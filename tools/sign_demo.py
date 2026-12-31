# /// script
# requires-python = "==3.13.*"
# dependencies = ["c2pa-python==0.39.2", "cryptography==51.0.1", "numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0"]
# ///
# sign_demo.py：签名、时间说明、可选的联网时间戳、验证。用法：python sign_demo.py photo.jpg [video.mp4]
import base64, datetime, json, os, re, shutil, struct, sys, tempfile
from c2pa import Builder, C2paBuilderIntent as I, C2paDigitalSourceType as S, C2paSigningAlg as A, Context, Reader, Settings, Signer
from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec, mldsa
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
import ocam_ref as R

LABEL = "app.ocam.record"                               # 标签别以 .v1 结尾，会被当成版本号去掉
b64 = lambda b: base64.b64encode(b).decode()
def _tlv(b):
    """严格的 DER：把一层里的各项拆成 [(标签, 内容, 连头带内容)]。长度的写法不是最短的、对不上，抛 ValueError。"""
    out, p = [], 0
    while p < len(b):
        if p + 2 > len(b): raise ValueError("DER 不对")
        n, head = b[p + 1], 2
        if n >= 0x80:
            k = n - 0x80
            if not 1 <= k <= 3 or p + 2 + k > len(b) or b[p + 2] == 0: raise ValueError("DER 不对")
            n = int.from_bytes(b[p + 2:p + 2 + k], "big"); head += k
            if n < 0x80: raise ValueError("DER 不对")
        if p + head + n > len(b): raise ValueError("DER 不对")
        out.append((b[p], b[p + head:p + head + n], b[p:p + head + n])); p += head + n
    return out
def _uint(x, most):                                     # DER 里的正整数：不是 0，写法最短，不超过 most 个字节
    t, c, _ = x
    return t == 2 and 1 <= len(c) <= most and c[0] < 0x80 and (c[0] != 0 or (len(c) > 1 and c[1] >= 0x80))
def _when(x):                                           # 证书里的时间：2049 年以前 YYMMDDHHMMSSZ，2050 年以后 YYYYMMDDHHMMSSZ，真有这一刻
    t, c, _ = x
    m = re.fullmatch(rb"([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})Z" if t == 0x17 else rb"([0-9]{4})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})Z", c) if t in (0x17, 0x18) else None
    if not m: return False
    y, mo, d, h, mi, sec = (int(v) for v in m.groups())
    if t == 0x17: y += 1900 if y >= 50 else 2000
    elif y < 2050: return False
    return real_time(y, mo, d, h, mi, sec)
def real_time(y, mo, d, h, mi, sec):                    # 真有这一天、这一刻
    days = [31, 29 if y % 4 == 0 and (y % 100 != 0 or y % 400 == 0) else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]
    return 1 <= mo <= 12 and 1 <= d <= days[mo - 1] and h <= 23 and mi <= 59 and sec <= 59
_ALG = bytes.fromhex("300a06082a8648ce3d040303")                                             # ecdsa-with-SHA384
_NAME = bytes.fromhex("3016311430120603550403") + b"\x0c\x0bDevice Root"                     # CN=Device Root
_SPKI = bytes.fromhex("3076301006072a8648ce3d020106052b8104002203620004")                    # P-384 的公钥，后面跟 96 个字节
_EXTS = [bytes.fromhex(x) for x in ("30120603551d130101ff040830060101ff020100",              # 能签发证书，下面不能再有一级
                                    "300e0603551d0f0101ff040403020106",                      # 用途：签证书、签吊销表
                                    "301d0603551d0e04160414", "301f0603551d23041830168014")] # 自己的钥匙编号、签发者的钥匙编号，后面各跟 20 个字节
