#!/usr/bin/env python3
"""测试自己也要考：把手机端的 Kotlin 和 C++ 故意改坏，每一处都必须有单元测试变红（PLAN.md 7.6）。

  python3 tools/mutate_kt.py          全部试一遍，约 15 分钟
  python3 tools/mutate_kt.py 3 9      只试第 3 和第 9 处

改法照 tools/test_ref.py 的 MUTANTS，一处对一处；参考代码里还没轮到手机端做的（写字、签名）先不列。
改的是工作区里的文件，试完马上改回去；中途被打断也会改回去。只用标准库。
"""
import os
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = "app/src/ocam/"
KEYS, BOX = SRC + "java/app/ocam/crypto/Keys.kt", SRC + "java/app/ocam/crypto/Lockbox.kt"
MARK, BCH, SEG = SRC + "java/app/ocam/mark/Mark128.kt", SRC + "java/app/ocam/mark/Bch.kt", SRC + "java/app/ocam/mark/Segments.kt"
JPEG, PHOTO = SRC + "cpp/ocam_jpeg.cpp", SRC + "java/app/ocam/mark/Photo.kt"
JPG, SELF = SRC + "java/app/ocam/mark/Jpg.kt", SRC + "java/app/ocam/ui/SelfTest.kt"
RECORD, CERTS, RING = SRC + "java/app/ocam/sign/Record.kt", SRC + "java/app/ocam/sign/Certs.kt", SRC + "java/app/ocam/crypto/KeyRing.kt"
EXIF = SRC + "java/app/ocam/mark/Exif.kt"
BUSY = SRC + "java/app/ocam/Busy.kt"
RESULTS = "app/build/test-results/testOcamDebugUnitTest"

