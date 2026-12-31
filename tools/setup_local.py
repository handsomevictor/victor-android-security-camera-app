#!/usr/bin/env python3
"""把这个项目要用的工具装进仓库里的 .local/：JDK 25、JDK 17、Android SDK（含模拟器）、c2patool。

不动仓库外面的任何东西，也不用全局的 JDK、SDK 和模拟器。装什么版本、从哪下载、校验值是多少，
都写在 tools/toolchain.json；下载下来先核对校验值，对不上就停。装好的不重复装。

  python3 tools/setup_local.py check                    只看缺什么，不下载
  python3 tools/setup_local.py jdk                      装两个 JDK，并写好 .local/gradle/gradle.properties
  python3 tools/setup_local.py sdk --accept-licenses    装 Android SDK。Google 的许可协议要作者先同意
  python3 tools/setup_local.py c2patool                 装 c2patool（电脑上验证 C2PA 签名用）
  python3 tools/setup_local.py all --accept-licenses    全部

Android SDK 的包用新的 android 命令装（sdkmanager 已经只是它的外壳）。它默认会向 Google 上报用了哪些命令，
所以这里每次都带 --no-metrics。

只用标准库，兼容 Python 3.9。只支持 Apple 芯片的 Mac。GitHub 上的自动任务自己装工具，不用这个脚本。
"""
import hashlib
import json
import platform
import shutil
import subprocess
import sys
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocam_env import JDK, LOCAL, ROOT, SDK, die, ours  # noqa: E402

PLAN = json.loads((ROOT / "tools/toolchain.json").read_text(encoding="utf-8"))
PACKAGES = PLAN["android_sdk"]["packages"]
DOWNLOADS = LOCAL / "downloads"
JAVA = {v: JDK / v / "Contents/Home" for v in PLAN["jdk"]}
ANDROID = SDK / "cmdline-tools/latest/bin/android"
C2PATOOL = ROOT / PLAN["c2patool"]["装到"] / "c2patool"


def fetch(url, algo, want):                             # 下载到 .local/downloads/，核对校验值；已有而且对得上就不再下
    DOWNLOADS.mkdir(parents=True, exist_ok=True)
    dest = DOWNLOADS / url.rsplit("/", 1)[1].replace("%2B", "+")
    digest = lambda p: hashlib.new(algo, p.read_bytes()).hexdigest()               # noqa: E731
    if not (dest.exists() and digest(dest) == want):
        part = dest.with_name(dest.name + ".part")
        print("下载 %s" % url, flush=True)
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "ocam-setup"}), timeout=60) as r, open(part, "wb") as f:
            shutil.copyfileobj(r, f, 1 << 20)
        if digest(part) != want:
            part.unlink()
            die("下载的文件校验值对不上，已经删掉：%s" % url)
        part.replace(dest)
    return dest


def unpack(archive, target):                            # 解到临时文件夹，再把里面唯一的那个文件夹挪到 target
    tmp = target.with_name(target.name + ".tmp")
    shutil.rmtree(tmp, ignore_errors=True)
    tmp.mkdir(parents=True)
    cmd = ["unzip", "-q", str(archive), "-d", str(tmp)] if archive.suffix == ".zip" else ["tar", "-xzf", str(archive), "-C", str(tmp)]
    r = subprocess.run(cmd, capture_output=True, text=True)
    inner = [p for p in tmp.iterdir() if not p.name.startswith(".")]
    if r.returncode or len(inner) != 1:
        die("解不开 %s：%s" % (archive.name, r.stderr.strip()[-300:]))
    shutil.rmtree(target, ignore_errors=True)
    inner[0].replace(target)
    shutil.rmtree(tmp)


def java_version(home):
    f = home / "release"
    return dict(x.split("=", 1) for x in f.read_text().splitlines() if "=" in x).get("JAVA_RUNTIME_VERSION", "").strip('"') if f.exists() else ""


def has_jdk(v):                                         # 有的版本号后面带 -LTS，所以只比开头
    return java_version(JAVA[v]).startswith(PLAN["jdk"][v]["version"])


def jdk():
    for v, spec in PLAN["jdk"].items():
        if not has_jdk(v):
            unpack(fetch(spec["url"], "sha256", spec["sha256"]), JDK / v)
        print("JDK %s：%s，在 %s" % (v, java_version(JAVA[v]), (JDK / v).relative_to(ROOT)))
    props = LOCAL / "gradle/gradle.properties"            # Gradle 只用这两个 JDK：不去找全局装的，也不自己下载
    props.parent.mkdir(parents=True, exist_ok=True)
    mine = {"org.gradle.java.installations.paths": ",".join(str(JAVA[v]) for v in sorted(JAVA)),
            "org.gradle.java.installations.auto-detect": "false", "org.gradle.java.installations.auto-download": "false"}
    keep = [x for x in (props.read_text(encoding="utf-8").splitlines() if props.exists() else []) if x.split("=")[0].strip() not in mine]
    props.write_text("\n".join(keep + ["%s=%s" % kv for kv in mine.items()]) + "\n", encoding="utf-8")