def root_shape(d):
    """d 是不是这个 App 做出来的那种根证书，逐字节照模板对：版本、序号、算法、名字、有效期、P-384 公钥、四个扩展项、签名，一项不多一项不少。
    不靠各家的证书解析库来判断“是不是一张证书”：手机、电脑、浏览器里的库松紧不一样，同一个文件会得出不同的结论。
    手机端的 Record.rootShape、网页的 rootShape 是同一个模板，考题在 testdata/attacks/rules.json 的 signers 里。"""
    try:
        (t, body, _), = _tlv(d)
        tbs, alg, sig = _tlv(body)
        ver, serial, alg1, issuer, valid, subject, spki, ext = _tlv(tbs[1])
        t1, t2 = _tlv(valid[1])
        (st, sq, _), = _tlv(sig[1][1:])
        r, s_ = _tlv(sq)
        (et, es, _), = _tlv(ext[1])
        e = [x[2] for x in _tlv(es)]
        return (t == 0x30 and tbs[0] == 0x30 and ver[2] == bytes.fromhex("a003020102") and _uint(serial, 20) and alg1[2] == _ALG and issuer[2] == _NAME
                and valid[0] == 0x30 and _when(t1) and _when(t2) and subject[2] == _NAME and spki[2][:len(_SPKI)] == _SPKI and len(spki[2]) == len(_SPKI) + 96
                and ext[0] == 0xA3 and et == 0x30 and len(e) == 4 and e[0] == _EXTS[0] and e[1] == _EXTS[1]
                and e[2][:-20] == _EXTS[2] and e[3][:-20] == _EXTS[3] and len(e[2]) == len(_EXTS[2]) + 20 and e[2][-20:] == e[3][-20:]
                and alg[2] == _ALG and sig[0] == 3 and sig[1][:1] == b"\0" and st == 0x30 and _uint(r, 49) and _uint(s_, 49))
    except (ValueError, IndexError):
        return False
SIGNER_MOST = 4096                                       # signer 最多这么多个字符（UTF-16 的码元，三处数法一样：能过正则的只有 ASCII）
def der(pem):
    """signer 必须是正好一张根证书的 PEM，除了空白一个字都不能多，证书是 root_shape() 说的那种。返回它的 DER；不是就抛 ValueError。
    为什么这么严：C2PA 的库读信任锚时不看标签，任何 -----BEGIN xxx----- 段都算一张证书。只数“BEGIN CERTIFICATE”有几个的话，
    别人在后面夹一段标签不一样的，指纹照旧算第一张，信任锚却两张都认，等于谁都能冒充。"""
    # 最长 SIGNER_MOST 个字符：这种根证书连空白不到一千个字符，再长的不用看，也免得有人塞几百万个字符进来拖垮验证的那一方
    m = re.fullmatch(r"[ \t\r\n]*-----BEGIN CERTIFICATE-----([A-Za-z0-9+/= \t\r\n]+)-----END CERTIFICATE-----[ \t\r\n]*", pem) if isinstance(pem, str) and len(pem) <= SIGNER_MOST else None
    if not m: raise ValueError("signer 不是正好一张证书")
    text = re.sub(r"[ \t\r\n]", "", m.group(1))            # 空白只认空格、制表符、回车、换行这四种：三处的“空白”各有各的范围，写死才一样
    try: d = base64.b64decode(text, validate=True)
    except ValueError: raise ValueError("signer 不是正好一张证书") from None
    if b64(d) != text or not root_shape(d): raise ValueError("signer 不是正好一张证书")       # base64 不能有第二种写法；证书后面不能跟着别的字节
    return d
def root_pem(d):                                          # 交给 C2PA 的库当信任锚的，永远是用 DER 重新写出来的这一份，不是记录里的原文
    t = b64(d); return "-----BEGIN CERTIFICATE-----\n" + "".join(t[i:i + 64] + "\n" for i in range(0, len(t), 64)) + "-----END CERTIFICATE-----\n"

