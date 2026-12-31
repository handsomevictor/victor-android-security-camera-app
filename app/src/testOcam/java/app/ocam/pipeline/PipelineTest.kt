package app.ocam.pipeline

import app.ocam.Fixtures
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Random
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 暂存目录、照片编号、后台处理（F2）。相册、索引、做成品的那一步都用假的；真的在模拟器上测。 */
class PipelineTest {
    /** 测试里模拟“进程在这里被杀”：不是 Exception，处理的代码不会把它当成普通的出错接住。 */
    private class Killed : Error()

    private fun dir(): File = Files.createTempDirectory("ocam-stage").toFile()
    private fun id(i: Int) = "20261227_1015%02d_%03d".format(i / 1000, i % 1000)
    private fun jpgOf(seed: Int, n: Int = 300): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(n).also(Random(seed.toLong())::nextBytes) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    private fun metaOf(i: Int) = JSONObject().put("name", "IMG_${id(i)}.jpg").put("taken", 1_800_000_000_000L + i).put("no", i + 1).put("key_no", 7).put("key", "ab".repeat(32)).put("storage", "")

    /** 相机往暂存目录里放一张：先有拍摄信息，再写 JPEG，写完落盘。 */
    private fun shoot(stage: Stage, i: Int, jpg: ByteArray = jpgOf(i)): String {
        assertTrue(stage.create(id(i), metaOf(i)))
        stage.part(id(i)).writeBytes(jpg)
        assertTrue(stage.finish(id(i)))
        return id(i)
    }

    /** 假相册。同一个名字只有一份；写到一半被杀会留下一条 pending 的。 */
    private class FakeAlbum(val killAt: () -> Boolean = { false }) : Album {
        val files = LinkedHashMap<String, ByteArray>()
        val pending = HashSet<String>()
        val order = ArrayList<String>()
        var fail = false
        override fun publish(name: String, storage: String, file: File, sha256: String): String {
            if (fail) throw IOException("存储满了")
            val have = files[name]
            if (have != null && name !in pending && sha256(have).hex() == sha256) return "album://$name"
            files.remove(name); pending.remove(name)
            files[name] = file.readBytes().copyOf(file.length().toInt() / 2); pending += name       // 先 pending，写了一半
            if (killAt()) throw Killed()
            files[name] = file.readBytes(); pending -= name
            order += name
            return "album://$name"
        }
        override fun remove(uri: String) { files.remove(uri.removePrefix("album://")) }
    }

    private class FakeIndex : Index {
        val rows = LinkedHashMap<String, Row>()
        override fun put(row: Row) { rows[row.name] = row }
        override fun get(name: String) = rows[name]
        override fun all() = rows.values.toList()
    }

    /** 假的“做成品”：原图后面加 4 个字节，五步各报一次。 */
    private val maker = Maker { jpg, meta, at ->
        for (i in 1..5) at(i)
        Outcome(jpg + byteArrayOf(1, 2, 3, meta.getInt("no").toByte()), Kept.PROTECTED, true, ByteArray(16) { meta.getInt("no").toByte() }, true, null)
    }

    @Test fun `编号只认上游文件名里的那种时间，别的字符进不了暂存目录`() {
        val stage = Stage(dir())
        for (bad in listOf("", "a", "../x", "20261227_101500_12", "20261227_101500_1234", "20261227-101500-123", "20261227_101500_123/../x", "20261227_101500_123.json")) {
            try { stage.create(bad, JSONObject()); throw AssertionError("应该拒绝：$bad") } catch (e: IllegalArgumentException) { /* 对 */ }
            assertNull(stage.read(bad))
            assertFalse(stage.finish(bad))
            stage.remove(bad)
        }
        assertEquals(emptyList<String>(), stage.all())
    }

