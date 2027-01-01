package com.github.codeworkscreativehub.mlauncher

import com.github.codeworkscreativehub.mlauncher.helper.roundUpToMinute
import org.junit.Assert.assertEquals
import org.junit.Test

class NextAlarmTest {
    private val eight = 8 * 3_600_000L

    @Test
    fun timesJustBeforeTheMinuteShowThatMinute() {
        assertEquals(eight, roundUpToMinute(eight - 1))
        assertEquals(eight, roundUpToMinute(eight - 59_999))
    }

    @Test
    fun wholeMinutesStayTheSame() {
        assertEquals(eight, roundUpToMinute(eight))
    }
}
