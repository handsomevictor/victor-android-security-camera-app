# /// script
# requires-python = "==3.13.*"
# dependencies = []
# ///
"""导出 Baseline Profile（PLAN.md 的 F25 第 6 条）：让新装的 App 第一次打开就快。

  uv run tools/baseline.py          在模拟器上把主要操作走一遍，导出，写进 app/src/ocam/baselineProfiles/baseline-prof.txt
  uv run tools/baseline.py check    只检查：仓库里的那一份在不在、里面的类现在还都在（改了名、删了的会报出来）
  uv run tools/baseline.py again    不碰模拟器：拿仓库里的那一份，按现在的筛选规矩再筛一遍

先要 python3 tools/emu.py up，并且装好调试版（python3 tools/emu.py test 会装）。

不用官方的 Baseline Profile 插件：它要改上游的 settings.gradle.kts。做法照计划里写的：
  1. 把系统记下来的“常用的类和方法”清掉；
  2. 冷启动几次，再跑一遍把功能走一遍的模拟器测试（须知、安全页、钥匙页、拍照界面、工具排、设置页）；
  3. 让 App 把这一段记下来的存盘，叫系统导出成文字（pm dump-profiles）；
  4. 取回电脑，只留我们自己和上游的类、用到的库，去掉测试自己的类，排好序写进仓库。
打包时安卓的构建工具会把这份文字编进安装包（assets/dexopt/baseline.prof），装好以后由系统在后台编译。
调试版的类名没有混淆，所以拿它来导；正式版和试用版的混淆由构建工具自己对上。
"""
import pathlib
import re
import subprocess
import sys
import time

ROOT = pathlib.Path(__file__).resolve().parent.parent
PKG = "app.ocam.dev"
OUT = ROOT / "app/src/ocam/baselineProfiles/baseline-prof.txt"
WALK = ["app.ocam.ui.PagesOnDeviceTest", "app.ocam.ui.LooksOnDeviceTest", "app.ocam.ui.SettingsPageOnDeviceTest",
        "app.ocam.ui.CameraScreenOnDeviceTest#photoTools_exposureTimerAspectGridLocation_takeEffect"]
# 留下哪些：我们自己的、上游的，和界面一打开就用到的库。别的（系统自己的类）系统早就编译好了，写进来没有用
KEEP = ("Lapp/ocam/", "Lapp/grapheneos/camera/", "Landroidx/", "Lkotlin/", "Lkotlinx/", "Lcom/google/android/material/", "Lcom/google/common/")
# 测试自己的类也在 app.ocam、app.grapheneos.camera 这两个包里：照源码目录里的文件名去掉
TEST_DIRS = ["app/src/androidTest/java", "app/src/androidTestOcam/java"]
# 测试用的库：测试进程里才有，安装包里没有
TEST_LIBS = ("Landroidx/test/", "Landroidx/tracing/", "Lorg/junit/", "Lorg/hamcrest/", "Ljunit/")
RULE = re.compile(r"^([HSP]*)(L[\w/$\-]+;)(->.*)?$")


def emu(*args, check=True, timeout=300):
    r = subprocess.run([sys.executable, str(ROOT / "tools/emu.py"), "adb", *args], capture_output=True, text=True, timeout=timeout)
    if check and r.returncode:
        sys.exit(f"模拟器上的命令没成功：{' '.join(args[:5])}\n{(r.stdout + r.stderr)[-600:]}")
    return r.stdout


def test_classes():
    """测试源码里的类名，写成 app/ocam/ui/PagesOnDeviceTest 这样。里面套着的类（$ 后面的）跟着外面的走。"""
    names = set()
    for d in TEST_DIRS:
        base = ROOT / d
        for f in list(base.rglob("*.kt")) + list(base.rglob("*.java")):
            names.add(str(f.relative_to(base).with_suffix("")))
    return names


