#!/usr/bin/env python3
"""模拟器：我们自己的一台，和别的项目、和手机都没有关系。

  python3 tools/emu.py up [--window] [--photo 照片]   启动，等它开完机；--photo 让后置相机一直看着这张照片
  python3 tools/emu.py down                          关掉，连同我们自己的 adb 服务
  python3 tools/emu.py status
  python3 tools/emu.py install APK                   装上去，保留数据
  python3 tools/emu.py test [类名或包名 …]             跑模拟器测试，不写就是全部
  python3 tools/emu.py shot 文件.png                  截图
  python3 tools/emu.py adb 参数…                      别的 adb 命令，只会发给这一台

以后要的命令（inject、gps、settime、crash、fill 等）照 PLAN.md 7.3 加在这里。
"""
import json
import os
import re
import signal
import socket
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocam_env import ADB_PORT, EMU_PORT, LOCAL, ROOT, TRIAL, ask_server, die, ours, run, tool  # noqa: E402

NAME, SERIAL = "ocam", "emulator-%d" % EMU_PORT
PACKAGES = json.loads((ROOT / "tools/toolchain.json").read_text(encoding="utf-8"))["android_sdk"]["packages"]
IMAGE = next(p for p in PACKAGES if p.startswith("system-images/")).replace("/", ";")   # 系统镜像的版本只写在 toolchain.json 一处
PID, LOG = LOCAL / "emu.pid", LOCAL / "emu.log"


def adb(*a, check=True, **kw):
    return run([tool("adb"), "-P", ADB_PORT, "-s", SERIAL, *a], ours(), check, **kw)


def alive():                                            # 记下的进程还在，而且确实是我们的模拟器
    if not PID.exists():
        return None
    pid = int(PID.read_text())
    r = subprocess.run(["ps", "-o", "command=", "-p", str(pid)], capture_output=True, text=True)
    return pid if "-avd %s" % NAME in r.stdout and str(EMU_PORT) in r.stdout else None


