# /// script
# requires-python = "==3.13.*"
# dependencies = ["c2pa-python==0.39.2", "cryptography==51.0.1", "numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0"]
# ///
"""后台处理经不经得起被杀（PLAN.md 的 F2-2、F2-3）。在模拟器上的调试版里真的把进程杀掉，再看相册。

  uv run tools/kill_test.py            全部：8 个位置各杀一次，拍完切走并锁屏，拍完马上重启，照片刚进相册就重启
  uv run tools/kill_test.py 3 6        只杀第 3、第 6 步
  uv run tools/kill_test.py away       只测“拍完切走、锁屏”
  uv run tools/kill_test.py reboot     只测“拍完马上重启”（把模拟器硬关掉再开机）
  uv run tools/kill_test.py reboot-late  只测“照片刚进相册就重启”

先要 python3 tools/emu.py up，并且装好调试版（python3 tools/emu.py test 会装）。
做法：调试版里有一个只有调试命令行能用的入口（app/src/ocamDebug 的 DebugReceiver），把 testdata/golden 里的两张照片当成刚拍的送进去，
让处理在第几步之后把自己的进程杀掉。然后先等 20 秒，看系统会不会自己把 App 叫起来接着处理（WorkManager）；不会就重新打开 App。
照片要在限定的时间里出现在相册里。最后核对：相册里正好是送进去的那几张，没有多的，没有半截的；索引里的哈希和相册里的文件一致；取回电脑用参考代码验签名。
照片都假装是 2031 年拍的，测完删掉。只打印结论和哈希。全部通过退出码是 0。
"""
import hashlib
import json
import pathlib
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import sign_demo as S         # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
PKG = "app.ocam.dev"
OUT = f"/sdcard/Android/data/{PKG}/files"
PHOTOS = ["real.jpg", "o6.jpg"]
BASE = 1_925_000_000_000                                # 2031 年元旦前后；一张比一张晚一秒
STEPS = ["隐形水印", "锁盒和补丁", "签名", "联网时间戳", "读回验证", "写进相册", "记索引", "删暂存"]
GRACE = 20                                              # 进程被杀以后，先等系统这么多秒，看它会不会自己接着做
LIMIT = 120                                             # 重新打开 App 以后，这么多秒里一步都没往前做，就算卡死了。F2-2 只要求“一张不少、一张不多”，没有时限；
                                                        # 调试版在模拟器上处理一张要 8 到 25 秒，重新打开相机时预览还会抢 CPU，量到过 23 到 57 秒；
                                                        # 电脑同时忙着别的事时量到过两张 140 秒以上（照片没丢，只是慢）。所以看的是“还在不在往前做”，不是总共多久
CAP = 600                                               # 一直在往前做，最多也只等这么久
problems = []


def emu(*args, check=True, timeout=120):
    r = subprocess.run([sys.executable, str(ROOT / "tools/emu.py"), "adb", *args], capture_output=True, text=True, timeout=timeout)
    if check and r.returncode:
        sys.exit(f"模拟器上的命令没成功：{' '.join(args[:4])}\n{(r.stdout + r.stderr)[-600:]}")
    return r.stdout


def cast(action, *extras):
    # --include-stopped-packages：App 刚被“强行停止”过（装包、别的脚本 force-stop）以后处在“已停止”状态，
    # 系统不给它送广播，直到有人打开它。不带这一项，整个第一项就是对着一个收不到命令的 App 在测
    emu("shell", "am", "broadcast", "-a", f"app.ocam.debug.{action}", "-p", PKG, "--receiver-foreground", "--include-stopped-packages", *extras)


def expect(ok, what):
    print(("通过  " if ok else "没过  ") + what)
    if not ok:
        problems.append(what)
    return ok


def names():
    stamp = lambda i: time.strftime("%Y%m%d_%H%M%S", time.localtime((BASE + i * 1000) / 1000))    # noqa: E731
    return [f"IMG_{stamp(i)}_000.jpg" for i in range(len(PHOTOS))]


def in_album():
    """系统相册里名字带 2031 的、已经写完的照片。问的是系统，不碰 App。"""
    out = emu("shell", "content", "query", "--uri", "content://media/external/images/media", "--projection", "_display_name", "--where", "\"_display_name LIKE '%IMG_2031%'\"", check=False)
    return sorted(line.split("_display_name=")[1].strip() for line in out.splitlines() if "_display_name=" in line)


def wipe_album():
    """从系统这一侧把 2031 年的测试照片删干净。断电以后系统会把刚写的照片重新登记成“没有主人的”，App 自己看不到，也就删不掉。"""
    emu("shell", "content", "delete", "--uri", "content://media/external/images/media", "--where", "\"_display_name LIKE '%IMG_2031%'\"", check=False)


