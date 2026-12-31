# /// script
# requires-python = "==3.13.*"
# dependencies = ["numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0", "cryptography==51.0.1", "onnxruntime==1.32.0"]
# ///
# ocam_ref.py：文件格式的唯一标准。手机端的 Kotlin/C++ 必须和它对得上。
import base64, hashlib, hmac, io, json, lzma, os, struct, sys
import cv2, galois, jpeglib, numpy as np
from PIL import Image, ImageDraw, ImageFont
from scipy.fft import dctn, idctn
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

GRID, NBITS, EPOCH, NONE20 = 4, 256, 1767225600, (1 << 20) - 1   # EPOCH = 2026-01-01 UTC
FIELDS = ["name", "user", "place", "phone", "hwid", "note", "camera", "origin"]
sha = lambda b: hashlib.sha256(b).digest()
# 假的恢复密钥，只用于测试和自检：就是字节 0 到 15，谁都能算出来，不保护任何东西。
# 规矩（见 CLAUDE.md“测试用的假密钥”）：现算，不写成字面值；不打印它和它的文字，只打印 SHA-256。
FAKE_TEST_RECOVERY_KEY = bytes(range(16))

# ---------- 1. 密钥 ----------
def hkdf(key, salt, info, n): return HKDF(hashes.SHA256(), n, salt, info).derive(key)
def derive(recovery):
    return {k: hkdf(recovery, b"ocam/v1", k.encode(), n)
            for k, n in (("wm/enc", 16), ("wm/mac", 32), ("wm/pads", 32), ("box/master", 32))}
B32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
def key_to_text(rk):                                    # 16 字节 + 12 位校验 = 28 个字符
    x = (int.from_bytes(rk, "big") << 12) | (int.from_bytes(sha(rk)[:2], "big") >> 4)
    s = "".join(B32[(x >> 5 * i) & 31] for i in range(27, -1, -1))
    return "OCK1-" + "-".join(s[i:i + 4] for i in range(0, 28, 4))
def text_to_key(t):
    t = t.strip().upper().replace("-", "").replace(" ", "")
    if not t.startswith("OCK1") or len(t) != 32: return None
    s = t[4:].replace("O", "0").replace("I", "1").replace("L", "1"); x = 0
    for c in s:
        if c not in B32: return None
        x = x * 32 + B32.index(c)
    rk = (x >> 12).to_bytes(16, "big")
    return rk if key_to_text(rk)[5:].replace("-", "") == s else None

# ---------- 2. 隐形水印里的 128 位 ----------
def pack_mark(k, t, lat, lon, key_id, no):
    q = lambda v, lo, span: min(NONE20 - 1, int((v - lo) / span * NONE20))
    la, lo = (NONE20, NONE20) if lat is None else (q(lat, -90, 180), q(lon, -180, 360))
    x = 0
    for v, n in ((1, 4), (t - EPOCH, 32), (la, 20), (lo, 20), (key_id, 8), (no & 0xFFFFF, 20)):
        x = (x << n) | v
    head = x.to_bytes(13, "big"); tag = hmac.new(k["wm/mac"], head, "sha256").digest()[:3]
    e = Cipher(algorithms.AES(k["wm/enc"]), modes.ECB()).encryptor()   # 只有一个块，等于一次置换
    return e.update(head + tag) + e.finalize()
def unpack_mark(k, ct):
    d = Cipher(algorithms.AES(k["wm/enc"]), modes.ECB()).decryptor(); b = d.update(ct) + d.finalize()
    if hmac.new(k["wm/mac"], b[:13], "sha256").digest()[:3] != b[13:]: return None
    x = int.from_bytes(b[:13], "big"); o = {}
    for n, w in (("no", 20), ("key_id", 8), ("lon", 20), ("lat", 20), ("t", 32), ("ver", 4)):
        o[n] = x & ((1 << w) - 1); x >>= w
    none = o["lat"] == NONE20
    return dict(ver=o["ver"], t=o["t"] + EPOCH, key_id=o["key_id"], no=o["no"],
                lat=None if none else (o["lat"] + .5) / NONE20 * 180 - 90,
                lon=None if none else (o["lon"] + .5) / NONE20 * 360 - 180)

