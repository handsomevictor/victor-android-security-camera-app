# /// script
# requires-python = "==3.13.*"
# dependencies = ["torch", "numpy", "einops", "timm", "omegaconf", "onnx", "onnxscript", "onnxruntime", "onnxconverter-common"]
# ///
"""第 1 步：把 Pixel Seal 导出成两个 ONNX 文件（写入、读取），再转成半精度，并和 PyTorch 对结果。

  uv run tools/wm_export.py fetch     下载 Pixel Seal 的代码和模型到 .local/（约 1.2 GB），核对 SHA-256
  uv run tools/wm_export.py           导出、转半精度、对结果，写到 .local/models/

来源和版本固定在下面。代码和模型都是 MIT 许可（Meta Platforms, Inc.）。模型文件不进 Git。
只用 CPU，4 线程。
"""
import copy
import hashlib
import importlib
import json
import subprocess
import sys
import types
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC, MODELS = ROOT / ".local/wm/videoseal", ROOT / ".local/models"
REPO, COMMIT = "https://github.com/facebookresearch/videoseal", "f12875a"
CKPT_URL = "https://dl.fbaipublicfiles.com/videoseal/pixelseal/checkpoint.pth"
CKPT_SHA = "0c5665cff20eb6ce1b5aaa7d91c19dafb418bfee32d02dd3344e4ed60d9d75bd"       # 2026-12-25 下载时算的
CKPT = MODELS / "pixelseal-checkpoint.pth"
NAMES = {"embed": "pixelseal-embed", "extract": "pixelseal-extract"}


def die(msg):
    sys.exit("停：" + msg)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def fetch():
    if not SRC.is_dir():
        SRC.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(["git", "clone", "-q", REPO, str(SRC)], check=True)
    subprocess.run(["git", "-C", str(SRC), "checkout", "-q", COMMIT], check=True)
    MODELS.mkdir(parents=True, exist_ok=True)
    if not CKPT.exists():
        print("下载模型，约 1.2 GB……", flush=True)
        urllib.request.urlretrieve(CKPT_URL, CKPT)
    if sha256(CKPT) != CKPT_SHA:
        die("模型文件的 SHA-256 对不上，不用它。删掉 %s 再下载一次；还对不上就告诉作者。" % CKPT.relative_to(ROOT))
    print("代码在提交 %s，模型的 SHA-256 对得上" % COMMIT)


def load():                                             # 只装需要的两个网络。不走 videoseal 自己的入口：它会顺带要一大串用不上的包
    import torch
    from omegaconf import OmegaConf
    if not SRC.is_dir() or not CKPT.exists():
        die("先运行 uv run tools/wm_export.py fetch")
    if sha256(CKPT) != CKPT_SHA:
        die("模型文件的 SHA-256 对不上。")
    for name in ("videoseal", "videoseal.models", "videoseal.modules"):         # 空壳包：跳过它们的 __init__
        m = types.ModuleType(name)
        m.__path__ = [str(SRC / name.replace(".", "/"))]
        sys.modules[name] = m
    cfg = OmegaConf.load(SRC / "videoseal/cards/pixelseal.yaml")
    a = cfg.args
    embedder = importlib.import_module("videoseal.models.embedder").build_embedder(cfg.embedder.model, cfg.embedder.params, a.nbits, a.hidden_size_multiplier)
    extractor = importlib.import_module("videoseal.models.extractor").build_extractor(cfg.extractor.model, cfg.extractor.params, a.img_size_proc, a.nbits)
    state = torch.load(CKPT, map_location="cpu", weights_only=True)["model"]   # weights_only：只读数字，不执行文件里的代码
    for net, prefix in ((embedder, "embedder."), (extractor, "detector.")):
        net.load_state_dict({k[len(prefix):]: v for k, v in state.items() if k.startswith(prefix)}, strict=True)   # 少一个、多一个权重都报错
        net.eval()
    return embedder, extractor, float(a.scaling_w)


def wrappers(embedder, extractor):
    import torch

    class Embed(torch.nn.Module):                       # y：1x1x256x256 的亮度，0 到 1；msg：1x256，每个是 0 或 1。输出：网络的原始输出，-1 到 1
        def __init__(self):
            super().__init__()
            self.net = embedder

        def forward(self, y, msg):
            return self.net(y, msg.round().long())     # 先变成整数：位只用来查表，这样转半精度时不会碰到它

    class Extract(torch.nn.Module):                     # rgb：1x3x256x256，0 到 1。输出：256 个数，正数表示 1。第 0 个（有没有水印）去掉了
        def __init__(self):
            super().__init__()
            self.net = extractor

        def forward(self, rgb):
            return self.net(rgb)[:, 1:]

    return Embed().eval(), Extract().eval()


def sample(seed):                                       # 一张像照片的测试图：几层不同粗细的噪声叠起来，有亮有暗有纹理
    import numpy as np
    import torch
    g = torch.Generator().manual_seed(seed)
    img = sum(torch.nn.functional.interpolate(torch.rand(1, 3, s, s, generator=g), size=(256, 256), mode="bicubic", align_corners=False) * w for s, w in ((4, .5), (16, .25), (64, .15), (256, .1)))
    img = img.clamp(0, 1)
    msg = torch.randint(0, 2, (1, 256), generator=g).float()
    y = (img * torch.tensor([.299, .587, .114]).view(1, 3, 1, 1)).sum(1, keepdim=True)
    return img, y, msg, np