def private_words():
    """提交时会被拦的词（只在本机有的清单）。库里有按手机牌子起名的方法，带着这些词的行不要：少这几行不影响快慢。"""
    f = ROOT / ".local/private-words.txt"
    if not f.is_file():
        return []
    return [w.strip().lower() for w in f.read_text(encoding="utf-8").splitlines() if w.strip() and not w.startswith("#")]


def generated(outer):
    """构建时生成的类：源码里本来就没有。"""
    return outer.rsplit("/", 1)[-1] in ("BuildConfig", "R") or "/databinding/" in outer


def clean(text):
    """导出来的文字 -> 要写进仓库的行。一行一条规则：H（常用的方法）、S（启动时用的）、P（启动以后用的）加类名，或者只有类名。"""
    tests = test_classes()
    words = private_words()
    keep = set()
    for line in text.splitlines():
        line = line.strip()
        m = RULE.match(line)
        if not m:
            continue
        cls = m.group(2)
        if not cls.startswith(KEEP) or cls.startswith(TEST_LIBS):
            continue
        # 编译器给 lambda 起的名字带编号，调试版和正式版的编号不一样，写进来也对不上
        if "$$ExternalSyntheticLambda" in line or "$$Lambda" in line:
            continue
        low = line.lower()
        if any(w in low for w in words):
            continue
        outer = cls[1:-1].split("$")[0]
        if outer in tests or outer.endswith("Kt") and outer[:-2] in tests:
            continue
        keep.add(line)
    # 类的规则在前，方法的规则在后；各自按字母排，这样两次导出的差别一眼看得出来
    return sorted(keep, key=lambda l: ("->" in l, RULE.match(l).group(2), l))


def export():
    if "package:" not in emu("shell", "pm", "path", PKG, check=False):
        sys.exit(f"模拟器上没有装 {PKG}。先 python3 tools/emu.py test app.ocam.ui.FlavorTest 装一次。")
    print("清掉以前记下来的，冷启动 5 次")
    emu("shell", "am", "force-stop", PKG)
    emu("shell", "cmd", "package", "compile", "--reset", PKG)
    for _ in range(5):
        emu("shell", "am", "force-stop", PKG)
        emu("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", PKG + "/app.grapheneos.camera.ui.activities.MainActivity")      # 调试版有两个桌面入口（相机、自检）：指明开相机
        time.sleep(4)
    save()
    print("把功能走一遍（约 4 分钟）")
    r = subprocess.run([sys.executable, str(ROOT / "tools/emu.py"), "test", *WALK], capture_output=True, text=True, timeout=1800)
    out = r.stdout + r.stderr
    tail = out.strip().splitlines()[-1:]
    if r.returncode or not any(t.startswith("OK (") for t in tail):
        sys.exit("走一遍的测试没全过，不导出：\n" + out[-1500:])
    # 名字写错的测试不会报错，只会“跑了 0 条”：上面每一项都得真的跑到（第一次导出时就有一项因为名字错了没跑）
    for w in WALK:
        if w.split("#")[0] + ":" not in out or "OK (0 tests)" in out:
            sys.exit("走一遍的测试里有一项没跑到（名字对不对？）：%s\n%s" % (w, out[-800:]))
    # 测试跑完进程就没了，它记的那些在退出前已经存过；再冷启动一次，把最后一段也存下来
    emu("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", PKG + "/app.grapheneos.camera.ui.activities.MainActivity")      # 调试版有两个桌面入口（相机、自检）：指明开相机
    time.sleep(4)
    save()
    emu("shell", "pm", "dump-profiles", "--dump-classes-and-methods", PKG)
    text = emu("shell", "cat", f"/data/misc/profman/{PKG}-primary.prof.txt")
    emu("shell", "am", "force-stop", PKG)
    raw = ROOT / ".local/tmp/baseline-raw.txt"                # 原样留一份在本机，改了筛选的规矩不用重新走一遍
    raw.parent.mkdir(parents=True, exist_ok=True)
    raw.write_text(text, encoding="utf-8")
    write(text)