def alive():
    return emu("shell", "pidof", PKG, check=False).strip() != ""


def state(tmp):
    emu("shell", "rm", "-f", f"{OUT}/debug/state.json", check=False)
    cast("DUMP")
    for _ in range(40):
        time.sleep(.5)
        f = pathlib.Path(tmp) / "state.json"
        f.unlink(missing_ok=True)
        if subprocess.run([sys.executable, str(ROOT / "tools/emu.py"), "adb", "pull", f"{OUT}/debug/state.json", str(f)], capture_output=True).returncode == 0 and f.exists():
            return json.loads(f.read_text(encoding="utf-8"))
    sys.exit("调试入口没有回话：装的是调试版吗？")


def death(step):
    """进程是怎么没的。True：做完第 step 步以后照我们写的自己杀的；不是的话，返回系统日志里说的原因。"""
    ours = emu("logcat", "-d", "-s", "ocam:I", check=False)
    if f"crash-at {step}" in ours:
        return True
    if "inject " not in ours:
        return "照片根本没送进去：调试入口没收到广播，进程没起来过"
    log = emu("logcat", "-d", check=False)
    told =[line.split(": ", 1)[-1][:200] for line in log.splitlines() if PKG in line and any(k in line for k in ("Killing", "ANR in", "has died", "Force stopping", "lowmemorykiller"))]
    return "；".join(told[-3:]) or "系统日志里没说"


def prepare():
    emu("logcat", "-c", check=False)                    # 每一项从空的系统日志开始：出了事查原因时，看到的都是这一项的
    cast("CLEAN")
    wipe_album()
    cast("DEFAULTS")
    time.sleep(1)
    emu("shell", "am", "kill", PKG, check=False)        # 每次都从一个刚启动的进程开始：上一轮留在后台的进程可能被系统冻住
    time.sleep(1)
    emu("shell", "rm", "-rf", f"{OUT}/inject")
    emu("shell", "mkdir", "-p", f"{OUT}/inject")
    for i, p in enumerate(PHOTOS):
        emu("push", str(ROOT / "testdata/golden" / p), f"{OUT}/inject/{i:02d}.jpg")
    if in_album():
        sys.exit("相册里还有上次留下的 2031 年的照片，删不掉")


def progress():
    """调试版每做完一步在日志里记一行。行数在涨，就是还在往前做。"""
    return emu("logcat", "-d", "-s", "ocam:I", check=False).count(" done")


def wait_album(want, seconds, first=False, patient=False):
    """等相册里正好是 want 这几张。first：只等其中第一张出现。返回等了多久，没等到返回 None。

    patient：seconds 不是总时间，是“这么久一步都没往前做”才放弃；一直在往前做就接着等，最多 CAP 秒。
    """
    start = last = time.time()
    seen = progress() if patient else 0
    while True:
        got = in_album()
        if got == want or (first and want[0] in got):
            return time.time() - start
        now = time.time()
        if patient:
            n = progress()
            if n != seen:
                seen, last = n, now
            if now - last >= seconds or now - start >= CAP:
                return None
        elif now - start >= seconds:
            return None
        time.sleep(2)


def check_result(tmp, what, power_cut=False):
    """相册、索引、暂存三处对得上，取回来的照片验得过。

    power_cut：这一项是硬断电。断电时系统自己的相册登记可能还没落盘，开机后它会照着磁盘上的文件重新登记一遍，这样的照片没有“主人”，
    App 自己查不到它（文件还在相册里，谁都看得到）。所以断电的两项里，App 看到的可以比系统相册少，但不能多，也不能有重复的。
    """
    want, before = names(), len(problems)
    time.sleep(3)                                       # 进了相册以后还有“记索引、删暂存”两步
    s = state(tmp)
    album = {a["name"]: a for a in s["album"]}
    expect(in_album() == want, f"{what}：系统相册里正好是送进去的 {len(want)} 张，没有多的")
    if power_cut:
        expect(set(album) <= set(want) and len(s["album"]) == len(album), f"{what}：App 自己看到的没有多出来的，也没有重复的")
        for n in sorted(set(want) - set(album)):
            print(f"记一笔  {what}：{n} 断电后被系统重新登记，App 自己查不到它了（文件在相册里，下面照样取回来验）")
    else:
        expect(sorted(album) == want and len(s["album"]) == len(want), f"{what}：App 自己看到的也正好是这 {len(want)} 张")
    expect(all(a["pending"] == 0 for a in s["album"]), f"{what}：相册里没有写到一半的")
    expect(s["stage"] == [], f"{what}：暂存清空了")
    index = {r["name"]: r for r in s["index"]}
    expect(sorted(index) == want, f"{what}：索引里正好 {len(want)} 行")
    for n in want:
        row, a = index.get(n), album.get(n)
        if not row:
            continue
        f = pathlib.Path(tmp) / n
        f.unlink(missing_ok=True)
        emu("pull", f"/sdcard/DCIM/Camera/{n}", str(f), check=False)
        got = hashlib.sha256(f.read_bytes()).hexdigest() if f.exists() else ""
        expect(row["sha256"] == got and (a is None or (a["sha256"] == got and a["uri"] == row["uri"])), f"{what}：{n} 索引里记的就是相册里这一份（SHA-256 {got[:16]}…）")
        expect(row["kept"] == "PROTECTED" and row["signed"], f"{what}：{n} 是保护好的（{row['kept']}，出过的错：{row['error']}）")
        try:
            r = S.check(str(f), row["fingerprint"])
            expect(r["没改过"] and r["签名者属实"] and r.get("第二签名") is not False, f"{what}：{n} 取回电脑，参考代码验得过")
        except Exception as e:                          # noqa: BLE001
            expect(False, f"{what}：{n} 取回电脑，参考代码验得过（{type(e).__name__}）")
    numbers = [index[n]["no"] for n in want if n in index]
    expect(numbers == list(range(numbers[0], numbers[0] + len(numbers))) if numbers else False, f"{what}：编号连续 {numbers}")
    if len(problems) > before:                          # 没过时把看到的写出来，不然清场以后就查不到了
        print("      当时看到的：相册 %s；暂存 %s；索引 %s；系统相册 %s" % (
            [(a["name"], a["pending"]) for a in s["album"]], s["stage"], [(r["name"], r["kept"], r["error"]) for r in s["index"]], in_album()))