# ---------- 3. 纠错码和 16 块密码本 ----------
BCH = galois.BCH(255, 131)
def ecc_encode(ct):
    m = np.r_[np.unpackbits(np.frombuffer(ct, np.uint8)), np.zeros(3, np.uint8)]
    c = np.array(BCH.encode(galois.GF2(m)), np.uint8); return np.r_[c, c.sum() % 2].astype(np.uint8)
GEN = np.array(BCH.encode(galois.GF2(np.eye(131, dtype=np.uint8))), np.uint8); GEN = np.c_[GEN, GEN.sum(1) % 2]   # 131 x 256 生成矩阵
PAIR = np.triu_indices(131, 1)
def ecc_decode(soft):                                   # 软判决译码（OSD，2 阶）：soft > 0 表示 1，绝对值越大越有把握
    order = np.argsort(-np.abs(soft), kind="stable"); A = GEN[:, order].copy(); t = soft[order]; piv, row = [], 0
    for c in range(256):                                # 高斯消元，挑出最有把握且互相独立的 131 位
        q = np.flatnonzero(A[row:, c])
        if not q.size: continue
        A[[row, q[0] + row]] = A[[q[0] + row, row]]; x = np.flatnonzero(A[:, c]); A[x[x != row]] ^= A[row]
        piv.append(c); row += 1
        if row == 131: break
    c0 = (t[piv] > 0).astype(np.uint8) @ A % 2          # 先按这 131 位还原出一个码字，再试着翻转其中 1 位或 2 位
    g = (2. * c0 - 1) * t; one = A @ g; two = one[PAIR[0]] + one[PAIR[1]] - 2 * ((A * g) @ A.T)[PAIR]
    i, j = int(np.argmin(one)), int(np.argmin(two)); best = min(0., one[i], two[j]); c = c0.astype(np.uint8)
    if best < 0: c = c ^ A[i] if best == one[i] else c ^ A[PAIR[0][j]] ^ A[PAIR[1][j]]
    out = np.empty(256, np.uint8); out[order] = c       # OSD 总会给出一个码字，所以对不对要靠末尾 3 个 0 和 unpack_mark 里的校验
    return None if out[128:131].any() else np.packbits(out[:128]).tobytes()
def pads(k):                                            # 256 x 16；每一位正好在 8 块里翻转
    P = np.zeros((NBITS, 16), np.uint8)
    for j in range(NBITS):
        a, buf, ctr = [0] * 8 + [1] * 8, b"", 0
        for i in range(15, 0, -1):
            while True:
                if not buf: buf = hmac.new(k["wm/pads"], b"pad" + struct.pack(">HH", j, ctr), "sha256").digest(); ctr += 1
                v, buf = buf[0], buf[1:]
                if v < 256 - 256 % (i + 1): break
            s = v % (i + 1); a[i], a[s] = a[s], a[i]
        P[j] = a
    return P