    @Test fun `相机写完才算数：没写完的、不完整的不处理，也不留垃圾`() {
        val d = dir()
        val stage = Stage(d)
        assertTrue(stage.create(id(1), metaOf(1)))
        assertFalse("同一张不能开两次", stage.create(id(1), metaOf(1)))
        assertEquals(emptyList<String>(), stage.ready())
        assertFalse("还没写", stage.finish(id(1)))
        for (broken in listOf(ByteArray(0), byteArrayOf(0xFF.toByte(), 0xD8.toByte()), jpgOf(1).copyOf(100), byteArrayOf(0) + jpgOf(1), jpgOf(1) + byteArrayOf(7))) {
            stage.create(id(2), metaOf(2))
            stage.part(id(2)).writeBytes(broken)
            assertFalse(stage.finish(id(2)))
            assertNull("不完整的要删干净", stage.read(id(2)))
            assertFalse(stage.part(id(2)).exists())
        }
        stage.part(id(1)).writeBytes(jpgOf(1) + ByteArray(5000))        // 末尾补 0 的也是完整的（F2-5）
        assertTrue(stage.finish(id(1)))
        assertTrue("做过了再调一次没关系", stage.finish(id(1)))
        assertEquals(listOf(id(1)), stage.ready())
        assertArrayEquals(jpgOf(1) + ByteArray(5000), stage.jpg(id(1)).readBytes())
        stage.remove(id(1))
        assertEquals(emptyList<String>(), d.list().orEmpty().toList())
    }

    @Test fun `重启以后：写完了还没改名的收下，没写完的删掉，没人要的文件清掉，编号文件留着`() {
        val d = dir()
        val stage = Stage(d)
        shoot(stage, 1)
        stage.create(id(2), metaOf(2)); stage.part(id(2)).writeBytes(jpgOf(2))                     // 写完了，还没来得及改名
        stage.create(id(3), metaOf(3)); stage.part(id(3)).writeBytes(jpgOf(3).copyOf(50))          // 写到一半
        stage.create(id(4), metaOf(4))                                                             // 还没开始写
        File(d, "${id(5)}.jpg").writeBytes(jpgOf(5))                                               // 没有拍摄信息的孤儿
        File(d, "${id(1)}.tmp").writeBytes(ByteArray(3))
        File(d, "junk").writeBytes(ByteArray(3))
        assertEquals(1, Counter(d).next("k"))
        Stage(d).recover()
        assertEquals(listOf(id(1), id(2)), Stage(d).ready())
        assertEquals(setOf("${id(1)}.json", "${id(1)}.jpg", "${id(2)}.json", "${id(2)}.jpg", Counter.NAME), d.list().orEmpty().toSet())
        assertEquals("编号接着数", 2, Counter(d).next("k"))
    }

    @Test fun `拍摄信息坏了读成没有，不会崩`() {
        val stage = Stage(dir())
        shoot(stage, 1)
        stage.meta(id(1)).writeText("{\"name\":")
        assertNull(stage.read(id(1)))
        assertNull(stage.update(id(1)) { it.put("x", 1) })
    }

    @Test fun `照片编号：每把钥匙各数各的，从 1 开始，不重复；文件坏了也不会重号`() {
        val d = dir()
        assertEquals(listOf(1, 2, 3), (1..3).map { Counter(d).next("a") })
        assertEquals(1, Counter(d).next("b"))
        assertEquals(4, Counter(d).next("a"))
        File(d, Counter.NAME).writeText("不是 JSON")
        assertEquals("索引里记得最大的是 4", 5, Counter(d).next("a", floor = 4))
        assertEquals(6, Counter(d).next("a", floor = 4))
        Fixtures.prop {
            checkAll(60, Arb.list(Arb.int(0..3), 1..40)) { who ->
                val dd = dir()
                val seen = HashMap<Int, ArrayList<Int>>()
                for (w in who) seen.getOrPut(w) { ArrayList() } += Counter(dd).next("key$w")
                for ((_, nos) in seen) assertEquals((1..nos.size).toList(), nos)
            }
        }
    }

    @Test fun `连拍 30 张：相册里正好 30 张，顺序和编号都对，暂存清空`() {
        val d = dir()
        val stage = Stage(d)
        val album = FakeAlbum()
        val index = FakeIndex()
        val done = ArrayList<String>()
        val ids = (0 until 30).map { shoot(stage, it) }
        assertEquals(0, Pipeline(stage, maker, album, index, done = { id, _ -> done += id }).drain())
        assertEquals(ids.map { "IMG_$it.jpg" }, album.order)
        assertEquals(ids, done)
        assertEquals((1..30).toList(), index.all().map { it.no })
        for ((i, r) in index.all().withIndex()) {
            assertEquals("album://IMG_${id(i)}.jpg", r.uri)
            assertEquals(sha256(album.files.getValue(r.name)).hex(), r.sha256)
            assertArrayEquals(jpgOf(i) + byteArrayOf(1, 2, 3, (i + 1).toByte()), album.files.getValue(r.name))
            assertEquals(Kept.PROTECTED, r.kept)
            assertEquals(ByteArray(16) { (i + 1).toByte() }.hex(), r.mark)
            assertEquals(7, r.keyNo)
        }
        assertEquals(emptyList<String>(), d.list().orEmpty().toList())
    }

