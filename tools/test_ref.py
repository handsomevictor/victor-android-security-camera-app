# /// script
# requires-python = "==3.13.*"
# dependencies = ["hypothesis==6.179.0", "numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0", "cryptography==51.0.1", "c2pa-python==0.39.2"]
# ///
"""参考代码的随机测试（property test）：不挑例子，让机器随机造几百种输入，规则必须一直成立。

  uv run tools/test_ref.py          不到 1 分钟
  uv run tools/test_ref.py 10       每条多跑 10 倍，发布前用
  uv run tools/test_ref.py mutate   考一考测试自己：把参考代码（ocam_ref.py、sign_demo.py）故意改坏四十几处，每一处都必须被发现。约 12 分钟
  uv run tools/test_ref.py mutate 几个字…   只跑名字里带这些字的几处

Kotlin 那边要写同样的规则（用 Kotest 的 kotest-property），一条都不能少。发现反例时，先把它变成一条固定的测试，再修。
"""
import atexit
import base64
import io
import json
import os
import re
import shutil
import struct
import sys
import tempfile

import cv2
import numpy as np
from hypothesis import HealthCheck, example, given, settings, strategies as st
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ocam_ref as R  # noqa: E402

TIMES = int(sys.argv[1]) if len(sys.argv) > 1 and sys.argv[1].isdigit() else 1
_local = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".local", "tmp")
if os.path.isdir(_local):                               # 临时文件放进本文件夹的 .local/tmp；没有这个文件夹时（比如在 GitHub 上）才用系统的
    os.environ.setdefault("TMPDIR", os.path.realpath(_local))
TMP = tempfile.mkdtemp()
atexit.register(shutil.rmtree, TMP, True)                # 跑完把临时文件夹删掉
K = R.derive(R.FAKE_TEST_RECOVERY_KEY)                  # 假的恢复密钥（字节 0 到 15），只用于测试
RULES = []


def rule(name, n):
    def wrap(f):
        RULES.append((name, settings(max_examples=n * TIMES, deadline=None, suppress_health_check=list(HealthCheck), database=None)(f)))
        return f
    return wrap


raw16 = st.binary(min_size=16, max_size=16)


# ---------- 恢复密钥 ----------
@rule("恢复密钥写成文字再读回来，不变；小写、空格、把 0 写成 O、把 1 写成 I 或 l 都认", 400)
@given(raw16, st.randoms())
def key_text(rk, rnd):
    t = R.key_to_text(rk)
    assert len(t) == 39 and R.text_to_key(t) == rk
    body = "".join(rnd.choice({"0": "0Oo", "1": "1IiLl"}.get(c, c + c.lower())) for c in t[5:])
    assert R.text_to_key("ocK1" + rnd.choice(["-", " ", ""]) + body.replace("-", rnd.choice(["-", " ", ""]))) == rk


@rule("恢复密钥抄错一个字符，几乎都能发现（漏掉的不超过千分之二）", 30)
@given(raw16)
def key_typo(seed):
    miss = tried = 0
    for n in range(8):                                  # 一次看 8 把密钥、六千多种抄错：只看一把的话样本太小，偶尔会冤枉好代码
        s = R.key_to_text(R.sha(seed + bytes([n]))[:16])
        for i in (i for i, c in enumerate(s) if i > 4 and c != "-"):
            for c in R.B32:
                if c != s[i]:
                    tried += 1
                    miss += R.text_to_key(s[:i] + c + s[i + 1:]) is not None
    assert miss <= .002 * tried, (miss, tried)          # 平均是 1/4096，约 1.6 个；千分之二是 13 个，好代码超过它的机会不到一亿分之一


# ---------- 隐形水印里的 128 位 ----------
place = st.one_of(st.none(), st.tuples(st.floats(-90, 90), st.floats(-180, 180)))


@rule("水印内容加密再解开，时间和编号不变，位置误差不超过半格（纬度约 10 米，经度在赤道上约 19 米）", 600)
@given(raw16, st.integers(0, 2**32 - 1), place, st.integers(0, 255), st.integers(0, 2**20 - 1))
def mark(rk, t, where, kid, no):
    k = R.derive(rk)
    d = R.unpack_mark(k, R.pack_mark(k, R.EPOCH + t, *(where or (None, None)), kid, no))
    assert (d["ver"], d["t"], d["key_id"], d["no"]) == (1, R.EPOCH + t, kid, no)
    if where is None:
        assert d["lat"] is None and d["lon"] is None
    else:
        half = lambda span: span / R.NONE20 / 2 * (1 + 1e-9)                    # noqa: E731  解出来的是格子的中心，所以最多差半格
        assert abs(d["lat"] - where[0]) <= half(180) and abs(d["lon"] - where[1]) <= half(360), (where, d["lat"], d["lon"])


@rule("随便一串数，或者换一把密钥，都解不开", 2000)
@given(raw16, raw16, raw16)
def mark_noise(rk, other, ct):
    k = R.derive(rk)
    assert R.unpack_mark(k, ct) is None                 # 碰巧通过的机会是 1/1600 万
    if rk != other:
        assert R.unpack_mark(R.derive(other), R.pack_mark(k, R.EPOCH, 1., 2., 3, 4)) is None


@rule("纠错：256 位里错 12 位，而且错的那些把握较低，总能救回来", 120)
@given(raw16, st.integers(0, 2**32 - 1))
def ecc(ct, seed):
    g = np.random.default_rng(seed)
    s = (2. * R.ecc_encode(ct) - 1) * g.uniform(.6, 1.4, 256)
    s[g.choice(256, 12, replace=False)] *= -.5
    assert R.ecc_decode(s) == ct


@rule("密码本：每一位正好在 8 块里翻转；换一把密钥就完全不同", 15)
@given(raw16, raw16)
def codebook(a, b):
    P, Q = R.pads(R.derive(a)), R.pads(R.derive(b))
    assert (P.sum(1) == 8).all()
    if a != b:
        assert .4 < (P == Q).mean() < .6


