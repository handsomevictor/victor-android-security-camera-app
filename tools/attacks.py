# /// script
# requires-python = "==3.13.*"
# dependencies = ["c2pa-python==0.39.2", "cryptography==51.0.1", "numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0"]
# ///
"""已知的伪造办法，做成样张。参考代码、验证网页、手机端三处的验证都必须认得出（第 3 步验收时发现的）。

  uv run tools/attacks.py make        重新生成 testdata/attacks/（钥匙是现生成的，用完就丢，不落盘）

testdata/attacks/ 里除了样张还有 rules.json：两条规矩的考题和答案，手机端（RecordTest）、参考代码（test_ref.py）、
网页（test_web.py）都照这一份考，三处对同一份清单、同一个 signer 的结论必须相同。
  stores   C2PA 的库读出来的清单 → 认哪一条记录（want 是那条记录里的 x）、none（没有记录）、forged（判伪造）、newer（新版本写的）
  signers  记录里的 signer → 认不认（ok）

三种办法：
  orphan     往别人签好的照片里多塞一个声明，里面是伪造的公开记录（假的时间、假的承诺）。
             签名里有一段没人管的填充，缩短它腾出地方，文件长度不变，原来的哈希照样对。
             如果验证时“从所有声明里找记录”，找到的就是假的那条，而签名者验的是真的那个声明。
  two_roots  记录的 signer 里放两张根证书：受害者的在前，攻击者的在后。攻击者用自己的钥匙签一张不同的图。
             如果指纹只算第一张、信任锚却两张都认，结果就是“签名者属实、指纹和公布的一致”。
  odd_label  和 two_roots 一样，但攻击者那张的标签不写 CERTIFICATE（写成 X、TRUSTED CERTIFICATE、小写、空的……）。
             C2PA 的库读信任锚时不看标签，照样当一张证书；只数“BEGIN CERTIFICATE”有几个的检查就被绕过去了。
             第二轮验收时发现的。堵法：信任锚不用记录里的原文，用解析出来的那一张证书重新写一份。

orphan()、two_roots()、odd_label() 和 FORGERIES 也给 tools/test_ref.py、tools/test_web.py、tools/signcheck.py 用。
"""
import base64
import json
import os
import pathlib
import struct
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import ocam_ref as R          # noqa: E402
import sign_demo as S         # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "testdata/attacks"
FAKE_TIME = "2019-01-01T00:00:00+00:00"                 # 伪造的记录里写的时间，认出它就知道中招了


def app11(jpg):
    """JPEG 里的 C2PA：返回 [(段的位置, 段总长, 第几段, 内容长度)] 和拼起来的 JUMBF。"""
    segs, out, p = [], b"", 2
    while p < len(jpg):
        m = jpg[p + 1]
        if m == 0xDA:
            break
        n = struct.unpack(">H", jpg[p + 2:p + 4])[0]
        if m == 0xEB and jpg[p + 4:p + 6] == b"JP":
            z = struct.unpack(">I", jpg[p + 8:p + 12])[0]
            body = jpg[p + 12:p + 2 + n]
            segs.append((p, n + 2, z, len(body)))
            out += body if z == 1 else body[8:]
        p += 2 + n
    return segs, out


def boxes(b, at=0, end=None, depth=0):
    """JUMBF 的盒子树：[(深度, 位置, 长度, 类型, 名字)]。"""
    end, res = len(b) if end is None else end, []
    while at < end:
        n, t = struct.unpack(">I4s", b[at:at + 8])
        t, label = t.decode("latin1"), ""
        if t == "jumb":
            dn = struct.unpack(">I", b[at + 8:at + 12])[0]
            d = b[at + 16:at + 8 + dn]
            if d[16] & 2:
                label = d[17:d.index(b"\0", 17)].decode()
        res.append((depth, at, n, t, label))
        if t == "jumb":
            res += boxes(b, at + 8, at + n, depth + 1)
        at += n
    return res


def _head(n):                                           # CBOR 字节串的头
    return bytes([0x40 + n]) if n < 24 else bytes([0x58, n]) if n < 256 else b"\x59" + struct.pack(">H", n)


def _shrink(manifest, by=None):
    """把一个声明里签名的填充缩短 by 个字节（None 是缩到没有），几层盒子的长度跟着改。签名本身不动。"""
    tree = boxes(manifest)
    sig = next(x for x in tree if x[3] == "jumb" and x[4].startswith("c2pa.signature"))
    cb = next(x for x in tree if x[3] == "cbor" and sig[1] < x[1] < sig[1] + sig[2])
    i = manifest.find(b"\x63pad\x59", cb[1])
    if i < 0:
        raise ValueError("签名里没有找到填充，这个办法用不了")
    length = struct.unpack(">H", manifest[i + 5:i + 7])[0]
    old = 3 + length
    keep = 0 if by is None else next((n for n in range(length, -1, -1) if len(_head(n)) + n == old - by), None)
    if keep is None:
        raise ValueError("填充不够长，塞不下")
    new = _head(keep) + bytes(keep)
    cut = old - len(new)
    out = bytearray(manifest[:i + 4] + new + manifest[i + 4 + old:])
    for b in (tree[0], sig, cb):
        struct.pack_into(">I", out, b[1], b[2] - cut)
    return bytes(out), cut


def _record(path):
    store = json.loads(S.Reader(str(path), context=S.cfg()).json())
    return next(a["data"] for m in store["manifests"].values() for a in m["assertions"] if a["label"] == S.LABEL)


def _forged(signer):
    return {"v": 1, "time": S.time_statement(FAKE_TIME, True, "2019-01-01T00:00:00Z"), "commitments": [S.b64(bytes([0xEE]) * 32)] * 8, "signer": signer, "pq": None}


