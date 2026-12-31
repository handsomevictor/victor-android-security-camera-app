# /// script
# requires-python = "==3.13.*"
# dependencies = ["c2pa-python==0.39.2", "cryptography==51.0.1", "numpy==2.5.5", "scipy==1.18.1", "opencv-python-headless==5.1.0.95", "galois==0.5.1", "numba==0.68.1", "llvmlite==0.50.0", "jpeglib==1.0.2", "pillow==13.0.0"]
# ///
"""手机端签的照片，拿到电脑上用参考代码和 c2patool 验（PLAN.md 的 F6-1 到 F6-5、F7-1、F7-2、F8-2）。

  uv run tools/signcheck.py 文件夹

文件夹是模拟器测试 SignOnDeviceTest 写出来的 signed-out/（先用 tools/emu.py 取回电脑）。里面有：
  core.jpg   签名之前的成品            a.jpg      正常签的
  fake.jpg   别人的钥匙签的，贴了我们的根证书和第二把公钥
  down.jpg   留着第二把公钥，去掉了第二签名
  nopq.jpg   这台设备不支持第二签名时签的
  f72.jpg    手机的钟调到 2020 年时签的（F7-2）
  info.json  指纹和时间说明
这些文件缺一个都算没过（down.jpg 例外：设备没有第二签名时本来就没有它）。
还会拿手机签的照片现做每一种已知的伪造（tools/attacks.py 的 FORGERIES），参考代码必须认得出。
全部通过退出码是 0。只打印结论和哈希，不打印照片内容。
"""
import base64
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import attacks                # noqa: E402
import ocam_ref as R          # noqa: E402
import sign_demo as S         # noqa: E402
from c2pa import C2paError    # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
C2PATOOL = ROOT / ".local/tools/c2patool/c2patool"
NOTE = "Time from phone clock; it can be changed. 时间来自手机时钟，可以被更改。"
BROKEN = (C2paError, ValueError)                        # 文件被改坏到读不出来、被认出是伪造的，参考代码只抛这两种（sign_demo.check 的说明）；别的错是脚本自己的毛病，不能当成“验不过”
problems, untested = [], []


def expect(ok, what):
    print(("通过  " if ok else "没过  ") + what)
    if not ok:
        problems.append(what)


def three(path, fingerprint):
    r = S.check(str(path), fingerprint)
    return r["没改过"], r["签名者属实"], r.get("第二签名")


def skip(what):
    print("没测  " + what)
    untested.append(what)


def record(path):
    return S.find_record(json.loads(S.Reader(str(path), context=S.cfg()).json()))


def refused(path, fingerprint):                         # 参考代码是不是拒绝了这个文件
    try:
        S.check(str(path), fingerprint)
    except BROKEN:
        return True
    return False


def find(data, needle, what):                           # 要改的那一处在文件的哪里；找不到就是这个脚本要跟着改
    at = data.find(needle)
    if at < 0:
        raise SystemExit("在成品里找不到%s，没法改它。检查脚本要跟着格式改" % what)
    return at + len(needle) // 2


def c2patool(path, *more):                              # 返回 c2patool 认定的状态：Valid、Trusted、Invalid
    r = subprocess.run([str(C2PATOOL), str(path), *more], capture_output=True, text=True)
    if r.returncode:
        return "读不出来"
    return json.loads(r.stdout).get("validation_state", "没有这一项")


