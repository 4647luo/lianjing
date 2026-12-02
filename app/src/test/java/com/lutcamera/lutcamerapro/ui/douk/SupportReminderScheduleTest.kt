package com.lutcamera.lutcamerapro.ui.douk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 赞赏提示的 1 个月节奏：首次等一个月，之后每个月最多一次。 */
class SupportReminderScheduleTest {

    private val day = 24L * 60 * 60 * 1000
    private val oneMonth = 30L * day

    @Test
    fun firstPromptWaitsOneMonthAfterInstall() {
        val install = 1_700_000_000_000L
        assertFalse(SupportReminder.isDue(install + oneMonth - day, install, 0L))
        assertTrue(SupportReminder.isDue(install + oneMonth, install, 0L))
    }

    @Test
    fun repeatPromptWaitsOneMonthAfterLastPrompt() {
        val install = 1_700_000_000_000L
        val firstPrompt = install + oneMonth
        assertFalse(SupportReminder.isDue(firstPrompt + oneMonth - day, install, firstPrompt))
        assertTrue(SupportReminder.isDue(firstPrompt + oneMonth, install, firstPrompt))
    }

    @Test
    fun invalidInstallTimeNeverPrompts() {
        assertFalse(SupportReminder.isDue(System.currentTimeMillis(), 0L, 0L))
    }
}
