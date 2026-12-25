#!/usr/bin/env python3
"""手机：作者每天在用，要他同意才能碰，用完就放开。只装、只测这个 App 的试用版，别的什么都不动。

  python3 tools/phone.py allow [分钟]    请求使用，默认 120 分钟。CC 运行它时会弹窗，作者点了同意才算数
  python3 tools/phone.py done           用完了，收回许可
  python3 tools/phone.py status         有没有许可，还剩多久
  python3 tools/phone.py info           型号、系统版本、电量、温度
  python3 tools/phone.py install [APK]  装试用版，保留数据；不写就用刚编译出来的
  python3 tools/phone.py start | stop   打开、关掉试用版
  python3 tools/phone.py shot 文件.png   截图，只有试用版在最前面时才截
  python3 tools/phone.py log            试用版自己的日志
  python3 tools/phone.py report         取回试用版写的自检和诊断报告
  python3 tools/phone.py perf [秒]      作者自己划着用，这里只读掉帧数据，默认 30 秒

没有卸载、清数据、改设置、重启、传文件、替他点屏幕这些命令，也不要加。
和别的项目共用电脑上原有的那个 adb 服务，不另开、不关掉，所以不会把手机占住。
"""
import re
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocam_env import LOCAL, RELEASE, ROOT, TRIAL, ask_server, die, plain, run, tool  # noqa: E402

GRANT, SHARED = LOCAL / "phone-ok", 5037
MAIN = "%s/app.grapheneos.camera.ui.activities.MainActivity" % TRIAL


def shared_server():                                    # 只加入，不赶走别人
    mine = re.search(r"version 1\.0\.(\d+)", run([tool("adb"), "version"], plain()).stdout)
    theirs = ask_server(SHARED, "host:version")
    if theirs is None:                                  # 现在没有人在用，开一个大家共用的
        return run([tool("adb"), "start-server"], plain())
    if not mine or theirs == "" or int(theirs, 16) != int(mine[1]):
        die("别的项目正用着另一个版本的 adb。现在动手会把它的服务关掉，先问作者。")


def devices():
    rows = run([tool("adb"), "devices", "-l"], plain()).stdout.splitlines()[1:]
    out = []
    for r in rows:
        f = r.split()
        if len(f) > 1 and not f[0].startswith("emulator-"):
            out.append((f[0], f[1], next((x[6:] for x in f if x.startswith("model:")), "")))
    return out


