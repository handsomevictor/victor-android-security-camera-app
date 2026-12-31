package app.ocam

import app.ocam.Fixtures.prop
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F4：手填的 IMEI 用 Luhn 校验。这里的号码都是公开的示例号或者现算的，不是哪台手机的。 */
class LuhnTest {
    /** 公开文档里常用的示例 IMEI。 */
    private val sample = "490154203237518"

    @Test fun theWellKnownSample_isAccepted() = assertTrue(Luhn.imeiOk(sample))

    @Test fun wrongLength_orNotDigits_isRefused() {
        for (bad in listOf("", "0", sample.dropLast(1), sample + "0", sample.replaceRange(3, 4, "x"), sample.replaceRange(0, 1, " "),
            sample.map { '０' + (it - '0') }.joinToString("")))            // 全角的数字（现拼的）：看着一样，不算
            assertFalse("“$bad”不该算对", Luhn.imeiOk(bad))
    }

    /** 随便 14 位数字：十个校验位里正好有一个对，而且就是照定义现算出来的那个。 */
    @Test fun forAnyFourteenDigits_exactlyOneCheckDigitFits() = prop {
        checkAll(Arb.list(Arb.int(0..9), 14..14)) { digits ->
            val body = digits.joinToString("")
            val sum = digits.withIndex().sumOf { (i, d) -> if (i % 2 == 1) (d * 2).let { it / 10 + it % 10 } else d }
            val want = (10 - sum % 10) % 10
            assertEquals(listOf(want), (0..9).filter { Luhn.imeiOk(body + it) })
        }
    }

    /** 抄错一位（任何一位换成别的数字）一定查得出来。 */
    @Test fun anySingleWrongDigit_isCaught() = prop {
        checkAll(Arb.list(Arb.int(0..9), 14..14), Arb.int(0..14), Arb.int(1..9)) { digits, at, by ->
            val body = digits.joinToString("")
            val good = body + (0..9).first { Luhn.imeiOk(body + it) }
            val wrong = good.replaceRange(at, at + 1, ((good[at] - '0' + by) % 10).toString())
            assertFalse("把第 ${at + 1} 位改了还算对：$good → $wrong", Luhn.imeiOk(wrong))
        }
    }
}
