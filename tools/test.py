#!/usr/bin/env python3
"""测试分两档：小改只跑相关的，第一版和大改跑全套。通过以后才推得上去（gate.py 会查）。

  uv run tools/test.py          只跑和这次改动有关的，要快
  uv run tools/test.py full     全套。平时交给 GitHub 在 PR 里跑，不占这台电脑
  uv run tools/test.py list     只看会跑哪些，不真的跑

要跑什么写在 tools/tests.json。结果记在 .local/tests/，日志在 .local/tests/logs/。
"""
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocam_env import LOCAL, ROOT, die, ours  # noqa: E402

DOCS = re.compile(r"^(docs/|design/)|\.md$")


def git(*a, env=None):
    r = subprocess.run(["git", "-C", str(ROOT), "-c", "core.quotepath=off", *a], capture_output=True, text=True, env=env)
    return r.stdout.strip() if r.returncode == 0 else ""


def tree():                                             # 现在这一刻所有文件的指纹，包括还没提交的；提交以后不会变
    with tempfile.TemporaryDirectory(dir=LOCAL / "tmp" if (LOCAL / "tmp").is_dir() else None) as t:      # 放在本文件夹里；没有 .local 时（GitHub 上）用系统的
        env = {**os.environ, "GIT_INDEX_FILE": t + "/index"}
        git("read-tree", "HEAD", env=env)
        git("add", "-A", env=env)
        return git("write-tree", env=env)


def changed():                                          # 从最近一次测过的提交算起；没测过就从 main 算起
    old = git("merge-base", "HEAD", "refs/remotes/origin/main") or git("rev-list", "--max-parents=0", "HEAD").split("\n")[0]
    for row in git("log", "--first-parent", "-50", "--format=%H %T").split("\n"):
        if row and (LOCAL / "tests" / row.split()[1]).exists():
            old = row.split()[0]
            break
    names = set(git("diff", "--name-only", old).split("\n")) | set(git("ls-files", "--others", "--exclude-standard").split("\n"))
    return sorted(n for n in names if n)


def choose(full):
    suites = json.loads((ROOT / "tools/tests.json").read_text(encoding="utf-8"))["suites"]
    if full:                                            # 有“全部模拟器测试”，就不再单跑分组的
        return [s for s in suites if s.get("full") or "emu" not in s]
    files = [f for f in changed() if not DOCS.search(f)]
    pick = [s for s in suites if files and any(re.search(s["paths"], f) for f in files)]
    if any(s.get("full") for s in pick):                # 动到了上游的文件，只能全跑
        return choose(True)
    return pick


def steps(suites):
    out = [(s["name"], s["run"], s.get("minutes", 10)) for s in suites if "run" in s]
    emu = [s for s in suites if "emu" in s]
    if emu:
        names = [] if any(not s["emu"] for s in emu) else sorted({n for s in emu for n in s["emu"]})
        out.append(("、".join(s["name"] for s in emu), "python3 tools/emu.py up && python3 tools/emu.py test " + " ".join(names), sum(s.get("minutes", 5) for s in emu)))
    return out


def main(mode):
    if mode not in ("quick", "full", "list"):
        sys.exit(__doc__)
    todo = steps(choose(mode == "full"))
    if not todo:
        return print("没有要测的：代码没变，或者只改了文档")
    if mode == "list":
        return print("\n".join("%s：%s" % (n, c) for n, c, _ in todo))
    before, logs, bad, t0 = tree(), LOCAL / "tests/logs", [], time.time()
    logs.mkdir(parents=True, exist_ok=True)
    tmp = LOCAL / "tmp" / ("test-%d" % os.getpid())     # 测试的临时文件放在本文件夹里，跑完删掉，不往系统的临时目录写
    tmp.mkdir(parents=True, exist_ok=True)
    for i, (name, cmd, minutes) in enumerate(todo, 1):
        t, log = time.time(), logs / ("%02d.txt" % i)
        with open(log, "w", encoding="utf-8") as f:
            env = ours() if "emu.py" in cmd else {**ours(), "TMPDIR": str(tmp)}      # 模拟器不换：它在临时目录里放套接字，路径太长会连不上
            p = subprocess.Popen(["nice", "-n", "10", "sh", "-c", cmd], cwd=ROOT, env=env, stdout=f, stderr=subprocess.STDOUT, start_new_session=True)
            try:
                ok = p.wait(minutes * 60) == 0
                why = "通过" if ok else "没过"
            except (subprocess.TimeoutExpired, KeyboardInterrupt):
                os.killpg(p.pid, signal.SIGTERM)        # 只关这一项自己开的进程
                ok, why = False, "超过 %d 分钟，停了" % minutes
        print("%s  %s（%d 秒）" % (why, name, time.time() - t), flush=True)
        if not ok:
            bad.append(name)
            print("    " + "\n    ".join(log.read_text(encoding="utf-8", errors="replace").strip().splitlines()[-12:]), flush=True)
    shutil.rmtree(tmp, ignore_errors=True)
    if bad:
        die("%d 项没过，修好再推：%s" % (len(bad), "、".join(bad)))
    if tree() != before:
        die("测试的时候文件变了，这次不算，再跑一遍。")
    (LOCAL / "tests" / before).write_text(json.dumps({"ok": True, "mode": mode, "time": time.strftime("%F %T"), "suites": [n for n, _, _ in todo]}, ensure_ascii=False), encoding="utf-8")
    print("全部通过，用了 %d 秒。提交以后就能推。" % (time.time() - t0))


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "quick")