def write(text):
    lines = clean(text)
    ours = [l for l in lines if "Lapp/ocam/" in l]
    if len(lines) < 500 or len(ours) < 50:
        sys.exit(f"导出来的太少（一共 {len(lines)} 行，我们自己的 {len(ours)} 行），多半是没记上，不写进仓库。")
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"写好了：{OUT.relative_to(ROOT)}，{len(lines)} 行，其中我们自己的 {len(ours)} 行，上游的 {sum('Lapp/grapheneos/' in l for l in lines)} 行")


def save():
    """叫 App 把记下来的存盘（androidx.profileinstaller 带的入口，只有调试命令行叫得动）。"""
    out = emu("shell", "am", "broadcast", "-a", "androidx.profileinstaller.action.SAVE_PROFILE", f"{PKG}/androidx.profileinstaller.ProfileInstallReceiver", check=False)
    if "result=12" not in out:                           # 12 是它说“存好了”
        print("  存盘的入口没应声（" + out.strip().splitlines()[-1][:120] + "），等系统自己存")
        time.sleep(45)
    time.sleep(2)


def check():
    """仓库里的那一份：在不在；我们自己的和上游的类，源码里还找不找得到。"""
    if not OUT.is_file():
        sys.exit(f"还没有 {OUT.relative_to(ROOT)}。运行 uv run tools/baseline.py 导出。")
    lines = [l for l in OUT.read_text(encoding="utf-8").splitlines() if l.strip()]
    bad = [l for l in lines if not RULE.match(l)]
    if bad:
        sys.exit(f"有 {len(bad)} 行不是规则的样子，比如：{bad[0][:120]}")
    sources = {}
    for d in ["app/src/ocam/java", "app/src/main/java"]:
        base = ROOT / d
        for f in list(base.rglob("*.kt")) + list(base.rglob("*.java")):
            sources[str(f.relative_to(base).with_suffix(""))] = f.read_text(encoding="utf-8", errors="replace")
    gone = set()
    for l in lines:
        cls = RULE.match(l).group(2)[1:-1]
        if not cls.startswith(("app/ocam/", "app/grapheneos/camera/")):
            continue
        outer = cls.split("$")[0]
        pkg, name = outer.rsplit("/", 1)
        if outer in sources or (name.endswith("Kt") and outer[:-2] in sources) or generated(outer):
            continue
        # 一个文件里可以放好几个类：同一个包的文件里找得到这个名字也算在
        if not any(k.rsplit("/", 1)[0] == pkg and re.search(rf"\b(class|object|interface)\s+{re.escape(name)}\b", v) for k, v in sources.items()):
            gone.add(outer)
    tests = test_classes()
    leaked = sorted({RULE.match(l).group(2)[1:-1].split("$")[0] for l in lines} & tests)
    ours = sum("Lapp/ocam/" in l for l in lines)
    print(f"{OUT.relative_to(ROOT)}：{len(lines)} 行，我们自己的 {ours} 行")
    if leaked:
        sys.exit(f"里面混进了测试的类：{leaked[:5]}")
    if len(gone) > 0.1 * max(1, ours):
        sys.exit(f"有 {len(gone)} 个类在源码里找不到了（改了名或者删了），该重新导出：{sorted(gone)[:8]}")
    if gone:
        print(f"有 {len(gone)} 个类在源码里找不到了，下次顺手重新导出：{sorted(gone)[:8]}")
    print("通过")


if __name__ == "__main__":
    if sys.argv[1:] == ["check"]:
        check()
    elif sys.argv[1:] == ["again"]:                          # 不碰模拟器：拿仓库里的那一份按现在的规矩再筛一遍
        write(OUT.read_text(encoding="utf-8"))
    elif not sys.argv[1:]:
        export()
    else:
        sys.exit(__doc__)
