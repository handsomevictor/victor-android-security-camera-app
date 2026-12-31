# /// script
# requires-python = "==3.13.*"
# dependencies = ["numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0", "cryptography==51.0.1", "onnxruntime==1.32.0"]
# ///
"""给 Kotlin/C++ 对答案用的样张：参考代码（ocam_ref.py）处理一遍，结果存进 testdata/golden/。

  uv run tools/golden.py make     重新生成全部样张（要先有 .local/models/ 里的模型）
  uv run tools/golden.py check    手机端写的成品，用参考代码还原和读水印：uv run tools/golden.py check 文件夹

样张都是程序画的，没有真照片。密钥是假的（字节 0 到 15，见 ocam_ref.FAKE_TEST_RECOVERY_KEY），只用于测试。
锁盒每次生成都换盐，所以重新生成以后 *.final.jpg 的字节会变；*.jpg 和 golden.json 里的哈希不变。
"""
import hashlib
import io
import json
import lzma
import pathlib
import sys
import tempfile

import numpy as np
from PIL import Image

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import ocam_ref as R  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT, MODELS = ROOT / "testdata" / "golden", ROOT / ".local" / "models"
K = R.derive(R.FAKE_TEST_RECOVERY_KEY)                  # 假的恢复密钥，只用于测试
MARK = dict(t=R.EPOCH + 30_000_000, lat=48.8566, lon=2.3522, key_id=1, no=12345)
FIELDS = {"name": '"测试"', "note": '"golden \\" \\n 样张"'}
STRONG = 1.0                                            # 假网络的样张用大一点的强度：改到的系数多，对答案才严
sha = lambda b: hashlib.sha256(b).hexdigest()


def golden_embed(y, m):                                 # 假网络：只用整数算，Kotlin 那边能算出一模一样的数（见 Golden.kt）
    s = sum((i + 1) * int(b) for i, b in enumerate(m)) % 65521
    r, c = np.mgrid[0:256, 0:256].astype(np.int64)
    v = ((r * 31 + c * 17 + s) * 2654435761 % 2**32) >> 24
    return ((v.astype(np.float32) - 127.5) / 64).astype(np.float32)


