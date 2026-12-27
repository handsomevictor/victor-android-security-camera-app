package app.ocam.crypto

import app.ocam.Fixtures.prop
import app.ocam.Fixtures.raw16
import io.kotest.property.Arb
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 恢复密钥的保管（F8 第 6、8 条，F8-3、F8-4 的逻辑）。手机上加密用的是钥匙库里的钥匙，这里用一把假的。 */
class KeyRingTest {
    /** 假的加密钥匙，只用于测试：每次测试现生成，不保存。 */
    private class FakeWrap : Wrap {
        private val fakeKey = ByteArray(32).also(SecureRandom()::nextBytes)
        private val random = SecureRandom()
        override fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also(random::nextBytes)
            return iv + Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(fakeKey, "AES"), GCMParameterSpec(128, iv)); doFinal(plain) }
        }
        override fun open(sealed: ByteArray): ByteArray = try {
            Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(fakeKey, "AES"), GCMParameterSpec(128, sealed.copyOf(12))); doFinal(sealed, 12, sealed.size - 12) }
        } catch (e: java.security.GeneralSecurityException) {
            throw IOException("解不开", e)
        }
    }

    private fun dir(): File = Files.createTempDirectory("ocam-ring").toFile().also { it.deleteOnExit() }

    @Test fun `第一次用时生成一把，以后每次都是它；重新打开文件还是它`() {
        val d = dir(); val wrap = FakeWrap()
        val ring = KeyRing(File(d, "recovery.json"), wrap)
        assertEquals(0, ring.size)
        val rk = ring.current()
        assertEquals(16, rk.size)
        assertArrayEquals(rk, ring.current())
        assertEquals(1, ring.size)
        assertFalse(ring.saved)
        val again = KeyRing(File(d, "recovery.json"), wrap)
        assertArrayEquals(rk, again.current())
        assertEquals(1, again.size)
        assertFalse(File(d, "recovery.json.tmp").exists())
    }

    @Test fun `文件里没有明文的恢复密钥`() = prop {
        checkAll(50, raw16) { rk ->
            val d = dir()
            val ring = KeyRing(File(d, "recovery.json"), FakeWrap())
            ring.import(rk)
            val bytes = File(d, "recovery.json").readBytes()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse(text.contains(String(rk, Charsets.ISO_8859_1)))
            assertFalse(text.contains(rk.hex()))
            assertFalse(text.contains(java.util.Base64.getEncoder().encodeToString(rk).trimEnd('=')))
            assertFalse(text.contains(RecoveryText.of(rk)))
        }
    }

    @Test fun `导入旧的不会换掉当前这把；重复导入不算；全部列出来时当前的排最前`() = prop {
        checkAll(60, Arb.list(raw16, 1..5)) { old ->
            val d = dir(); val wrap = FakeWrap()
            val ring = KeyRing(File(d, "recovery.json"), wrap)
            val mine = ring.current()
            val distinct = old.distinctBy { it.hex() }.filterNot { it.contentEquals(mine) }
            val seen = hashSetOf(mine.hex())
            for (rk in old) assertEquals("没见过的才算导入了", seen.add(rk.hex()), ring.import(rk))
            for (rk in old + mine) assertFalse("重复导入不算", ring.import(rk))
            assertArrayEquals(mine, ring.current())
            assertEquals(1 + distinct.size, ring.size)
            val all = KeyRing(File(d, "recovery.json"), wrap).all()      // 重新打开也一样
            assertArrayEquals(mine, all[0])
            assertEquals((distinct + mine).map { it.hex() }.toSet(), all.map { it.hex() }.toSet())
        }
    }

    @Test fun `清空以后先导入旧的：旧的成为当前这把，算保存过`() {
        val ring = KeyRing(File(dir(), "recovery.json"), FakeWrap())
        val old = ByteArray(16) { (it * 7 + 1).toByte() }
        assertTrue(ring.import(old))
        assertFalse(ring.import(old))
        assertArrayEquals(old, ring.current())
        assertTrue(ring.saved)
    }

    @Test fun `两把恢复密钥各封一只锁盒，两只都打得开；没有对应的那一把就打不开`() {
        val d = dir(); val wrap = FakeWrap()
        val ring = KeyRing(File(d, "recovery.json"), wrap)
        val first = ring.current()
        val a = Lockbox.seal(Keys.derive(first), mapOf("note" to "\"第一把\""), byteArrayOf(1, 2, 3)).blob
        val second = ByteArray(16).also(SecureRandom()::nextBytes)
        val b = Lockbox.seal(Keys.derive(second), mapOf("note" to "\"第二把\""), byteArrayOf(4)).blob
        assertEquals("\"第一把\"", ring.open(a)!!.opened.box.getValue("note").value)
        assertNull(ring.open(b))                                        // 还没导入第二把
        assertTrue(ring.import(second))
        assertEquals("\"第二把\"", ring.open(b)!!.opened.box.getValue("note").value)
        assertEquals("\"第一把\"", ring.open(a)!!.opened.box.getValue("note").value)
        assertArrayEquals(byteArrayOf(4), ring.open(b)!!.opened.patch)
        assertNotNull(KeyRing(File(d, "recovery.json"), wrap).open(b))
        try { ring.open(byteArrayOf(1, 2, 3)); throw AssertionError("格式不对应该报错") } catch (e: BadLockbox) { /* 对 */ }
    }

    @Test fun `保存过的标记只标当前这把，重新打开还在`() {
        val d = dir(); val wrap = FakeWrap()
        val ring = KeyRing(File(d, "recovery.json"), wrap)
        ring.current()
        assertFalse(ring.saved)
        ring.markSaved()
        assertTrue(ring.saved)
        assertTrue(KeyRing(File(d, "recovery.json"), wrap).saved)
    }

    @Test fun `文件坏了、换了一把加密钥匙、是新版本写的，都报错，不会悄悄换一把新的恢复密钥`() {
        val d = dir(); val wrap = FakeWrap()
        val f = File(d, "recovery.json")
        KeyRing(f, wrap).current()
        val good = f.readText()
        val fails = { text: String, w: Wrap -> f.writeText(text); try { KeyRing(f, w); false } catch (e: IOException) { true } }
        assertTrue(fails(good, FakeWrap()))                             // 加密钥匙换了（比如钥匙库被清了）
        assertTrue(fails(good.dropLast(5), wrap))
        assertTrue(fails("", wrap))
        assertTrue(fails("[]", wrap))
        assertTrue(fails(good.replace("\"v\":1", "\"v\":2"), wrap))
        assertTrue(fails(good.replace("\"current\":true", "\"current\":false"), wrap))
        f.writeText(good)
        assertEquals(1, KeyRing(f, wrap).size)                          // 原样放回去还读得出来
    }
}