def orphan(victim_path, work):
    """返回伪造的文件内容：受害者的照片，前面多了一个攻击者签的声明。画面、受害者的声明都没动。"""
    work = pathlib.Path(work)
    victim = pathlib.Path(victim_path).read_bytes()
    thief = S.Identity(pq=False)
    (work / "any.jpg").write_bytes(R.strip_c2pa(victim))
    S.c2pa_sign(thief, str(work / "any.jpg"), str(work / "thief.jpg"), _forged(_record(victim_path)["signer"]))
    _, tj = app11((work / "thief.jpg").read_bytes())
    cm = next(x for x in boxes(tj) if x[0] == 1 and x[3] == "jumb")
    extra, _ = _shrink(tj[cm[1]:cm[1] + cm[2]])
    segs, vj = app11(victim)
    mine = [x for x in boxes(vj) if x[0] == 1 and x[3] == "jumb"]
    if len(segs) != 1 or len(mine) != 1:
        raise ValueError("只会处理一个 APP11 段、一个声明的照片")
    am = mine[0]
    kept, cut = _shrink(vj[am[1]:am[1] + am[2]], len(extra))
    assert cut == len(extra)
    nj = vj[:am[1]] + extra + kept + vj[am[1] + am[2]:]
    p, n, _, _ = segs[0]
    out = victim[:p + 12] + nj + victim[p + n:]
    assert len(out) == len(victim) and R.strip_c2pa(out) == R.strip_c2pa(victim)
    return out


def two_roots(victim_path, work):
    """返回伪造的文件内容：一张画面不同的图，攻击者签的，记录的 signer 里受害者的根证书在前、攻击者的在后。"""
    work = pathlib.Path(work)
    thief = S.Identity(pq=False)
    other = bytearray(R.strip_c2pa(pathlib.Path(victim_path).read_bytes()))
    other[-300] ^= 0x55
    (work / "other.jpg").write_bytes(other)
    S.c2pa_sign(thief, str(work / "other.jpg"), str(work / "two.jpg"), _forged(_record(victim_path)["signer"] + thief.root))
    return (work / "two.jpg").read_bytes()


# 标签的各种写法，和放在前面还是后面。"swap" 是反过来：受害者那张换标签，攻击者的用正常写法
ODD_LABELS = ("X", "TRUSTED CERTIFICATE", "X509 CERTIFICATE", "certificate", " CERTIFICATE", "", "X:before", "X:crlf", "swap")


def odd_label(victim_path, work, how="X"):
    """返回伪造的文件内容：和 two_roots 一样，只是 signer 里攻击者那张证书的标签换了写法。how 见 ODD_LABELS。"""
    work = pathlib.Path(work)
    thief = S.Identity(pq=False)
    mine = _record(victim_path)["signer"]
    body = lambda pem: "\n".join(x for x in pem.strip().splitlines() if not x.startswith("-----"))      # noqa: E731
    block = lambda label, pem: "-----BEGIN %s-----\n%s\n-----END %s-----\n" % (label, body(pem), label)   # noqa: E731
    if how == "swap":
        signer = block("X", mine) + thief.root
    elif how == "X:before":
        signer = block("X", thief.root) + mine
    elif how == "X:crlf":
        signer = (mine + block("X", thief.root)).replace("\n", "\r\n")
    else:
        signer = mine + block(how, thief.root)
    other = bytearray(R.strip_c2pa(pathlib.Path(victim_path).read_bytes()))
    other[-300] ^= 0x55
    (work / "other.jpg").write_bytes(other)
    S.c2pa_sign(thief, str(work / "other.jpg"), str(work / "odd.jpg"), _forged(signer))
    return (work / "odd.jpg").read_bytes()


# 测试都照这张表逐个做：(说明, 做法)
FORGERIES = (("多塞一个声明、里面放假记录", orphan), ("signer 里放两张证书", two_roots)) + tuple(
    ("signer 里夹一段标签是“%s”的证书" % how, lambda v, w, how=how: odd_label(v, w, how)) for how in ODD_LABELS)


def verdict(store):
    """参考代码对一份清单的结论，写法和 rules.json 的 want 一样。"""
    try:
        r = S.find_record(store)
    except S.NewerRecord:
        return "newer"
    except ValueError:
        return "forged"
    return "none" if r is None else r.get("x")


def rules_pem():
    """给 rules() 用的一张真的根证书。要挑长度不是 3 的倍数的：这样 base64 末尾有补位，才做得出“写法不标准、解出来却一样”的考题。"""
    while True:
        pem = S.Identity(pq=False).root
        if len(S.der(pem)) % 3:
            return pem


