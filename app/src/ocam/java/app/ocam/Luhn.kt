package app.ocam

/** IMEI 的校验（F4：手填的 IMEI 用 Luhn 校验，填错要提示）。 */
object Luhn {
    /** 15 位数字，而且最后一位校验位对，才算对。 */
    fun imeiOk(s: String): Boolean {
        if (s.length != 15 || s.any { it !in '0'..'9' }) return false
        var sum = 0
        for ((i, c) in s.withIndex()) { val d = c - '0'; sum += if (i % 2 == 1) (d * 2).let { it / 10 + it % 10 } else d }
        return sum % 10 == 0
    }
}