def ecc_power():                                        # 噪声大到平均要错四分之一时，200 次里至少读出 100 次
    g, ok = np.random.default_rng(5), 0
    for _ in range(200):
        ct = g.bytes(16)
        ok += R.ecc_decode((2. * R.ecc_encode(ct) - 1) * 1.2 + g.normal(size=256)) == ct
    assert ok >= 100, ok


# ---------- 锁盒 ----------
words = st.dictionaries(st.sampled_from(R.FIELDS), st.text(max_size=700).map(lambda t: json.dumps(t, ensure_ascii=False)))
safe = words.filter(lambda d: all("\ud800" > c or c > "\udfff" for v in d.values() for c in v))


@rule("锁盒：放进去什么，拿出来就是什么；长度总是 1024 的倍数；每一项的承诺都对得上", 200)
@given(raw16, safe, st.binary(max_size=3000))
def box(rk, fields, patch):
    k = R.derive(rk)
    blob, rec = R.seal(k, fields, patch)
    got, p = R.unseal(k, blob)
    assert p == patch and {n: v for n, (_, v) in got.items()} == {n: fields.get(n, "null") for n in R.FIELDS}
    assert (struct.unpack(">I", blob[20:24])[0] - 16) % 1024 == 0
    for (n, (r, v)), c in zip(got.items(), rec["commitments"]):
        assert base64.b64encode(R.commit(r, n, v.encode())).decode() == c
        assert R.commit(r, n, (v + " ").encode()) != R.commit(r, n, v.encode())
    assert R.seal(k, fields, patch)[0][4:20] != blob[4:20]                 # 每次都要换盐：密钥由它推出，nonce 固定是 0，盐重复就等于没加密


@rule("锁盒改任何一位都打不开", 300)
@given(safe, st.binary(max_size=200), st.integers(0, 10**9), st.integers(0, 7))
def box_tamper(fields, patch, at, bit):
    blob = bytearray(R.seal(K, fields, patch)[0])
    i = at % len(blob)
    blob[i] ^= 1 << bit
    try:
        R.unseal(K, bytes(blob))
    except Exception:
        return
    raise AssertionError("改了第 %d 个字节还能打开" % i)