def kill_at(step, tmp):
    what = f"第 {step} 步（{STEPS[step - 1]}）之后强杀"
    prepare()
    cast("CRASH_AT", "--ei", "step", str(step))
    cast("INJECT", "--el", "base", str(BASE))
    # 进程死没死，看的是 App 自杀前写的那一行日志，不是“现在还有没有这个进程”：
    # 系统发现进程死了，十几毫秒就会把它重新叫起来接着做（这是好事），每秒查一次进程根本看不见它死过
    died = False
    for _ in range(60):
        time.sleep(1)
        if death(step) is True or not alive():
            died = True
            break
    if not expect(died, f"{what}：进程确实被杀了"):
        scene(tmp, what)
        return
    why = death(step)
    if why is not True:                                 # 进程没了，但不是做完这一步以后自己杀的：这一项等于没测到，照实说
        expect(False, f"{what}：进程是做完这一步以后自己杀的（系统日志里说的是：{why}）")
        scene(tmp, what)
        return
    # F2-2 要的是“重启后一张不少，一张不多”。先给系统一点时间：它自己把 App 叫起来接着做（WorkManager）最好，用了多久记下来；
    # 没有就像用户那样重新打开 App。模拟器上系统常常迟迟不跑排着的任务，所以这一段只记录，不算过不过
    took = wait_album(names(), GRACE)
    if took is not None:
        print(f"      系统自己把 App 叫起来做完了，用了 {took:.0f} 秒")
    else:
        emu("shell", "am", "start", "-n", f"{PKG}/app.grapheneos.camera.ui.activities.MainActivity")
        took = wait_album(names(), LIMIT, patient=True)
        emu("shell", "input", "keyevent", "KEYCODE_HOME", check=False)
    if expect(took is not None, f"{what}：重新打开 App，照片都出现在相册里" + (f"（用了 {took:.0f} 秒）" if took is not None else f"（{LIMIT} 秒没有往前做，或者超过了 {CAP} 秒；现在相册里有 {in_album()}）")):
        if took > LIMIT:
            print(f"记一笔  {what}：用了 {took:.0f} 秒，比平时的 23 到 57 秒慢得多。照片没丢；多半是电脑同时在忙别的")
        check_result(tmp, what)
    else:
        scene(tmp, what)


def scene(tmp, what):
    """没等到照片时把现场留下来：进程在不在、暂存里每张停在哪一步、系统日志里和我们有关的最后几百行（日志只留在本机的 .local/ 里）。"""
    was = alive()
    s = state(tmp)
    log = emu("logcat", "-d", check=False)              # 每一项开头清过日志，这里是这一项从头到尾的
    keep = [line for line in log.splitlines() if any(k in line for k in ("ocam", "WM-", "lowmemorykiller", "ActivityManager: Process", "Killing", "ANR in", "has died", "am_proc", "JobScheduler", "freez", "Freez", "FATAL"))
            and "com.android.commands.content" not in line]
    out = ROOT / ".local/tests/logs" / time.strftime("kill-scene-%m%d-%H%M%S.txt")
    out.parent.mkdir(parents=True, exist_ok=True)
    exits = emu("shell", "dumpsys", "activity", "exit-info", PKG, check=False)      # 系统自己记的“这个进程最近几次是怎么没的”，不怕日志被冲掉
    out.write_text("\n".join(keep[-1500:]) + "\n\n==== 系统记的进程退出原因 ====\n" + "\n".join(exits.splitlines()[:80]), encoding="utf-8")
    print("      现场：进程%s；暂存 %s；索引 %s；日志在 %s" % ("在" if was else "不在", s.get("stage_info", s["stage"]), [(r["name"], r["kept"], r["error"]) for r in s["index"]], out.relative_to(ROOT)))