# 名字，文件，原来的写法，改坏的写法，跑哪些测试，该由谁发现（别的测试碰巧变红不算）。
# “该由谁发现”一项一项用空格隔开：写 类名，或者 类名#测试名里的几个字（测试名里有空格的话，挑没有空格的一段）
MUTANTS = [
    ("恢复密钥不查校验", KEYS, 'return if (of(rk).substring(5).replace("-", "") == s) rk else null', "return rk", "app.ocam.crypto.*", "KeysTest"),
    ("不认写成 O 的 0", KEYS, ".replace('O', '0')", "", "app.ocam.crypto.*", "KeysTest"),
    ("经度偏一点", MARK, "q(lon!!, -180.0, 360.0)", "q(lon!!, -179.99, 360.0)", "app.ocam.mark.MarkTest", "MarkTest"),
    ("水印不查校验", MARK, "b.copyOfRange(13, 16))) return null", "b.copyOfRange(13, 16))) Unit", "app.ocam.mark.MarkTest", "MarkTest"),
    ("纠错只试翻 1 位", BCH, "if (bestTwo < best) {", "if (bestTwo < best && false) {", "app.ocam.mark.MarkTest", "MarkTest"),
    ("每张照片用同一个盐", BOX, "val salt = ByteArray(16).also(random::nextBytes)", "val salt = ByteArray(16)", "app.ocam.*", "LockboxTest JpegTest"),
    ("锁盒不补齐长度", BOX, "json.copyOf(json.size + (1024 - json.size % 1024) % 1024)", "json.copyOf(json.size)", "app.ocam.crypto.*", "LockboxTest"),
    ("承诺里漏了长度", BOX, "ByteBuffer.allocate(4).putInt(value.size).array(), value)", "ByteArray(0), value)", "app.ocam.crypto.*", "LockboxTest"),
    ("锁盒的第二个长度不核对", BOX, "if (m < 16 || 28L + n + m != blob.size.toLong())", "if (m < 16 || 28L + n + m > blob.size.toLong())", "app.ocam.crypto.*", "LockboxTest"),
    ("段长多 1", SEG, "private const val PART = 65533 - 6 - 4", "private const val PART = 65534 - 6 - 4", "app.ocam.mark.JpegTest", "JpegTest#随便多长的数据"),
    ("锁盒的段缺了也不管", SEG, "if (parts.size != maxOf(count, 0))", "if (false)", "app.ocam.mark.JpegTest", "JpegTest#少一段"),
    ("不认垫了 FF 的标记", SEG, "while (u8(b, p + 1) == 0xFF) p++", "", "app.ocam.mark.*", "JpegTest GoldenTest"),
    ("方向 7 转错", JPEG, "{0, 0, 0, 2, 2, 1, 3, 3, 1}", "{0, 0, 0, 2, 2, 1, 3, 1, 1}", "app.ocam.mark.*", "JpegTest GoldenTest"),
    ("超出范围也照改", JPEG, "if (c1 > 1023 || c1 < -1023) e = 0;", "if (false) e = 0;", "app.ocam.mark.JpegTest", "JpegTest"),
    ("还原以后不核对原图的哈希", PHOTO, "sha256(out).hex() == want)", "true)", "app.ocam.mark.JpegTest", "JpegTest#搬到另一张照片上"),
    ("不完整的照片也照样处理", PHOTO, 'if (j.warnings > 0) throw IOException("照片文件不完整")', "", "app.ocam.mark.JpegTest", "JpegTest#截断的照片"),
    ("补丁的大数标记差 1", JPEG, "(e > 127 || e < -127)", "(e > 128 || e < -128)", "app.ocam.mark.JpegTest", "JpegTest"),
    ("失效的图照样给用", JPG, "h != 0L && epoch == mine", "h != 0L", "app.ocam.mark.JpegTest", "JpegTest#就失效"),
    ("温控读不到也算达标", SELF, "hottest in 0 until SEVERE", "hottest < SEVERE", "app.ocam.ui.*", "SelfTestTest#温控读不到"),
    ("点了停下还把 16 块跑完", SELF, "if (stop) throw Cancelled(); embed.embed(y, m)", "embed.embed(y, m)", "app.ocam.ui.*", "SelfTestTest#下一块就不再过网络"),
    ("读水印读到一半停不下来", SELF, "if (stop) throw Cancelled(); extract.extract(rgb)", "extract.extract(rgb)", "app.ocam.ui.*", "SelfTestTest#下一块也不再过网络"),
    # 下面两处在写 JPEG 的输出里。小样张不到 64K，走不到扩容，所以要靠用真照片的那几组测试
    ("写 JPEG 扩容以后从头写", JPEG, "s->pub.next_output_byte = s->out.data() + old;", "s->pub.next_output_byte = s->out.data();", "app.ocam.mark.*", "GoldenTest BigPhotoTest RealModelTest"),
    ("写完 JPEG 不去掉没用到的尾巴", JPEG, "s->out.resize(s->out.size() - s->pub.free_in_buffer);", "s->out.resize(s->out.size());", "app.ocam.mark.*", "GoldenTest BigPhotoTest RealModelTest"),
    ("太慢也算达标", SELF, "wrong == 0 && median + signMedian <= LIMIT_MS && hottest", "wrong == 0 && hottest", "app.ocam.ui.*", "SelfTestTest#太慢就不算达标"),
    ("签名动了照片也算对", SELF, "mark?.no == i && signedRight", "mark?.no == i", "app.ocam.ui.*", "SelfTestTest#签名动了照片的内容"),
    ("签名的时间不算进去", SELF, "median + signMedian <= LIMIT_MS", "median <= LIMIT_MS", "app.ocam.ui.*", "SelfTestTest#带签名的自检"),
    ("钥匙的情况不查白名单", SELF, "require(SIGNING_KEYS.containsAll(signing.keys))", "require(true)", "app.ocam.ui.*", "SelfTestTest#钥匙的情况里多带一项"),
    # 第 3 步：钥匙、签名、时间说明里电脑上测得到的部分。钥匙库和 C2PA 库只在设备上有，那一半的改坏检查记在 docs/TESTS.md
    ("指纹不算第二把公钥", RECORD, "if (pqPub == null || pqPub.isEmpty()) ByteArray(32) else sha256(pqPub)).hex()", "ByteArray(32)).hex()", "app.ocam.sign.*", "RecordTest#标准答案 RecordTest#指纹"),
    ("第二签名不管时间说明", RECORD, "+ timeHash + sha256(rootDer)", "+ ByteArray(32) + sha256(rootDer)", "app.ocam.sign.*", "RecordTest#标准答案 RecordTest#第二签名签的内容"),
    ("第二签名不管是谁的根证书", RECORD, "+ timeHash + sha256(rootDer)", "+ timeHash + ByteArray(32)", "app.ocam.sign.*", "RecordTest#标准答案 RecordTest#第二签名签的内容"),
    ("时间说明的哈希不算是不是自动对时", RECORD, 'if (phoneAuto) "1" else "0"', '"1"', "app.ocam.sign.*", "RecordTest#标准答案 RecordTest#时间说明改任何一项"),
    ("时间说明不写可以被更改", RECORD, '.put("changeable", true)', '.put("changeable", false)', "app.ocam.sign.*", "RecordTest#读回来不变 RecordTest#公开记录的样子"),
    ("公开记录从所有声明里找", RECORD, "while (label != null && manifests.has(label) && seen.add(label)) {", "for (k in manifests.keys()) records(manifests.getJSONObject(k)).firstOrNull()?.let { return it }\n        while (label != null && manifests.has(label) && seen.add(label)) {", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("多余的声明也认", RECORD, 'require(manifests.length() == seen.size) { "照片里有多余的声明" }', "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("一个声明里两条记录也认", RECORD, 'require(got.size == 1) { "一个声明里有两条公开记录" }', "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("来料不看是不是 parentOf", RECORD, 'up.optJSONObject(0)?.opt("relationship") == "parentOf"', "true", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("来料有两个就跟第一个走", RECORD, "if (up != null && up.length() == 1 && up.optJSONObject(0)", "if (up != null && up.length() >= 1 && up.optJSONObject(0)", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("记录在别的声明里只当没有", RECORD, 'require(manifests.keys().asSequence().none { k -> manifests.optJSONObject(k)?.let(::records)?.isNotEmpty() == true }) { "公开记录不在签名管着的声明里" }', "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("新版本写的记录说成格式不对", RECORD, "if (v > 1) throw NewerRecord()", "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("版本写成 true、文字也认", RECORD, '(record.opt("v") as? Number)?.toDouble() ?: throw IllegalArgumentException("公开记录的格式不对")', 'record.optDouble("v", if (record.optBoolean("v")) 1.0 else 0.0)', "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("记录里各项的格式不查", RECORD, "require(v == 1.0 && good(record))", "require(v == 1.0)", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("承诺的长度不查", RECORD, "(0 until 8).forEach { raw(com.opt(it), 32) }", "(0 until 8).forEach { require(com.opt(it) is String) }", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("base64 有第二种写法也认", RECORD, "require(bytes.size == size && Base64.getEncoder().encodeToString(bytes) == text)", "require(bytes.size == size)", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("第二签名的算法不查", RECORD, "require(pq.opt(\"alg\") == PQ_ALG)", "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("第二把公钥的长度不查", RECORD, 'raw(pq.opt("pub"), SoftPq.PUB_BYTES)', 'require(pq.opt("pub") is String)', "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("第二签名的长度不查", RECORD, 'if (!pq.isNull("sig")) raw(pq.opt("sig"), SoftPq.SIG_BYTES)', "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("记录里的时间说明不查", RECORD, 'TimeStatement.parse(record.opt("time") as? JSONObject ?: throw IllegalArgumentException())', "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("时间说明不查来源", RECORD, 'if (o.opt("source") != "phone_clock" || o.opt("changeable") != true) throw bad', 'if (o.opt("changeable") != true) throw bad', "app.ocam.sign.*", "RecordTest#找公开记录 RecordTest#时间说明改任何一项"),
    ("时间说明不查写没写可以更改", RECORD, 'if (o.opt("source") != "phone_clock" || o.opt("changeable") != true) throw bad', 'if (o.opt("source") != "phone_clock") throw bad', "app.ocam.sign.*", "RecordTest#找公开记录 RecordTest#时间说明改任何一项"),
    ("自动对时不是布尔值就当成关", RECORD, 'val auto = o.opt("phone_auto") as? Boolean ?: throw bad', 'val auto = o.opt("phone_auto") as? Boolean ?: false', "app.ocam.sign.*", "RecordTest#找公开记录 RecordTest#时间说明改任何一项"),
    ("时间不查有没有这一天", RECORD, "return mo in 1..12 && d in 1..days[mo - 1] && h <= 23 && mi <= 59 && sec <= 59", "return mo in 1..12 && d in 1..31 && h <= 23 && mi <= 59 && sec <= 59", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("闰年只看能不能被 4 整除", RECORD, "if (y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)) 29 else 28", "if (y % 4 == 0) 29 else 28", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("时区差多少都认", RECORD, "if (!real(m) || om > 59 || oh * 60 + om > 18 * 60) throw bad", "if (!real(m)) throw bad", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("手机时间后面多出字也认", RECORD, "val m = PHONE_TIME.matchEntire(phone) ?: throw bad", "val m = PHONE_TIME.find(phone) ?: throw bad", "app.ocam.sign.*", "RecordTest#找公开记录 RecordTest#时间说明里的三个时间"),
    ("核对时间不查格式", RECORD, "?.takeIf { x -> UTC_TIME.matchEntire(x)?.let(::real) == true } ?: throw bad", "?: throw bad", "app.ocam.sign.*", "RecordTest#找公开记录 RecordTest#时间说明里的三个时间"),
    ("signer 只数 BEGIN CERTIFICATE 有几个", RECORD, 'val m = (if (signer.length <= SIGNER_MOST) ONE_CERT.matchEntire(signer) else null) ?: throw IllegalArgumentException("signer 不是正好一张证书")', 'val m = ONE_CERT.find(signer)?.takeIf { Regex("BEGIN CERTIFICATE").findAll(signer).count() == 1 } ?: throw IllegalArgumentException("signer 不是正好一张证书")', "app.ocam.sign.*", "RecordTest#signer"),
    ("signer 里的证书不查样子", RECORD, "require(Base64.getEncoder().encodeToString(der) == text && rootShape(der))", "require(Base64.getEncoder().encodeToString(der) == text)", "app.ocam.sign.*", "RecordTest#signer"),
    ("signer 的 base64 有第二种写法也认", RECORD, "require(Base64.getEncoder().encodeToString(der) == text && rootShape(der))", "require(rootShape(der))", "app.ocam.sign.*", "RecordTest#signer"),
    # 根证书的模板，一处一处拿掉，照 tools/test_ref.py 的 SIGN_MUTANTS。公钥和两个钥匙编号“总长度对不对”没列：长度写在前面那几个固定的字节里，拿掉了结论也不变
    ("证书：DER 的长度有长的写法也认", RECORD, "                require(n >= 0x80)\n", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：DER 的长度前面垫 0 也认", RECORD, " && b[p + 2].toInt() != 0)", ")", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：序号不查", RECORD, " && uint(f[1], 20)", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：正整数是 0、前面多垫 0 也认", RECORD, " && (c[0].toInt() != 0 || (c.size > 1 && c[1] < 0))", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：负数也认", RECORD, " && c[0] >= 0", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：版本不查", RECORD, 'f[0].all.contentEquals(hexBytes("a003020102"))', "f[0].tag == 0xA0", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：里面的签名算法不查", RECORD, " && f[2].all.contentEquals(ALG)", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：外面的签名算法不查", RECORD, "            alg.all.contentEquals(ALG) && sig.tag == 3", "            sig.tag == 3", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：签发者的名字不查", RECORD, " && f[3].all.contentEquals(NAME)", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：主体的名字不查", RECORD, " && f[5].all.contentEquals(NAME)", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：有效期不查", RECORD, " && certTime(times[0]) && certTime(times[1])", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：时间不查有没有这一刻", RECORD, " && TimeStatement.realTime(y, v[1], v[2], v[3], v[4], v[5])", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：2050 年以前用四位年份也认", RECORD, "return (x.tag == 0x17 || y >= 2050) && ", "return ", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：公钥是哪条曲线不查", RECORD, " && starts(f[6].all, SPKI, 96)", " && f[6].all.size == SPKI.size + 96", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：能不能签发证书那一项不查", RECORD, " && e[0].contentEquals(EXTS[0])", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：用途那一项不查", RECORD, " && e[1].contentEquals(EXTS[1])", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：自己的钥匙编号那一项不查", RECORD, " && starts(e[2], EXTS[2], 20)", " && e[2].size == EXTS[2].size + 20", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：签发者的钥匙编号那一项不查", RECORD, " && starts(e[3], EXTS[3], 20)", " && e[3].size == EXTS[3].size + 20", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：两个钥匙编号不比", RECORD, "            e[2].copyOfRange(e[2].size - 20, e[2].size).contentEquals(e[3].copyOfRange(e[3].size - 20, e[3].size)) &&\n", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：扩展项多一个也认", RECORD, "map { it.all }.also { require(it.size == 4) }", "map { it.all }.also { require(it.size >= 4) }", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：待签的内容多一项也认", RECORD, "tlv(tbs.body).also { require(it.size == 8) }", "tlv(tbs.body).also { require(it.size >= 8) }", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：扩展项外面那一层的标记不查", RECORD, "            f[7].tag == 0xA3 && box.tag == 0x30", "            box.tag == 0x30", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：签名里的两个数不查", RECORD, " && uint(rs[0], 49) && uint(rs[1], 49)", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：签名里多一个数也认", RECORD, "tlv(pair.body).also { require(it.size == 2) }", "tlv(pair.body).also { require(it.size >= 2) }", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：签名那一段有不用的位也认", RECORD, " && sig.body[0].toInt() == 0", "", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：后面多一个字节也认", RECORD, "val top = tlv(der).single()", "val top = tlv(der).first()", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：最外面那一层的标签不查", RECORD, "top.tag == 0x30 && tbs.tag == 0x30 && f[0]", "tbs.tag == 0x30 && f[0]", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：待签内容那一层的标签不查", RECORD, "top.tag == 0x30 && tbs.tag == 0x30 && f[0]", "top.tag == 0x30 && f[0]", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：有效期那一层的标签不查", RECORD, "f[4].tag == 0x30 && certTime(times[0])", "certTime(times[0])", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：扩展项里面那一层的标签不查", RECORD, "f[7].tag == 0xA3 && box.tag == 0x30 && ", "f[7].tag == 0xA3 && ", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：签名里那一对数外面的标签不查", RECORD, " && pair.tag == 0x30 && uint(rs[0], 49)", " && uint(rs[0], 49)", "app.ocam.sign.*", "RecordTest#signer"),
    ("证书：时间不看长度，两种写法串着用也认", RECORD, "if ((x.tag != 0x17 || x.body.size != 13) && (x.tag != 0x18 || x.body.size != 15)) return false", "if (x.tag != 0x17 && x.tag != 0x18) return false", "app.ocam.sign.*", "RecordTest#signer"),
    ("signer 多长都收", RECORD, "(if (signer.length <= SIGNER_MOST) ONE_CERT.matchEntire(signer) else null)", "ONE_CERT.matchEntire(signer)", "app.ocam.sign.*", "RecordTest#signer"),
    ("signer 的上限多一个字符", RECORD, "const val SIGNER_MOST = 4096", "const val SIGNER_MOST = 4097", "app.ocam.sign.*", "RecordTest#signer"),
    ("清单不是对象只当没有", RECORD, 'val manifests = all as? JSONObject ?: throw IllegalArgumentException("清单的格式不对")', "val manifests = all as? JSONObject ?: return null", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("清单里的声明不是对象也往下走", RECORD, 'require(manifests.keys().asSequence().all { manifests.opt(it) is JSONObject }) { "清单的格式不对" }', "", "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("时间说明：去掉首尾空白再比", RECORD, 'if (o.opt("note_zh") != NOTE_ZH || o.opt("note_en") != NOTE_EN) throw bad',
     'if ((o.opt("note_zh") as? String)?.trim() != NOTE_ZH || (o.opt("note_en") as? String)?.trim() != NOTE_EN) throw bad', "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("时间说明：先归一（NFKC）再比", RECORD, 'if (o.opt("note_zh") != NOTE_ZH || o.opt("note_en") != NOTE_EN) throw bad',
     'if (listOf("note_zh" to NOTE_ZH, "note_en" to NOTE_EN).any { (k, v) -> java.text.Normalizer.normalize(o.optString(k), java.text.Normalizer.Form.NFKC) != java.text.Normalizer.normalize(v, java.text.Normalizer.Form.NFKC) }) throw bad', "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("时间说明：英文那句不分大小写", RECORD, 'if (o.opt("note_zh") != NOTE_ZH || o.opt("note_en") != NOTE_EN) throw bad',
     'if (o.opt("note_zh") != NOTE_ZH || !(o.opt("note_en") as? String).equals(NOTE_EN, ignoreCase = true)) throw bad', "app.ocam.sign.*", "RecordTest#找公开记录"),
    ("时间说明：中文那句不查", RECORD, 'if (o.opt("note_zh") != NOTE_ZH || o.opt("note_en") != NOTE_EN) throw bad', 'if (o.opt("note_en") != NOTE_EN) throw bad', "app.ocam.sign.*", "RecordTest#找公开记录 RecordTest#时间说明改任何一项"),
    ("时间说明：英文那句不查", RECORD, 'if (o.opt("note_zh") != NOTE_ZH || o.opt("note_en") != NOTE_EN) throw bad', 'if (o.opt("note_zh") != NOTE_ZH) throw bad', "app.ocam.sign.*", "RecordTest#找公开记录 RecordTest#时间说明改任何一项"),
    ("去掉 C2PA 段：开头不是 FFD8 也认", SEG, "if (u16(b, 0) != 0xFFD8) bad()", "if (b.size < 2) bad()", "app.ocam.sign.*", "RecordTest#头的结构对不对"),
    ("去掉 C2PA 段：段不是 FF 开头也认", SEG, "if (u8(b, p) != 0xFF) bad()", "", "app.ocam.sign.*", "RecordTest#头的结构对不对"),
    ("去掉 C2PA 段：头里出现 00、01 也认", SEG, "if (m == 0 || m == 1 || m in 0xD0..0xD9) bad()", "if (m in 0xD0..0xD9) bad()", "app.ocam.sign.*", "RecordTest#头的结构对不对"),
    ("去掉 C2PA 段：头里出现 D0 到 D9 也认", SEG, "if (m == 0 || m == 1 || m in 0xD0..0xD9) bad()", "if (m == 0 || m == 1) bad()", "app.ocam.sign.*", "RecordTest#头的结构对不对"),
    ("去掉 C2PA 段：两个字节都没有就冒出别的异常", SEG, "        val segs = walk(jpg)                                            // 先走一遍：头的结构不对（连两个字节都没有也算）在这里抛 IOException\n        val out = java.io.ByteArrayOutputStream(jpg.size)\n        out.write(jpg, 0, 2)\n",
     "        val out = java.io.ByteArrayOutputStream(jpg.size)\n        out.write(jpg, 0, 2)\n        val segs = walk(jpg)\n", "app.ocam.sign.*", "RecordTest#头的结构对不对"),
    ("signer 前后别的空白也当空白", RECORD, r'-----END CERTIFICATE-----[ \t\r\n]*")', r'-----END CERTIFICATE-----\\s*")', "app.ocam.sign.*", "RecordTest#signer"),
    ("签名的格式不查长度", RECORD, 'require(p == der.size) { "签名的格式不对" }', "", "app.ocam.sign.*", "RecordTest#DER"),
    ("证书的签名不挑 s 小的那一种", CERTS, "override fun getSignature(): ByteArray = lowS(inner.signature, n)", "override fun getSignature(): ByteArray = inner.signature", "app.ocam.sign.*", "CertsTest#根证书正好是验证时认的那个样子"),
    ("证书从生成那一刻起才有效", CERTS, "val from = Date.from(VALID_FROM)", "val from = Date.from(now)", "app.ocam.sign.*", "CertsTest#根证书和签名证书"),
    ("签名证书不带组织名", CERTS, '"O=$ORG_NAME,CN=$LEAF_NAME"', '"CN=$LEAF_NAME"', "app.ocam.sign.*", "CertsTest#根证书和签名证书"),
    ("签名证书也能签证书", CERTS, "if (ca) BasicConstraints(0) else BasicConstraints(false)", "BasicConstraints(0)", "app.ocam.sign.*", "CertsTest#扩展项"),
    ("去掉 C2PA 段其实没去掉", SEG, "(if (s.marker == 0xEB) s.start else s.end) - from", "s.end - from", "app.ocam.sign.*", "SignPureTest#只少了"),
    ("导入旧的恢复密钥换掉了当前这把", RING, "current = entries.isEmpty()))", "current = true))", "app.ocam.crypto.KeyRingTest", "KeyRingTest#导入旧的不会换掉当前这把"),
    ("已经有的恢复密钥再导入一遍，也说导入了", RING, "if (entries.any { it.rk.contentEquals(rk) }) return false", "if (entries.any { it.rk.contentEquals(rk) }) return true", "app.ocam.crypto.KeyRingTest", "KeyRingTest#导入旧的不会换掉当前这把 KeyRingTest#清空以后先导入旧的"),
    ("读旧照片只试当前这把恢复密钥", RING, "for (rk in all()) {", "for (rk in all().take(1)) {", "app.ocam.crypto.KeyRingTest", "KeyRingTest#两把恢复密钥各封一只锁盒"),
    ("恢复密钥明文写进文件", RING, "Base64.getEncoder().encodeToString(wrap.seal(e.rk))", "Base64.getEncoder().encodeToString(e.rk)", "app.ocam.crypto.KeyRingTest", "KeyRingTest#文件里没有明文的恢复密钥"),
    ("坏掉的恢复密钥文件当成没有", RING, 'if (out.count { it.current } != 1) throw IOException("恢复密钥的文件坏了")', "", "app.ocam.crypto.KeyRingTest", "KeyRingTest#文件坏了"),
    ("成品的 EXIF 里不写时间说明", PHOTO, "if (exifNote == null) Segments.miniExif(meta.orientation) else Exif.segment(meta.orientation, exifNote)", "Segments.miniExif(meta.orientation)", "app.ocam.mark.GoldenTest", "GoldenTest#带时间说明的成品"),
    ("EXIF 的说明按错的字节序写", EXIF, "comment.toByteArray(Charsets.UTF_16BE)", "comment.toByteArray(Charsets.UTF_16LE)", "app.ocam.mark.ExifTest", "ExifTest#写进去的方向和说明读得回来"),
    # 后台处理给界面让路（F25 第 2 条）
    ("手指按着也不等", BUSY, "fun now(): Boolean = touching || clock() - shotAt < AFTER_SHUTTER", "fun now(): Boolean = clock() - shotAt < AFTER_SHUTTER", "app.ocam.BusyTest", "BusyTest#whileAFingerIsDown"),
    ("手指不抬就等四倍那么久", BUSY, "while (now() && clock() - start < AT_MOST) sleep(20)", "while (now() && clock() - start < AT_MOST * 4) sleep(20)", "app.ocam.BusyTest", "BusyTest#aFingerThatNeverLifts"),
    ("按了快门不等", BUSY, "fun shutter() { shotAt = clock() }", "fun shutter() { }", "app.ocam.BusyTest", "BusyTest#rightAfterTheShutter"),
    ("录像时不歇", BUSY, "if (recording && !now()) { sleep(WHILE_RECORDING); return clock() - start }", "", "app.ocam.BusyTest", "BusyTest#whileRecording"),
    ("录像时一直等", BUSY, "if (recording && !now()) { sleep(WHILE_RECORDING); return clock() - start }", "while (recording && clock() - start < AT_MOST) sleep(20)", "app.ocam.BusyTest", "BusyTest#whileRecording"),
]


def gradle(tests):
    r = subprocess.run(["nice", "-n", "10", "./gradlew", "-q", ":app:testOcamDebugUnitTest", "--tests", tests], cwd=ROOT, capture_output=True, text=True)
    out = r.stdout + r.stderr
    return r.returncode, "There were failing tests" in out, out


def red():                                              # 变红的测试：(类名, 测试名)
    found = []
    for f in sorted((ROOT / RESULTS).glob("TEST-*.xml")):
        for m in re.finditer(r'<testcase name="([^"]*)" classname="([^"]*)"[^>]*>\s*<(?:failure|error)\b', f.read_text(encoding="utf-8", errors="replace")):
            found.append((m[2].rsplit(".", 1)[-1], m[1]))
    return found


def main(which):
    todo = [(i, m) for i, m in enumerate(MUTANTS, 1) if not which or i in which]
    for _, (name, file, old, new, _, _) in todo:           # 先全部查一遍：要改的地方必须正好有一处，不然等于没考
        n = (ROOT / file).read_text(encoding="utf-8").count(old)
        if n != 1:
            sys.exit("%s：%s 里要改的那一句有 %d 处，应该正好 1 处。代码改过了，这张表要跟着改" % (name, file, n))
    missed = []
    for i, (name, file, old, new, tests, who) in todo:
        f = ROOT / file
        good = f.read_text(encoding="utf-8")
        try:
            f.write_text(good.replace(old, new), encoding="utf-8")
            code, failed, out = gradle(tests)
            by = [(c, t) for c, t in red() if any(c == w.split("#")[0] and w.partition("#")[2] in t for w in who.split())] if failed else []
        finally:
            f.write_text(good, encoding="utf-8")
        if code != 0 and by:
            print("%2d 发现了    %s  ← %s" % (i, name, "；".join("%s：%s" % b for b in by[:2])[:150]), flush=True)
        elif code != 0 and failed:
            print("%2d 没发现    %s（变红的不是该管它的 %s，是碰巧：%s）" % (i, name, who, "；".join("%s：%s" % b for b in red()[:2])[:150]), flush=True)
            missed.append(name)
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