# ---------- JPEG ----------
def photo(seed, h, w, o, sub, gray=False, icc=False):
    g = np.random.default_rng(seed)
    small = g.uniform(0, 255, (max(2, h // 24), max(2, w // 24), 3)).astype(np.uint8)
    im = Image.fromarray(small).resize((w, h), Image.BICUBIC)
    im = Image.fromarray(np.clip(np.asarray(im, np.float32) + g.normal(0, 6, (h, w, 3)), 0, 255).astype(np.uint8))
    im = im.convert("L") if gray else im
    e = im.getexif()
    e[274], e[271] = o, "TestCam"
    b = io.BytesIO()
    im.save(b, "JPEG", quality=int(g.integers(80, 100)), exif=e, **({} if gray else {"subsampling": sub}), **({"icc_profile": g.bytes(70000)} if icc else {}))
    return b.getvalue()


shots = st.builds(photo, st.integers(0, 2**32 - 1), st.integers(17, 260), st.integers(17, 260), st.integers(1, 8), st.sampled_from([0, 1, 2]), st.booleans(), st.booleans())


def fake_embed(y, m):                                   # 代替真模型：花纹由内容决定，强度差不多
    g = np.random.default_rng(int(m.sum()) * 1000 + int(y.mean() * 999))
    return g.normal(0, 1, (256, 256)).astype(np.float32)


@rule("转正再转回来，8 种方向都不变", 200)
@given(st.integers(1, 40), st.integers(1, 40), st.integers(1, 8))
def turn(h, w, o):
    a = np.arange(h * w).reshape(h, w)
    assert (R.sensor(R.upright(a, o), o) == a).all()


@rule("补丁压缩再解开不变，数字很大时也一样", 60)
@given(st.integers(0, 2**32 - 1), st.integers(1, 9), st.integers(1, 9), st.sampled_from([1, 100, 127, 128, 2000]))
@example(1, 3, 3, 127)                                  # 分界线两边每次都考：只靠随机抽，全套改坏检查里有一次 60 回都没抽到 128
@example(2, 3, 3, 128)
@example(3, 1, 1, 128)
def patch(seed, h, w, top):
    g = np.random.default_rng(seed)
    E, k = g.integers(-top, top + 1, (h, w, 8, 8)).astype(np.int32), g.integers(1, 9, (8, 8)).astype(np.int32)
    E.flat[0] = top                                     # 保证最大值正好是 top：只靠随机数，偶尔碰不到 127 和 128 这条分界线
    assert (R.unpack_patch(R.pack_patch(E, k)) == E * k).all()


@rule("改动不会超出 JPEG 允许的范围，本来就在边上的系数也一样", 60)
@given(st.integers(0, 2**32 - 1), st.integers(1, 30))
def in_range(seed, q):
    g = np.random.default_rng(seed)
    C = g.choice([-1023, -1020, 0, 1015, 1023], (3, 4, 8, 8)).astype(np.int32)
    E, k = R.coeff_delta(g.normal(0, 60, (24, 32)).astype(np.float32), C, np.full((8, 8), q, np.int32))
    assert np.abs(C + E * k).max() <= 1023 and E.any()


@rule("随便多长的数据，装进 JPEG 再取出来不变，画面不动，别的软件照样打得开", 80)
@given(shots, st.integers(0, 200000), st.integers(0, 2**32 - 1))
def carry(jpg, n, seed):
    blob = np.random.default_rng(seed).bytes(n)
    out = R.put_segments(jpg, blob)
    assert R.get_segments(out) == blob
    for full in (65523, 65524):                         # 每次都压在边界上：一段刚好装满，和多出 1 个字节。不能只靠碰巧抽到大数
        edge = bytes([seed % 256]) * full
        assert R.get_segments(R.put_segments(jpg, edge)) == edge
    if n:
        assert (np.asarray(Image.open(io.BytesIO(out))) == np.asarray(Image.open(io.BytesIO(jpg)))).all()
    assert R.strip_c2pa(out) == out


@rule("JPEG 标记前面垫几个 FF（标准允许），照样能读", 60)
@given(shots, st.integers(1, 5))
def fill_bytes(jpg, n):
    padded = jpg[:2] + b"".join((b"\xff" * n + s) if m != 0xDA else s for m, s in R.segments(jpg))
    assert R.meta(padded) == R.meta(jpg)


@rule("整条链路：加水印、装锁盒，再还原，和拍摄时逐字节相同；读回来的内容也对", 60)
@given(shots, safe)
def whole(jpg, fields):
    fields.pop("origin", None)
    tmp = TMP + "/a.jpg"
    ct = R.pack_mark(K, R.EPOCH + 9, 48.85, 2.35, 1, 7)
    final, rec, original = R.protect(jpg, K, ct, fields, fake_embed, tmp)
    back, got, same = R.restore(final, K, tmp)
    assert same and back == original and all(got[n][1] == v for n, v in fields.items())
    assert (np.asarray(Image.open(io.BytesIO(original))) == np.asarray(Image.open(io.BytesIO(jpg)))).all()      # “标准原图”的画面和相机给的一样
    assert Image.open(io.BytesIO(final)).getexif().get(274) == Image.open(io.BytesIO(jpg)).getexif().get(274)


@rule("关掉隐形水印或原图还原：亮度系数该不动的不动，锁盒照样打得开，还原时明说还原不了", 40)
@given(shots, safe, st.booleans())
def switches(jpg, fields, watermark):
    fields.pop("origin", None)
    tmp = TMP + "/s.jpg"
    ct = R.pack_mark(K, R.EPOCH + 9, None, None, 1, 7)
    extra = {"no": 7, "errors": ["watermark:Example"]}
    final, rec, original = R.protect(jpg, K, ct, fields, fake_embed, tmp, watermark=watermark, restorable=False, origin=extra)
    box, patch = R.unseal(K, R.get_segments(final))
    assert patch == b"" and len(rec["commitments"]) == 8 and all(box[n][1] == v for n, v in fields.items())
    assert json.loads(box["origin"][1]) == {"sha256": R.sha(original).hex(), **extra}
    same = (R.load(final, tmp).Y == R.load(jpg, tmp).Y).all()
    assert same == (not watermark)                      # 没加水印：一个系数都没动；加了：动了
    try: R.restore(final, K, tmp); raise AssertionError("没有补丁，不该还原得出来")
    except R.NotRestorable: pass
    if not watermark:                                   # 没加水印时，就算要求留补丁也没有补丁（PLAN.md F9 第 1 条）
        assert R.unseal(K, R.get_segments(R.protect(jpg, K, ct, fields, fake_embed, tmp, watermark=False)[0]))[1] == b""


@rule("可见水印：文字盖不到的方块，系数一个都没变；EXIF 和尺寸不变", 100)
@given(shots, st.lists(st.text(st.characters(min_codepoint=32, max_codepoint=0x2FF), min_size=1, max_size=20), min_size=1, max_size=3), st.sampled_from(["br", "bl", "tr", "tl"]), st.floats(.015, .04))
def visible(jpg, lines, corner, size):
    out, hit = R.draw_text(jpg, lines, None, TMP + "/v.jpg", corner, size)
    a, b = R.load(jpg, TMP + "/v1.jpg"), R.load(out, TMP + "/v2.jpg")
    for n, h in zip(("Y", "Cb", "Cr"), hit):
        assert (getattr(a, n)[~h] == getattr(b, n)[~h]).all()
    o, _ = R.meta(jpg)
    before, after = (R.upright(R.luma(z), o).astype(np.float32) for z in (jpg, out))
    alpha, tone = R.text_layer(*before.shape, lines, None, corner, size, .85)
    miss = np.abs(cv2.blur(before * (1 - alpha) + tone * alpha - after, (4, 4))).max()
    assert miss < 6, miss                               # 文字画出来的样子，和直接在画面上画的一样，边缘没有缺一块
    x, y = Image.open(io.BytesIO(jpg)), Image.open(io.BytesIO(out))
    assert x.size == y.size and dict(x.getexif()) == dict(y.getexif()) and x.info.get("icc_profile") == y.info.get("icc_profile")


CLEAN = (ValueError, IndexError, struct.error, KeyError, EOFError)


@rule("坏文件：截断的、改乱的，解析时只会干净地报错，不会卡死", 400)
@given(shots, st.integers(0, 10**9), st.lists(st.tuples(st.integers(0, 10**9), st.integers(0, 255)), max_size=6))
def broken(jpg, cut, changes):
    from cryptography.exceptions import InvalidTag
    import lzma
    b = bytearray(R.put_segments(jpg, R.seal(K, {}, b"x" * 50)[0]))
    b = b[:2 + cut % len(b)]
    for at, v in changes:
        b[at % len(b)] = v
    for f in (lambda: list(R.segments(bytes(b))), lambda: R.unseal(K, R.get_segments(bytes(b))), lambda: R.unpack_patch(bytes(b)[:300])):
        try:
            f()
        except (*CLEAN, InvalidTag, lzma.LZMAError, UnicodeDecodeError, OverflowError):
            pass


# ---------- 签名：固定的十来种情况 ----------
def signatures():
    import sign_demo as S
    import tsa_server
    me, j = S.Identity(), lambda n: os.path.join(TMP, n)
    url, roots = tsa_server.start()
    blob, rec = R.seal(K, {"name": '"测试"'}, b"")
    com = [base64.b64decode(c) for c in rec["commitments"]]
    core = R.put_segments(photo(1, 600, 800, 6, 2), blob)
    open(j("core.jpg"), "wb").write(core)
    now = S.time_statement("2026-12-25T11:02:33+01:00", True, "2026-12-25T10:02:33Z")
    three = lambda p, **kw: tuple(S.check(j(p), me.fingerprint, **kw)[n] for n in ("没改过", "签名者属实", "第二签名"))      # noqa: E731
    S.sign_photo(me, j("core.jpg"), j("a.jpg"), com, now)
    a = open(j("a.jpg"), "rb").read()
    assert three("a.jpg") == (True, True, True) and R.strip_c2pa(a) == core
    # 第三轮验收查出来的，三处原来不一样：可以不写的项没写，和写成“没有”一样；文件的头走不通，第二签名算不对，别的照常给结论
    full = S.sign_record(me, j("core.jpg"), com, now)
    less = lambda t, *drop: {x: y for x, y in t.items() if x not in drop}     # noqa: E731
    S.c2pa_sign(me, j("core.jpg"), j("nognss.jpg"), dict(full, time=less(now, "gnss")))
    S.c2pa_sign(me, j("core.jpg"), j("nonet.jpg"), S.sign_record(me, j("core.jpg"), com, less(now, "os_network")))
    S.c2pa_sign(me, j("core.jpg"), j("nosig.jpg"), dict(full, pq=less(full["pq"], "sig")))
    assert three("nognss.jpg") == (True, True, True) and three("nonet.jpg") == (True, True, True) and three("nosig.jpg") == (True, True, False)
    tiny = b"\xff\xd8" + b"\xff\xe0\x00\x10JFIF\0\x01\x01\0\0\x01\0\x01\0\0" + b"\xff\xd9"       # 没有图像数据的 JPEG
    open(j("tiny.jpg"), "wb").write(tiny)
    S.c2pa_sign(me, j("tiny.jpg"), j("tiny-signed.jpg"), dict(full, pq=dict(full["pq"], sig=S.b64(me.pq.sign(R.pq_message(tiny, com, S.time_hash(now), S.der(me.root)))))))
    assert three("tiny-signed.jpg") == (True, True, False)
    for i, t in enumerate((dict(now, note_zh="这个时间已经由第三方证明。"), dict(now, note_en="Proven."), less(now, "note_zh"), less(now, "note_en"))):     # 两句固定的说明一个字都不能改
        S.c2pa_sign(me, j("core.jpg"), j("note%d.jpg" % i), dict(full, time=t))
        try:
            S.check(j("note%d.jpg" % i))
            raise AssertionError("时间说明里的固定说明改了，参考代码还认")
        except ValueError as e:
            assert not isinstance(e, S.NewerRecord)
    app = [m for m, _ in R.segments(a)].index(0xEB)     # 每一处各改 1 位：画面、锁盒、EXIF、C2PA
    spots, p = {"画面": len(a) - 5000}, 2
    for i, (m, s) in enumerate(R.segments(a)):
        if m == 0xE1:
            spots["EXIF"] = p + 40
        if m == 0xEA:
            spots["锁盒"] = p + 60
        if i == app:
            spots["C2PA"] = p + len(s) // 2
        p += len(s)
    for name, at in spots.items():
        x = bytearray(a)
        x[at] ^= 1
        open(j("bad.jpg"), "wb").write(x)
        try:
            got = three("bad.jpg")
        except Exception:
            continue                                    # 改坏到读不出来，也算验不过
        assert not got[0] and (name == "C2PA" or got[2] is False), (name, got)          # 两个签名要各自都能发现，不能只靠其中一个
    p = 2                                               # 在每个标记前面各多塞一个 FF，画面不变，第二签名也必须发现
    for m, s in R.segments(a):
        open(j("bad.jpg"), "wb").write(a[:p] + b"\xff" + a[p:])
        try:
            assert three("bad.jpg")[2] is False, "标记 %X 前面多塞的字节没发现" % m
        except AssertionError:
            raise
        except Exception:
            pass                                        # 塞在 C2PA 段里，读不出来，也算验不过
        p += len(s)
    S.add_timestamp(me, j("a.jpg"), j("late.jpg"), url + "ok")
    assert three("late.jpg", tsa_roots=roots) == (True, True, True) and S.check(j("late.jpg"), me.fingerprint, roots)["第三方时间戳"] not in ("没有", "机构不认识")
    assert S.check(j("late.jpg"), me.fingerprint)["第三方时间戳"] == "机构不认识"
    thief = S.Identity()
    thief.root, thief.pq_pub = me.root, me.pq_pub
    S.sign_photo(thief, j("core.jpg"), j("fake.jpg"), com, now)
    assert three("fake.jpg")[1] is False and three("fake.jpg")[2] is False
    S.sign_video(me, j("core.jpg"), j("down.jpg"), com, now)
    assert three("down.jpg")[2] is False                # 第二签名被去掉了
    for mode in ("silent", "garbage", "500"):
        try:
            S.add_timestamp(me, j("a.jpg"), j("x.jpg"), url + mode)
        except Exception:
            assert open(j("a.jpg"), "rb").read() == a and not os.path.exists(j("x.jpg"))
        else:
            raise AssertionError("坏掉的时间戳网站不该成功：" + mode)


def forgeries():                                        # 已知的伪造办法（tools/attacks.py 的 FORGERIES），对有、没有第二把钥匙的身份都要认得出
    import attacks
    import sign_demo as S
    import tsa_server
    j = lambda n: os.path.join(TMP, n)                  # noqa: E731
    url, roots = tsa_server.start()
    blob, rec = R.seal(K, {"name": '"测试"'}, b"")
    com = [base64.b64decode(c) for c in rec["commitments"]]
    open(j("fcore.jpg"), "wb").write(R.put_segments(photo(1, 600, 800, 6, 2), blob))
    now = S.time_statement("2026-12-25T11:02:33+01:00", True, "2026-12-25T10:02:33Z")
    for me in (S.Identity(pq=False), S.Identity()):
        S.sign_photo(me, j("fcore.jpg"), j("victim.jpg"), com, now)
        ok = S.check(j("victim.jpg"), me.fingerprint)
        assert ok["没改过"] and ok["签名者属实"] and ok["和公布的指纹一致"], "没动过的对照验不过，下面的“认得出”就不算数"
        for name, forge in attacks.FORGERIES:
            open(j("forged.jpg"), "wb").write(forge(j("victim.jpg"), TMP))
            try:
                got = S.check(j("forged.jpg"), me.fingerprint)
            except ValueError:
                continue                                # 拒绝，对
            raise AssertionError("%s 没认出来：%s" % (name, {k: got.get(k) for k in ("没改过", "签名者属实", "和公布的指纹一致", "手机时间（可以被更改）")}))
        # 补过时间戳的照片外面多一层声明，记录在里面那层：这种合法的情况要照样认
        S.add_timestamp(me, j("victim.jpg"), j("stamped.jpg"), url + "ok")
        S.add_timestamp(me, j("stamped.jpg"), j("stamped2.jpg"), url + "ok")
        for f in ("stamped.jpg", "stamped2.jpg"):
            got = S.check(j(f), me.fingerprint, roots)
            assert got["没改过"] and got["签名者属实"] and got["和公布的指纹一致"] and got["手机时间（可以被更改）"] == now["phone"], (f, got)
    # 仓库里存着的那批样张（testdata/attacks/，手机上的测试用的就是它们）：对照的要验得过，伪造的要认得出
    stored = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "testdata", "attacks")
    files = json.load(open(os.path.join(stored, "attacks.json"), encoding="utf-8"))["files"]
    assert sum(f["genuine"] for f in files.values()) >= 2 and sum(not f["genuine"] for f in files.values()) >= 10, "testdata/attacks/ 里的样张不全，运行 uv run tools/attacks.py make"
    for name, f in files.items():
        try:
            got = S.check(os.path.join(stored, name), f["fingerprint"])
        except ValueError:
            assert not f["genuine"], "对照的样张验不过：" + name
            continue
        assert f["genuine"] and got["没改过"] and got["签名者属实"] and got["和公布的指纹一致"] and got.get("第二签名", None) in ((True,) if f["pq"] else (None,)), "%s：%s" % (name, got)
    # 两条规矩（找哪条记录、signer 怎么写才认）：照 testdata/attacks/rules.json 考。这份考题手机端和网页也在考，三处的结论必须相同
    doc = json.load(open(os.path.join(stored, "rules.json"), encoding="utf-8"))
    assert len(doc["stores"]) >= 160 and len(doc["signers"]) >= 95 and len(doc["strips"]) >= 30, "rules.json 里的考题少了"
    bad = attacks.check_rules(doc)
    assert not bad, "；".join(bad[:5])
    fresh = attacks.rules(attacks.rules_pem())       # 仓库里存的那一份没有落后于 attacks.py 里写的（证书每次不同，只比题目和答案）
    assert [(c["name"], c["want"]) for c in fresh["stores"]] == [(c["name"], c["want"]) for c in doc["stores"]], "rules.json 旧了，运行 uv run tools/attacks.py make"
    assert [(c["name"], c["ok"]) for c in fresh["signers"]] == [(c["name"], c["ok"]) for c in doc["signers"]], "rules.json 旧了，运行 uv run tools/attacks.py make"
    assert fresh["strips"] == doc["strips"], "rules.json 旧了，运行 uv run tools/attacks.py make"
    pem = S.Identity(pq=False).root
    assert S.root_pem(S.der(pem.replace("\n", "\r\n"))) == pem, "交给库当信任锚的那一份，要是重新写出来的标准写法"
    try:
        S.find_record({"active_manifest": "A", "manifests": {"A": {"assertions": [{"label": S.LABEL, "data": {"v": 2}}]}}})
        raise AssertionError("版本 2 不该认")
    except S.NewerRecord as e:
        assert "新版本" in str(e), "版本更新的记录要说是新版本写的，不能说成伪造"


def vectors():                                          # tools/vectors.json 里的标准答案没有变
    v = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "vectors.json"), encoding="utf-8"))
    s = json.dumps(v)
    fake = v["fake_test_recovery_key"]                  # 假的恢复密钥：文件里只写了怎么算，这里现算
    rk = bytes(range(fake["first_byte"], fake["first_byte"] + fake["length"]))
    assert rk == R.FAKE_TEST_RECOVERY_KEY
    ct = R.pack_mark(K, R.EPOCH + 30_000_000, 48.8566, 2.3522, 1, 12345)
    assert ct.hex() in s and np.packbits(R.ecc_encode(ct)).tobytes().hex() in s and R.sha(R.pads(K).tobytes()).hex() in s
    # 长得像密钥的答案，文件里只有 SHA-256：恢复密钥文字、四把派生密钥、一张照片的两把密钥
    assert R.sha(R.key_to_text(rk).encode()).hex() == v["fake_test_recovery_text_sha256"]
    assert {n: R.sha(key).hex() for n, key in R.derive(rk).items()} == v["fake_test_derived_keys_sha256"]
    photo = v["photo_keys"]
    salt = bytes.fromhex(photo["salt"])
    for info, name in ((b"box/photo", "fake_test_box_key_sha256"), (b"patch/photo", "fake_test_patch_key_sha256")):
        assert R.sha(R.hkdf(K["box/master"], salt, info, 32)).hex() == photo[name]
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    sealed = AESGCM(R.hkdf(K["box/master"], salt, b"box/photo", 32)).encrypt(bytes.fromhex(photo["nonce"]), photo["plaintext_utf8"].encode(), bytes.fromhex(photo["aad"]))
    assert sealed.hex() == photo["box_ciphertext_and_tag"]
    assert not re.search(r"OCK1(-[0-9A-Z]{4}){7}", s.upper()), "vectors.json 里不能有完整的恢复密钥，假的也不行"