# ---------- 1. 钥匙和证书 ----------
class Identity:                                         # 手机上两把私钥都在 AndroidKeyStore 里，取不出来。用 P-384，不用 P-256，原因见 PLAN.md 的 A9
    def __init__(self, pq=True):
        self.key = ec.generate_private_key(ec.SECP384R1()); self.pq = mldsa.MLDSA65PrivateKey.generate() if pq else None
        self.root = self.cert("Device Root", True); self.chain = self.cert("Device Signing Key", False) + self.root
        self.pq_pub = self.pq.public_key().public_bytes(ser.Encoding.Raw, ser.PublicFormat.Raw) if pq else b""
        self.fingerprint = R.fingerprint(der(self.root), self.pq_pub)
    def cert(self, cn, ca):                             # 单张自签证书会被 C2PA 拒绝，所以用同一把钥匙签“根证书 + 签名证书”两张
        now = datetime.datetime.now(datetime.timezone.utc); pub = self.key.public_key()
        # 签名证书的主题里要有组织名 O：没有的话，内置旧版库（0.90）的 c2patool 0.27.23 会把签名判成不对（claimSignature.mismatch），新版库才认。写的是 App 的代号，不是人名
        nm = lambda c, org=False: x509.Name(([x509.NameAttribute(NameOID.ORGANIZATION_NAME, "ocam")] if org else []) + [x509.NameAttribute(NameOID.COMMON_NAME, c)])
        b = (x509.CertificateBuilder().subject_name(nm(cn, not ca)).issuer_name(nm("Device Root")).public_key(pub).serial_number(x509.random_serial_number())
             .not_valid_before(now - datetime.timedelta(minutes=5)).not_valid_after(now + datetime.timedelta(days=9000 if ca else 8900))
             .add_extension(x509.BasicConstraints(ca, 0 if ca else None), True)
             .add_extension(x509.KeyUsage(not ca, False, False, False, False, ca, ca, False, False), True)
             .add_extension(x509.SubjectKeyIdentifier.from_public_key(pub), False).add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(pub), False))
        if not ca: b = b.add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.EMAIL_PROTECTION]), False)
        return b.sign(self.key, hashes.SHA384()).public_bytes(ser.Encoding.PEM).decode()
    def raw_sign(self, d):                              # C2PA 要 96 字节的 r||s；AndroidKeyStore 给的是 DER，要转换
        r, s = decode_dss_signature(self.key.sign(d, ec.ECDSA(hashes.SHA384()))); return r.to_bytes(48, "big") + s.to_bytes(48, "big")

# ---------- 2. 时间说明：每张照片都公开写明，时间来自手机时钟，可以被更改 ----------
NOTE_ZH = "这个时间来自手机时钟，可以被更改，不能单独证明拍摄时间。只有另外带有第三方时间戳时，才能证明照片最晚在那个时间已经存在。"
NOTE_EN = ("This time comes from the phone's clock. It can be changed, so on its own it does not prove when the photo was taken. "
           "Only a separate third-party timestamp proves that the photo existed by that time.")
def time_statement(phone, auto, os_network=None, gnss=None):     # 后两个不联网也能拿到：SystemClock.currentNetworkTimeClock() / currentGnssTimeClock()
    return {"source": "phone_clock", "changeable": True, "phone": phone, "phone_auto": auto, "os_network": os_network, "gnss": gnss, "note_zh": NOTE_ZH, "note_en": NOTE_EN}

def time_hash(t): return R.sha("|".join([t["phone"], "1" if t["phone_auto"] else "0", t.get("os_network") or "", t.get("gnss") or ""]).encode())

# ---------- 3. 签名 ----------
def cfg(anchor=None, tsa_roots=None, late=False):
    c = {"verify": {"verify_trust": True, "verify_timestamp_trust": True, "remote_manifest_fetch": False, "ocsp_fetch": False},
         "core": {"time_stamp_request_attempts": 1, "time_stamp_request_timeout_in_ms": 4000},      # 不设的话，时间戳网站不应答时会卡 31 秒
         "builder": {"thumbnail": {"enabled": False}}}                                              # 不关缩略图，每张多约 100 KB
    c["trust"] = {"anchors": [{"trust_anchors": pem, "trust_uri": kind, "trust_kind": kind} for pem, kind in ((anchor, "manifest"), (tsa_roots, "tsa")) if pem]}
    if late: c["builder"]["auto_timestamp_assertion"] = {"enabled": True, "skip_existing": True, "fetch_scope": "all"}
    return Context(Settings.from_dict(c))