def granted():
    try:
        until, serial = GRANT.read_text().split()[:2]
        left = float(until) - time.time()
    except (OSError, ValueError):
        return None
    if left <= 0:
        GRANT.unlink()
        return None
    return serial, int(left // 60) + 1


def allow(args):
    minutes = int(args[0]) if args and args[0].isdigit() else 120
    if not 1 <= minutes <= 480:
        die("最多 480 分钟。")
    shared_server()
    ds = devices()
    pick = [d for d in ds if d[0] in args] or ds
    if len(pick) != 1:
        die("没看到手机。插上线，在手机上允许调试，再来一次。" if not ds else "连着好几台，写明是哪一台：" + "、".join("%s（%s）" % (d[0], d[2]) for d in ds))
    serial, state, model = pick[0]
    if state != "device":
        die("手机还没点“允许调试”，或者正被别的程序占着。状态是 %s。" % state)
    LOCAL.mkdir(exist_ok=True)
    GRANT.write_text("%f %s\n" % (time.time() + minutes * 60, serial))
    print("可以用 %s %d 分钟，到时间自动收回。提前收回：python3 tools/phone.py done" % (model or serial, minutes))


def need():
    g = granted()
    if not g:
        die("没有手机的许可。先告诉作者要做什么、要多久，再运行 python3 tools/phone.py allow，让他点同意。他不在就先记进 docs/DEVICE_CHECKLIST.md，继续做别的。")
    shared_server()
    if not any(d[0] == g[0] and d[1] == "device" for d in devices()):
        die("手机没连着。不用等，先记进 docs/DEVICE_CHECKLIST.md，继续做别的。")
    return g[0]


def adb(serial, *a, **kw):
    return run([tool("adb"), "-s", serial, *a], plain(), **kw)


def in_front(serial):
    s = adb(serial, "shell", "dumpsys activity activities").stdout
    m = re.search(r"(?:topResumedActivity|mResumedActivity|ResumedActivity)[=:]\s*ActivityRecord\{\S+ \S+ ([\w.]+)/", s)
    return bool(m) and m[1] == TRIAL


def install(serial, args):
    apk = Path(args[0]) if args else next(iter(sorted((ROOT / "app/build/outputs/apk/ocam/trial").glob("*.apk"))), None)
    if not apk or not apk.exists():
        die("没有试用版的安装包，先编译：./gradlew assembleOcamTrial")
    name = run([tool("aapt2"), "dump", "packagename", apk], plain()).stdout.strip()
    if name == RELEASE:
        die("这是正式版。正式版只由作者自己从 GitHub 下载安装，CC 不碰。")
    if name != TRIAL:
        die("只能装 %s，这个是 %s。" % (TRIAL, name or "认不出来的包"))
    r = adb(serial, "install", "-r", apk, check=False)
    if r.returncode or "Success" not in r.stdout:
        if "UPDATE_INCOMPATIBLE" in r.stdout + r.stderr:
            die("签名和手机上的试用版对不上。不要卸载，卸载会丢掉它的钥匙。先告诉作者。")
        die("没装上：" + (r.stderr or r.stdout).strip()[-400:])
    print("试用版装好了，数据都还在。正式版没有动。")


def perf(serial, args):
    seconds = min(int(args[0]) if args and args[0].isdigit() else 30, 300)
    if not in_front(serial):
        die("试用版不在最前面。请作者打开它，再运行一次。")
    adb(serial, "shell", "dumpsys gfxinfo %s reset" % TRIAL)
    print("开始记 %d 秒，请作者正常划、点、拍照。" % seconds, flush=True)
    time.sleep(seconds)
    s = adb(serial, "shell", "dumpsys gfxinfo %s" % TRIAL).stdout
    for want in (r"Total frames rendered: \d+", r"Janky frames: .*", r"Janky frames \(legacy\): .*", r"50th percentile: \w+", r"90th percentile: \w+", r"99th percentile: \w+", r"Number Missed Vsync: \d+", r"Number Slow UI thread: \d+"):
        m = re.search(want, s)
        if m:
            print("  " + m[0])
    (LOCAL / "phone-perf.txt").write_text(s, encoding="utf-8")
    print("完整数据：.local/phone-perf.txt")


def main(c, args):
    if c == "allow":
        return allow(args)
    if c == "done":
        if GRANT.exists():
            GRANT.unlink()
        return print("手机已经放开，可以拔线了。")
    if c == "status":
        g = granted()
        return print("有许可，还剩 %d 分钟" % g[1] if g else "没有许可")
    if c not in ("info", "install", "start", "stop", "shot", "log", "report", "perf"):
        sys.exit(__doc__)
    serial = need()
    if c == "info":
        print(adb(serial, "shell", "getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.security_patch; dumpsys battery | grep -E 'level|temperature'").stdout.strip())
    elif c == "install":
        install(serial, args)
    elif c == "start":
        adb(serial, "shell", "am start -n " + MAIN)
        print("打开了")
    elif c == "stop":
        adb(serial, "shell", "am force-stop " + TRIAL)
        print("关掉了")
    elif c == "shot" and args:
        if not in_front(serial):
            die("试用版不在最前面，不截图。")
        r = subprocess.run([tool("adb"), "-s", serial, "exec-out", "screencap", "-p"], env=plain(), capture_output=True)
        if r.returncode or not in_front(serial):        # 截的那一下他可能正好切走了
            die("截图时试用版被切到后面了，图没有留。")
        Path(args[0]).write_bytes(r.stdout)
        print("截好了：%s" % args[0])
    elif c == "log":
        pid = adb(serial, "shell", "pidof " + TRIAL, check=False).stdout.strip()
        if not pid.isdigit():
            die("试用版没在运行。")
        s = adb(serial, "logcat", "-d", "-v", "time", "--pid=" + pid).stdout
        (LOCAL / "phone-log.txt").write_text(s, encoding="utf-8")
        print(s[-6000:])
    elif c == "report":
        adb(serial, "pull", "/sdcard/Android/data/%s/files/reports" % TRIAL, LOCAL / "phone-reports")
        print("取回来了：.local/phone-reports")
    elif c == "perf":
        perf(serial, args)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "", sys.argv[2:])