def away(tmp):
    what = "拍完立刻切走、锁屏"
    prepare()
    emu("shell", "am", "start", "-n", f"{PKG}/app.grapheneos.camera.ui.activities.MainActivity")
    time.sleep(3)
    cast("INJECT", "--el", "base", str(BASE))
    emu("shell", "input", "keyevent", "KEYCODE_HOME")
    emu("shell", "input", "keyevent", "KEYCODE_SLEEP")
    took = wait_album(names(), 60)
    emu("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    emu("shell", "input", "keyevent", "KEYCODE_MENU", check=False)
    if expect(took is not None, f"{what}：照片 1 分钟内出现在相册里" + (f"（用了 {took:.0f} 秒）" if took is not None else "")):
        check_result(tmp, what)


def settle(tmp, seconds):
    """等 App 把手上的事做完：暂存空了。返回等了多久，没等到返回 None。"""
    start = time.time()
    while time.time() - start < seconds:
        if state(tmp)["stage"] == []:
            return time.time() - start
        time.sleep(2)
    return None


def reboot(tmp, when):
    """when：early 是照片刚交给后台、还没开始处理就断电；late 是照片刚进相册就断电，那时“记索引、删暂存”多半还没落盘。"""
    what = "拍完立刻重启" if when == "early" else "照片刚进相册就重启"
    prepare()
    cast("CRASH_AT", "--ei", "step", "0")               # 不杀：让重启来打断
    cast("INJECT", "--el", "base", str(BASE))
    if when == "early":
        time.sleep(1.5)
    elif wait_album(names(), 90) is None:
        return expect(False, f"{what}：断电之前照片就没进相册")
    # 这台模拟器收到重启命令会直接退出，所以关掉再开。关是硬关，相当于突然断电，比正常重启更严：没落盘的东西都会丢
    tool = [sys.executable, str(ROOT / "tools/emu.py")]
    subprocess.run(tool + ["down"], capture_output=True, timeout=120)
    r = subprocess.run(tool + ["up"], capture_output=True, text=True, timeout=600)
    if r.returncode:
        sys.exit("模拟器重启以后没起来\n" + (r.stdout + r.stderr)[-400:])
    emu("shell", "input", "keyevent", "KEYCODE_WAKEUP", check=False)
    emu("shell", "input", "keyevent", "KEYCODE_MENU", check=False)
    start = time.time()                                 # F2-3 说的是“拍完立刻重启，解锁后 1 分钟内出现”：按第一张算；送进去的是两张，第二张再给 1 分钟
    one = wait_album(names(), 60, first=True)
    expect(one is not None, f"{what}：开机解锁后 1 分钟内出现在相册里" + (f"（第一张用了 {one:.0f} 秒）" if one is not None else f"（现在相册里有 {in_album()}）"))
    took = wait_album(names(), 120 - (time.time() - start)) if one is not None else None
    if expect(took is not None, f"{what}：两张 2 分钟内都在相册里" + (f"（共用了 {time.time() - start:.0f} 秒）" if took is not None else f"（现在相册里有 {in_album()}）")):
        done = settle(tmp, 90)                          # 断电前已经进了相册的，开机后 App 还要把没落盘的那几步补上，照片“在相册里”不等于做完了
        expect(done is not None, f"{what}：开机后 90 秒内把剩下的事做完（暂存清空）" + (f"（又用了 {done:.0f} 秒）" if done is not None else ""))
        check_result(tmp, what, power_cut=True)


def main():
    todo = sys.argv[1:] or [str(i) for i in range(1, 9)] + ["away", "reboot", "reboot-late"]
    with tempfile.TemporaryDirectory(dir=str(ROOT / ".local/tmp") if (ROOT / ".local/tmp").exists() else None) as tmp:
        for t in todo:
            if t == "away":
                away(tmp)
            elif t in ("reboot", "reboot-late"):
                reboot(tmp, "late" if t == "reboot-late" else "early")
            elif t.isdigit() and 1 <= int(t) <= 8:
                kill_at(int(t), tmp)
            else:
                sys.exit(__doc__)
        cast("CLEAN")
        wipe_album()
    print(f"\n{'全部通过' if not problems else '没过 ' + str(len(problems)) + ' 条'}")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