def photo(seed, h, w, o, sub=2, gray=False, icc=False, quality=90, **save):       # 和 test_ref.photo 一样的画法
    g = np.random.default_rng(seed)
    small = g.uniform(0, 255, (max(2, h // 24), max(2, w // 24), 3)).astype(np.uint8)
    im = Image.fromarray(small).resize((w, h), Image.BICUBIC)
    im = Image.fromarray(np.clip(np.asarray(im, np.float32) + g.normal(0, 6, (h, w, 3)), 0, 255).astype(np.uint8))
    im = im.convert("L") if gray else im
    e = im.getexif()
    e[274], e[271] = o, "TestCam"
    b = io.BytesIO()
    im.save(b, "JPEG", quality=quality, exif=e, **({} if gray else {"subsampling": sub}), **({"icc_profile": g.bytes(70000)} if icc else {}), **save)
    return b.getvalue()


def padded(jpg, n=3): return jpg[:2] + b"".join((b"\xff" * n + s) if m != 0xDA else s for m, s in R.segments(jpg))


def samples():                                          # 名字 -> JPEG。宽高故意不是 8 和 16 的倍数
    d = {"o%d" % o: photo(o, 131, 205, o) for o in range(1, 9)}
    d["s444"], d["s422"], d["s420"] = (photo(20 + s, 150, 118, 1, sub=s) for s in (0, 1, 2))
    d["gray"] = photo(30, 141, 99, 3, gray=True)
    d["icc"] = photo(31, 120, 160, 8, icc=True)
    d["progressive"] = photo(32, 133, 190, 6, progressive=True)
    d["restart"] = photo(33, 96, 144, 1, restart_marker_blocks=5)
    d["zeros"] = photo(34, 111, 222, 6) + bytes(4096)   # 有的手机在文件末尾补 0
    d["fill"] = padded(photo(35, 100, 100, 5))          # 标记前面垫了 FF
    d["q100"] = photo(36, 90, 170, 2, sub=0, quality=100)       # 量化表全是 1 和 2：步长要放大
    d["q30"] = photo(37, 170, 90, 7, quality=30)
    d["tiny"] = photo(38, 17, 23, 4)
    return d


def body_of(final):                                     # 成品里的补丁正文（解压以后），和它的头
    patch = R.unseal(K, R.get_segments(final))[1]
    return patch[:72], lzma.decompress(patch[72:])


def describe(jpg, final, original, tmp):
    o, icc = R.meta(jpg)
    y = R.upright(R.luma(jpg), o)
    head, body = body_of(final)
    cell = next(R.cells(*y.shape))
    return {"orientation": o, "icc_bytes": len(icc), "width": int(y.shape[1]), "height": int(y.shape[0]), "original_sha256": sha(original), "luma_sha256": sha(y.tobytes()),
            "cell0_sha256": sha((R.shrink(y[cell[1], cell[2]]) / 255).astype("<f4").tobytes()), "patch_head": head.hex(), "body_sha256": sha(body), "body_nonzero": int(np.count_nonzero(np.frombuffer(body, np.uint8)))}


def real_nets():
    import onnxruntime as ort
    o = ort.SessionOptions()
    o.intra_op_num_threads = 4
    e, x = (ort.InferenceSession(str(MODELS / ("pixelseal-%s.fp16.onnx" % n)), o, providers=["CPUExecutionProvider"]) for n in ("embed", "extract"))
    return (lambda y, m: e.run(None, {"y": y[None, None].astype(np.float32), "msg": m[None].astype(np.float32)})[0][0, 0],
            lambda rgb: x.run(None, {"rgb": rgb[None].astype(np.float32)})[0][0])


def make():
    import PIL, scipy, jpeglib, cv2
    OUT.mkdir(parents=True, exist_ok=True)
    for f in OUT.glob("*"):
        f.unlink()
    ct = R.pack_mark(K, **{"t": MARK["t"], "lat": MARK["lat"], "lon": MARK["lon"], "key_id": MARK["key_id"], "no": MARK["no"]})
    doc = {"说明": "tools/golden.py make 生成的。密钥是假的（字节 0 到 15），只用于测试。", "mark": MARK, "encrypted": ct.hex(), "fields": FIELDS, "strong": STRONG, "strength": R.STRENGTH,
           "versions": {"pillow": PIL.__version__, "scipy": scipy.__version__, "jpeglib": jpeglib.__version__, "opencv": cv2.__version__, "numpy": np.__version__}, "files": {}, "real": {}}
    with tempfile.TemporaryDirectory(dir=ROOT / ".local" / "tmp") as t:
        tmp = t + "/a.jpg"
        for name, jpg in samples().items():
            final, _, original = R.protect(jpg, K, ct, FIELDS, golden_embed, tmp, STRONG)
            back, _, same = R.restore(final, K, tmp)
            assert same and back == original
            (OUT / (name + ".jpg")).write_bytes(jpg)
            (OUT / (name + ".final.jpg")).write_bytes(final)
            doc["files"][name] = describe(jpg, final, original, tmp)
        embed, extract = real_nets()                    # 真网络：一张大一点的，方向 6
        jpg = photo(50, 600, 800, 6)
        final, _, original = R.protect(jpg, K, ct, FIELDS, embed, tmp)
        got = R.read_mark(R.upright(np.asarray(Image.open(io.BytesIO(final)).convert("RGB")), 6), K, extract)
        assert got and got["no"] == MARK["no"], got
        (OUT / "real.jpg").write_bytes(jpg)
        (OUT / "real.final.jpg").write_bytes(final)
        doc["real"] = describe(jpg, final, original, tmp)
    (OUT / "golden.json").write_text(json.dumps(doc, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    print("写好了 %d 张样张，共 %.1f MB" % (len(doc["files"]) + 1, sum(f.stat().st_size for f in OUT.glob("*")) / 1e6))


def check(folder):                                      # 手机端写的成品：参考代码要能还原、能读
    embed, extract = real_nets()
    doc = json.loads((OUT / "golden.json").read_text(encoding="utf-8"))
    files = sorted(pathlib.Path(folder).glob("*.final.jpg"))
    assert files, "文件夹里没有 *.final.jpg"
    with tempfile.TemporaryDirectory(dir=ROOT / ".local" / "tmp") as t:
        for f in files:
            name = f.name[:-len(".final.jpg")]
            want = doc["real"] if name == "real" else doc["files"][name]
            final = f.read_bytes()
            back, box, same = R.restore(final, K, t + "/a.jpg")
            assert same and sha(back) == want["original_sha256"], name + "：还原出来的和参考代码的不一样"
            assert box["name"][1] == FIELDS["name"], name + "：锁盒的内容不对"
            line = "%s：还原 SHA-256 一致" % name
            if name == "real":
                got = R.read_mark(R.upright(np.asarray(Image.open(io.BytesIO(final)).convert("RGB")), want["orientation"]), K, extract)
                assert got and (got["no"], got["key_id"], got["t"]) == (MARK["no"], MARK["key_id"], MARK["t"]), "real：水印读不出来"
                _, body = body_of(final)
                ref = body_of((OUT / "real.final.jpg").read_bytes())[1]
                mine, theirs = np.frombuffer(body, np.int8).astype(int), np.frombuffer(ref, np.int8).astype(int)
                same_share = float(np.mean(mine == theirs))
                touched = (mine != 0) | (theirs != 0)       # 两边至少有一边改过的：只看它们，口径更严
                touched_share, far = float(np.mean(mine[touched] == theirs[touched])), int(np.abs(mine - theirs).max())
                assert same_share >= .99, "real：系数改动只有 %.2f%% 相同" % (same_share * 100)
                assert far <= 1 and touched_share >= .85, "real：改过的系数里只有 %.2f%% 相同，最多差 %d" % (touched_share * 100, far)
                line += "；水印读得出；系数改动 %.3f%% 相同；只看改过的 %d 个是 %.2f%%，最多差 %d" % (same_share * 100, int(touched.sum()), touched_share * 100, far)
            print(line)
    print("参考代码能读手机端写的 %d 张" % len(files))
    crops = pathlib.Path(folder) / "locate.json"
    if crops.exists():                                  # 裁剪定位（A6）：手机端认出来的，参考代码也要认出来，位置也要一样
        import cv2
        d = json.loads(crops.read_text(encoding="utf-8"))
        rgb = lambda name: np.asarray(Image.open(pathlib.Path(folder) / name).convert("RGB"))
        gray = lambda a: cv2.cvtColor(a, cv2.COLOR_RGB2GRAY)
        full, code = rgb(d["full"]), R.ecc_encode(bytes.fromhex(doc["encrypted"]))
        far = 0.
        for c in d["crops"]:
            q = rgb(c["file"])
            assert R.same_photo(q, full, code, K, extract) is True, c["file"] + "：参考代码没认出来"
            H = R.locate(gray(q), gray(full))
            pts = np.array([[0, 0, 1], [q.shape[1], 0, 1], [0, q.shape[0], 1], [q.shape[1], q.shape[0], 1], [q.shape[1] / 2, q.shape[0] / 2, 1]], float).T
            mine, theirs = H @ pts, np.array(c["h"], float).reshape(3, 3) @ pts
            far = max(far, float(np.abs(mine[:2] / mine[2] - theirs[:2] / theirs[2]).max()))
        cell = full.shape[1] / 4
        assert far < .002 * cell, "裁剪定位：手机端和参考代码找到的位置差了 %.2f 个点" % far
        assert R.same_photo(rgb(d["unmarked"]), full, code, K, extract) is False, "没有水印的图被认成了同一张"
        assert R.same_photo(rgb(d["other"]), full, code, K, extract) is not True, "别的照片被认成了同一张"
        print("裁剪定位：%d 张裁剪图，参考代码都认得出；两边找到的位置最多差 %.2f 个点（一块宽 %d）；没有水印的、别的照片都没认错" % (len(d["crops"]), far, cell))


if __name__ == "__main__":
    if sys.argv[1:2] == ["make"]:
        make()
    elif sys.argv[1:2] == ["check"] and len(sys.argv) == 3:
        check(sys.argv[2])
    else:
        sys.exit(__doc__)
