#!/usr/bin/env python3
"""GitHub 上的模拟器测试没全过时接着跑这个：没过的如果全是 tools/emu_baseline.json 里登记过的上游测试，这一格就算过。

本机的 tools/emu.py test 一直是这么算的；GitHub 上原来不看那张表，表里那几条在它的模拟器上和本机一样不过，
PR 就一直是红的（作者 2026-12-31 同意 GitHub 也看这张表）。只放过表里的：我们自己的测试不过、进程崩溃、
根本没跑出结果，照样算失败。放过的每一条都打印出来。

用法（.github/workflows/ocam-ci.yml）：./gradlew connectedOcamDebugAndroidTest ... || python3 tools/ci_baseline.py
"""
import json
import pathlib
import sys
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
RESULTS = ROOT / "app/build/outputs/androidTest-results"
CRASH = ("Process crashed", "Instrumentation run failed", "Test run failed to complete")


def verdict(xmls, known):
    """xmls：每个结果文件的内容。known：表里登记的名字。返回（算不算过，要打印的几行）。"""
    total, same, bad = 0, [], []
    for text in xmls:
        for case in ET.fromstring(text).iter("testcase"):
            total += 1
            fails = [c for c in case if c.tag in ("failure", "error")]
            if not fails:
                continue
            name = "%s(%s)" % (case.get("name"), case.get("classname"))
            said = " ".join((f.get("message") or "") + " " + (f.text or "") for f in fails)
            crashed = any(c in said for c in CRASH)
            (same if name in known and not crashed else bad).append(name + ("  ← 进程崩溃" if crashed else ""))
    if total == 0:
        return False, ["没有找到测试结果：不是哪条测试没过，是没跑起来。"]
    if bad:
        return False, ["没过的 %d 条：" % len(bad)] + ["  " + b for b in sorted(bad)] + (["另有 %d 条是表里登记过的：" % len(same)] + ["  " + s for s in sorted(same)] if same else [])
    if not same:
        return False, ["Gradle 报了失败，但 %d 条测试的结果里没有不过的：是别的原因，看上面的输出。" % total]
    return True, ["跑了 %d 条，没过的 %d 条全是原样的上游在模拟器上也不过的（tools/emu_baseline.json），这一格算过：" % (total, len(same))] + ["  " + s for s in sorted(same)]


def main():
    known = {k["test"] for k in json.loads((ROOT / "tools/emu_baseline.json").read_text(encoding="utf-8"))["known"]}
    files = sorted(RESULTS.rglob("TEST-*.xml")) if RESULTS.is_dir() else []
    ok, lines = verdict([f.read_text(encoding="utf-8", errors="replace") for f in files], known)
    print("\n".join(lines), flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
