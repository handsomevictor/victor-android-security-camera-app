#!/usr/bin/env python3
"""CC 每次启动时跑一遍：换上本项目自己的环境，收回过期的手机许可，把待办提醒给 CC。兼容 Python 3.9。"""
import os
import shlex
import sys
import time
from pathlib import Path

ROOT = Path(os.environ.get("CLAUDE_PROJECT_DIR") or Path(__file__).resolve().parents[2])
sys.path.insert(0, str(ROOT / "tools"))
import ocam_env  # noqa: E402

out = os.environ.get("CLAUDE_ENV_FILE")
if out:
    with open(out, "a", encoding="utf-8") as f:
        f.writelines("export %s=%s\n" % (k, shlex.quote(v)) for k, v in ocam_env.ENV.items())

grant = ROOT / ".local/phone-ok"
left = 0
if grant.exists():
    try:
        left = int((float(grant.read_text().split()[0]) - time.time()) / 60)
    except (ValueError, IndexError):
        left = 0
    if left <= 0:
        grant.unlink()
print("红线在 CLAUDE.md 最上面，先读。手机：" + ("作者同意用到 %d 分钟以后。" % left if left > 0 else "没有许可，不能碰。"))
todo = ROOT / "TODO.md"
if todo.exists():
    rows = [x.strip()[6:] for x in todo.read_text(encoding="utf-8").splitlines() if x.startswith("- [ ] ")]
    if rows:
        print("作者还没做的事（TODO.md）。每次最后的总结里，提醒他到时候该做的那几件：")
        print("\n".join("- " + r for r in rows))