def main():
    import numpy as np
    import onnx
    import onnxruntime as ort
    import torch
    from onnxconverter_common import float16
    torch.set_num_threads(4)
    embedder, extractor, scaling_w = load()
    embed, extract = wrappers(embedder, extractor)
    img, y, msg, _ = sample(0)
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    out = {}
    for key, net, args, names in (("embed", embed, (y, msg), (["y", "msg"], ["delta"])), ("extract", extract, (img,), (["rgb"], ["logits"]))):
        f32, f16 = MODELS / (NAMES[key] + ".fp32.onnx"), MODELS / (NAMES[key] + ".fp16.onnx")
        with torch.no_grad():
            torch.onnx.export(net, args, str(f32), input_names=names[0], output_names=names[1], opset_version=18, dynamo=False)
        onnx.checker.check_model(str(f32))
        onnx.save(float16.convert_float_to_float16(onnx.load(str(f32)), keep_io_types=True), str(f16))     # 输入输出还是普通的 float32，里面算的时候用半精度
        # 标准答案用双精度的 PyTorch 算。单精度的 PyTorch 自己就有约 0.00015 的舍入误差，拿它当标准反而不准。
        exact, out[key] = copy.deepcopy(net).double(), {}
        for tag, path in (("fp32", f32), ("fp16", f16)):
            sess, worst, torch32 = ort.InferenceSession(str(path), opts, providers=["CPUExecutionProvider"]), 0., 0.
            for seed in range(8):
                img, y, msg, _ = sample(seed)
                feed = {"y": y.numpy(), "msg": msg.numpy()} if key == "embed" else {"rgb": img.numpy()}
                with torch.no_grad():
                    want = (exact(y.double(), msg.double()) if key == "embed" else exact(img.double())).numpy()
                    single = (net(y, msg) if key == "embed" else net(img)).numpy()
                scale = 1 if key == "embed" else max(1., float(np.abs(want).max()))        # 读取网络的输出没有上限，按最大的那个数算相对误差
                worst = max(worst, float(np.abs(sess.run(None, feed)[0] - want).max() / scale))
                torch32 = max(torch32, float(np.abs(single - want).max() / scale))
            out[key][tag] = {"file": path.name, "bytes": path.stat().st_size, "sha256": sha256(path), "max_error": worst, "torch_float32_max_error": torch32}
            print("%-8s %s  %6.1f MB  和双精度 PyTorch 最大相差 %.2e（单精度 PyTorch 自己相差 %.2e）" % (key, tag, path.stat().st_size / 1e6, worst, torch32), flush=True)

    # 整条链路走一遍：照原版的做法写进去（网络输出 × JND × scaling_w），再读出来。单精度和半精度各走一遍。
    heat = importlib.import_module("videoseal.modules.jnd").JND(in_channels=1, out_channels=1)
    for tag in ("fp32", "fp16"):
        es, xs = (ort.InferenceSession(str(MODELS / (NAMES[k] + ".%s.onnx" % tag)), opts, providers=["CPUExecutionProvider"]) for k in ("embed", "extract"))
        right = total = 0
        blind = []
        for seed in range(8):
            img, y, msg, _ = sample(100 + seed)
            delta = es.run(None, {"y": y.numpy(), "msg": msg.numpy()})[0]
            with torch.no_grad():
                marked = (img + heat.heatmaps(img) * scaling_w * torch.from_numpy(delta)).clamp(0, 1).numpy().astype(np.float32)
            right += int(((xs.run(None, {"rgb": marked})[0] > 0) == (msg.numpy() > .5)).sum())
            total += 256
            blind.append(float(((xs.run(None, {"rgb": img.numpy()})[0] > 0) == (msg.numpy() > .5)).mean()))
        out["roundtrip_bit_accuracy_" + tag] = right / total
        psnr = 10 * np.log10(1 / float(np.mean((marked - img.numpy()) ** 2)))
        print("%s：写进去再读出来，按位准确率 %.4f，最后一张的 PSNR %.1f dB（没写水印的图读出来是 %.2f，接近 0.5 才对）" % (tag, right / total, psnr, sum(blind) / len(blind)), flush=True)
    out["source"] = {"repo": REPO, "commit": COMMIT, "checkpoint": CKPT_URL, "checkpoint_sha256": CKPT_SHA, "license": "MIT, Copyright (c) Meta Platforms, Inc. and affiliates", "scaling_w": scaling_w}
    (MODELS / "export.json").write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    bad = [k for k in ("embed", "extract") if out[k]["fp32"]["max_error"] >= 1e-4]
    if bad or min(out["roundtrip_bit_accuracy_fp32"], out["roundtrip_bit_accuracy_fp16"]) < .99:
        die("没过关：%s" % ("、".join(bad) + " 的 ONNX 和双精度 PyTorch 相差超过 0.0001" if bad else "写进去读不出来"))
    print("过关。结果记在 .local/models/export.json")


if __name__ == "__main__":
    fetch() if sys.argv[1:] == ["fetch"] else main() if not sys.argv[1:] else sys.exit(__doc__)
