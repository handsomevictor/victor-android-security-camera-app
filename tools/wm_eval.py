# /// script
# requires-python = "==3.13.*"
# dependencies = ["numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0", "cryptography==51.0.1", "onnxruntime==1.32.0"]
# ///
"""第 1 步：在 Mac 上用真的 Pixel Seal 试隐形水印（F3-1、F3-3）。写入和读取都走 tools/ocam_ref.py，它是标准。

  uv run tools/wm_eval.py calibrate [--jnd full|small]     看强度和画质的关系：每张照片在一串强度下的亮度 PSNR（按系数估的，比解码后量的高一点）
  uv run tools/wm_eval.py run [--strength 数] [--jnd …]     跑 PLAN.md 第 1 步的那张表，结果写到 .local/wm/results/。强度默认取 ocam_ref.STRENGTH
  uv run tools/wm_eval.py compare --pick 3,8,…             给作者看的对比图（F3-4），放在 .local/wm/compare/
  uv run tools/wm_eval.py blockwise [--limit 6]            已知的局限：照着我们的分块，每块用公开的 Pixel Seal 再盖一次
  选项：--photos 文件夹（默认 .local/wm/photos）  --limit 张数  --sigma 数  --taper 数  --tag 名字

先运行 tools/wm_export.py 导出模型。只用 CPU，4 线程。照片和结果都不进 Git。
"""
import argparse
import hashlib
import io
import json
import sys
import time
from pathlib import Path

import cv2
import numpy as np
import onnxruntime as ort
from PIL import Image, ImageOps
from scipy.fft import dctn

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import ocam_ref as R  # noqa: E402

WM, MODELS = ROOT / ".local/wm", ROOT / ".local/models"
TMP = str(WM / "tmp.jpg")
GRID = np.round(np.geomspace(.03, 1.2, 40), 4)          # 定强度时试的那些强度
# 每种情况：名字、怎么处理、怎么读、30 张里至少成功几张（按比例折算到实际张数）
CASES = [("不处理", None, "direct", 30), ("JPEG 75", ("jpeg", 0, 75), "direct", 29), ("长边缩到 2048，JPEG 75", ("jpeg", 2048, 75), "direct", 29),
         ("长边缩到 1280，JPEG 75", ("jpeg", 1280, 75), "direct", 28), ("长边缩到 1080，JPEG 70", ("jpeg", 1080, 70), "direct", 27),
         ("只剩四分之一画面，JPEG 75", ("crop", 0, 75), "compare", 28), ("用公开的 Pixel Seal 再盖一次", ("overlay", 0, 95), "compare", 28), ("换一把恢复密钥", None, "wrong", 0)]


class Nets:
    def __init__(self):
        o = ort.SessionOptions()
        o.intra_op_num_threads = 4
        self.e, self.x = (ort.InferenceSession(str(MODELS / ("pixelseal-%s.fp16.onnx" % n)), o, providers=["CPUExecutionProvider"]) for n in ("embed", "extract"))
        self.seconds = {"embed": 0., "extract": 0.}
        self.cache = WM / "cache" / hashlib.sha256((MODELS / "pixelseal-embed.fp16.onnx").read_bytes()).hexdigest()[:16]     # 换了模型文件，旧的缓存就不会再被用到

    def embed(self, y, bits):                           # 同一块、同一串位只算一次，结果留在 .local/wm/cache/：调强度、调接缝、出对比图时不用重算网络
        f = self.cache / (hashlib.sha1(np.ascontiguousarray(y, np.float32).tobytes() + bytes(bits)).hexdigest() + ".npy")
        if f.exists():
            return np.load(f)
        t = time.time()
        out = self.e.run(None, {"y": y[None, None].astype(np.float32), "msg": bits[None].astype(np.float32)})[0][0, 0]
        self.seconds["embed"] += time.time() - t
        f.parent.mkdir(parents=True, exist_ok=True)
        np.save(f, out)
        return out

    def extract(self, rgb):
        t = time.time()
        out = self.x.run(None, {"rgb": rgb[None].astype(np.float32)})[0][0]
        self.seconds["extract"] += time.time() - t
        return out