def c2pa_sign(me, src, dst, record=None, tsa=None):     # 先写临时文件：签名失败时 C2PA 会留下半个文件
    m = {"claim_generator_info": [{"name": "ocam", "version": "0.1"}]}
    if record: m["assertions"] = [{"label": LABEL, "data": record}]
    b = Builder(json.dumps(m), context=cfg(late=record is None)); b.set_intent(I.UPDATE) if record is None else b.set_intent(I.CREATE, S.DIGITAL_CAPTURE)
    d = tempfile.mkdtemp(); tmp = os.path.join(d, os.path.basename(dst))
    try: b.sign_file(src, tmp, Signer.from_callback(me.raw_sign, A.ES384, me.chain, tsa)); os.replace(tmp, dst)
    finally: shutil.rmtree(d, ignore_errors=True)   # 成不成功都把临时文件夹删掉
def sign_record(me, src, commitments, when):            # 照片的公开记录。src 是 ocam_ref.protect() 的成品，里面已有 OCAM1 段
    core = open(src, "rb").read(); rec = {"v": 1, "time": when, "commitments": [b64(c) for c in commitments], "signer": me.root, "pq": None}
    if me.pq: rec["pq"] = {"alg": "ML-DSA-65", "pub": b64(me.pq_pub), "sig": b64(me.pq.sign(R.pq_message(core, commitments, time_hash(when), der(me.root))))}
    return rec
def sign_photo(me, src, dst, commitments, when): c2pa_sign(me, src, dst, sign_record(me, src, commitments, when))
def sign_video(me, src, dst, commitments, when, box=b""):        # 录完再签。C2PA 会挪动 MP4 内部的位置表，第二签名没法验，所以视频只签一种
    c2pa_sign(me, src, dst, {"v": 1, "time": when, "commitments": [b64(c) for c in commitments], "signer": me.root, "pq": {"alg": "ML-DSA-65", "pub": b64(me.pq_pub), "sig": None} if me.pq else None, "box": b64(box)})
def add_timestamp(me, src, dst, tsa): c2pa_sign(me, src, dst, None, tsa)     # 可选，要联网：给已经签好的文件补一个第三方时间戳

# ---------- 4. 验证（网页 verify.js 是同样的顺序） ----------
PHONE_TIME = re.compile(r"([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})([+-])([0-9]{2}):([0-9]{2})")     # 手机时间：到秒，带时区
UTC_TIME = re.compile(r"([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})Z")                                  # 系统网络时间、卫星时间：到秒，UTC
def good_time(t):
    """时间说明的格式对不对。每一项的写法都是定死的，手机端的 TimeStatement.parse、网页的 goodTime 是同一个规矩。"""
    if not isinstance(t, dict) or t.get("source") != "phone_clock" or t.get("changeable") is not True or not isinstance(t.get("phone_auto"), bool): return False
    m = PHONE_TIME.fullmatch(t["phone"]) if isinstance(t.get("phone"), str) else None
    if not m or not real_time(*(int(v) for v in m.groups()[:6])) or int(m.group(9)) > 59 or int(m.group(8)) * 60 + int(m.group(9)) > 18 * 60: return False      # 时区最多差 18 小时
    for x in (t.get("os_network"), t.get("gnss")):
        m = UTC_TIME.fullmatch(x) if isinstance(x, str) else None
        if x is not None and not (m and real_time(*(int(v) for v in m.groups()))): return False
    return t.get("note_zh") == NOTE_ZH and t.get("note_en") == NOTE_EN       # 两句固定的说明一个字都不能改：换成“已由第三方证明”也得认不出才行
def raw(text, size):
    """记录里的 base64 只认标准写法（有补位、没有空白），解出来的长度要正好。不是就抛 ValueError。"""
    if not isinstance(text, str): raise ValueError("公开记录的格式不对")
    b = base64.b64decode(text, validate=True)
    if b64(b) != text or len(b) != size: raise ValueError("公开记录的格式不对")
    return b