# ---------- 考一考测试自己 ----------
MUTANTS = [
    ("恢复密钥不查校验", 'return rk if key_to_text(rk)[5:].replace("-", "") == s else None', "return rk"),
    ("不认写成 O 的 0", '.replace("O", "0")', ""),
    ("经度偏一点", "q(lon, -180, 360)", "q(lon, -179.99, 360)"),
    ("水印不查校验", "digest()[:3] != b[13:]: return None", "digest()[:3] != b[13:]: pass"),
    ("纠错只试翻 1 位", "best = min(0., one[i], two[j])", "best = min(0., one[i])"),
    ("每张照片用同一个盐", "salt = os.urandom(16); rows", "salt = bytes(16); rows"),
    ("锁盒不补齐长度", 'box += b" " * (-len(box) % 1024)', 'box += b""'),
    ("承诺里漏了长度", 'struct.pack(">I", len(val)) + val', "val.strip()"),
    ("段长多 1", "n = 65533 - len(TAG) - 4;", "n = 65534 - len(TAG) - 4;"),
    ("方向 7 转错", "6: 3, 7: 3, 8: 1}[o]))\ndef sensor", "6: 3, 7: 1, 8: 1}[o]))\ndef sensor"),
    ("超出范围也照改", "E[(C1 > 1023) | (C1 < -1023)] = 0", "pass"),
    ("补丁的大数标记差 1", "np.abs(E).max() > 127", "np.abs(E).max() > 128"),
    ("颜色的点数算错", "for a, b in zip(im.samp_factor[0], im.samp_factor[c]))", "for a, b in zip((im.Y.shape[0], im.Y.shape[1]), (bh, bw)))"),
    ("文字边缘缺一块", "hit = a.max((2, 3)) > 0;", "hit = a.max((2, 3)) > .8;"),
    ("不认垫了 FF 的标记", "while b[p + 1] == 0xFF: p += 1", "pass"),
    ("去掉 C2PA 段：开头不是 FFD8 也认", 'if jpg[:2] != b"\\xff\\xd8": raise bad', "pass"),
    ("去掉 C2PA 段：段不是 FF 开头也认", "if jpg[p] != 0xFF: raise bad", "pass"),
    ("去掉 C2PA 段：头里出现 00、01 也认", "if m in (0, 1) or 0xD0 <= m <= 0xD9: raise bad", "if 0xD0 <= m <= 0xD9: raise bad"),
    ("去掉 C2PA 段：头里出现 D0 到 D9 也认", "if m in (0, 1) or 0xD0 <= m <= 0xD9: raise bad", "if m in (0, 1): raise bad"),
    ("第二签名没包含文件", 'b"ocam/pq/1" + sha(core)', 'b"ocam/pq/1"'),
    ("多塞的字节被悄悄扔掉", "return b\"\".join(out) + jpg[q:]", "return b\"\".join(out) + jpg[p:]")]
