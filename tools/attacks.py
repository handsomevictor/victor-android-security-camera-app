# /// script
# requires-python = ">=3.13"
# dependencies = ["c2pa-python", "cryptography", "numpy", "scipy", "opencv-python-headless", "galois", "jpeglib", "pillow"]
# ///
"""已知的伪造办法，做成样张。参考代码、验证网页、手机端三处的验证都必须认得出（第 3 步验收时发现的）。

  uv run tools/attacks.py make        重新生成 testdata/attacks/（钥匙是现生成的，用完就丢，不落盘）

两种办法：
  orphan     往别人签好的照片里多塞一个声明，里面是伪造的公开记录（假的时间、假的承诺）。
             签名里有一段没人管的填充，缩短它腾出地方，文件长度不变，原来的哈希照样对。
             如果验证时“从所有声明里找记录”，找到的就是假的那条，而签名者验的是真的那个声明。
  two_roots  记录的 signer 里放两张根证书：受害者的在前，攻击者的在后。攻击者用自己的钥匙签一张不同的图。
             如果指纹只算第一张、信任锚却两张都认，结果就是“签名者属实、指纹和公布的一致”。

orphan()、two_roots() 也给 tools/test_ref.py、tools/test_web.py、tools/signcheck.py 用。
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
            files = {"attack-ok%s.jpg" % tag: good.read_bytes(), "attack-orphan%s.jpg" % tag: orphan(good, d), "attack-two-roots%s.jpg" % tag: two_roots(good, d)}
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


if __name__ == "__main__":
    if sys.argv[1:] != ["make"]:
        sys.exit(__doc__)
    make()
