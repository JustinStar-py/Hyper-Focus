package ir.night.guard

import java.time.Instant

/** Converts ASCII digits to Persian digits with a single CharArray allocation (zero allocation if none). */
fun String.fa(): String {
    var firstDigit = -1
    for (i in indices) {
        if (this[i] in '0'..'9') {
            firstDigit = i
            break
        }
    }
    if (firstDigit < 0) return this
    val out = toCharArray()
    for (i in firstDigit until out.size) {
        val c = out[i]
        if (c in '0'..'9') out[i] = ('۰'.code + (c.code - '0'.code)).toChar()
    }
    return String(out)
}

fun clock(time: Instant): String =
    time.atZone(PolicyClock.zone).toLocalTime().withSecond(0).withNano(0).toString().fa()