def residual_small(Y, code, P, embed, strength, sigma, taper):     # 和 ocam_ref.residual 一样，只是 JND 在缩小到 256 的块上算
    ramp = np.ones(256, np.float32)
    ramp[:taper] = .5 - .5 * np.cos(np.pi * (np.arange(taper) + .5) / taper)
    ramp[-taper:] = ramp[:taper][::-1]
    out = np.zeros(Y.shape, np.float32)
    for c, a, b in R.cells(*Y.shape):
        small = R.shrink(Y[a, b])
        q = embed(small / 255, code ^ P[:, c])
        q = (q - cv2.GaussianBlur(q, (0, 0), sigma)) * ramp[:, None] * ramp[None] * R.jnd(small)
        out[a, b] = cv2.resize(q, (b.stop - b.start, a.stop - a.start), interpolation=cv2.INTER_LINEAR)
    return out * strength


def base_residual(jpg, code, P, nets, a):               # 强度为 1 时的改动，传感器方向
    o, _ = R.meta(jpg)
    Y = R.upright(R.luma(jpg), o)
    f = R.residual if a.jnd == "full" else residual_small
    return R.sensor(f(Y, code, P, nets.embed, 1., a.sigma, a.taper), o)


def mark(jpg, base, strength):                          # 返回 (标准原图, 写了水印的图, 补丁的字节数)
    o, icc = R.meta(jpg)
    im = R.load(jpg, TMP)
    C0, Q = im.Y.astype(np.int32), im.qt[im.quant_tbl_no[0]].astype(np.int32)
    original = R.write_jpg(im, o, icc, TMP)
    E, step = R.coeff_delta(base * strength, C0, Q)
    im.Y = (C0 + E * step).astype(im.Y.dtype)
    return original, R.write_jpg(im, o, icc, TMP), len(R.pack_patch(E, step))


def rgb_of(jpg):                                        # 正立方向的 RGB
    return np.asarray(ImageOps.exif_transpose(Image.open(io.BytesIO(jpg))).convert("RGB"))


def psnr_y(a, b):
    ya, yb = (np.asarray(Image.open(io.BytesIO(x)).convert("YCbCr"))[..., 0].astype(np.float32) for x in (a, b))
    return float(10 * np.log10(65025 / max(float(np.mean((ya - yb) ** 2)), 1e-9)))


def save_jpeg(rgb, quality):
    f = io.BytesIO()
    Image.fromarray(rgb).save(f, "JPEG", quality=quality)
    return np.asarray(Image.open(io.BytesIO(f.getvalue())).convert("RGB"))


def overlay(rgb, nets, rng):                            # 别人用公开的 Pixel Seal 在整张图上再盖一层：整张缩到 256，强度 0.2，照原版的做法
    y = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    d = nets.e.run(None, {"y": (R.shrink(y) / 255)[None, None].astype(np.float32), "msg": rng.integers(0, 2, (1, 256)).astype(np.float32)})[0][0, 0]
    d = cv2.resize(d, (rgb.shape[1], rgb.shape[0]), interpolation=cv2.INTER_LINEAR) * R.jnd(y) * .2
    return np.clip(rgb.astype(np.float32) + d[..., None], 0, 255).round().astype(np.uint8)