def main(folder):
    d = pathlib.Path(folder)
    info = json.loads((d / "info.json").read_text(encoding="utf-8"))
    a, core = (d / "a.jpg").read_bytes(), (d / "core.jpg").read_bytes()
    fp = info["fingerprint"]
    has_pq = info["pq_where"] != "NONE"                 # 这台设备有没有第二签名（Android 17 以下没有）
    for name in ("fake.jpg", "nopq.jpg", "f72.jpg") + (("down.jpg",) if has_pq else ()):
        expect((d / name).exists(), "文件夹里有 %s" % name)
    tmp = pathlib.Path(tempfile.mkdtemp(dir=os.environ.get("TMPDIR")))
    try:
        # F6-1：两种办法都验得过
        expect(three(d / "a.jpg", fp) == (True, True, True if has_pq else None), "F6-1 参考代码：没改过、签名者属实%s，指纹和手机上显示的一致" % ("、第二签名都对" if has_pq else "（这台设备没有第二签名）"))
        expect(S.check(str(d / "a.jpg"), fp)["和公布的指纹一致"] is True, "F6-1 指纹一致")
        if C2PATOOL.exists():
            rec = record(d / "a.jpg")
            (tmp / "root.pem").write_text(rec["signer"])
            tool_ok = c2patool(d / "a.jpg") == "Valid"
            expect(tool_ok, "F6-1 c2patool：不给信任锚时是 Valid")
            expect(c2patool(d / "a.jpg", "trust", "--trust_anchors", str(tmp / "root.pem")) == "Trusted", "F6-1 c2patool：拿照片自带的根证书当信任锚时是 Trusted")
            expect(c2patool(d / "fake.jpg", "trust", "--trust_anchors", str(tmp / "root.pem")) != "Trusted", "F6-3 c2patool：别人的钥匙签的，拿它自称的根证书当信任锚也不是 Trusted")
        else:
            tool_ok = False
            expect(False, "F6-1 c2patool 没装：python3 tools/setup_local.py c2patool")

        # F6-4：去掉 C2PA 段，和签名前逐字节相同
        expect(R.strip_c2pa(a) == core, "F6-4 去掉 C2PA 段以后和签名前的文件逐字节相同")

        # F7-1：公开记录和 EXIF 里都写明时间可以被更改
        rec = record(d / "a.jpg")
        t = rec["time"]
        expect(t["source"] == "phone_clock" and t["changeable"] is True and t["note_zh"] == S.NOTE_ZH and t["note_en"] == S.NOTE_EN, "F7-1 公开记录里有 changeable 和中英文说明，和标准的字句一样")
        expect(t == info["time"], "F7-1 公开记录里的时间和手机上记的一样")
        from PIL import Image
        comment = Image.open(d / "a.jpg").getexif().get_ifd(0x8769).get(0x9286, b"")
        expect(comment[:8] == b"UNICODE\0" and comment[8:].decode("utf-16-be") == NOTE, "F7-1 EXIF 的 UserComment 里有那一句（Pillow 读的）")
        expect(len(rec["commitments"]) == 8 and all(len(base64.b64decode(c)) == 32 for c in rec["commitments"]), "公开记录里有 8 个承诺")
        expect("水印" not in json.dumps(rec, ensure_ascii=False) and "watermark" not in json.dumps(rec).lower(), "F6 第 3 条：公开部分不提隐形水印")

        # F6-2：六处各改 1 位，全部验不过
        root_der = S.der(rec["signer"])
        spots, p = {"画面": len(a) - 5000}, 2
        for m, s in R.segments(a):
            if m == 0xE1 and "EXIF" not in spots:
                spots["EXIF"] = p + 40
            if m == 0xEA and "锁盒" not in spots:
                spots["锁盒"] = p + 60
            p += len(s)
        spots["时间说明"] = find(a, t["phone"].encode(), "时间说明")
        spots["承诺"] = find(a, rec["commitments"][3].encode(), "承诺")
        spots["证书"] = find(a, root_der[len(root_der) // 2 - 16:len(root_der) // 2 + 16], "证书")
        for name, at in spots.items():
            x = bytearray(a)
            x[at] ^= 1
            (tmp / "bad.jpg").write_bytes(x)
            try:
                got = three(tmp / "bad.jpg", fp)
                caught = not got[0] and (name in ("时间说明", "承诺", "证书") or not has_pq or got[2] is False)      # 画面、锁盒、EXIF 要两个签名各自都发现
            except BROKEN:
                caught = True                           # 改坏到读不出来，也算验不过
            expect(caught, "F6-2 %s改 1 位，验不过" % name)
            if C2PATOOL.exists():                       # c2patool 连没改过的都不认时，它说“不对”不算数
                expect(tool_ok and c2patool(tmp / "bad.jpg") in ("Invalid", "读不出来"), "F6-2 %s改 1 位，c2patool 也验不过" % name)

        # F6-3：别人的钥匙签的，贴上我们的证书
        if (d / "fake.jpg").exists():
            got = three(d / "fake.jpg", fp)
            expect(got[1] is False and (not has_pq or got[2] is False), "F6-3 别的钥匙签的、贴了我们的证书：签名者不属实%s" % ("，第二签名也不对" if has_pq else ""))

        # F6-5：第二签名被去掉
        if not has_pq:
            skip("F6-5 去掉第二签名：这台设备本来就没有第二签名")
        elif (d / "down.jpg").exists():
            got = three(d / "down.jpg", fp)
            expect(got[0] is True and got[1] is True and got[2] is False, "F6-5 留着第二把公钥、去掉第二签名：判第二签名被去掉了")

        # F8-2：不支持第二签名的设备
        if (d / "nopq.jpg").exists():
            r = S.check(str(d / "nopq.jpg"), info["fingerprint_nopq"])
            expect(r["没改过"] and r["签名者属实"] and "第二签名" not in r and r["和公布的指纹一致"], "F8-2 不支持第二签名时：只有一个签名，照样验得过，指纹按没有第二把公钥算")

        # 两种已知的伪造办法，拿手机签的照片现做。没有第二把钥匙的那张最要紧：假记录连指纹都对得上
        for name, f in (("a.jpg", fp), ("nopq.jpg", info["fingerprint_nopq"])):
            if not (d / name).exists():
                continue
            for what, forge in attacks.FORGERIES:
                (tmp / "forged.jpg").write_bytes(forge(d / name, tmp))
                expect(refused(tmp / "forged.jpg", f), "伪造 %s：%s，参考代码认得出" % (name, what))

        # F7-2：手机的钟调到 2020 年时签的。照片里记的是 2020 年，写明不是自动对时；签名在电脑上照样验得过
        if (d / "f72.jpg").exists():
            r, t72 = S.check(str(d / "f72.jpg"), ""), record(d / "f72.jpg")["time"]
            expect(t72["phone"].startswith("2020-") and t72["phone_auto"] is False and t72["changeable"] is True, "F7-2 钟调到 2020 年：照片里记的就是 2020 年，phone_auto 是 false")
            expect(r["没改过"] and r["签名者属实"] and r.get("第二签名") in (None, True), "F7-2 钟调到 2020 年签的，电脑上验得过")
            if C2PATOOL.exists():
                expect(c2patool(d / "f72.jpg") == "Valid", "F7-2 钟调到 2020 年签的，c2patool 也验得过")
            other = t72.get("os_network") or t72.get("gnss")
            if other:
                import datetime
                gap = (datetime.datetime.fromisoformat(t72["phone"]) - datetime.datetime.fromisoformat(other.replace("Z", "+00:00"))).total_seconds()
                expect(gap < -120, "F7-2 照片里记了系统自己对的时间，和手机时间相差 %.0f 天，远超 2 分钟" % (-gap / 86400))
            else:
                skip("F7-2 相差多少：这台设备当时没有系统网络时间，也没有卫星时间")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    if problems:
        sys.exit("有 %d 条没过：%s" % (len(problems), "；".join(problems)))
    print("手机端签的照片，电脑上都验过了" + ("；%d 条没测，见上面" % len(untested) if untested else ""))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(sys.argv[1])