# 验证的那一半在 sign_demo.py 里，也要考
# 没列进来的两处，改了也看不出来，不是漏了：der() 里 base64 中间的空白换成“什么空白都算”，后面严格解码照样拒绝；
# “证书后面跟着别的字节”，解析证书的库自己就拒绝。手机端解析证书的库不拒绝，那一处在 tools/mutate_kt.py 里有
SIGN_MUTANTS = [
    ("公开记录从所有声明里找", "    rec = find_record(doc)\n", '    rec = next(a["data"] for m in ms for a in m["assertions"] if a["label"] == LABEL)\n'),
    ("多余的声明也认", 'if set(ms) != set(seen): raise ValueError("照片里有多余的声明")', "pass"),
    ("一个声明里两条记录也认", 'if len(got) != 1: raise ValueError("一个声明里有两条公开记录")', "pass"),
    ("来料不看是不是 parentOf", 'if len(up) == 1 and up[0].get("relationship") == "parentOf" else None', "if len(up) == 1 else None"),
    ("来料有两个就跟第一个走", 'if len(up) == 1 and up[0].get("relationship") == "parentOf" else None', 'if up and up[0].get("relationship") == "parentOf" else None'),
    ("记录在别的声明里只当没有", 'if any(records(m) for m in ms.values()): raise ValueError("公开记录不在签名管着的声明里")', "pass"),
    ("新版本写的记录说成格式不对", 'if rec["v"] > 1: raise NewerRecord("公开记录是新版本写的，这一版读不了")', "pass"),
    ("版本写成 true 也认", "num = hit[0], lambda x: isinstance(x, (int, float)) and not isinstance(x, bool)", "num = hit[0], lambda x: isinstance(x, (int, float))"),
    ("记录里各项的格式不查", 'if rec["v"] != 1 or not good_record(rec): raise ValueError("公开记录的格式不对")', 'if rec["v"] != 1: raise ValueError("公开记录的格式不对")'),
    ("承诺的长度不查", "for c in com: raw(c, 32)", "for c in com: isinstance(c, str) or raw(c, 0)"),
    ("base64 有第二种写法也认", 'if b64(b) != text or len(b) != size: raise ValueError("公开记录的格式不对")', 'if len(b) != size: raise ValueError("公开记录的格式不对")'),
    ("第二签名的算法不查", 'if not isinstance(pq, dict) or pq.get("alg") != "ML-DSA-65": return False', "if not isinstance(pq, dict): return False"),
    ("第二把公钥的长度不查", 'raw(pq.get("pub"), PQ_PUB)', 'raw(pq.get("pub"), len(base64.b64decode(pq.get("pub") or "")))'),
    ("第二签名的长度不查", 'if pq.get("sig") is not None: raw(pq["sig"], PQ_SIG)', "pass"),
    ("记录里的时间说明不查", 'return good_time(rec.get("time"))', 'return isinstance(rec.get("time"), dict)'),
    ("时间说明不查来源", ' or t.get("source") != "phone_clock"', ""),
    ("时间说明不查写没写可以更改", ' or t.get("changeable") is not True', ""),
    ("自动对时不查是不是布尔值", 'not isinstance(t.get("phone_auto"), bool)', "False"),
    ("时间不查有没有这一天", "1 <= d <= days[mo - 1]", "1 <= d <= 31"),
    ("闰年只看能不能被 4 整除", "29 if y % 4 == 0 and (y % 100 != 0 or y % 400 == 0) else 28", "29 if y % 4 == 0 else 28"),
    ("时区差多少都认", " or int(m.group(9)) > 59 or int(m.group(8)) * 60 + int(m.group(9)) > 18 * 60", ""),
    ("手机时间后面多出字也认", 'm = PHONE_TIME.fullmatch(t["phone"])', 'm = PHONE_TIME.match(t["phone"])'),
    ("核对时间不查格式", "if x is not None and not (m and real_time(*(int(v) for v in m.groups()))): return False", "if x is not None and not isinstance(x, str): return False"),
    ("signer 只数 BEGIN CERTIFICATE 有几个", r'm = re.fullmatch(r"[ \t\r\n]*-----BEGIN CERTIFICATE-----([A-Za-z0-9+/= \t\r\n]+)-----END CERTIFICATE-----[ \t\r\n]*", pem) if isinstance(pem, str) and len(pem) <= SIGNER_MOST else None',
     r'm = re.search(r"-----BEGIN CERTIFICATE-----([A-Za-z0-9+/= \t\r\n]+)-----END CERTIFICATE-----", pem) if isinstance(pem, str) and pem.count("BEGIN CERTIFICATE") == 1 else None'),
    ("signer 前后别的空白也当空白", r'-----END CERTIFICATE-----[ \t\r\n]*", pem)', r'-----END CERTIFICATE-----\s*", pem)'),
    ("signer 的 base64 有第二种写法也认", 'if b64(d) != text or not root_shape(d): raise ValueError("signer 不是正好一张证书")', 'if not root_shape(d): raise ValueError("signer 不是正好一张证书")'),
    ("signer 里的证书不查样子", 'if b64(d) != text or not root_shape(d): raise ValueError("signer 不是正好一张证书")', 'if b64(d) != text: raise ValueError("signer 不是正好一张证书")'),
    # 根证书的模板，一处一处拿掉。公钥和两个钥匙编号“总长度对不对”那几句没列：长度写在前面那几个固定的字节里，DER 又是严格拆的，拿掉了结论也不变
    ("证书：DER 的长度有长的写法也认", 'if n < 0x80: raise ValueError("DER 不对")', "pass"),
    ("证书：DER 的长度前面垫 0 也认", " or b[p + 2] == 0", ""),
    ("证书：序号不查", " and _uint(serial, 20)", ""),
    ("证书：正整数是 0、前面多垫 0 也认", " and (c[0] != 0 or (len(c) > 1 and c[1] >= 0x80))", ""),
    ("证书：负数也认", " and c[0] < 0x80", ""),
    ("证书：版本不查", 'ver[2] == bytes.fromhex("a003020102") and ', "ver[0] == 0xA0 and "),
    ("证书：里面的签名算法不查", " and alg1[2] == _ALG", ""),
    ("证书：外面的签名算法不查", "and alg[2] == _ALG and sig[0] == 3", "and sig[0] == 3"),
    ("证书：签发者的名字不查", " and issuer[2] == _NAME", ""),
    ("证书：主体的名字不查", " and subject[2] == _NAME", ""),
    ("证书：有效期不查", " and _when(t1) and _when(t2)", ""),
    ("证书：时间不查有没有这一刻", "    return real_time(y, mo, d, h, mi, sec)\ndef real_time", "    return True\ndef real_time"),
    ("证书：2050 年以前用四位年份也认", "elif y < 2050: return False", "elif y < 0: return False"),
    ("证书：公钥是哪条曲线不查", " and spki[2][:len(_SPKI)] == _SPKI", ""),
    ("证书：能不能签发证书那一项不查", " and e[0] == _EXTS[0]", ""),
    ("证书：用途那一项不查", " and e[1] == _EXTS[1]", ""),
    ("证书：自己的钥匙编号那一项不查", "and e[2][:-20] == _EXTS[2] ", "and "),
    ("证书：签发者的钥匙编号那一项不查", "and e[3][:-20] == _EXTS[3] ", ""),
    ("证书：两个钥匙编号不比", " and e[2][-20:] == e[3][-20:]", ""),
    ("证书：扩展项多一个也认", " and len(e) == 4", ""),
    ("证书：扩展项外面那一层的标记不查", "and ext[0] == 0xA3 and et == 0x30 ", "and et == 0x30 "),
    ("证书：签名里的两个数不查", " and _uint(r, 49) and _uint(s_, 49)", ""),
    ("证书：签名那一段有不用的位也认", ' and sig[1][:1] == b"\\0"', ""),
    ("证书：最外面那一层的标签不查", "return (t == 0x30 and tbs[0] == 0x30 and ", "return (tbs[0] == 0x30 and "),
    ("证书：待签内容那一层的标签不查", "t == 0x30 and tbs[0] == 0x30 and ver", "t == 0x30 and ver"),
    ("证书：有效期那一层的标签不查", "and valid[0] == 0x30 and _when(t1)", "and _when(t1)"),
    ("证书：扩展项里面那一层的标签不查", "and ext[0] == 0xA3 and et == 0x30 ", "and ext[0] == 0xA3 "),
    ("证书：签名里那一对数外面的标签不查", " and st == 0x30 and _uint(r, 49)", " and _uint(r, 49)"),
    ("证书：两位年份的写法也收三位、四位", 'rb"([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})Z" if t == 0x17', 'rb"([0-9]{2,4})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})Z" if t == 0x17'),
    ("signer 多长都收", " and len(pem) <= SIGNER_MOST", ""),
    ("signer 的上限多一个字符", "len(pem) <= SIGNER_MOST", "len(pem) <= SIGNER_MOST + 1"),
    ("清单不是对象只当没有", 'if not isinstance(ms, dict) or not all(isinstance(m, dict) for m in ms.values()): raise ValueError("清单的格式不对")', "if not isinstance(ms, dict): ms = {}"),
    ("清单里的声明不是对象就跳过", 'if not isinstance(ms, dict) or not all(isinstance(m, dict) for m in ms.values()): raise ValueError("清单的格式不对")', "ms = {k: m for k, m in ms.items() if isinstance(m, dict)}"),
    ("时间说明：中文那句去掉首尾空白再比", 't.get("note_zh") == NOTE_ZH and', 'str(t.get("note_zh")).strip() == NOTE_ZH and'),
    ("时间说明：英文那句去掉首尾空白再比", 'and t.get("note_en") == NOTE_EN', 'and str(t.get("note_en")).strip() == NOTE_EN'),
    ("时间说明：两句都先归一（NFKC）再比", 'return t.get("note_zh") == NOTE_ZH and t.get("note_en") == NOTE_EN',
     'return all(__import__("unicodedata").normalize("NFKC", str(t.get(k))) == __import__("unicodedata").normalize("NFKC", v) for k, v in (("note_zh", NOTE_ZH), ("note_en", NOTE_EN)))'),
    ("时间说明：英文那句不分大小写", 'and t.get("note_en") == NOTE_EN', 'and str(t.get("note_en")).lower() == NOTE_EN.lower()'),
    ("时间说明：看不见的字去掉再比", 't.get("note_zh") == NOTE_ZH and', 'str(t.get("note_zh")).replace("\\u200b", "").replace("\\ufeff", "") == NOTE_ZH and'),
    ("时间说明：中文那句不查", 'return t.get("note_zh") == NOTE_ZH and t.get("note_en") == NOTE_EN', 'return t.get("note_en") == NOTE_EN'),
    ("时间说明：英文那句不查", 'return t.get("note_zh") == NOTE_ZH and t.get("note_en") == NOTE_EN', 'return t.get("note_zh") == NOTE_ZH'),
    ("没写核对时间的记录读不了", 't.get("os_network") or "", t.get("gnss") or ""', 't["os_network"] or "", t["gnss"] or ""'),
    ("第二把钥匙那一段没写 sig 的记录读不了", 'if pq and pq.get("sig"):', 'if pq and pq["sig"]:'),
    ("文件的头走不通就整个读不了", "except (InvalidSignature, ValueError): out[\"第二签名\"] = False", "except InvalidSignature: out[\"第二签名\"] = False"),
    ("信任锚用记录里的原文，signer 也不查", "    root = der(rec.get(\"signer\")); pq = rec.get(\"pq\")\n    out = {\"没改过\": r.get_validation_state() in (\"Valid\", \"Trusted\")}\n    out[\"签名者属实\"] = Reader(p, context=cfg(root_pem(root)))",
     "    root = x509.load_pem_x509_certificates(rec[\"signer\"].encode())[0].public_bytes(ser.Encoding.DER); pq = rec.get(\"pq\")\n    out = {\"没改过\": r.get_validation_state() in (\"Valid\", \"Trusted\")}\n    out[\"签名者属实\"] = Reader(p, context=cfg(rec[\"signer\"]))")]