PQ_PUB, PQ_SIG = 1952, 3309                             # ML-DSA-65 的公钥和签名有多少字节
def good_record(rec):
    """公开记录里每一项的类型、写法、长度都对。标准不能是三处里最松的：同一个文件，手机端、网页、这里的结论必须相同。"""
    try:
        com, pq = rec.get("commitments"), rec.get("pq")
        if not isinstance(com, list) or len(com) != 8: return False
        for c in com: raw(c, 32)
        if pq is not None:
            if not isinstance(pq, dict) or pq.get("alg") != "ML-DSA-65": return False
            raw(pq.get("pub"), PQ_PUB)
            if pq.get("sig") is not None: raw(pq["sig"], PQ_SIG)
        return good_time(rec.get("time"))
    except ValueError:
        return False
class NewerRecord(ValueError): pass                      # 记录是比这一版更新的 App 写的：不是伪造，只是读不了，要分开说
def find_record(doc):
    """公开记录只认一条：在当前声明里，或者在当前声明经 parentOf 一路指到的那个声明里（补时间戳会在外面再套一层）。
    不能“从所有声明里找”：签名只管当前声明这一串，别人可以往文件里多塞一个声明，里面放一条假记录。
    整个文件里都没有记录返回 None。这一串以外还有别的声明、一个声明里两条记录、格式不对，抛 ValueError；新版本写的抛 NewerRecord。
    手机端的 Record.find、网页的 findRecord 是同一个规矩，三处用 testdata/attacks/rules.json 对过。"""
    ms, label, seen, hit = doc.get("manifests"), doc.get("active_manifest"), [], None
    if ms is None: ms = {}                               # 没有清单：没有记录。写了但不是“名字 → 声明”的样子，或者哪个声明不是对象：格式不对
    if not isinstance(ms, dict) or not all(isinstance(m, dict) for m in ms.values()): raise ValueError("清单的格式不对")
    records = lambda m: [a.get("data") for a in m.get("assertions") or [] if a.get("label") == LABEL]
    while isinstance(label, str) and label and label in ms and label not in seen:
        seen.append(label); got = records(ms[label])
        if got:
            if len(got) != 1: raise ValueError("一个声明里有两条公开记录")
            hit = got; break
        up = ms[label].get("ingredients") or []
        label = up[0].get("active_manifest") if len(up) == 1 and up[0].get("relationship") == "parentOf" else None
    if hit is None:
        if any(records(m) for m in ms.values()): raise ValueError("公开记录不在签名管着的声明里")
        return None
    if set(ms) != set(seen): raise ValueError("照片里有多余的声明")
    rec, num = hit[0], lambda x: isinstance(x, (int, float)) and not isinstance(x, bool)
    if not isinstance(rec, dict) or not num(rec.get("v")): raise ValueError("公开记录的格式不对")
    if rec["v"] > 1: raise NewerRecord("公开记录是新版本写的，这一版读不了")
    if rec["v"] != 1 or not good_record(rec): raise ValueError("公开记录的格式不对")
    return rec
def check(p, published=None, tsa_roots=None):            # 文件读不出来抛 C2paError；公开记录不对、是已知的伪造办法做的，抛 ValueError；别的异常不会跑出来
    try: return _check(p, published, tsa_roots)
    except (KeyError, TypeError, AttributeError, IndexError, struct.error) as e: raise ValueError("公开记录或者文件的结构不对") from e