def overlay_blocks(rgb, nets, rng, flip):               # 知道我们怎么分块的人：16 块各用公开的 Pixel Seal 盖一次。flip：先读出这一块现在的位，再写相反的
    y = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    d = np.zeros(y.shape, np.float32)
    for _, a, b in R.cells(*y.shape):
        bits = nets.extract(np.stack([R.shrink(rgb[a, b, c]) for c in range(3)]) / 255) <= 0 if flip else rng.integers(0, 2, 256)
        q = nets.e.run(None, {"y": (R.shrink(y[a, b]) / 255)[None, None].astype(np.float32), "msg": np.asarray(bits, np.float32)[None]})[0][0, 0]
        d[a, b] = cv2.resize(q, (b.stop - b.start, a.stop - a.start), interpolation=cv2.INTER_LINEAR)
    return np.clip(rgb.astype(np.float32) + (d * R.jnd(y) * .2)[..., None], 0, 255).round().astype(np.uint8)


def blockwise(a):                                       # 已知的局限，不算进过关条件：分块的办法是公开的，照着分块再盖一次，水印就读不出来了
    k, _, P, nets = setup(a)
    files, rows = photos(a)[:a.limit or 6], []
    for i, f in enumerate(files, 1):
        jpg = f.read_bytes()
        code = code_for(k, i)[1]
        original, marked, _ = mark(jpg, base_residual(jpg, code, P, nets, a), a.strength)
        full, rng, row = rgb_of(marked), np.random.default_rng(i), {"file": f.name}
        for name, flip in (("每块写随机的位", False), ("每块写相反的位", True)):
            img = save_jpeg(overlay_blocks(full, nets, rng, flip), 95)
            m = R.read_mark(img, k, nets.extract)
            v = R.vote([nets.extract(np.stack([R.shrink(img[y, x, c]) for c in range(3)]) / 255) for _, y, x in R.cells(*img.shape[:2])], P)
            g = cv2.cvtColor(full, cv2.COLOR_RGB2GRAY).astype(np.float64) - cv2.cvtColor(img, cv2.COLOR_RGB2GRAY)
            row[name] = {"read": bool(m) and m["no"] == i, "compare": R.same_photo(img, full, code, k, nets.extract) is True, "raw_errors": int(((v > 0) != code.astype(bool)).sum()), "psnr": float(10 * np.log10(65025 / np.mean(g ** 2)))}
        rows.append(row)
        print("%2d %-26s %s" % (i, f.name[:26], "；".join("%s：直接读%s，和原图比%s，纠错前错 %d 位，这一层 %.1f dB" % (n, "✓" if r["read"] else "✗", "✓" if r["compare"] else "✗", r["raw_errors"], r["psnr"]) for n, r in row.items() if n != "file")), flush=True)
    for n in ("每块写随机的位", "每块写相反的位"):
        print("%s：%d 张里直接读成功 %d，和原图比成功 %d" % (n, len(rows), sum(r[n]["read"] for r in rows), sum(r[n]["compare"] for r in rows)))
    (WM / "results").mkdir(parents=True, exist_ok=True)
    (WM / "results" / ("blockwise-%s.json" % a.tag)).write_text(json.dumps(rows, ensure_ascii=False, indent=1))