def android_sdk(*a, **kw):                              # --no-metrics：不向 Google 上报用了哪些命令
    return subprocess.run([str(ANDROID), "--no-metrics", "--sdk=%s" % SDK, "sdk", *a], env=ours(), text=True, **kw)


def version_of(package):                                # 装着的版本，从包自己的 package.xml 里读
    f = SDK / package / "package.xml"
    if not f.exists():
        return ""
    import re
    m = re.search(r"<revision>(.*?)</revision>", f.read_text(encoding="utf-8", errors="replace"), re.S)
    return ".".join(re.findall(r"<(?:major|minor|micro)>(\d+)<", m[1])) if m else "?"


def missing():
    return [p for p, spec in PACKAGES.items() if not version_of(p).startswith(spec["version"])]


def sdk(accept):
    if not accept:
        die("装 Android SDK 要接受 Google 的许可协议（%s）。作者同意以后，加上 --accept-licenses 再运行。" % "、".join(PLAN["android_sdk"]["licenses"]))
    if not JAVA["25"].exists():
        die("先装 JDK：python3 tools/setup_local.py jdk")
    tools = PLAN["android_sdk"]["cmdline_tools"]
    if not ANDROID.exists():
        unpack(fetch(tools["url"], "sha1", tools["sha1"]), SDK / "cmdline-tools/latest")
    need = missing()
    if need:
        print("安装 %s" % "、".join(need), flush=True)
        if android_sdk("install", "--force", *["%s@%s" % (p, PACKAGES[p]["version"]) for p in need], input="y\n" * 40, stdout=subprocess.DEVNULL).returncode:
            die("没装成。单独运行一次看报错：%s --no-metrics --sdk=%s sdk install 包名" % (ANDROID.relative_to(ROOT), SDK.relative_to(ROOT)))
    check()


def c2patool_version():
    if not C2PATOOL.exists():
        return ""
    r = subprocess.run([str(C2PATOOL), "--version"], capture_output=True, text=True)
    return r.stdout.strip().split(" ")[-1] if r.returncode == 0 else ""


def c2patool():
    spec = PLAN["c2patool"]
    if c2patool_version() != spec["version"]:
        unpack(fetch(spec["url"], "sha256", spec["sha256"]), C2PATOOL.parent)
        if c2patool_version() != spec["version"]:
            die("c2patool 装上了但跑不起来，或者版本不是 %s" % spec["version"])
    print("c2patool：%s，在 %s" % (c2patool_version(), C2PATOOL.parent.relative_to(ROOT)))


def check():
    ok = True
    for v, spec in PLAN["jdk"].items():
        ok &= has_jdk(v)
        print("%s  JDK %s（%s）%s" % ("有" if has_jdk(v) else "缺", v, spec["用途"], "" if has_jdk(v) else "，要的是 %s" % spec["version"]))
    print("%s  Android SDK 的命令行工具" % ("有" if ANDROID.exists() else "缺"))
    ok &= ANDROID.exists()
    lack = missing()
    for p, spec in PACKAGES.items():
        ok &= p not in lack
        print("%s  %s %s（%s）%s" % ("缺" if p in lack else "有", p, spec["version"], spec["用途"], "，现在装着的是 %s" % version_of(p) if p in lack and version_of(p) else ""))
    have = c2patool_version() == PLAN["c2patool"]["version"]
    ok &= have
    print("%s  c2patool %s（%s）%s" % ("有" if have else "缺", PLAN["c2patool"]["version"], PLAN["c2patool"]["用途"], "" if have else "，用 python3 tools/setup_local.py c2patool 装"))
    print("都在 %s 里。" % LOCAL.relative_to(ROOT) if ok else "缺的用 python3 tools/setup_local.py all --accept-licenses 装（许可协议要作者先同意）。")
    return ok


if __name__ == "__main__":
    c, accept = (sys.argv[1] if len(sys.argv) > 1 else ""), "--accept-licenses" in sys.argv
    if platform.system() != "Darwin" or platform.machine() != "arm64":
        die("这个脚本只支持 Apple 芯片的 Mac。别的机器照 tools/toolchain.json 自己装。")
    if c == "check":
        sys.exit(0 if check() else 1)
    elif c == "jdk":
        jdk()
    elif c == "sdk":
        sdk(accept)
    elif c == "c2patool":
        c2patool()
    elif c == "all":
        jdk()
        sdk(accept)
        c2patool()
    else:
        sys.exit(__doc__)
