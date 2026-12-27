# /// script
# requires-python = ">=3.13"
# dependencies = ["c2pa-python", "cryptography", "numpy", "scipy", "opencv-python-headless", "galois", "jpeglib", "pillow"]
# ///
# sign_demo.py：签名、时间说明、可选的联网时间戳、验证。用法：python sign_demo.py photo.jpg [video.mp4]
import base64, datetime, json, os, shutil, sys, tempfile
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
def der(pem):                                           # signer 里只能有正好一张证书：多放一张的话，指纹只算第一张，信任锚却两张都认，等于谁都能冒充
    cs = x509.load_pem_x509_certificates(pem.encode())
    if len(cs) != 1 or pem.count("BEGIN CERTIFICATE") != 1: raise ValueError("signer 里只能有一张证书")
    return cs[0].public_bytes(ser.Encoding.DER)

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

def time_hash(t): return R.sha("|".join([t["phone"], "1" if t["phone_auto"] else "0", t["os_network"] or "", t["gnss"] or ""]).encode())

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
def sign_photo(me, src, dst, commitments, when):        # src 是 ocam_ref.protect() 的成品，里面已有 OCAM1 段
    core = open(src, "rb").read(); rec = {"v": 1, "time": when, "commitments": [b64(c) for c in commitments], "signer": me.root, "pq": None}
    if me.pq: rec["pq"] = {"alg": "ML-DSA-65", "pub": b64(me.pq_pub), "sig": b64(me.pq.sign(R.pq_message(core, commitments, time_hash(when), der(me.root))))}
    c2pa_sign(me, src, dst, rec)
def sign_video(me, src, dst, commitments, when, box=b""):        # 录完再签。C2PA 会挪动 MP4 内部的位置表，第二签名没法验，所以视频只签一种
    c2pa_sign(me, src, dst, {"v": 1, "time": when, "commitments": [b64(c) for c in commitments], "signer": me.root, "pq": {"alg": "ML-DSA-65", "pub": b64(me.pq_pub), "sig": None} if me.pq else None, "box": b64(box)})
def add_timestamp(me, src, dst, tsa): c2pa_sign(me, src, dst, None, tsa)     # 可选，要联网：给已经签好的文件补一个第三方时间戳

# ---------- 4. 验证（网页 verify.js 是同样的顺序） ----------
def find_record(doc):
    """公开记录只认一条：在当前声明里，或者在当前声明经 parentOf 一路指到的那个声明里（补时间戳会在外面再套一层）。
    不能“从所有声明里找”：签名只管当前声明这一串，别人可以往文件里多塞一个声明，里面放一条假记录。
    所以这一串以外还有别的声明、这一串里有两条记录，一律不认，抛 ValueError。"""
    ms, label, seen, rec = doc["manifests"], doc.get("active_manifest"), [], None
    while label in ms and label not in seen:
        seen.append(label); got = [a["data"] for a in ms[label].get("assertions", []) if a["label"] == LABEL]
        if got: rec = got[0] if len(got) == 1 else None; break
        up = [i.get("active_manifest") for i in ms[label].get("ingredients", []) if i.get("relationship") == "parentOf"]
        label = up[0] if len(up) == 1 and len(ms[label].get("ingredients", [])) == 1 else None
    if rec is None: raise ValueError("没有公开记录")
    if set(ms) != set(seen): raise ValueError("照片里有多余的声明")
    if rec.get("v") != 1 or len(rec.get("commitments") or []) != 8: raise ValueError("公开记录的格式不对")
    return rec
def check(p, published=None, tsa_roots=None):
    r = Reader(p, context=cfg(tsa_roots=tsa_roots)); doc = json.loads(r.json()); store = doc["manifests"]; ms = store.values()
    rec = find_record(doc); root = der(rec["signer"]); pq = rec["pq"]
    out = {"没改过": r.get_validation_state() != "Invalid"}
    out["签名者属实"] = Reader(p, context=cfg(rec["signer"])).get_validation_state() == "Trusted"      # 拿照片自带的根证书当信任锚再验一遍；贴别人的证书会在这里露馅
    fp = R.fingerprint(root, base64.b64decode(pq["pub"]) if pq else b""); out["指纹"] = fp[:16]; out["和公布的指纹一致"] = None if published is None else fp == published
    if pq and pq["sig"]:
        msg = R.pq_message(R.strip_c2pa(open(p, "rb").read()), [base64.b64decode(c) for c in rec["commitments"]], time_hash(rec["time"]), root)
        try: mldsa.MLDSA65PublicKey.from_public_bytes(base64.b64decode(pq["pub"])).verify(base64.b64decode(pq["sig"]), msg); out["第二签名"] = True
        except InvalidSignature: out["第二签名"] = False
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