def attack(rgb, how, nets, rng):
    kind, side, quality = how
    if kind == "crop":                                  # 随便取一块，长宽各一半
        h, w = rgb.shape[:2]
        y0, x0 = int(rng.integers(0, h - h // 2 + 1)), int(rng.integers(0, w - w // 2 + 1))
        rgb = np.ascontiguousarray(rgb[y0:y0 + h // 2, x0:x0 + w // 2])
    if kind == "overlay":
        rgb = overlay(rgb, nets, rng)
    if side and max(rgb.shape[:2]) > side:
        f = side / max(rgb.shape[:2])
        rgb = np.asarray(Image.fromarray(rgb).resize((round(rgb.shape[1] * f), round(rgb.shape[0] * f)), Image.BICUBIC))
    return save_jpeg(rgb, quality)


def photos(a):
    files = sorted(p for p in Path(a.photos).iterdir() if p.suffix.lower() in (".jpg", ".jpeg"))[:a.limit or None]
    if not files:
        sys.exit("停：%s 里没有照片。先运行 uv run tools/wm_photos.py fetch，或者把手机照片放进 testdata/phone/ 再用 --photos 指过去。" % a.photos)
    return files


def setup(a):
    rk = R.FAKE_TEST_RECOVERY_KEY                       # 假的恢复密钥，只用于测试，见 ocam_ref.py
    k, other = R.derive(rk), R.derive(bytes(reversed(rk)))     # other：另一把假密钥，用来试“换一把恢复密钥读不出来”
    return k, other, R.pads(k), Nets()


def code_for(k, i):                                     # 每张照片写进去的内容不一样：编号是 i，时间往后挪 i 分钟
    ct = R.pack_mark(k, R.EPOCH + 30_000_000 + 60 * i, 48.8566, 2.3522, 1, i)
    return ct, R.ecc_encode(ct)


def calibrate(a):
    k, _, P, nets = setup(a)
    rows = []
    for i, f in enumerate(photos(a), 1):
        jpg = f.read_bytes()
        base = base_residual(jpg, code_for(k, i)[1], P, nets, a)
        im = R.load(jpg, TMP)
        C0, Q = im.Y.astype(np.int32), im.qt[im.quant_tbl_no[0]].astype(np.int32)
        H, W = C0.shape[0] * 8, C0.shape[1] * 8
        r = np.pad(base, ((0, max(0, H - base.shape[0])), (0, max(0, W - base.shape[1]))), mode="edge")[:H, :W]
        F = dctn(r.reshape(C0.shape[0], 8, C0.shape[1], 8).swapaxes(1, 2), axes=(2, 3), norm="ortho")
        step = Q * np.maximum(1, np.ceil(3 / Q))        # JPEG 的 DCT 是正交的，所以亮度的均方误差就是系数改动的均方
        rows.append([float(10 * np.log10(65025 / max(float(np.mean((np.rint(s * F / step) * step) ** 2)), 1e-9))) for s in GRID])
        print("%2d %-28s 强度 %.3f 时 %.1f dB" % (i, f.name[:28], GRID[len(GRID) // 2], rows[-1][len(GRID) // 2]), flush=True)
    mean = np.mean(rows, 0)
    j = int(np.argmax(mean < 48))                       # 平均 PSNR 随强度下降，在跨过 48 dB 的两格之间按对数插值
    if j == 0:
        sys.exit("停：试过的强度里，平均 PSNR 没有跨过 48 dB。")
    s = float(np.exp(np.interp(48, [mean[j], mean[j - 1]], [np.log(GRID[j]), np.log(GRID[j - 1])])))
    print("\n平均亮度 PSNR 等于 48 dB 的强度：%.4f（JND：%s，sigma %g，渐弱 %d）。照这个强度，最差的一张约 %.1f dB" % (s, a.jnd, a.sigma, a.taper, min(np.interp(np.log(s), np.log(GRID), r) for r in rows)))
    (WM / "results").mkdir(parents=True, exist_ok=True)
    (WM / "results" / ("calibrate-%s.json" % a.tag)).write_text(json.dumps({"strength": s, "jnd": a.jnd, "sigma": a.sigma, "taper": a.taper, "grid": GRID.tolist(), "psnr": rows}, indent=1))


def run(a):
    k, other, P, nets = setup(a)
    files, out = photos(a), {"strength": a.strength, "jnd": a.jnd, "sigma": a.sigma, "taper": a.taper, "photos": []}
    for i, f in enumerate(files, 1):
        jpg = f.read_bytes()
        ct, code = code_for(k, i)
        rng, before = np.random.default_rng(i), dict(nets.seconds)
        base = base_residual(jpg, code, P, nets, a)
        original, marked, patch = mark(jpg, base, a.strength)
        full = rgb_of(marked)
        row = {"file": f.name, "size": list(full.shape[1::-1]), "psnr": psnr_y(original, marked), "patch_mb": patch / 1e6, "cases": {}, "embed_s": nets.seconds["embed"] - before["embed"]}
        for name, how, read, _ in CASES:
            img = attack(full, how, nets, rng) if how else full
            if read == "direct":                        # 和 ocam_ref.read_mark 一样的三步，多记一个数：纠错之前 256 位里错了几位，越少说明余量越大
                L = [nets.extract(np.stack([R.shrink(img[y, x, c]) for c in range(3)]) / 255) for _, y, x in R.cells(*img.shape[:2])]
                v = R.vote(L, P)
                ct2 = R.ecc_decode(v)
                m = ct2 and R.unpack_mark(k, ct2)
                ok = bool(m) and m["no"] == i
                row.setdefault("raw_errors", {})[name] = int(((v > 0) != code.astype(bool)).sum())
            elif read == "compare":
                ok = R.same_photo(img, full, code, k, nets.extract) is True
            else:
                ok = not R.read_mark(full, other, nets.extract)         # 成功 = 读不出来
            row["cases"][name] = bool(ok)
        # F3-3：没有密钥的人照公开的办法直接读（整张图缩到 256），和我们写进去的 256 位比
        whole = nets.extract(np.stack([R.shrink(full[..., c]) for c in range(3)]) / 255) > 0
        blocks = sum(nets.extract(np.stack([R.shrink(full[y, x, c]) for c in range(3)]) / 255) for _, y, x in R.cells(*full.shape[:2])) > 0     # 16 块直接加起来，不用密码本翻回来
        row["naive_whole"], row["naive_blocks"] = float((whole == code.astype(bool)).mean()), float((blocks == code.astype(bool)).mean())
        row["extract_s_per_read"] = (nets.seconds["extract"] - before["extract"]) / (len(CASES) + 1.06)
        out["photos"].append(row)
        print("%2d %-26s %5.1f dB  %s  瞎读 %.2f/%.2f  补丁 %.2f MB" % (i, f.name[:26], row["psnr"], "".join("✓" if row["cases"][c[0]] else "✗" for c in CASES), row["naive_whole"], row["naive_blocks"], row["patch_mb"]), flush=True)
    n, rows = len(files), out["photos"]
    ps = [r["psnr"] for r in rows]
    print("\n%d 张，强度 %.4f，JND %s。亮度 PSNR 平均 %.2f dB，最差 %.2f dB。16 块写入平均 %.1f 秒，读取平均 %.1f 秒。" % (n, a.strength, a.jnd, np.mean(ps), min(ps), np.mean([r["embed_s"] for r in rows]), np.mean([r["extract_s_per_read"] for r in rows])))
    fail = []
    for name, _, _, need in CASES:
        got, want = sum(r["cases"][name] for r in rows), (n if need == 0 else int(np.ceil(need * n / 30)))
        good = got == n if need == 0 else got >= want
        fail += [] if good else [name]
        print("  %s %-28s %2d / %d（要求%s %d）" % ("通过" if good else "没过", name, got, n, "正好" if need == 0 else "至少", want))
    nw, nb = np.mean([r["naive_whole"] for r in rows]), np.mean([r["naive_blocks"] for r in rows])
    for name in [c[0] for c in CASES if c[2] == "direct"]:
        e = [r["raw_errors"][name] for r in rows]
        print("     纠错之前错的位数（256 位里）%-22s 平均 %.1f，最多 %d" % (name, np.mean(e), max(e)))
    print("  %s 没有密钥直接读，按位准确率：整张图 %.3f，16 块相加 %.3f（要求 0.45 到 0.55）" % ("通过" if .45 <= nw <= .55 and .45 <= nb <= .55 else "没过", nw, nb))
    print("  %s 最差一张的 PSNR %.2f dB（要求不低于 45）" % ("通过" if min(ps) >= 45 else "没过", min(ps)))
    out["summary"] = {"n": n, "psnr_mean": float(np.mean(ps)), "psnr_min": float(min(ps)), "naive_whole": float(nw), "naive_blocks": float(nb), "failed": fail,
                      "cases": {c[0]: sum(r["cases"][c[0]] for r in rows) for c in CASES}}
    (WM / "results").mkdir(parents=True, exist_ok=True)
    (WM / "results" / ("run-%s.json" % a.tag)).write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
    sys.exit(1 if fail or min(ps) < 45 or not (.45 <= nw <= .55 and .45 <= nb <= .55) else 0)


def compare(a):                                         # F3-4：每张照片出一张对比图，上面一排是原图，下面一排是写了水印的，都是不缩放的局部
    k, _, P, nets = setup(a)
    files, out = photos(a), WM / "compare"
    out.mkdir(parents=True, exist_ok=True)
    for i in [int(x) for x in a.pick.split(",")]:
        jpg = files[i - 1].read_bytes()
        original, marked, _ = mark(jpg, base_residual(jpg, code_for(k, i)[1], P, nets, a), a.strength)
        A, B = rgb_of(original), rgb_of(marked)
        (out / ("%02d-原图.jpg" % i)).write_bytes(original)
        (out / ("%02d-有水印.jpg" % i)).write_bytes(marked)
        h, w = A.shape[:2]
        gray = cv2.cvtColor(A, cv2.COLOR_RGB2GRAY).astype(np.float32)
        busy = cv2.blur(np.abs(cv2.Laplacian(gray, cv2.CV_32F)), (700, 700))[350:h - 350:50, 350:w - 350:50]     # 每个 700x700 窗口里纹理有多少
        spots = [np.unravel_index(f(busy), busy.shape) for f in (np.argmin, lambda b: np.abs(b - np.median(b)).argmin(), np.argmax)]   # 最平的、中等的、纹理最多的三处
        tiles = [[img[y * 50:y * 50 + 700, x * 50:x * 50 + 700] for y, x in spots] for img in (A, B)]
        sheet = np.full((2 * 700 + 30, 3 * 700 + 20, 3), 255, np.uint8)
        for r in range(2):
            for c in range(3):
                sheet[r * 730:r * 730 + 700, c * 710:c * 710 + 700] = tiles[r][c]
        Image.fromarray(sheet).save(out / ("%02d-对比.png" % i))
        d = np.abs(cv2.cvtColor(A, cv2.COLOR_RGB2GRAY).astype(np.float32) - cv2.cvtColor(B, cv2.COLOR_RGB2GRAY))      # 自己检查用：改动的大小放大 40 倍，看得出块的边界和改动集中在哪
        d = cv2.resize(cv2.blur(d, (9, 9)), (1600, 1600 * h // w), interpolation=cv2.INTER_AREA)
        Image.fromarray(np.clip(d * 40, 0, 255).astype(np.uint8)).save(out / ("%02d-改动放大.png" % i))
        print("%02d %s：PSNR %.1f dB，对比图 .local/wm/compare/%02d-对比.png（上排原图，下排有水印；左起：最平的地方、一般的地方、纹理最多的地方）" % (i, files[i - 1].name, psnr_y(original, marked), i), flush=True)


if __name__ == "__main__":
    ap = argparse.ArgumentParser(usage=__doc__)
    ap.add_argument("cmd", choices=["calibrate", "run", "compare", "blockwise"])
    ap.add_argument("--pick", default="1,2,3,4,5")
    ap.add_argument("--photos", default=str(WM / "photos"))
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--strength", type=float, default=R.STRENGTH)
    ap.add_argument("--jnd", choices=["full", "small"], default="full")
    ap.add_argument("--sigma", type=float, default=13)
    ap.add_argument("--taper", type=int, default=10)
    ap.add_argument("--tag", default="default")
    a = ap.parse_args()
    {"calibrate": calibrate, "run": run, "compare": compare, "blockwise": blockwise}[a.cmd](a)