    /** F2-2：在 8 步的每一步之后杀一次，再加“写相册写到一半”。重启以后一张不少、一张不多，内容对。 */
    @Test fun `在每一步之后强杀再重启：相册里一张不少，一张不多`() {
        for (step in 1..9) {
            val d = dir()
            val album = FakeAlbum(killAt = { false })
            val index = FakeIndex()
            val ids = (0 until 3).map { shoot(Stage(d), it) }
            var armed = true
            val killingAlbum = FakeAlbum(killAt = { step == 9 && armed.also { armed = false } })
            val a = if (step == 9) killingAlbum else album
            try {
                Pipeline(Stage(d), maker, a, index, at = { if (it == step && armed) { armed = false; throw Killed() } }).drain()
                throw AssertionError("第 $step 步之后应该被杀")
            } catch (e: Killed) { /* 进程没了 */ }
            // 重启：新的对象，同一个文件夹、同一个相册和索引
            Stage(d).recover()
            assertEquals("第 $step 步", 0, Pipeline(Stage(d), maker, a, index).drain())
            assertEquals("第 $step 步", ids.map { "IMG_$it.jpg" }.toSet(), a.files.keys)
            assertTrue("第 $step 步：不该留下 pending 的", a.pending.isEmpty())
            assertEquals("第 $step 步", 3, index.all().size)
            for ((i, r) in index.all().sortedBy { it.name }.withIndex()) {
                assertArrayEquals("第 $step 步", jpgOf(i) + byteArrayOf(1, 2, 3, (i + 1).toByte()), a.files.getValue(r.name))
                assertEquals(sha256(a.files.getValue(r.name)).hex(), r.sha256)
            }
            assertEquals("第 $step 步：暂存要清空", emptyList<String>(), d.list().orEmpty().toList())
        }
    }

    @Test fun `随便拍几张、随便在哪几步被杀多少次，最后相册和索引都正好是拍的那几张`() = Fixtures.prop {
        checkAll(120, Arb.int(1..6), Arb.list(Arb.int(1..9), 0..8), Arb.long()) { n, kills, seed ->
            val d = dir()
            val g = Random(seed)
            var armed = false
            var step = 0
            val album = FakeAlbum(killAt = { step == 9 && armed.also { armed = false } })
            val index = FakeIndex()
            var shot = 0
            fun run() {
                Stage(d).recover()
                while (shot < n && g.nextBoolean()) shoot(Stage(d), shot++)                 // 处理的同时还在拍
                try { Pipeline(Stage(d), maker, album, index, at = { if (it == step && armed) { armed = false; throw Killed() } }).drain() } catch (e: Killed) { /* 重启 */ }
            }
            for (k in kills) { step = k; armed = true; run() }
            armed = false
            while (shot < n) shoot(Stage(d), shot++)
            run()
            assertEquals((0 until n).map { "IMG_${id(it)}.jpg" }.toSet(), album.files.keys)
            assertTrue(album.pending.isEmpty())
            assertEquals(n, index.all().size)
            // 死在“做成品”那五步里不到 3 次的，一定是保护好的；到了 3 次，那一张可能当成“每次都崩”，原图进相册
            val mayGiveUp = kills.count { it <= 5 } >= Pipeline.MAX_TRIES
            for (i in 0 until n) {
                val got = album.files.getValue("IMG_${id(i)}.jpg")
                val kept = index.get("IMG_${id(i)}.jpg")!!.kept
                if (kept == Kept.PROTECTED) assertArrayEquals(jpgOf(i) + byteArrayOf(1, 2, 3, (i + 1).toByte()), got)
                else { assertTrue(mayGiveUp); assertArrayEquals(jpgOf(i), got) }
            }
            assertEquals(emptyList<String>(), d.list().orEmpty().toList())
        }
    }

