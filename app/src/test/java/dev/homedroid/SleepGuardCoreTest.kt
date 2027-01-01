package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepGuardCoreTest {
    @Test
    fun normalizeMinutesClamps() {
        assertEquals(SleepGuardCore.DEFAULT_MINUTES, SleepGuardCore.normalizeMinutes(0))
        assertEquals(SleepGuardCore.DEFAULT_MINUTES, SleepGuardCore.normalizeMinutes(-5))
        assertEquals(1, SleepGuardCore.normalizeMinutes(1))
        assertEquals(240, SleepGuardCore.normalizeMinutes(999))
    }

    @Test
    fun resolveMinutesUsesOverrideOrFallback() {
        assertEquals(30, SleepGuardCore.resolveMinutes(30, 15))
        assertEquals(15, SleepGuardCore.resolveMinutes(null, 15))
        assertEquals(SleepGuardCore.DEFAULT_MINUTES, SleepGuardCore.resolveMinutes(0, 15))
        assertEquals(240, SleepGuardCore.resolveMinutes(999, 15))
        assertEquals(SleepGuardCore.DEFAULT_MINUTES, SleepGuardCore.resolveMinutes(null, 0))
    }

    @Test
    fun shouldSleepOnlyWhenIdlePastTimeout() {
        assertFalse(SleepGuardCore.shouldSleep(idleMs = 14 * 60_000L, timeoutMinutes = 15, hasConnections = false))
        assertTrue(SleepGuardCore.shouldSleep(idleMs = 15 * 60_000L, timeoutMinutes = 15, hasConnections = false))
        assertFalse(SleepGuardCore.shouldSleep(idleMs = 30 * 60_000L, timeoutMinutes = 15, hasConnections = true))
    }

    @Test
    fun parsesEstablishedConnectionsFromProcNetTcp() {
        val tcp = """
            sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
            0: 00000000:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000        0 1 0 1
            1: 0100007F:1F90 0100007F:C350 01 00000000:00000000 00:00000000 00000000 1000        0 2 0 1
        """.trimIndent()
        val tcp6 = """
            sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
            0: 00000000000000000000000000000000:1F90 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 1000        0 3 0 1
        """.trimIndent()
        assertTrue(SleepGuardCore.hasEstablishedConnection(tcp, tcp6, 8080))
        assertFalse(SleepGuardCore.hasEstablishedConnection(tcp, tcp6, 8081))
    }

    @Test
    fun wakeHtmlEscapesName() {
        val html = SleepGuardCore.wakeHtml("A<B>&\"")
        assertTrue(html.contains("A&lt;B&gt;&amp;&quot;"))
        assertTrue(html.contains("Refresh"))
    }
}