# ---------- 4. 算出要加的改动（Y 是正立方向的亮度图） ----------
def shrink(a): return np.asarray(Image.fromarray(a.astype(np.float32)).resize((256, 256), Image.BILINEAR))  # 等同 PyTorch antialias=True
def cells(h, w):
    for c in range(16):
        r, q = divmod(c, GRID); yield c, slice(r * h // GRID, (r + 1) * h // GRID), slice(q * w // GRID, (q + 1) * w // GRID)
def jnd(y):                                             # 和 videoseal/modules/jnd.py 的 jnd_1_1 相同
    y = y.astype(np.float32); K = np.ones((5, 5), np.float32); K[1:4, 1:4] = 2; K[2, 2] = 0
    la = cv2.filter2D(y, -1, K / 32); la = np.where(la <= 127, 17 * (1 - np.sqrt(np.maximum(la, 0) / 127 + 1e-5)), 3 / 128 * (la - 127) + 3)
    cm = cv2.magnitude(cv2.Sobel(y, cv2.CV_32F, 1, 0), cv2.Sobel(y, cv2.CV_32F, 0, 1)); cm = .117 * 16 * cm ** 2.4 / (cm ** 2 + 676)
    return np.maximum(la + cm - .3 * np.minimum(la, cm), 0).astype(np.float32)
STRENGTH = .175      # 第 1 步在 30 张手机原图上定的（tools/wm_eval.py）：平均亮度 PSNR 49.3 dB，最差一张 45.1 dB。再大，最差的一张就低于 45 dB
def residual(Y, code, P, embed, strength=STRENGTH, sigma=13, taper=10):
    ramp = np.ones(256, np.float32); ramp[:taper] = .5 - .5 * np.cos(np.pi * (np.arange(taper) + .5) / taper); ramp[-taper:] = ramp[:taper][::-1]
    out = np.zeros(Y.shape, np.float32)
    for c, a, b in cells(*Y.shape):
        q = embed(shrink(Y[a, b]) / 255, code ^ P[:, c])            # 256x256，网络原始输出
        q = (q - cv2.GaussianBlur(q, (0, 0), sigma)) * ramp[:, None] * ramp[None]   # 去掉块之间的接缝
        out[a, b] = cv2.resize(q, (b.stop - b.start, a.stop - a.start), interpolation=cv2.INTER_LINEAR)
    return out * jnd(Y) * strength

# ---------- 5. 直接改 JPEG 的亮度系数；能精确还原 ----------
ZIG = sorted(((u, v) for u in range(8) for v in range(8)), key=lambda s: (s[0] + s[1], s[0]))
def coeff_delta(res, C0, Q):                            # res 必须已转回传感器方向；步长至少 3，补丁才小
    H, W = C0.shape[0] * 8, C0.shape[1] * 8
    r = np.pad(res, ((0, max(0, H - res.shape[0])), (0, max(0, W - res.shape[1]))), mode="edge")[:H, :W]
    k = np.maximum(1, np.ceil(3 / Q)).astype(np.int32)
    F = dctn(r.reshape(C0.shape[0], 8, C0.shape[1], 8).swapaxes(1, 2), axes=(2, 3), norm="ortho")
    E = np.rint(F / (Q * k)).astype(np.int32); C1 = C0 + E * k
    E[(C1 > 1023) | (C1 < -1023)] = 0                   # 会超出 JPEG 范围的系数不改
    return E, k
def pack_patch(E, k):
    wide = int(np.abs(E).max() > 127); body = np.stack([E[:, :, u, v].ravel() for u, v in ZIG]).astype(">i2" if wide else np.int8)
    return b"OP1" + struct.pack(">BHH", wide, *E.shape[:2]) + k.astype(np.uint8).tobytes() + lzma.compress(body.tobytes(), preset=6)
def unpack_patch(b):
    wide, h, w = struct.unpack(">BHH", b[3:8]); k = np.frombuffer(b[8:72], np.uint8).reshape(8, 8).astype(np.int32)
    v = np.frombuffer(lzma.decompress(b[72:]), ">i2" if wide else np.int8).reshape(64, h, w); E = np.zeros((h, w, 8, 8), np.int32)
    for i, (u, x) in enumerate(ZIG): E[:, :, u, x] = v[i]
    return E * k
def segments(b):                                        # 逐段走 JPEG 头，直到图像数据
    p = 2
    while True:
        while b[p + 1] == 0xFF: p += 1                  # 标准允许标记前面垫几个 FF
        if b[p + 1] == 0xDA: break
        n = struct.unpack(">H", b[p + 2:p + 4])[0] + 2; yield b[p + 1], b[p:p + n]; p += n
    yield 0xDA, b[p:]
def meta(jpg):                                          # 方向 + 色彩配置：没有它们，还原出来的图会躺倒或偏色
    icc = b"".join(s for m, s in segments(jpg) if m == 0xE2 and s[4:16] == b"ICC_PROFILE\0")
    o = Image.open(io.BytesIO(jpg)).getexif().get(274, 1); return (o if o in range(1, 9) else 1), icc
def mini_exif(o): return b"\xff\xe1\x00\x22Exif\0\0MM\0*\0\0\0\x08\0\x01\x01\x12\0\x03\0\0\0\x01" + struct.pack(">HH", o, 0) + bytes(4)
def write_jpg(im, o, icc, tmp):                         # 除了方向和色彩配置，不带任何附加段
    im.write_dct(tmp); b = open(tmp, "rb").read()
    return b[:2] + mini_exif(o) + icc + b"".join(s for m, s in segments(b) if not (0xE0 <= m <= 0xEF or m == 0xFE))
def luma(jpg):                                          # 直接取 JPEG 的 Y 通道，传感器方向
    i = Image.open(io.BytesIO(jpg)); i.draft("L", i.size); return np.asarray(i)
def upright(a, o):                                      # EXIF 方向 1-8 -> 正立
    a = np.fliplr(a) if o in (2, 5, 7, 4) else a
    return np.ascontiguousarray(np.rot90(a, {1: 0, 2: 0, 3: 2, 4: 2, 5: 1, 6: 3, 7: 3, 8: 1}[o]))
def sensor(a, o):                                       # upright 的逆变换
    a = np.rot90(a, -{1: 0, 2: 0, 3: 2, 4: 2, 5: 1, 6: 3, 7: 3, 8: 1}[o])
    return np.ascontiguousarray(np.fliplr(a) if o in (2, 5, 7, 4) else a)

# ---------- 5b. 可见水印：只改文字盖住的 8x8 方块，别的系数一个都不动 ----------
def text_layer(h, w, lines, font, corner, size, opacity):               # 正立方向的整张图：每个点的不透明度（0-1）和亮度（0-255）
    s = min(h, w); px = max(8, round(s * size)); f = ImageFont.truetype(font, px) if font else ImageFont.load_default(px); edge = max(1, round(px / 14)); pad = round(s * .025)
    outer, inner = Image.new("L", (w, h)), Image.new("L", (w, h)); a, b = ImageDraw.Draw(outer), ImageDraw.Draw(inner)
    for i, t in enumerate(lines):
        n = f.getlength(t); x = w - pad - n if "r" in corner else pad
        y = pad + i * px * 1.3 if "t" in corner else h - pad - (len(lines) - i) * px * 1.3
        a.text((x, y), t, 255, f, stroke_width=edge, stroke_fill=255); b.text((x, y), t, 255, f)
    A, B = np.asarray(outer, np.float32) / 255, np.asarray(inner, np.float32) / 255
    return A * opacity, 20 + 235 * B                                    # 白字，深色描边
def draw_text(jpg, lines, font, tmp, corner="br", size=.022, opacity=.85):              # “写进原图”：拍完先做这一步，再走后面的流程
    o, _ = meta(jpg); im = load(jpg, tmp); turned = o >= 5; h, w = (im.width, im.height) if turned else (im.height, im.width)
    alpha, tone = (sensor(x, o) for x in text_layer(h, w, lines, font, corner, size, opacity)); touched = []
    for c, (name, table) in enumerate(zip(("Y", "Cb", "Cr"), im.quant_tbl_no)):
        C = getattr(im, name)
        if C is None: continue                                          # 灰度图没有颜色
        C = C.astype(np.int32); Q = im.qt[table].astype(np.int32); bh, bw = C.shape[:2]
        fy, fx = (int(a) // int(b) for a, b in zip(im.samp_factor[0], im.samp_factor[c]))              # 颜色的点数可能只有一半
        grid = lambda x: np.pad(x, ((0, bh * 8 * fy - x.shape[0]), (0, bw * 8 * fx - x.shape[1])), mode="edge").reshape(bh * 8, fy, bw * 8, fx).mean((1, 3)).reshape(bh, 8, bw, 8).swapaxes(1, 2)
        a = grid(alpha); hit = a.max((2, 3)) > 0; a = a[hit]
        old = idctn(C[hit] * Q, axes=(1, 2), norm="ortho") + 128        # 只解开这些方块
        new = old * (1 - a) + (grid(tone * alpha)[hit] if name == "Y" else 128 * a)
        C[hit] = np.clip(np.rint(dctn(new - 128, axes=(1, 2), norm="ortho") / Q), -1023, 1023); touched.append(hit)
        setattr(im, name, C.astype(getattr(im, name).dtype))
    im.write_dct(tmp); b = open(tmp, "rb").read()
    keep = b"".join(s for m, s in segments(jpg) if 0xE0 <= m <= 0xEF or m == 0xFE)      # 原来的 EXIF 和色彩配置原样留下
    return b[:2] + keep + b"".join(s for m, s in segments(b) if not (0xE0 <= m <= 0xEF or m == 0xFE)), touched

# ---------- 6. 锁盒、逐项承诺、装进照片 ----------
def commit(r, name, val):
    n = name.encode(); return sha(b"\x01" + r + struct.pack(">H", len(n)) + n + struct.pack(">I", len(val)) + val)
def seal(k, fields, patch):                             # fields: 名称 -> JSON 字符串；关掉的项传 "null"
    salt = os.urandom(16); rows = [(n, os.urandom(32), fields.get(n, "null")) for n in FIELDS]
    box = json.dumps({"v": 1, "f": [[n, base64.b64encode(r).decode(), v] for n, r, v in rows]}, ensure_ascii=False).encode()
    box += b" " * (-len(box) % 1024)                    # 补齐长度，外人看不出关了哪几项
    enc = lambda info, d: AESGCM(hkdf(k["box/master"], salt, info, 32)).encrypt(bytes(12), d, b"ocam/1" + salt)   # 每张照片换盐，密钥只用一次
    a, b = enc(b"box/photo", box), enc(b"patch/photo", patch)
    blob = b"OC01" + salt + struct.pack(">I", len(a)) + a + struct.pack(">I", len(b)) + b
    record = {"v": 1, "payload_sha256": sha(blob).hex(), "commitments": [base64.b64encode(commit(r, n, v.encode())).decode() for n, r, v in rows]}
    return blob, record                                 # record 是公开的，放进 C2PA 声明
def unseal(k, blob):
    salt = blob[4:20]; n = struct.unpack(">I", blob[20:24])[0]; a, b = blob[24:24 + n], blob[28 + n:]
    if blob[:4] != b"OC01" or struct.unpack(">I", blob[24 + n:28 + n])[0] != len(b): raise ValueError("锁盒的格式不对")   # 两个长度都要核对
    dec = lambda info, d: AESGCM(hkdf(k["box/master"], salt, info, 32)).decrypt(bytes(12), d, b"ocam/1" + salt)
    return {x[0]: (base64.b64decode(x[1]), x[2]) for x in json.loads(dec(b"box/photo", a))["f"]}, dec(b"patch/photo", b)
TAG = b"OCAM1\0"
def put_segments(jpg, blob):                            # APP10，每段最多 65523 字节数据
    n = 65533 - len(TAG) - 4; parts = [blob[i:i + n] for i in range(0, len(blob), n)]; p = 2
    while jpg[p + 1] in (0xE0, 0xE1): p += 2 + struct.unpack(">H", jpg[p + 2:p + 4])[0]
    seg = b"".join(b"\xff\xea" + struct.pack(">H", len(x) + len(TAG) + 6) + TAG + struct.pack(">HH", i, len(parts)) + x for i, x in enumerate(parts))
    return jpg[:p] + seg + jpg[p:]
def get_segments(jpg):
    p, got = 2, {}
    while jpg[p + 1] != 0xDA:
        n = struct.unpack(">H", jpg[p + 2:p + 4])[0]; d = jpg[p + 4:p + 2 + n]
        if jpg[p + 1] == 0xEA and d.startswith(TAG): got[struct.unpack(">H", d[6:8])[0]] = d[10:]
        p += 2 + n
    return b"".join(got[i] for i in sorted(got))

# ---------- 7. 读隐形水印 ----------
def vote(logits, P, use=range(16)): return sum(logits[c] * (1 - 2 * P[:, c].astype(np.float32)) for c in use)
def read_mark(rgb, k, extract):                         # rgb 正立方向；extract 返回 256 个 logit（已去掉第 0 个）
    P = pads(k); L = [extract(np.stack([shrink(rgb[a, b, i]) for i in range(3)]) / 255) for _, a, b in cells(*rgb.shape[:2])]
    ct = ecc_decode(vote(L, P)); return ct and unpack_mark(k, ct)
def locate(query, original):                            # 裁剪过的图在原图的哪里：RootSIFT + MAGSAC++，返回 query -> original 的单应矩阵
    f = [min(1., 1600 / max(g.shape)) for g in (query, original)]; sift = cv2.SIFT_create(6000, contrastThreshold=.01)
    (kq, dq), (ko, do) = (sift.detectAndCompute(cv2.resize(g, None, fx=x, fy=x, interpolation=cv2.INTER_AREA), None) for g, x in zip((query, original), f))
    if dq is None or do is None: return None
    root = lambda d: np.sqrt(d / (d.sum(1, keepdims=True) + 1e-9))
    m = [a for a, b in cv2.BFMatcher(cv2.NORM_L2).knnMatch(root(dq), root(do), k=2) if a.distance < .8 * b.distance]
    if len(m) < 15: return None
    src, dst = np.float32([kq[x.queryIdx].pt for x in m]) / f[0], np.float32([ko[x.trainIdx].pt for x in m]) / f[1]
    H, ok = cv2.findHomography(src, dst, cv2.USAC_MAGSAC, 3. / f[1], maxIters=5000, confidence=.999)
    return H if H is not None and ok.sum() >= 15 else None
def visible_cells(rgb, H, shape):                       # 把裁剪图放回原图的位置，返回完整露出的那些块
    f = min(1., 2048 / max(shape)); size = (round(shape[1] * f), round(shape[0] * f)); M = np.diag([f, f, 1.]) @ H
    back = cv2.warpPerspective(rgb, M, size, flags=cv2.INTER_AREA); seen = cv2.warpPerspective(np.ones(rgb.shape[:2], np.float32), M, size)
    return {c: back[a, b] for c, a, b in cells(size[1], size[0]) if seen[a, b].mean() > .97}
def same_photo(rgb, original, code, k, extract):        # code 是图库里那张的 256 位编码；随便一张图撞上的概率约 1.4e-11
    H = locate(cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY), cv2.cvtColor(original, cv2.COLOR_RGB2GRAY))
    V = visible_cells(rgb, H, original.shape[:2]) if H is not None else {}
    if not V: return None
    L = {c: extract(np.stack([shrink(v[..., i]) for i in range(3)]) / 255) for c, v in V.items()}
    return int(((vote(L, pads(k), L) > 0) != code).sum()) <= 75

# ---------- 7b. 第二签名（抗量子）和指纹 ----------
def strip_c2pa(jpg):                                    # 去掉 C2PA 段（APP11），得到签名前的文件，逐字节相同；别的字节一个都不丢，连垫的 FF 也留着，这样多塞一个字节也验不过
    # 头的结构不对就抛 ValueError，三处（这里、手机端 Segments.walk、网页 stripC2pa）查的是同一套：FFD8 开头；每段以 FF 开头；
    # 图像数据之前不该有 00、01、D0 到 D9 这些标记；段的长度至少是 2，不能伸到文件外面；必须走得到图像数据。考题在 rules.json 的 strips 里
    bad = ValueError("JPEG 的结构不对")
    if jpg[:2] != b"\xff\xd8": raise bad
    out, p = [jpg[:2]], 2
    try:
        while True:
            q = p
            if jpg[p] != 0xFF: raise bad
            while jpg[p + 1] == 0xFF: p += 1
            m = jpg[p + 1]
            if m == 0xDA: return b"".join(out) + jpg[q:]
            if m in (0, 1) or 0xD0 <= m <= 0xD9: raise bad
            n = struct.unpack(">H", jpg[p + 2:p + 4])[0] + 2
            if n < 4 or p + n > len(jpg): raise bad
            out.append(jpg[q:p] if m == 0xEB else jpg[q:p + n]); p += n
    except (IndexError, struct.error): raise bad from None
def pq_message(core, commitments, time_hash, root_der): return b"ocam/pq/1" + sha(core) + b"".join(commitments) + time_hash + sha(root_der)
def fingerprint(root_der, pq_pub): return sha(b"ocam/id/1" + sha(root_der) + (sha(pq_pub) if pq_pub else bytes(32))).hex()   # 发到区块链的就是它

# ---------- 8. 整条链路 ----------
def load(jpg, tmp): open(tmp, "wb").write(jpg); return jpeglib.read_dct(tmp)
def protect(jpg, k, ct, fields, embed, tmp, strength=STRENGTH, watermark=True, restorable=True, origin=None):   # ct 来自 pack_mark；返回还没签名的成品
    # watermark=False：不加隐形水印（F9 的开关，或者水印那一步失败了），画面数据一个系数都不动。
    # 补丁只在加了水印并且 restorable 时才有；别的情况补丁是空的（0 个字节，和视频一样，见 PLAN.md 5.3），这张照片以后还原不了。
    # origin：锁盒 origin 那一项里除了 sha256 以外还要写的东西（PLAN.md F4：算法、强度、PSNR、模型哈希、照片编号、出过的错）。
    o, icc = meta(jpg); im = load(jpg, tmp); C0 = im.Y.astype(np.int32); Q = im.qt[im.quant_tbl_no[0]].astype(np.int32)
    original = write_jpg(im, o, icc, tmp)                               # “标准原图”，哈希写进锁盒
    patch = b""
    if watermark:
        E, step = coeff_delta(sensor(residual(upright(luma(jpg), o), ecc_encode(ct), pads(k), embed, strength), o), C0, Q)
        im.Y = (C0 + E * step).astype(im.Y.dtype)
        if restorable: patch = pack_patch(E, step)
    assert not (origin and "sha256" in origin)
    blob, record = seal(k, {**fields, "origin": json.dumps({"sha256": sha(original).hex(), **(origin or {})})}, patch)
    return put_segments(write_jpg(im, o, icc, tmp), blob), record, original
class NotRestorable(ValueError): pass                                   # 拍的时候关掉了原图还原（或者没加水印）：照片里没有补丁
def restore(final, k, tmp):                                             # 还原出和拍摄时逐字节相同的标准原图
    box, patch = unseal(k, get_segments(final)); im = load(final, tmp)
    if not patch: raise NotRestorable("这张照片拍的时候关掉了原图还原")
    im.Y = (im.Y.astype(np.int32) - unpack_patch(patch)).astype(im.Y.dtype)
    out = write_jpg(im, *meta(final), tmp); return out, box, sha(out).hex() == json.loads(box["origin"][1])["sha256"]

# ---------- 自检 ----------
def selftest(path, embed, strength=STRENGTH, tmp="/tmp/ocam_ref.jpg"):
    rk = FAKE_TEST_RECOVERY_KEY; k = derive(rk); P = pads(k); text = key_to_text(rk)   # 假的，只用于自检
    assert text_to_key(text.lower()) == rk and text_to_key(text[:-1] + ("0" if text[-1] != "0" else "1")) is None
    ct = pack_mark(k, EPOCH + 30_000_000, 48.8566, 2.3522, 1, 12345); code = ecc_encode(ct)
    print("假恢复密钥文字的 SHA-256", sha(text.encode()).hex()); print("密文", ct.hex()); print("编码", np.packbits(code).tobytes().hex()); print("密码本", sha(P.tobytes()).hex())   # 日志会公开，不打印密钥本身
    assert (P.sum(1) == 8).all() and unpack_mark(k, ecc_decode(2. * code - 1))["no"] == 12345
    jpg = open(path, "rb").read(); final, rec, original = protect(jpg, k, ct, {"name": '"测试"'}, embed, tmp, strength)
    back, box, same = restore(final, k, tmp); assert same and back == original and sha(get_segments(final)).hex() == rec["payload_sha256"]
    r, v = box["name"]; assert base64.b64encode(commit(r, "name", v.encode())).decode() == rec["commitments"][0] and box["hwid"][1] == "null"
    a, b = (np.asarray(Image.open(io.BytesIO(x)).convert("YCbCr")).astype(np.float32) for x in (original, final)); d = b - a
    print(f"原图逐字节还原：是；文件 {len(jpg) / 1e6:.2f} -> {len(final) / 1e6:.2f} MB；亮度 PSNR {10 * np.log10(65025 / max(float(np.mean(d[..., 0] ** 2)), 1e-9)):.1f} dB；最大改动 {np.abs(d[..., 0]).max():.0f} 级")
    rng = np.random.default_rng(0); s = 2. * code - 1                   # 模拟每块只读对约 77%，看合起来能不能读
    L = [s * (1 - 2. * P[:, c]) * .75 + rng.normal(size=256) for c in range(16)]
    print("16 块投票读出", unpack_mark(k, ecc_decode(vote(L, P))))
if __name__ == "__main__":                                              # python ocam_ref.py photo.jpg embedder.onnx
    import onnxruntime as ort
    net = ort.InferenceSession(sys.argv[2])
    selftest(sys.argv[1], lambda y, m: net.run(None, {"y": y[None, None].astype(np.float32), "msg": m[None].astype(np.float32)})[0][0, 0])