def _check(p, published, tsa_roots):
    r = Reader(p, context=cfg(tsa_roots=tsa_roots)); doc = json.loads(r.json()); store = doc["manifests"]; ms = store.values()
    rec = find_record(doc)
    if rec is None: raise ValueError("没有公开记录")
    root = der(rec.get("signer")); pq = rec.get("pq")
    out = {"没改过": r.get_validation_state() in ("Valid", "Trusted")}
    out["签名者属实"] = Reader(p, context=cfg(root_pem(root))).get_validation_state() == "Trusted"      # 拿照片自带的根证书当信任锚再验一遍；贴别人的证书会在这里露馅
    fp = R.fingerprint(root, base64.b64decode(pq["pub"]) if pq else b""); out["指纹"] = fp[:16]; out["和公布的指纹一致"] = None if published is None else fp == published
    if pq and pq.get("sig"):
        try:                                                # 文件的头走不通，就没法知道第二签名签的是什么：算它不对，不算整个文件读不了
            msg = R.pq_message(R.strip_c2pa(open(p, "rb").read()), [base64.b64decode(c) for c in rec["commitments"]], time_hash(rec["time"]), root)
            mldsa.MLDSA65PublicKey.from_public_bytes(base64.b64decode(pq["pub"])).verify(base64.b64decode(pq["sig"]), msg); out["第二签名"] = True
        except (InvalidSignature, ValueError): out["第二签名"] = False
    elif pq and open(p, "rb").read(2) == b"\xff\xd8": out["第二签名"] = False      # 照片里有第二把公钥，却没有第二签名：被人去掉了。只有视频允许没有
    out["手机时间（可以被更改）"] = rec["time"]["phone"]
    v = r.get_validation_results(); groups = [v["activeManifest"]] + [g["validationDeltas"] for g in v.get("ingredientDeltas") or []]; got = []
    for x in (x for g in groups for x in g.get("success", []) if x["code"] == "timeStamp.trusted"):           # 一张照片可以盖好几次，只算认识的机构
        label = x["url"].split("/c2pa/")[1].split("/")[0]; got.append((store[label]["signature_info"]["time"], x["explanation"].split("trusted: ")[-1].split(", trust list")[0]))
    out["第三方时间戳"] = sorted(got) or ("机构不认识" if any(m["signature_info"].get("time") for m in ms) else "没有")
    return out
if __name__ == "__main__":
    import tsa_server
    me = Identity(); src = sys.argv[1]; d = tempfile.mkdtemp(); j = lambda n: os.path.join(d, n); url, roots = tsa_server.start()
    k = R.derive(R.FAKE_TEST_RECOVERY_KEY); blob, rec = R.seal(k, {"name": '"测试"'}, b""); com = [base64.b64decode(c) for c in rec["commitments"]]
    core = R.put_segments(open(src, "rb").read(), blob); open(j("core.jpg"), "wb").write(core); now = time_statement("2026-12-25T11:02:33+01:00", True, "2026-12-25T10:02:33Z")
    sign_photo(me, j("core.jpg"), j("a.jpg"), com, now); a = open(j("a.jpg"), "rb").read(); print("离线签名，默认  ", check(j("a.jpg"), me.fingerprint), "多", len(a) - len(core), "字节"); assert R.strip_c2pa(a) == core
    x = bytearray(a); x[-5000] ^= 1; open(j("bad.jpg"), "wb").write(x); print("画面改 1 位     ", check(j("bad.jpg"), me.fingerprint))
    add_timestamp(me, j("a.jpg"), j("late.jpg"), url + "ok"); print("事后联网盖时间戳", check(j("late.jpg"), me.fingerprint, roots), "再多", os.path.getsize(j("late.jpg")) - len(a), "字节")
    thief = Identity(); mine, thief.root, thief.pq_pub = thief.root, me.root, me.pq_pub; sign_photo(thief, j("core.jpg"), j("fake.jpg"), com, now); print("别人贴我的证书  ", check(j("fake.jpg"), me.fingerprint))
    sign_video(me, j("core.jpg"), j("down.jpg"), com, now); print("第二签名被去掉  ", check(j("down.jpg"), me.fingerprint))      # 借用 sign_video：它不带第二签名
    for mode in ("silent", "garbage", "500"):
        try: add_timestamp(me, j("a.jpg"), j("x.jpg"), url + mode); print("时间戳网站", mode, "：不该成功")
        except Exception as e: print("时间戳网站", mode, "：报错，原文件没动", open(j("a.jpg"), "rb").read() == a, "，没留下半个文件", not os.path.exists(j("x.jpg")))
    if len(sys.argv) > 2: sign_video(me, sys.argv[2], j("v.mp4"), com, now, blob); print("视频            ", check(j("v.mp4"), me.fingerprint))
    print("样张在", d, "指纹", me.fingerprint); json.dump({"fingerprint": me.fingerprint, "tsa": roots, "reveal": {"name": [b64(R.unseal(k, blob)[0]["name"][0]), '"测试"']}}, open(j("info.json"), "w"))
