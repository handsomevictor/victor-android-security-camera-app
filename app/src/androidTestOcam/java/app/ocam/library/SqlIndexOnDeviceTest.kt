package app.ocam.library

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.ocam.pipeline.Kept
import app.ocam.pipeline.Row
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 索引用的是系统自带的 SQLite，只能在设备上测。每条测试用一个只在内存里的库，不碰 App 自己的索引。 */
@RunWith(AndroidJUnit4::class)
class SqlIndexOnDeviceTest {
    private val index = SqlIndex(InstrumentationRegistry.getInstrumentation().targetContext, null)
    @After fun close() = index.close()

    private fun row(name: String, no: Int = 1, key: String = "aa".repeat(32), taken: Long = 1000, uri: String = "content://media/x/$name", kept: Kept = Kept.PROTECTED,
                    mark: String? = "0f".repeat(16), readable: Boolean? = true, error: String? = null) =
        Row(uri, name, "ab".repeat(32), no, 170, key, taken, mark, kept, kept == Kept.PROTECTED, readable, error)

    private fun same(a: Row, b: Row) = listOf(a.uri, a.name, a.sha256, a.no, a.keyNo, a.fingerprint, a.taken, a.mark, a.kept, a.signed, a.readable, a.error) ==
        listOf(b.uri, b.name, b.sha256, b.no, b.keyNo, b.fingerprint, b.taken, b.mark, b.kept, b.signed, b.readable, b.error)

    @Test fun whatGoesIn_comesBackTheSame_includingNullsAndOddText() {
        val rows = listOf(
            row("IMG_a.jpg"),
            row("IMG_b.jpg", mark = null, readable = null, kept = Kept.UNPROTECTED, error = "sign:KeyStoreException"),
            row("IMG_c.jpg", readable = false, kept = Kept.PLAIN, mark = null),
            row("名字'; DROP TABLE photos; --.jpg", uri = "", error = "带'引号\"和\n换行"),
            row("IMG_big.jpg", no = Int.MAX_VALUE, taken = Long.MAX_VALUE))
        for (r in rows) index.put(r)
        for (r in rows) assertTrue(r.name, same(r, index.get(r.name)!!))
        assertEquals(rows.size, index.all().size)
        assertNull(index.get("没有这一张.jpg"))
        assertNull(index.get(""))
    }

    @Test fun sameNameAgain_overwrites_neverAddsARow() {
        index.put(row("IMG_a.jpg", no = 5))
        val again = row("IMG_a.jpg", no = 5, uri = "content://media/x/99", kept = Kept.UNPROTECTED, mark = null, readable = null, error = "retries")
        repeat(3) { index.put(again) }
        assertEquals(1, index.all().size)
        assertTrue(same(again, index.get("IMG_a.jpg")!!))
    }

    @Test fun all_isInTheOrderTaken_thenByName() {
        index.put(row("IMG_c.jpg", taken = 30)); index.put(row("IMG_b.jpg", taken = 10)); index.put(row("IMG_a.jpg", taken = 30)); index.put(row("IMG_d.jpg", taken = 20))
        assertEquals(listOf("IMG_b.jpg", "IMG_d.jpg", "IMG_a.jpg", "IMG_c.jpg"), index.all().map { it.name })
    }

    @Test fun byUri_findsTheRow_andEmptyAddressFindsNothingUseful() {
        index.put(row("IMG_a.jpg", uri = "content://media/x/1")); index.put(row("IMG_b.jpg", uri = "content://media/x/2"))
        assertEquals("IMG_b.jpg", index.byUri("content://media/x/2")!!.name)
        assertNull(index.byUri("content://media/x/3"))
        assertNull(index.byUri("content://media/x/1' OR '1'='1"))
    }

    @Test fun maxNo_isPerKey_andSurvivesRemoval() {
        val a = "aa".repeat(32); val b = "bb".repeat(32)
        assertEquals(0, index.maxNo(a))
        index.put(row("IMG_1.jpg", no = 3, key = a)); index.put(row("IMG_2.jpg", no = 7, key = a)); index.put(row("IMG_3.jpg", no = 2, key = b))
        assertEquals(7, index.maxNo(a)); assertEquals(2, index.maxNo(b)); assertEquals(0, index.maxNo(""))
        assertTrue(index.remove("IMG_1.jpg"))
        assertFalse(index.remove("IMG_1.jpg"))
        assertEquals(7, index.maxNo(a))
        assertEquals(listOf("IMG_2.jpg", "IMG_3.jpg"), index.all().map { it.name }.sorted())
    }

    /** 以后的版本可能多出别的处理结果；老版本读到不认识的，当成“未保护”，不崩。 */
    @Test fun unknownKind_readsAsUnprotected() {
        index.put(row("IMG_a.jpg"))
        index.writableDatabase.execSQL("UPDATE photos SET kept = 'SOMETHING_NEW' WHERE name = 'IMG_a.jpg'")
        assertEquals(Kept.UNPROTECTED, index.get("IMG_a.jpg")!!.kept)
        assertEquals(Kept.UNPROTECTED, index.all().single().kept)
    }

    /** 时间戳状态和每周检查的状态（第 7、8 步用）：同一张再记一次处理结果，不能把它们冲掉。 */
    @Test fun puttingAgain_keepsTimestampAndCheckState() {
        index.put(row("IMG_a.jpg"))
        index.writableDatabase.execSQL("UPDATE photos SET tsa = 2, checked = 5 WHERE name = 'IMG_a.jpg'")
        index.put(row("IMG_a.jpg", uri = "content://media/x/2"))
        index.readableDatabase.rawQuery("SELECT tsa, checked, uri FROM photos WHERE name = 'IMG_a.jpg'", null).use {
            assertTrue(it.moveToFirst()); assertEquals(2, it.getInt(0)); assertEquals(5, it.getInt(1)); assertEquals("content://media/x/2", it.getString(2))
        }
    }
}
