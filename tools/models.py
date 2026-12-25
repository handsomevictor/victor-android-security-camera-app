#!/usr/bin/env python3
"""下载隐形水印的两个模型文件，放进 .local/models/。地址、大小和 SHA-256 写在 tools/models.json，对不上就停。

  python3 tools/models.py fetch     缺的下载，已有的核对
  python3 tools/models.py check     只核对，不下载

模型是 Pixel Seal（MIT 许可）导出的半精度 ONNX，怎么导出的见 tools/wm_export.py。
tools/models.json 还没有的时候（模型还没传到发布页），fetch 什么都不做。只用标准库，兼容 Python 3.9。
"""
import hashlib
import json
import os
import re
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LIST, OUT = ROOT / "tools/models.json", ROOT / ".local/models"
NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,80}$")    # 文件名里不许有斜杠，不许以点开头：只能落在 .local/models/ 里面


def sha(f):
    h = hashlib.sha256()
    with open(f, "rb") as s:
        for part in iter(lambda: s.read(1 << 20), b""):
            h.update(part)
    return h.hexdigest()


def good(f, m):
    return f.is_file() and f.stat().st_size == m["bytes"] and sha(f) == m["sha256"]


def download(m, f):                                     # 先写到旁边的 .part，核对过了才改成正式的名字；对不上就删掉
    part = f.with_name(f.name + ".part")
    h, n = hashlib.sha256(), 0
    try:
        with urllib.request.urlopen(urllib.request.Request(m["url"], headers={"User-Agent": "ocam-models/1"}), timeout=120) as r, open(part, "wb") as o:
            for chunk in iter(lambda: r.read(1 << 20), b""):
                n += len(chunk)
                if n > m["bytes"]:
                    break
                h.update(chunk)
                o.write(chunk)
        if n != m["bytes"] or h.hexdigest() != m["sha256"]:
            sys.exit("%s 下载下来的内容和 tools/models.json 对不上（大小 %d，应该是 %d），已经删掉。不要用它" % (m["file"], n, m["bytes"]))
        os.replace(part, f)
    finally:
        if part.exists():
            part.unlink()


def run(cmd, list_file=LIST, out=OUT):
    if not Path(list_file).exists():
        print("还没有 %s：模型还没传到发布页，跳过" % Path(list_file).name)
        return 0
    models = json.loads(Path(list_file).read_text(encoding="utf-8"))["models"]
    for m in models:
        if not NAME.match(m["file"]) or not re.fullmatch(r"[0-9a-f]{64}", m["sha256"]) or not isinstance(m["bytes"], int):
            sys.exit("tools/models.json 里这一条写得不对：%s" % json.dumps(m, ensure_ascii=False)[:200])
    Path(out).mkdir(parents=True, exist_ok=True)
    for m in models:
        f = Path(out) / m["file"]
        if good(f, m):
            print("对得上  %s" % m["file"])
        elif cmd == "check":
            sys.exit("%s %s。运行 python3 tools/models.py fetch" % (m["file"], "和 tools/models.json 对不上" if f.exists() else "还没下载"))
        else:
            download(m, f)
            print("下载好  %s（%.1f MB）" % (m["file"], m["bytes"] / 1e6))
    return len(models)


if __name__ == "__main__":
    if len(sys.argv) != 2 or sys.argv[1] not in ("fetch", "check"):
        sys.exit(__doc__)
    run(sys.argv[1])
