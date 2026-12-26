#!/usr/bin/env python3
"""测试自己也要考：把手机端的 Kotlin 和 C++ 故意改坏，每一处都必须有单元测试变红（PLAN.md 7.6）。

  python3 tools/mutate_kt.py          全部试一遍，约 15 分钟
  python3 tools/mutate_kt.py 3 9      只试第 3 和第 9 处

改法照 tools/test_ref.py 的 MUTANTS，一处对一处；参考代码里还没轮到手机端做的（写字、签名）先不列。
改的是工作区里的文件，试完马上改回去；中途被打断也会改回去。只用标准库。
"""
import os
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = "app/src/ocam/"
KEYS, BOX = SRC + "java/app/ocam/crypto/Keys.kt", SRC + "java/app/ocam/crypto/Lockbox.kt"
MARK, BCH, SEG = SRC + "java/app/ocam/mark/Mark128.kt", SRC + "java/app/ocam/mark/Bch.kt", SRC + "java/app/ocam/mark/Segments.kt"
JPEG = SRC + "cpp/ocam_jpeg.cpp"

# 名字，文件，原来的写法，改坏的写法，跑哪些测试
MUTANTS = [
    ("恢复密钥不查校验", KEYS, 'return if (of(rk).substring(5).replace("-", "") == s) rk else null', "return rk", "app.ocam.crypto.*"),
    ("不认写成 O 的 0", KEYS, ".replace('O', '0')", "", "app.ocam.crypto.*"),
    ("经度偏一点", MARK, "q(lon!!, -180.0, 360.0)", "q(lon!!, -179.99, 360.0)", "app.ocam.mark.MarkTest"),
    ("水印不查校验", MARK, "b.copyOfRange(13, 16))) return null", "b.copyOfRange(13, 16))) Unit", "app.ocam.mark.MarkTest"),
    ("纠错只试翻 1 位", BCH, "if (bestTwo < best) {", "if (bestTwo < best && false) {", "app.ocam.mark.MarkTest"),
    ("每张照片用同一个盐", BOX, "val salt = ByteArray(16).also(random::nextBytes)", "val salt = ByteArray(16)", "app.ocam.*"),
    ("锁盒不补齐长度", BOX, "json.copyOf(json.size + (1024 - json.size % 1024) % 1024)", "json.copyOf(json.size)", "app.ocam.crypto.*"),
    ("承诺里漏了长度", BOX, "ByteBuffer.allocate(4).putInt(value.size).array(), value)", "ByteArray(0), value)", "app.ocam.crypto.*"),
    ("锁盒的第二个长度不核对", BOX, "if (m < 16 || 28L + n + m != blob.size.toLong())", "if (m < 16 || 28L + n + m > blob.size.toLong())", "app.ocam.crypto.*"),
    ("段长多 1", SEG, "private const val PART = 65533 - 6 - 4", "private const val PART = 65534 - 6 - 4", "app.ocam.mark.JpegTest"),
    ("锁盒的段缺了也不管", SEG, "if (parts.size != maxOf(count, 0))", "if (false)", "app.ocam.mark.JpegTest"),
    ("不认垫了 FF 的标记", SEG, "while (u8(b, p + 1) == 0xFF) p++", "", "app.ocam.mark.*"),
    ("方向 7 转错", JPEG, "{0, 0, 0, 2, 2, 1, 3, 3, 1}", "{0, 0, 0, 2, 2, 1, 3, 1, 1}", "app.ocam.mark.*"),
    ("超出范围也照改", JPEG, "if (c1 > 1023 || c1 < -1023) e = 0;", "if (false) e = 0;", "app.ocam.mark.JpegTest"),
    ("补丁的大数标记差 1", JPEG, "(e > 127 || e < -127)", "(e > 128 || e < -128)", "app.ocam.mark.JpegTest"),
]


def gradle(tests):
    r = subprocess.run(["nice", "-n", "10", "./gradlew", "-q", ":app:testOcamDebugUnitTest", "--tests", tests], cwd=ROOT, capture_output=True, text=True)
    out = r.stdout + r.stderr
    return r.returncode, "There were failing tests" in out, out


def main(which):
    todo = [(i, m) for i, m in enumerate(MUTANTS, 1) if not which or i in which]
    for _, (name, file, old, new, _) in todo:           # 先全部查一遍：要改的地方必须正好有一处，不然等于没考
        n = (ROOT / file).read_text(encoding="utf-8").count(old)
        if n != 1:
            sys.exit("%s：%s 里要改的那一句有 %d 处，应该正好 1 处。代码改过了，这张表要跟着改" % (name, file, n))
    missed = []
    for i, (name, file, old, new, tests) in todo:
        f = ROOT / file
        good = f.read_text(encoding="utf-8")
        try:
            f.write_text(good.replace(old, new), encoding="utf-8")
            code, red, out = gradle(tests)
        finally:
            f.write_text(good, encoding="utf-8")
        if code != 0 and red:
            print("%2d 发现了    %s" % (i, name), flush=True)
        elif code != 0:
            print("%2d 没编译过  %s（这一处的改法要重写）\n%s" % (i, name, out[-1500:]), flush=True)
            missed.append(name)
        else:
            print("%2d 没发现    %s" % (i, name), flush=True)
            missed.append(name)
    if missed:
        sys.exit("有 %d 处没发现：%s。先补测试" % (len(missed), "、".join(missed)))
    print("故意改坏 %d 处，全部被发现" % len(todo))


if __name__ == "__main__":
    if any(not a.isdigit() for a in sys.argv[1:]):
        sys.exit(__doc__)
    os.environ.setdefault("TMPDIR", str(ROOT / ".local/tmp"))
    main({int(a) for a in sys.argv[1:]})