def rules(pem):
    """两条规矩的考题。pem 是 rules_pem() 给的证书。答案是照规矩手写的，不是跑出来的；make() 会核对参考代码和它一致。"""
    cut = lambda d: {k: v for k, v in d.items() if v is not ...}                                    # noqa: E731  值写成 ... 表示去掉这一项
    b = lambda n, fill=0: S.b64(bytes([fill]) * n)                                                  # noqa: E731
    good_time = {"source": "phone_clock", "changeable": True, "phone": "2026-12-25T11:02:33+01:00", "phone_auto": True, "os_network": "2026-12-25T10:02:33Z", "gnss": None,
                 "note_zh": S.NOTE_ZH, "note_en": S.NOTE_EN}
    good_pq = {"alg": "ML-DSA-65", "pub": b(S.PQ_PUB), "sig": b(S.PQ_SIG)}

    def rec(x="A", **kw):
        r = {"v": 1, "time": good_time, "commitments": [b(32)] * 8, "signer": "s", "pq": None, "x": x}
        r.update(kw)
        return cut(r)
    when = lambda **kw: one(rec(time=cut(dict(good_time, **kw))))                                   # noqa: E731  时间说明里只改这一项
    phone = lambda t: when(phone=t)                                                                 # noqa: E731
    pq = lambda **kw: one(rec(pq=cut(dict(good_pq, **kw))))                                         # noqa: E731  第二把钥匙那一段里只改这一项
    com = lambda c: one(rec(commitments=[b(32)] * 7 + [c]))                                         # noqa: E731  只改最后一个承诺
    has = lambda *r: {"assertions": [{"label": "c2pa.actions.v2", "data": {}}] + [{"label": S.LABEL, "data": x} for x in r]}   # noqa: E731
    up = lambda *to, rel="parentOf": {"assertions": [{"label": "c2pa.actions.v2", "data": {}}],     # noqa: E731
                                      "ingredients": [dict({"active_manifest": t}, **({"relationship": rel} if rel else {})) for t in to]}
    st = lambda active, **ms: dict({"manifests": {k.replace("_", ""): v for k, v in ms.items()}}, **({} if active is ... else {"active_manifest": active}))   # noqa: E731
    one = lambda r: st("A", A=has(r))                                                               # noqa: E731
    fake = rec("假")
    nbsp, bom = "\u00a0", "\ufeff"
    stores = [
        ("记录在当前声明里", one(rec()), "A"),
        ("补过一次时间戳：经 parentOf 找到", st("B", A=has(rec()), B=up("A")), "A"),
        ("补过两次时间戳", st("C", A=has(rec()), B=up("A"), C=up("B")), "A"),
        ("清单里的先后顺序不算数", st("C", C=up("B"), B=up("A"), A=has(rec())), "A"),
        ("别的软件签的，没有记录", st("A", A=up()), "none"),
        ("空的", {}, "none"),
        ("清单是 null", {"manifests": None, "active_manifest": "A"}, "none"),
        # 清单要是“名字 → 声明”，每个声明要是对象。C2PA 的库写不出别的样子，三处也要说得一样
        ("清单是数组，里面有记录", {"manifests": [has(rec())], "active_manifest": "A"}, "forged"),
        ("清单是空的数组", {"manifests": [], "active_manifest": "A"}, "forged"),
        ("清单是文字", {"manifests": "A", "active_manifest": "A"}, "forged"),
        ("清单是 0", {"manifests": 0}, "forged"),
        ("清单是 false", {"manifests": False}, "forged"),
        ("当前声明是 null", st("A", A=None), "forged"),
        ("当前声明是数组", st("A", A=[has(rec())]), "forged"),
        ("别的软件签的，旁边有一个声明是文字", st("A", A=up(), X="x"), "forged"),
        ("别的软件签的，旁边有一个声明是数组", st("A", A=up(), X=[]), "forged"),
        ("绕圈，哪里都没有记录", st("B", A=up("B"), B=up("A")), "none"),
        ("多塞一个声明，放在前面", st("A", X=has(fake), A=has(rec())), "forged"),
        ("多塞一个声明，放在后面", st("A", A=has(rec()), X=has(fake)), "forged"),
        ("多塞一个没有记录的声明", st("A", A=has(rec()), X=up()), "forged"),
        ("一个声明里两条记录", st("A", A=has(rec(), fake)), "forged"),
        ("一个声明里同一条记录放两遍", st("A", A=has(rec(), rec())), "forged"),
        ("绕圈，记录在圈外", st("B", A=up("B"), B=up("A"), X=has(rec())), "forged"),
        ("两个来料", st("B", A=has(rec()), X=has(fake), B=up("A", "X")), "forged"),
        ("同一个来料写两遍", st("B", A=has(rec()), B=up("A", "A")), "forged"),
        ("来料指到不存在的声明", st("B", A=has(rec()), B=up("Z")), "forged"),
        ("来料是拼进来的素材（componentOf）", st("B", A=has(rec()), B=up("A", rel="componentOf")), "forged"),
        ("来料没写是什么关系", st("B", A=has(rec()), B=up("A", rel=None)), "forged"),
        ("来料的关系大小写不对", st("B", A=has(rec()), B=up("A", rel="ParentOf")), "forged"),
        ("来料指的声明名是数字", st("B", **{"5": has(rec()), "B": up(5)}), "forged"),
        ("没写当前声明是哪个", st(..., A=has(rec())), "forged"),
        ("当前声明不存在", st("Q", A=has(rec())), "forged"),
        ("当前声明的名字大小写不对", st("a", A=has(rec())), "forged"),
        ("当前声明的名字是数字", st(5, **{"5": has(rec())}), "forged"),
        ("当前声明的名字是空的", {"active_manifest": "", "manifests": {"": has(rec())}}, "forged"),
        ("外面套的那层自己也带一条记录", st("B", A=has(rec()), B=dict(up("A"), assertions=[{"label": S.LABEL, "data": fake}])), "forged"),
        ("版本写成 1.0", one(rec(v=1.0)), "A"),
        ("版本是 2", one(rec(v=2)), "newer"),
        ("版本是 1.5", one(rec(v=1.5)), "newer"),
        ("版本是 0", one(rec(v=0)), "forged"),
        ("版本是文字", one(rec(v="1")), "forged"),
        ("版本是 true", one(rec(v=True)), "forged"),
        ("版本是 null", one(rec(v=None)), "forged"),
        ("没写版本", one(rec(v=...)), "forged"),
        ("承诺 7 个", one(rec(commitments=[""] * 7)), "forged"),
        ("承诺 9 个", one(rec(commitments=[""] * 9)), "forged"),
        ("承诺是 8 个字的文字", one(rec(commitments="12345678")), "forged"),
        ("承诺是 8 个数字", one(rec(commitments=[1] * 8)), "forged"),
        ("承诺里有一个 null", one(rec(commitments=[""] * 7 + [None])), "forged"),
        ("没有承诺", one(rec(commitments=...)), "forged"),
        ("承诺少一个字节", com(b(31)), "forged"),
        ("承诺多一个字节", com(b(33)), "forged"),
        ("承诺的 base64 没有补位", com(b(32).rstrip("=")), "forged"),
        ("承诺的 base64 里有换行", com(b(32)[:20] + "\n" + b(32)[20:]), "forged"),
        ("承诺的 base64 后面带空格", com(b(32) + " "), "forged"),
        ("承诺用的是网址用的那种 base64", com(b(32, 0xFF).replace("/", "_").replace("+", "-")), "forged"),
        ("承诺的 base64 最后几位不是 0", com(b(32)[:-2] + "B="), "forged"),
        ("承诺是别的字节，写法标准", com(b(32, 0xFF)), "A"),
        ("pq 是文字", one(rec(pq="x")), "forged"),
        ("pq 是数组", one(rec(pq=[])), "forged"),
        ("pq 是数字", one(rec(pq=0)), "forged"),
        ("pq 是 false", one(rec(pq=False)), "forged"),
        ("pq 是空的对象", one(rec(pq={})), "forged"),
        ("没写 pq，当成没有第二把钥匙", one(rec(pq=...)), "A"),
        ("有第二把钥匙和第二签名", pq(), "A"),
        ("有第二把钥匙，第二签名是 null（视频）", pq(sig=None), "A"),
        ("有第二把钥匙，没写第二签名", pq(sig=...), "A"),
        ("第二签名的算法不认识", pq(alg="ML-DSA-87"), "forged"),
        ("没写第二签名的算法", pq(alg=...), "forged"),
        ("第二把公钥少一个字节", pq(pub=b(S.PQ_PUB - 1)), "forged"),
        ("第二把公钥多一个字节", pq(pub=b(S.PQ_PUB + 1)), "forged"),
        ("第二把公钥是空的", pq(pub=""), "forged"),
        ("第二把公钥是 null", pq(pub=None), "forged"),
        ("没写第二把公钥", pq(pub=...), "forged"),
        ("第二把公钥的 base64 里有别的符号", pq(pub="*" + b(S.PQ_PUB)[1:]), "forged"),
        ("第二签名少一个字节", pq(sig=b(S.PQ_SIG - 1)), "forged"),
        ("第二签名是空的", pq(sig=""), "forged"),
        ("第二签名是数字", pq(sig=5), "forged"),
        ("第二签名是 false", pq(sig=False), "forged"),
        ("时间说明是文字", one(rec(time="x")), "forged"),
        ("时间说明是数组", one(rec(time=[])), "forged"),
        ("时间说明是 null", one(rec(time=None)), "forged"),
        ("时间说明是空的对象", one(rec(time={})), "forged"),
        ("没有时间说明", one(rec(time=...)), "forged"),
        ("时间的来源写的不是手机时钟", when(source="gps"), "forged"),
        ("没写时间的来源", when(source=...), "forged"),
        ("写着时间不能更改", when(changeable=False), "forged"),
        ("“可以更改”写成了文字", when(changeable="true"), "forged"),
        ("“可以更改”写成了 1", when(changeable=1), "forged"),
        ("没写可不可以更改", when(changeable=...), "forged"),
        ("自动对时是关的", when(phone_auto=False), "A"),
        ("自动对时写成了文字", when(phone_auto="true"), "forged"),
        ("自动对时写成了 1", when(phone_auto=1), "forged"),
        ("自动对时是 null", when(phone_auto=None), "forged"),
        ("没写自动对时", when(phone_auto=...), "forged"),
        ("没写手机时间", when(phone=...), "forged"),
        ("手机时间是 null", phone(None), "forged"),
        ("手机时间是数字", phone(1798192953), "forged"),
        ("手机时间没有时区", phone("2026-12-25T11:02:33"), "forged"),
        ("手机时间的时区写成 Z", phone("2026-12-25T10:02:33Z"), "forged"),
        ("手机时间带小数秒", phone("2026-12-25T11:02:33.5+01:00"), "forged"),
        ("手机时间没有秒", phone("2026-12-25T11:02+01:00"), "forged"),
        ("手机时间的时区没有冒号", phone("2026-12-25T11:02:33+0100"), "forged"),
        ("手机时间的 T 是小写", phone("2026-12-25t11:02:33+01:00"), "forged"),
        ("手机时间的 T 写成空格", phone("2026-12-25 11:02:33+01:00"), "forged"),
        ("手机时间后面带换行", phone("2026-12-25T11:02:33+01:00\n"), "forged"),
        ("手机时间前面带空格", phone(" 2026-12-25T11:02:33+01:00"), "forged"),
        ("手机时间用全角数字", phone("２０２６-12-25T11:02:33+01:00"), "forged"),
        ("手机时间是 13 月", phone("2026-13-25T11:02:33+01:00"), "forged"),
        ("手机时间是 0 月", phone("2026-00-25T11:02:33+01:00"), "forged"),
        ("手机时间是 0 日", phone("2026-12-00T11:02:33+01:00"), "forged"),
        ("手机时间是 4 月 31 日", phone("2026-04-31T11:02:33+01:00"), "forged"),
        ("手机时间是平年的 2 月 29 日", phone("2026-02-29T11:02:33+01:00"), "forged"),
        ("手机时间是 1900 年 2 月 29 日（不是闰年）", phone("1900-02-29T11:02:33+01:00"), "forged"),
        ("手机时间是 2028 年 2 月 29 日（闰年）", phone("2028-02-29T11:02:33+01:00"), "A"),
        ("手机时间是 2000 年 2 月 29 日（闰年）", phone("2000-02-29T11:02:33+01:00"), "A"),
        ("手机时间是 24 点", phone("2026-12-25T24:00:00+01:00"), "forged"),
        ("手机时间是 60 分", phone("2026-12-25T11:60:33+01:00"), "forged"),
        ("手机时间是 60 秒", phone("2026-12-25T11:02:60+01:00"), "forged"),
        ("手机时间是一天的最后一秒", phone("2026-12-31T23:59:59-05:00"), "A"),
        ("手机时间的时区是 +18:00", phone("2026-12-25T11:02:33+18:00"), "A"),
        ("手机时间的时区是 -18:00", phone("2026-12-25T11:02:33-18:00"), "A"),
        ("手机时间的时区是 +18:01", phone("2026-12-25T11:02:33+18:01"), "forged"),
        ("手机时间的时区是 +19:00", phone("2026-12-25T11:02:33+19:00"), "forged"),
        ("手机时间的时区是 +01:60", phone("2026-12-25T11:02:33+01:60"), "forged"),
        ("手机时间的时区是 +05:45", phone("2026-12-25T11:02:33+05:45"), "A"),
        ("手机时间的时区是 +00:00", phone("2026-12-25T10:02:33+00:00"), "A"),
        ("系统网络时间是 null", when(os_network=None), "A"),
        ("没写系统网络时间", when(os_network=...), "A"),
        ("系统网络时间带时区", when(os_network="2026-12-25T11:02:33+01:00"), "forged"),
        ("系统网络时间带小数秒", when(os_network="2026-12-25T10:02:33.123Z"), "forged"),
        ("系统网络时间是空的文字", when(os_network=""), "forged"),
        ("系统网络时间是数字", when(os_network=0), "forged"),
        ("系统网络时间是 false", when(os_network=False), "forged"),
        ("系统网络时间是 2 月 30 日", when(os_network="2026-02-30T10:02:33Z"), "forged"),
        ("卫星时间写对了", when(gnss="2026-12-25T10:02:31Z"), "A"),
        ("没写卫星时间", when(gnss=...), "A"),
        ("卫星时间的 Z 是小写", when(gnss="2026-12-25T10:02:31z"), "forged"),
        ("卫星时间是数组", when(gnss=[]), "forged"),
        ("中文说明改成“已由第三方证明”", when(note_zh="这个时间已经由第三方证明。"), "forged"),
        ("中文说明少一个句号", when(note_zh=S.NOTE_ZH[:-1]), "forged"),
        ("没有中文说明", when(note_zh=...), "forged"),
        ("中文说明是 null", when(note_zh=None), "forged"),
        ("英文说明改了一个词", when(note_en=S.NOTE_EN.replace("does not prove", "proves")), "forged"),
        ("没有英文说明", when(note_en=...), "forged"),
        ("两句说明对调", when(note_zh=S.NOTE_EN, note_en=S.NOTE_ZH), "forged"),
        # 说明要一字不差：只差空白、只差写法（全角半角、看不见的字）也不行，免得哪一处先“整理”一下再比
        ("中文说明后面多一个空格", when(note_zh=S.NOTE_ZH + " "), "forged"),
        ("中文说明前面多一个换行", when(note_zh="\n" + S.NOTE_ZH), "forged"),
        ("中文说明的逗号写成半角", when(note_zh=S.NOTE_ZH.replace("，", ",")), "forged"),
        ("中文说明中间夹一个看不见的字", when(note_zh=S.NOTE_ZH[:4] + "\u200b" + S.NOTE_ZH[4:]), "forged"),
        ("中文说明前面有一个 BOM", when(note_zh=bom + S.NOTE_ZH), "forged"),
        ("英文说明后面多一个换行", when(note_en=S.NOTE_EN + "\n"), "forged"),
        ("英文说明前面多一个空格", when(note_en=" " + S.NOTE_EN), "forged"),
        ("英文说明的第一个字母写成全角", when(note_en="\uff34" + S.NOTE_EN[1:]), "forged"),
        ("英文说明的撇号换成弯的", when(note_en=S.NOTE_EN.replace("'", "\u2019")), "forged"),
        ("英文说明全部小写", when(note_en=S.NOTE_EN.lower()), "forged"),
        ("英文说明是数组", when(note_en=[S.NOTE_EN]), "forged"),
        ("时间说明里多出不认识的项", when(later="x"), "A"),
        ("记录里多出不认识的项", one(rec(box="AAAA", later={"a": 1})), "A"),
        ("记录是文字", one("x"), "forged"),
        ("记录是数组", one([]), "forged"),
        ("记录是 null", one(None), "forged"),
        ("记录没有内容", st("A", A={"assertions": [{"label": S.LABEL}]}), "forged"),
    ]
    lines = pem.strip().splitlines()
    head, tail, body = lines[0], lines[-1], "".join(lines[1:-1])
    d = base64.b64decode(body)
    block = lambda label, b=body: "-----BEGIN %s-----\n%s\n-----END %s-----\n" % (label, b, label)   # noqa: E731
    assert body.endswith("="), "要用 rules_pem() 给的证书"
    wrong_pad = body.rstrip("=")
    abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    last = len(wrong_pad) - 1                                                                       # 最后一个字里有几位用不到，本来是 0；改成 1，解出来的字节不变
    loose_bits = body[:last] + abc[abc.index(body[last]) | 1] + body[last + 1:]
    assert loose_bits != body and base64.b64decode(loose_bits) == d
    # 证书里面的写法。根证书的样子是定死的（sign_demo.root_shape），下面把真证书拆开、改一处、再照 DER 的规矩拼回去
    def enc(tag, content):
        n = len(content)
        size = n.to_bytes((n.bit_length() + 7) // 8, "big")
        return bytes([tag]) + (bytes([n]) if n < 0x80 else bytes([0x80 + len(size)]) + size) + content
    (_, top, _), = S._tlv(d)
    tbs, alg, sig = S._tlv(top)
    parts = [x[2] for x in S._tlv(tbs[1])]                                                          # 版本、序号、算法、签发者、有效期、主体、公钥、扩展项
    exts = [x[2] for x in S._tlv(S._tlv(S._tlv(parts[7])[0][1])[0][1])]
    (_, pair, _), = S._tlv(sig[1][1:])
    r, s_ = S._tlv(pair)

    def cert(change=None, alg=alg[2], sig=sig[2], extra=b"", tail=b"", top=0x30, body=0x30):        # change：{第几项: 换成什么}；top、body：最外层和待签内容的标签
        mine = [(change or {}).get(i, x) for i, x in enumerate(parts)]
        return block("CERTIFICATE", base64.b64encode(enc(top, enc(body, b"".join(mine) + extra) + alg + sig) + tail).decode())
    assert base64.b64decode("".join(cert().splitlines()[1:-1])) == d, "拆开再拼回去，应该和原来一字不差"
    serial = S._tlv(parts[1])[0][1]
    ext = lambda items: enc(0xA3, enc(0x30, b"".join(items)))                                       # noqa: E731
    null_alg = bytes.fromhex("300c06082a8648ce3d0403030500")
    sig_of = lambda r_, s2, unused=b"\0", more=b"", tag=0x30: enc(3, unused + enc(tag, r_ + s2 + more))      # noqa: E731
    span = S._tlv(parts[4])[0][1]                                                                   # 有效期里面的两个时间
    late = enc(0x18, b"20510817000000Z")
    shapes = [
        ("证书：有效期写成手机端那样，2000 年起、2051 年止", cert({4: enc(0x30, enc(0x17, b"000101000000Z") + enc(0x18, b"20510817000000Z"))}), True),
        ("证书：序号只有一个字节", cert({1: enc(2, b"\x05")}), True),
        ("证书：序号前面多垫一个 0", cert({1: enc(2, b"\0" + serial)}), False),
        ("证书：序号是 0", cert({1: enc(2, b"\0")}), False),
        ("证书：序号是负数", cert({1: enc(2, b"\x80" + serial[1:])}), False),
        ("证书：序号有 21 个字节", cert({1: enc(2, b"\x01" + bytes(20))}), False),
        ("证书：序号的长度用了长的写法", cert({1: bytes([2, 0x81, len(serial)]) + serial}), False),
        ("证书：里面的签名算法换了一种，外面的没换", cert({2: bytes.fromhex("300a06082a8648ce3d040302")}), False),
        ("证书：自己的钥匙编号那一项换了名字", cert({7: ext(exts[:2] + [exts[2].replace(bytes.fromhex("0603551d0e"), bytes.fromhex("0603551d09"))] + exts[3:])}), False),
        ("证书：签发者的钥匙编号那一项换了名字", cert({7: ext(exts[:3] + [exts[3].replace(bytes.fromhex("0603551d23"), bytes.fromhex("0603551d24"))])}), False),
        ("证书：扩展项外面那一层的标记不对", cert({7: b"\xa2" + ext(exts)[1:]}), False),
        ("证书：没有版本那一项（第 1 版）", cert({0: b""}), False),
        ("证书：版本写成第 2 版", cert({0: bytes.fromhex("a003020101")}), False),
        ("证书：签名算法带一个空参数", cert({2: null_alg}, alg=null_alg), False),
        ("证书：里外两处签名算法不一样", cert(alg=bytes.fromhex("300a06082a8648ce3d040302")), False),
        ("证书：签发者的名字差一个字", cert({3: parts[3][:-1] + b"d"}), False),
        ("证书：主体的名字和签发者不一样", cert({5: parts[5][:-1] + b"d"}), False),
        ("证书：名字的文字类型换了一种", cert({3: parts[3].replace(b"\x0c\x0bDevice", b"\x13\x0bDevice"), 5: parts[5].replace(b"\x0c\x0bDevice", b"\x13\x0bDevice")}), False),
        ("证书：有效期是 13 月", cert({4: enc(0x30, enc(0x17, b"001301000000Z") + enc(0x18, b"20510817000000Z"))}), False),
        ("证书：2050 年以前的时间用了四位年份的写法", cert({4: enc(0x30, enc(0x18, b"20000101000000Z") + enc(0x18, b"20510817000000Z"))}), False),
        ("证书：有效期没有秒", cert({4: enc(0x30, enc(0x17, b"0001010000Z") + enc(0x18, b"20510817000000Z"))}), False),
        ("证书：有效期有三个时间", cert({4: enc(0x30, enc(0x17, b"000101000000Z") * 2 + enc(0x18, b"20510817000000Z"))}), False),
        ("证书：公钥是另一条曲线", cert({6: parts[6].replace(bytes.fromhex("2b81040022"), bytes.fromhex("2b81040023"))}), False),
        ("证书：公钥少一个字节", cert({6: enc(0x30, S._tlv(S._tlv(parts[6])[0][1])[0][2] + enc(3, S._tlv(S._tlv(parts[6])[0][1])[1][1][:-1]))}), False),
        ("证书：没有扩展项", cert({7: b""}), False),
        ("证书：少一个扩展项", cert({7: ext(exts[:3])}), False),
        ("证书：多一个扩展项", cert({7: ext(exts + [exts[0]])}), False),
        ("证书：扩展项的顺序换了", cert({7: ext([exts[1], exts[0], exts[2], exts[3]])}), False),
        ("证书：扩展项里的“是”写成 01", cert({7: ext([exts[0].replace(bytes.fromhex("0101ff0408"), bytes.fromhex("0101010408"))] + exts[1:])}), False),
        ("证书：写着下面还能再有一级", cert({7: ext([exts[0][:-1] + b"\x01"] + exts[1:])}), False),
        ("证书：用途里多了“签文件”", cert({7: ext([exts[0], exts[1][:-1] + b"\x86"] + exts[2:])}), False),
        ("证书：两个钥匙编号不一样", cert({7: ext(exts[:3] + [exts[3][:-1] + bytes([exts[3][-1] ^ 1])])}), False),
        ("证书：待签的内容后面多一项", cert(extra=bytes.fromhex("0500")), False),
        ("证书：签名里 r 前面多垫一个 0", cert(sig=sig_of(enc(2, b"\0" + r[1]) if r[1][0] != 0 else enc(2, b"\0" + r[1]), s_[2])), False),
        ("证书：签名里多一个数", cert(sig=sig_of(r[2], s_[2], more=enc(2, b"\x01"))), False),
        ("证书：签名里 s 是 0", cert(sig=sig_of(r[2], enc(2, b"\0"))), False),
        ("证书：签名那一段声明有 1 位不用", cert(sig=sig_of(r[2], s_[2], unused=b"\x01")), False),
        ("证书：签名的数换成别的（样子对，验不过是后面的事）", cert(sig=sig_of(enc(2, b"\x01"), enc(2, b"\x02"))), True),
        ("证书：只有骨架", block("CERTIFICATE", base64.b64encode(enc(0x30, enc(0x30, enc(2, b"\x01") + enc(0x30, b"") * 5) + enc(0x30, b"") + enc(3, b"\0"))).decode()), False),
        ("证书：最外面的长度用了不是最短的写法", block("CERTIFICATE", base64.b64encode(b"\x30\x83\x00" + d[2:] if d[1] == 0x82 else d).decode()), False),
        # 每一层的标签都要是“一串”（0x30）。换成“一组”（0x31），里面一个字节不动，也不认
        ("证书：最外面那一层的标签不对", cert(top=0x31), False),
        ("证书：待签内容那一层的标签不对", cert(body=0x31), False),
        ("证书：有效期那一层的标签不对", cert({4: enc(0x31, span)}), False),
        ("证书：扩展项里面那一层的标签不对", cert({7: enc(0xA3, enc(0x31, b"".join(exts)))}), False),
        ("证书：签名里那一对数外面的标签不对", cert(sig=sig_of(r[2], s_[2], tag=0x31)), False),
        # 时间的两种写法各有各的长度，不能串着用
        ("证书：两位年份的那种标签，里面写了四位年份", cert({4: enc(0x30, enc(0x17, b"20000101000000Z") + late)}), False),
        ("证书：两位年份的那种标签，里面写了三位年份", cert({4: enc(0x30, enc(0x17, b"0000101000000Z") + late)}), False),
        ("证书：四位年份的那种标签，里面写了两位年份", cert({4: enc(0x30, enc(0x17, b"000101000000Z") + enc(0x18, b"510817000000Z"))}), False),
        ("证书：时间后面多一个 Z", cert({4: enc(0x30, enc(0x17, b"000101000000ZZ") + late)}), False),
        ("证书：后面多一个字节", cert(tail=b"\0"), False),
        ("证书：后面多跟完整的一项", cert(tail=bytes.fromhex("0500")), False),
        ("证书：后面再跟一张一样的", cert(tail=d), False),
    ]
    assert d[1] == 0x82, "根证书的长度应该是两个字节"
    signers = shapes + [
        ("标准写法", pem, True),
        ("换行是 CRLF", pem.replace("\n", "\r\n"), True),
        ("前后有空白", "\n \t " + pem + "\r\n\n", True),
        ("后面垫空白，正好 %d 个字符" % S.SIGNER_MOST, pem + " " * (S.SIGNER_MOST - len(pem)), True),
        ("后面垫空白，多出一个字符", pem + " " * (S.SIGNER_MOST - len(pem) + 1), False),
        ("base64 中间垫空白，多出一个字符", head + "\n" + body[:30] + " " * (S.SIGNER_MOST + 1 - len(head + body + tail) - 3) + body[30:] + "\n" + tail + "\n", False),
        ("base64 中间垫空白，正好 %d 个字符" % S.SIGNER_MOST, head + "\n" + body[:30] + " " * (S.SIGNER_MOST - len(head + body + tail) - 3) + body[30:] + "\n" + tail + "\n", True),
        ("base64 中间有空格和制表符", head + "\n" + body[:30] + " \t" + body[30:] + "\n" + tail, True),
        ("前面有一个不换行空格", nbsp + pem, False),
        ("前面有一个 BOM", bom + pem, False),
        ("后面有一个换页符", pem + "\x0c", False),
        ("后面有一个垂直制表符", pem + "\x0b", False),
        ("base64 中间有一个不换行空格", head + "\n" + body[:30] + nbsp + body[30:] + "\n" + tail, False),
        ("base64 中间有一个换页符", head + "\n" + body[:30] + "\x0c" + body[30:] + "\n" + tail, False),
        ("base64 中间有一个 U+2028", head + "\n" + body[:30] + "\u2028" + body[30:] + "\n" + tail, False),
        ("里面的 DER 有壳，不是证书", block("CERTIFICATE", base64.b64encode(bytes.fromhex("3003020105")).decode()), False),
        ("里面的 DER 长度用了不标准的写法", block("CERTIFICATE", base64.b64encode(bytes.fromhex("308103020105")).decode()), False),
        ("base64 写成一行", head + "\n" + body + "\n" + tail, True),
        ("一个换行都没有", head + body + tail, True),
        ("前面有别的字", "hello\n" + pem, False),
        ("后面有别的字", pem + "bye", False),
        ("同一张放两遍", pem + pem, False),
        ("后面跟一段标签是 X 的", pem + block("X"), False),
        ("前面有一段标签是 X 的", block("X") + pem, False),
        ("后面跟一段 TRUSTED CERTIFICATE", pem + block("TRUSTED CERTIFICATE"), False),
        ("后面跟一段空标签的", pem + block(""), False),
        ("只有一段，标签是 X", block("X"), False),
        ("只有一段，标签是 TRUSTED CERTIFICATE", block("TRUSTED CERTIFICATE"), False),
        ("只有一段，标签是 X509 CERTIFICATE", block("X509 CERTIFICATE"), False),
        ("标签是小写", block("certificate"), False),
        ("标签里两个空格", block(" CERTIFICATE"), False),
        ("头尾的标签不一样", "-----BEGIN CERTIFICATE-----\n" + body + "\n-----END X-----\n", False),
        ("证书少一个字节", block("CERTIFICATE", base64.b64encode(d[:-1]).decode()), False),
        ("base64 没有补位", block("CERTIFICATE", wrong_pad), False),
        ("base64 最后用不到的几位不是 0", block("CERTIFICATE", loose_bits), False),
        ("base64 里有别的符号", block("CERTIFICATE", body[:40] + "*" + body[40:]), False),
        ("base64 里夹着横线", block("CERTIFICATE", body[:40] + "-" + body[40:]), False),
        ("里面不是证书", block("CERTIFICATE", "AAAA"), False),
        ("里面是空的", block("CERTIFICATE", ""), False),
        ("空的", "", False),
        ("不是 PEM", "hello", False),
        ("是数字", 5, False),
        ("是 null", None, False),
        ("是数组", [pem], False),
    ]
    # 去掉 C2PA 段（第二签名签的是去掉以后的文件）。输入和答案都是十六进制，答案是 None 的是头的结构不对
    strips = [
        ("最小的文件：一段，接着图像数据", "ffd8 ffe0 0004 0102 ffda 0002", "ffd8 ffe0 0004 0102 ffda 0002"),
        ("一上来就是图像数据", "ffd8 ffda", "ffd8 ffda"),
        ("去掉一段 APP11", "ffd8 ffeb 0004 aabb ffe1 0004 0102 ffda 00", "ffd8 ffe1 0004 0102 ffda 00"),
        ("去掉两段 APP11，中间的留着", "ffd8 ffeb 0002 ffe1 0003 01 ffeb 0005 010203 ffda", "ffd8 ffe1 0003 01 ffda"),
        ("APP11 前面垫的 FF 留着", "ffd8 ff ffeb 0004 aabb ffda", "ffd8 ff ffda"),
        ("别的段前面垫的 FF 留着", "ffd8 ffff ffe0 0002 ffda 11", "ffd8 ffff ffe0 0002 ffda 11"),
        ("图像数据前面垫的 FF 留着", "ffd8 ffe0 0002 ffff ffda", "ffd8 ffe0 0002 ffff ffda"),
        ("图像数据里长得像 APP11 的不动", "ffd8 ffda 0002 ffeb 0004 aabb ffd9", "ffd8 ffda 0002 ffeb 0004 aabb ffd9"),
        ("段的内容里有 FFDA 不算图像数据", "ffd8 ffe0 0004 ffda ffeb 0002 ffda", "ffd8 ffe0 0004 ffda ffda"),
        ("空的", "", None),
        ("只有一个字节", "ff", None),
        ("只有开头", "ffd8", None),
        ("开头不是 FFD8", "ffd9 ffda", None),
        ("开头是 FFD8 但第一个字节不对", "00d8 ffda", None),
        ("段不是 FF 开头", "ffd8 00e0 0002 ffda", None),
        ("第二段不是 FF 开头", "ffd8 ffe0 0002 01da", None),
        ("标记是 00", "ffd8 ff00 0002 ffda", None),
        ("标记是 01", "ffd8 ff01 0002 ffda", None),
        ("图像数据之前就结束了（D9）", "ffd8 ffd9", None),
        ("图像数据之前出现 D0", "ffd8 ffd0 ffda", None),
        ("图像数据之前又一个 D8", "ffd8 ffd8 ffda", None),
        ("图像数据之前出现 D0，后面还像是带着长度", "ffd8 ffd0 0002 ffda", None),
        ("图像数据之前出现 D9，后面还像是带着长度", "ffd8 ffd9 0002 ffda", None),
        ("图像数据之前出现 D7，后面还像是带着长度", "ffd8 ffd7 0004 0000 ffda", None),
        ("段的长度是 0", "ffd8 ffe0 0000 ffda", None),
        ("段的长度是 1", "ffd8 ffe0 0001 ffda", None),
        ("段伸到文件外面", "ffd8 ffe0 0005 0102", None),
        ("段的长度只有半个", "ffd8 ffe0 00", None),
        ("只有标记，没有长度", "ffd8 ffe0", None),
        ("走不到图像数据", "ffd8 ffe0 0004 0102", None),
        ("走不到图像数据，最后是 APP11", "ffd8 ffeb 0004 0102", None),
        ("后面全是垫的 FF", "ffd8 ffff ffff", None),
        ("只多一个 FF", "ffd8 ff", None),
    ]
    return {"说明": "几条规矩的考题和答案，手机端、参考代码、网页都照这一份考。tools/attacks.py make 生成，答案是照规矩手写的。stores：清单 → 认哪条记录（x）、none、forged、newer。signers：signer → 认不认。strips：文件（十六进制）→ 去掉 C2PA 段以后的样子，null 是头的结构不对。",
            "stores": [{"name": n, "store": x, "want": w} for n, x, w in stores], "signers": [{"name": n, "signer": x, "ok": w} for n, x, w in signers],
            "strips": [{"name": n, "jpg": x.replace(" ", ""), "want": w and w.replace(" ", "")} for n, x, w in strips]}


def check_rules(doc):
    """参考代码照 rules.json 考一遍，返回不一致的那些。"""
    bad = ["清单“%s”：应该是 %s，参考代码是 %s" % (c["name"], c["want"], verdict(c["store"])) for c in doc["stores"] if verdict(c["store"]) != c["want"]]
    for c in doc["signers"]:
        try:
            S.der(c["signer"])
            ok = True
        except ValueError:
            ok = False
        if ok != c["ok"]:
            bad.append("signer“%s”：应该%s，参考代码%s" % (c["name"], "认" if c["ok"] else "不认", "认了" if ok else "没认"))
    for c in doc["strips"]:
        try:
            got = R.strip_c2pa(bytes.fromhex(c["jpg"])).hex()
        except ValueError:
            got = None
        if got != c["want"]:
            bad.append("去掉 C2PA 段“%s”：应该是 %s，参考代码是 %s" % (c["name"], c["want"], got))
    return bad


def make():
    OUT.mkdir(parents=True, exist_ok=True)
    k = R.derive(R.FAKE_TEST_RECOVERY_KEY)              # 假的，只用于测试
    blob, rec = R.seal(k, {"name": '"测试"'}, b"")
    com = [base64.b64decode(c) for c in rec["commitments"]]
    src = sorted((ROOT / "testdata/golden").glob("o1.jpg"))[0]
    now = S.time_statement("2026-12-25T11:02:33+01:00", True, "2026-12-25T10:02:33Z")
    info = {"说明": "tools/attacks.py make 生成的。ok 开头的是没动过的对照，必须验得过；别的都是伪造的，必须认得出。fake_time 是伪造的记录里写的时间。", "fake_time": FAKE_TIME, "files": {}}
    with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as d:
        d = pathlib.Path(d)
        (d / "core.jpg").write_bytes(R.put_segments(src.read_bytes(), blob))
        for tag, me in (("", S.Identity(pq=False)), ("-pq", S.Identity())):
            good = d / ("good%s.jpg" % tag)
            S.sign_photo(me, str(d / "core.jpg"), str(good), com, now)
            files = {"attack-ok%s.jpg" % tag: good.read_bytes(), "attack-orphan%s.jpg" % tag: orphan(good, d), "attack-two-roots%s.jpg" % tag: two_roots(good, d),
                     "attack-odd-label%s.jpg" % tag: odd_label(good, d), "attack-odd-label-trusted%s.jpg" % tag: odd_label(good, d, "TRUSTED CERTIFICATE"),
                     "attack-odd-label-swap%s.jpg" % tag: odd_label(good, d, "swap")}
            for name, data in files.items():
                (OUT / name).write_bytes(data)
                info["files"][name] = {"genuine": name.startswith("attack-ok"), "fingerprint": me.fingerprint, "pq": bool(me.pq)}
                c = None
                try:
                    c = S.check(str(OUT / name), me.fingerprint)
                except Exception as e:                  # noqa: BLE001  伪造的被拒绝时会报错，这里只是打印
                    print("%-26s 参考代码拒绝：%s" % (name, str(e)[:60]))
                if c:
                    print("%-26s 参考代码：没改过 %s，签名者属实 %s，指纹一致 %s，时间 %s" % (name, c["没改过"], c["签名者属实"], c["和公布的指纹一致"], c["手机时间（可以被更改）"]))
    (OUT / "attacks.json").write_text(json.dumps(info, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    doc = rules(rules_pem())
    bad = check_rules(doc)
    if bad:
        sys.exit("参考代码和手写的答案不一致，先弄清楚是哪边错了：\n  " + "\n  ".join(bad))
    line = lambda c: json.dumps(c, ensure_ascii=False, separators=(",", ":"))                      # noqa: E731  一道题一行，改了哪道题在 diff 里看得清
    (OUT / "rules.json").write_text('{"说明":%s,\n"stores":[\n%s\n],\n"signers":[\n%s\n],\n"strips":[\n%s\n]}\n' % (
        json.dumps(doc["说明"], ensure_ascii=False), ",\n".join(map(line, doc["stores"])), ",\n".join(map(line, doc["signers"])), ",\n".join(map(line, doc["strips"]))), encoding="utf-8")
    print("rules.json：清单 %d 份，signer %d 种，去掉 C2PA 段 %d 种，参考代码和答案一致" % (len(doc["stores"]), len(doc["signers"]), len(doc["strips"])))


if __name__ == "__main__":
    if sys.argv[1:] != ["make"]:
        sys.exit(__doc__)
    make()