    @Test fun `不是崩溃死的（被系统回收、重启手机）不算在照片头上：多少次以后照样保护`() {
        val d = dir()
        val album = FakeAlbum()
        val index = FakeIndex()
        shoot(Stage(d), 0)
        repeat(10) {
            val p = Pipeline(Stage(d), maker, album, index, at = { throw Killed() })
            p.forgive()
            try { p.drain(); throw AssertionError("应该被杀") } catch (e: Killed) { /* 重启 */ }
        }
        val p = Pipeline(Stage(d), maker, album, index)
        p.forgive()
        assertEquals(0, p.drain())
        assertEquals(Kept.PROTECTED, index.all().single().kept)
    }

    @Test fun `相册暂时写不了：照片留在暂存里，后面的照做，能写了再补上`() {
        val d = dir()
        val stage = Stage(d)
        val album = FakeAlbum()
        val index = FakeIndex()
        shoot(stage, 0); shoot(stage, 1)
        album.fail = true
        assertEquals(2, Pipeline(stage, maker, album, index).drain())
        assertEquals(listOf(id(0), id(1)), stage.ready())
        album.fail = false
        assertEquals(0, Pipeline(stage, maker, album, index).drain())
        assertEquals(2, album.files.size)
        assertEquals(Kept.PROTECTED, index.get("IMG_${id(0)}.jpg")!!.kept)        // 等过几次不算“每次都崩”，照样是保护好的
    }

    @Test fun `每次做到同一张进程就没了：第 4 次不再试，原图进相册，标未保护，后面的不受影响`() {
        val d = dir()
        val album = FakeAlbum()
        val index = FakeIndex()
        shoot(Stage(d), 0); shoot(Stage(d), 1)
        val deadly = Maker { jpg, meta, at -> if (meta.getInt("no") == 1) throw Killed() else maker.make(jpg, meta, at) }
        repeat(Pipeline.MAX_TRIES) {
            try { Pipeline(Stage(d), deadly, album, index).drain(); throw AssertionError("应该被杀") } catch (e: Killed) { /* 重启 */ }
        }
        assertEquals(0, Pipeline(Stage(d), deadly, album, index).drain())
        val first = index.get("IMG_${id(0)}.jpg")!!
        assertEquals(Kept.UNPROTECTED, first.kept)
        assertEquals("retries", first.error)
        assertFalse(first.signed)
        assertNull(first.mark)
        assertArrayEquals("相册里是相机给的原图", jpgOf(0), album.files.getValue(first.name))
        assertEquals(Kept.PROTECTED, index.get("IMG_${id(1)}.jpg")!!.kept)
    }

    @Test fun `做成品的那一步抛了没料到的异常：照片不丢，原图进相册`() {
        val d = dir()
        val album = FakeAlbum()
        val index = FakeIndex()
        shoot(Stage(d), 0)
        assertEquals(0, Pipeline(Stage(d), { _, _, _ -> throw IllegalStateException("带着照片里的内容") }, album, index).drain())
        val r = index.all().single()
        assertEquals(Kept.UNPROTECTED, r.kept)
        assertEquals("错误里只有是哪一类，没有异常的文字", "make:IllegalStateException", r.error)
        assertArrayEquals(jpgOf(0), album.files.getValue(r.name))
    }

    @Test fun `处理到一半，用户把这张删了：不会再冒出来`() {
        val d = dir()
        val stage = Stage(d)
        val album = FakeAlbum()
        shoot(stage, 0)
        val p = Pipeline(stage, { jpg, meta, at -> stage.remove(id(0)); maker.make(jpg, meta, at) }, album, FakeIndex())
        assertEquals(0, p.drain())
        assertEquals(emptyList<String>(), d.list().orEmpty().toList())
        assertTrue(album.files.isEmpty())
        // 刚进相册、还没记下来的那一刻删的：相册里那份也要拿掉
        shoot(stage, 1)
        val late = object : Album {
            override fun publish(name: String, storage: String, file: File, sha256: String): String = album.publish(name, storage, file, sha256).also { stage.remove(id(1)) }
            override fun remove(uri: String) = album.remove(uri)
        }
        assertEquals(0, Pipeline(stage, maker, late, FakeIndex()).drain())
        assertTrue(album.files.isEmpty())
        assertEquals(emptyList<String>(), d.list().orEmpty().toList())
    }
}