def mutate(only=()):                                    # only：只跑名字里带这些字的几条（对照总是跑）。不给就全跑
    import shutil
    import subprocess
    here, missed = os.path.dirname(os.path.abspath(__file__)), 0
    todo = [("对照：什么都不改", "", "", "ocam_ref.py")] + [(n, o, w, "ocam_ref.py") for n, o, w in MUTANTS] + [(n, o, w, "sign_demo.py") for n, o, w in SIGN_MUTANTS]
    picked = [t for t in todo if not t[1] or not only or any(x in t[0] for x in only)]
    assert len(picked) > 1, "没有哪一条的名字里带：" + "、".join(only)
    for name, old, new, which in todo:                    # 开跑前先把每一条都对一遍：跑到一半才发现有一条对不上，前面的就白跑了
        assert not old or open(here + "/" + which, encoding="utf-8").read().count(old) == 1, "参考代码变了，这一条要跟着改：" + name
    for name, old, new, which in picked:
        src = open(here + "/" + which, encoding="utf-8").read()
        base = tempfile.mkdtemp()                       # 和仓库一样的摆法：tools/ 和 testdata/attacks/，测试里按相对位置找样张
        d = base + "/tools"
        os.mkdir(d)
        for f in ("test_ref.py", "ocam_ref.py", "sign_demo.py", "attacks.py", "tsa_server.py", "vectors.json"):
            shutil.copy(here + "/" + f, d)
        shutil.copytree(here + "/../testdata/attacks", base + "/testdata/attacks")
        if old:
            open(d + "/" + which, "w", encoding="utf-8").write(src.replace(old, new))
        r = subprocess.run([sys.executable, d + "/test_ref.py"], capture_output=True, text=True)
        hit = [x[4:40] for x in r.stdout.splitlines() if x.startswith("没过")]
        shutil.rmtree(base)
        if not old:                                     # 不改也有测试红，说明是搬过来的环境有问题，后面的“发现了”都不算数
            if hit or r.returncode:
                sys.exit("对照没过，下面的结果不能信：%s %s" % ("；".join(hit), r.stderr[-300:]))
            print("通过    对照：什么都不改，全部通过", flush=True)
            continue
        missed += not hit
        print("%s  %s → %s" % ("发现了" if hit else "没发现", name, "；".join(hit)), flush=True)
    sys.exit("%d 处没被发现，测试要补" % missed if missed else 0)


if __name__ == "__main__":
    import time
    if sys.argv[1:2] == ["mutate"]:
        mutate(sys.argv[2:])
    bad = 0
    for name, f in [("标准答案没有变", vectors), ("签名：没改过、改一位、冒充、去掉第二签名、三种坏掉的时间戳网站", signatures), ("伪造：多塞一个声明、signer 里夹带别的证书都认得出，补过时间戳的照样认", forgeries), ("纠错在大噪声下的本事", ecc_power), *RULES]:
        t = time.time()
        try:
            f()
            print("通过  %s（%.0f 秒）" % (name, time.time() - t), flush=True)
        except BaseException as e:                      # noqa: BLE001
            if isinstance(e, KeyboardInterrupt):
                raise
            bad += 1
            print("没过  %s\n      %s: %s" % (name, type(e).__name__, re.sub(r"\s+", " ", str(e))[:700]), flush=True)
    sys.exit("%d 条没过" % bad if bad else 0)
