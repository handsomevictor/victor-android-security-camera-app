"""这个项目自己的一套环境：模拟器、adb 服务、编译缓存都和别的项目分开，也不去占手机。

端口和变量只在这里改；.claude/hooks/guard.py 里的 OURS 要一起改。只用标准库，兼容 Python 3.9。
"""
import os
import platform
import socket
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCAL = ROOT / ".local"
SDK, JDK = LOCAL / "android-sdk", LOCAL / "jdk"         # 本项目自己的 Android SDK 和 JDK，由 tools/setup_local.py 装。不用全局的
ADB_PORT, EMU_PORT = 15660, 5660                        # 默认是 5037 和 5554。模拟器端口超过 5584，别的 adb 服务扫不到它
# 2026-12-27 以前是 15640 和 5640，和这台电脑上另一个项目撞了（docs/LESSONS.md 第 100 条）。数字不一样不保证不撞：emu.py 每次都会认设备
TRIAL, RELEASE = "app.ocam.dev", "app.ocam"             # 试用版（模拟器和手机上测的都是它）和正式版
ENV = {
    "ANDROID_ADB_SERVER_PORT": str(ADB_PORT),
    "ADB_USB": "0",                                     # 我们的 adb 服务不看 USB，插上手机也不会去占
    "ADB_MDNS": "0",                                    # 也不自动连无线调试的手机
    "ADB_EMU": "0",                                     # 也不去认别的项目的模拟器
    "ANDROID_SERIAL": "emulator-%d" % EMU_PORT,
    "ANDROID_HOME": str(SDK),                           # 作者定的：SDK、模拟器、JDK、各种缓存全部放在本文件夹的 .local/ 里
    "ANDROID_SDK_ROOT": str(SDK),
    "JAVA_HOME": str(JDK / "25/Contents/Home"),         # 运行 Gradle 用 25；编译用的 17 写在 .local/gradle/gradle.properties
    "GRADLE_USER_HOME": str(LOCAL / "gradle"),
    "ANDROID_USER_HOME": str(LOCAL / "android"),
    "ANDROID_AVD_HOME": str(LOCAL / "android/avd"),
    "UV_CACHE_DIR": str(LOCAL / "uv-cache"),            # uv 下载的 Python 包
    "UV_PYTHON_INSTALL_DIR": str(LOCAL / "uv-python"),  # uv 自己下载的 Python
    "npm_config_cache": str(LOCAL / "npm-cache"),       # npm 的下载缓存
    "HYPOTHESIS_STORAGE_DIRECTORY": str(LOCAL / "hypothesis"),   # 随机测试的记录，里面有这台电脑的路径，不能进 Git
    "GRADLE_OPTS": "-Dorg.gradle.workers.max=4 -Dorg.gradle.jvmargs=-Xmx4g -Dorg.gradle.daemon.idletimeout=600000",
}


def die(msg):
    sys.exit("停：" + msg)


def sdk():                                              # 作者的电脑上只认本项目自己的 SDK，不去找全局的
    if os.environ.get("GITHUB_ACTIONS") == "true":      # GitHub 的机器是一次性的，用它自带的 SDK
        for p in (os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")):
            if p and Path(p).is_dir():
                return Path(p)
        die("GitHub 的机器上没有设 ANDROID_HOME。")
    if not SDK.is_dir():
        die("本项目自己的 Android SDK 还没装。运行 python3 tools/setup_local.py check 看缺什么。")
    return SDK


def tool(name):                                         # 只用本项目 SDK 里的，不用全局装的
    for p in ("platform-tools", "emulator", "cmdline-tools/latest/bin"):
        if (sdk() / p / name).exists():
            return str(sdk() / p / name)
    for d in sorted((sdk() / "build-tools").glob("*"), key=lambda d: [int(x) if x.isdigit() else 0 for x in d.name.split(".")], reverse=True):
        if (d / name).exists():
            return str(d / name)
    die("本项目的 Android SDK（.local/android-sdk）里没有 %s。把它加进 tools/toolchain.json，再运行 tools/setup_local.py。" % name)


def arch():
    return "arm64-v8a" if platform.machine() in ("arm64", "aarch64") else "x86_64"


def ours():                                             # 我们自己的环境
    return {**os.environ, **ENV}


def plain():                                            # 别的项目看到的环境：只有 phone.py 用
    return {k: v for k, v in os.environ.items() if k not in ENV}


def ask_server(port, message, timeout=3):               # 直接问 adb 服务一句话；没有服务返回 None，不会顺手启动一个
    try:
        with socket.create_connection(("127.0.0.1", port), timeout) as s:
            s.sendall(b"%04x" % len(message) + message.encode())
            s.settimeout(timeout)
            head = s.recv(4)
            if head != b"OKAY":
                return ""
            size = s.recv(4)
            return s.recv(int(size, 16)).decode() if len(size) == 4 else ""
    except (OSError, ValueError):
        return None


def run(cmd, env, check=True, **kw):
    r = subprocess.run([str(c) for c in cmd], env=env, capture_output=True, text=True, errors="replace", **kw)
    if check and r.returncode:
        die("%s 失败：%s" % (Path(str(cmd[0])).name, (r.stderr or r.stdout).strip()[-600:]))
    return r