def listener(port):                                     # 谁在听这个端口：进程号的集合。这台电脑上查不了（没有 lsof）返回 None
    try:
        r = subprocess.run(["lsof", "-nP", "-iTCP:%d" % port, "-sTCP:LISTEN", "-t"], capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return {int(x) for x in r.stdout.split() if x.isdigit()}


def exe(pid):                                           # 这个进程是哪个程序，完整路径；查不到返回空
    link = Path("/proc/%d/exe" % pid)                   # Linux
    if link.exists():
        return os.path.realpath(link)
    try:                                                # macOS：ps 只给得出启动时写的名字（调试服务写的就是不带路径的名字），要问 lsof 它装载的是哪个文件
        r = subprocess.run(["lsof", "-a", "-p", str(pid), "-d", "txt", "-Fn"], capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.TimeoutExpired):
        return ""
    return next((line[1:] for line in r.stdout.splitlines() if line.startswith("n/")), "")


def mine():
    """对面那一台是不是我们自己的。三样都对才算：记下的进程还在；在听我们那两个端口的就是它；它自己报的 AVD 名字是我们的。

    2026-12-27 出过事：别的项目的模拟器先占了同一个端口，我们的没占到，这里只看“有一台叫这个编号的设备开着”，
    就把十几个小时的命令都发给了别人的模拟器（docs/LESSONS.md 第 100 条）。所以每次发命令前都认一遍。
    """
    pid = alive()
    if not pid:
        return False
    for port in (EMU_PORT, EMU_PORT + 1):
        who = listener(port)
        if who is not None and who != {pid}:
            return False                                # 端口不是我们的模拟器在听：一句话都不往那边发
    r = adb("shell", "getprop ro.boot.qemu.avd_name; getprop ro.kernel.qemu.avd_name", check=False)
    return r.returncode == 0 and NAME in r.stdout.split()


def free_or_die():                                      # 启动之前：我们的两个端口必须是空的
    for port in (EMU_PORT, EMU_PORT + 1):
        who = listener(port)
        if who is None:                                 # 没有 lsof：能连上就是有人在听
            try:
                socket.create_connection(("127.0.0.1", port), 1).close()
                who = {0}
            except OSError:
                who = set()
        if who:
            die("端口 %d 被别的程序占着（进程 %s），多半是别的项目的模拟器。不能再用这个端口，也不要去动那个进程：\n"
                "告诉作者，换端口要改 tools/ocam_env.py 和护栏里对应的那一行。" % (port, "、".join(str(p) for p in sorted(who)) or "查不到"))


def server():                                           # 我们自己的 adb 服务：不看 USB，不连无线，不认别的模拟器
    a = tool("adb")
    for pid in listener(ADB_PORT) or ():                # 这个端口上已经有一个调试服务：是我们的 SDK 里的那个才能关掉重开
        if os.path.realpath(exe(pid)) != os.path.realpath(a):
            die("端口 %d 上的调试服务不是我们的（进程 %d）。别的项目可能也用了这个端口。不要动它，告诉作者换端口。" % (ADB_PORT, pid))
    if b"ADB_USB" not in Path(a).read_bytes():
        die("adb 太旧，没法让它不碰手机。在 tools/toolchain.json 里换成新的 platform-tools，再运行 tools/setup_local.py。")
    subprocess.run([a, "-P", str(ADB_PORT), "kill-server"], env=ours(), capture_output=True)
    run([a, "-P", ADB_PORT, "--one-device", "none", "start-server"], ours())


def booted():
    r = adb("shell", "getprop sys.boot_completed; getprop ro.boot.qemu; getprop ro.kernel.qemu", check=False)
    rows = r.stdout.split()
    if not (r.returncode == 0 and len(rows) >= 2 and rows[0] == "1" and "1" in rows[1:]):
        return False
    return "package:" in adb("shell", "pm path android", check=False).stdout      # 开完机以后安装服务还要再等一会儿，没好就装会报 still booting


def up(window=False, photo=None):
    LOCAL.mkdir(exist_ok=True)
    if alive() and ask_server(ADB_PORT, "host:version") and mine() and booted():
        return print("模拟器已经开着：%s" % SERIAL)
    if alive():
        die("记下的模拟器进程还在，但认不出它是我们那一台（端口不是它在听，或者它没回话）。先运行 tools/emu.py down，再 up。")
    free_or_die()                                       # 先看端口，再动调试服务：端口被占时什么都不碰
    server()
    avd = Path(ours()["ANDROID_AVD_HOME"])
    image = IMAGE
    if not (avd / (NAME + ".ini")).exists():
        avd.mkdir(parents=True, exist_ok=True)
        r = subprocess.run([tool("avdmanager"), "create", "avd", "-n", NAME, "-k", image, "-d", "pixel_8"], env=ours(), input="no\n", capture_output=True, text=True)
        if r.returncode:
            die("建不了模拟器。缺系统镜像（%s）时先运行 python3 tools/setup_local.py check\n%s" % (image, (r.stderr or r.stdout).strip()[-400:]))
        with open(avd / (NAME + ".avd/config.ini"), "a") as f:
            f.write("hw.ramSize=4096\nhw.cpu.ncore=4\ndisk.dataPartition.size=8G\nhw.keyboard=yes\n")
    camera = "imagefile:%s" % Path(photo).resolve() if photo else "emulated"
    cmd = ["nice", "-n", "10", tool("emulator"), "-avd", NAME, "-port", str(EMU_PORT), "-no-audio", "-no-boot-anim", "-no-snapshot", "-no-metrics", "-camera-back", camera]   # -no-metrics：不向 Google 上报使用统计
    p = subprocess.Popen(cmd + ([] if window else ["-no-window"]), env=ours(), stdout=open(LOG, "w"), stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL, start_new_session=True)
    PID.write_text(str(p.pid))                          # nice 会原地变成 emulator，进程号不变
    end = time.time() + 300
    while time.time() < end:
        if p.poll() is not None:
            die("模拟器没起来，看 %s 的末尾：\n%s" % (LOG, LOG.read_text(errors="replace")[-600:]))
        if listener(EMU_PORT + 1) not in (None, set(), {p.pid}):
            p.terminate()
            die("刚启动的模拟器没占到端口 %d，是别的程序在听。已经把刚启动的这个关掉了。告诉作者换端口。" % (EMU_PORT + 1))
        if mine() and booted():
            return print("模拟器开好了：%s" % SERIAL)
        if listener(EMU_PORT + 1) == {p.pid} and SERIAL not in (ask_server(ADB_PORT, "host:devices") or ""):
            ask_server(ADB_PORT, "host:emulator:%d" % (EMU_PORT + 1), 1)       # 它一般会自己登记，没登记就替它说一声：只在确实是它在听这个端口时
        time.sleep(2)
    die("等了 5 分钟还没开完机，看 %s" % LOG)


def down():
    pid = alive()
    if pid:
        if mine():                                      # “请你关机”这句话只对认得出的那一台说；认不出就只关我们记下的进程
            adb("emu", "kill", check=False)
        else:
            os.kill(pid, signal.SIGTERM)
        for _ in range(30):
            if not alive():
                break
            time.sleep(1)
        else:
            os.kill(pid, signal.SIGTERM)                # 只关我们自己记下的那个进程
    if PID.exists():
        PID.unlink()
    a = tool("adb")
    if all(os.path.realpath(exe(p)) == os.path.realpath(a) for p in listener(ADB_PORT) or ()) and ask_server(ADB_PORT, "host:version"):
        subprocess.run([a, "-P", str(ADB_PORT), "kill-server"], env=ours(), capture_output=True)       # 只关我们自己的调试服务
    print("模拟器已关")


def need():
    if not (mine() and booted()):
        die("模拟器没开，或者认不出是我们那一台。先运行 tools/emu.py up")


def install(apk):
    need()
    adb("install", "-r", "-t", "-g", apk)
    print("装好了：%s" % Path(apk).name)


def test(names):
    need()
    run(["nice", "-n", "10", ROOT / "gradlew", "-q", "assembleOcamDebug", "assembleOcamDebugAndroidTest"], ours(), cwd=ROOT)
    out = ROOT / "app/build/outputs/apk"
    for pat in ("ocam/debug/*.apk", "androidTest/ocam/debug/*.apk"):
        install(next(iter(sorted(out.glob(pat))), None) or die("没找到 %s" % pat))
    is_class = lambda n: n.split("#")[0].split(".")[-1][:1].isupper()                       # noqa: E731
    pick = [("class", ",".join(n for n in names if is_class(n))), ("package", ",".join(n for n in names if not is_class(n)))] if names else [("", "")]
    ok = True
    for key, value in pick:
        if key and not value:
            continue
        r = adb("shell", "am instrument -w %s %s.test/androidx.test.runner.AndroidJUnitRunner" % ("-e %s '%s'" % (key, value) if key else "", TRIAL), check=False)
        full = LOCAL / "tests/logs" / time.strftime("instrument-%m%d-%H%M%S.txt")      # 完整的输出每次留一份，屏幕上只打印没过的名字和结尾
        full.parent.mkdir(parents=True, exist_ok=True)
        full.write_text("包：%s  范围：%s\n%s" % (TRIAL, value or "全部", r.stdout), encoding="utf-8")
        failed = re.findall(r"^\d+\) (\S+)$", r.stdout, re.M)
        known = {k["test"] for k in json.loads((ROOT / "tools/emu_baseline.json").read_text(encoding="utf-8"))["known"]}
        same, ours_bad = [f for f in failed if f in known], [f for f in failed if f not in known]
        if same:                                        # 原样的上游在这台模拟器上也不过的，不算我们的，见 tools/emu_baseline.json
            print("%d 条没过，但原样的上游也不过（tools/emu_baseline.json）：\n  %s" % (len(same), "\n  ".join(same)))
        if ours_bad:
            print("没过的 %d 条（完整输出在 %s）：\n  %s" % (len(ours_bad), full.relative_to(ROOT), "\n  ".join(ours_bad)))
        print(r.stdout.strip()[-(1500 if ours_bad or not failed else 200):])
        ran = re.search(r"^(?:OK \((\d+) tests?\)|Tests run: (\d+),\s+Failures: (\d+))", r.stdout, re.M)
        count, fails = (int(ran[1] or ran[2]), int(ran[3] or 0)) if ran else (0, -1)
        ok = ok and count > 0 and fails == len(failed) and not ours_bad and "Process crashed" not in r.stdout
    if not ok:
        sys.exit(1)


if __name__ == "__main__":
    c, rest = (sys.argv[1] if len(sys.argv) > 1 else ""), sys.argv[2:]
    if c == "up":
        up("--window" in rest, rest[rest.index("--photo") + 1] if "--photo" in rest else None)
    elif c == "down":
        down()
    elif c == "status":
        print("开着" if mine() and booted() else "没开")
    elif c == "install" and rest:
        install(rest[0])
    elif c == "test":
        test(rest)
    elif c == "shot" and rest:
        need()
        Path(rest[0]).write_bytes(subprocess.run([tool("adb"), "-P", str(ADB_PORT), "-s", SERIAL, "exec-out", "screencap", "-p"], env=ours(), capture_output=True, check=True).stdout)
    elif c == "adb" and rest:
        if {"kill-server", "start-server", "-s", "-P", "-H", "connect", "tcpip", "usb"} & set(rest[:2]):
            die("只能用我们自己这台，别换设备，也别动 adb 服务。")
        need()
        sys.exit(subprocess.run([tool("adb"), "-P", str(ADB_PORT), "-s", SERIAL, *rest], env=ours()).returncode)
    else:
        sys.exit(__doc__)
