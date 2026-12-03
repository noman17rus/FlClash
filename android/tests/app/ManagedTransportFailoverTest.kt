package com.follow.clash

import com.follow.clash.ManagedTransport.OLCRTC
import com.follow.clash.ManagedTransport.VLESS
import com.follow.clash.ManagedTransport.WDTT
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedTransportFailoverTest {
    @Test
    fun `auto never starts or selects WDTT`() = runTest {
        val f = Fixture()
        f.tick(0)
        assertFalse(f.running.any { it.first == WDTT && it.second })
        assertFalse(f.selections.contains(WDTT.route("[1]")))
        assertEquals(OLCRTC.route("[1]"), f.currentRoute)
    }

    @Test
    fun `manual WDTT still starts and stays selected`() = runTest {
        val f = Fixture()
        f.mode = WDTT.preference("[1]")
        f.tick(0)
        assertTrue(f.running.any { it.first == WDTT && it.second && it.third })
        assertEquals(WDTT.route("[1]"), f.currentRoute)
    }

    @Test
    fun `switching away from WDTT stops it before selecting another transport`() = runTest {
        val f = Fixture()
        f.currentRoute = WDTT.route("[1]")
        f.tick(0)
        assertTrue(f.selections.contains("REJECT"))
        assertTrue(f.running.any { it.first == WDTT && !it.second })
        assertEquals(OLCRTC.route("[1]"), f.currentRoute)
    }

    @Test
    fun `auto failure does not fall back to WDTT`() = runTest {
        val f = Fixture()
        f.backupsHealthy = false
        f.tick(0)
        assertFalse(f.running.any { it.first == WDTT && it.second })
        assertFalse(f.selections.contains(WDTT.route("[1]")))
    }

    @Test
    fun `auto can select WDTT when it is enabled`() = runTest {
        val f = Fixture(autoWdtt = true)
        f.olcrtcHealthy = false
        f.tick(0)
        assertTrue(f.running.any { it.first == WDTT && it.second })
        assertEquals(WDTT.route("[1]"), f.currentRoute)
    }

    @Test
    fun `manual WDTT does not fall back when it fails`() = runTest {
        val f = Fixture()
        f.mode = WDTT.preference("[1]")
        f.vlessHealthy = true
        f.wdttHealthy = false
        f.tick(0)
        assertFalse(f.selections.contains(VLESS.route("[1]")))
        assertFalse(f.selections.contains(OLCRTC.route("[1]")))
        assertEquals("REJECT", f.currentRoute)
    }

    @Test
    fun `WARP stops a running WDTT`() = runTest {
        val f = Fixture()
        f.mode = "WARP [1]"
        f.currentRoute = WDTT.route("[1]")
        f.tick(0)
        assertTrue(f.running.any { it.first == WDTT && !it.second })
    }

    private class Fixture(autoWdtt: Boolean = false) {
        var mode = "Auto [1]"
        var currentRoute = "REJECT"
        var vlessHealthy = false
        var backupsHealthy = true
        var olcrtcHealthy = true
        var wdttHealthy = true
        val running = mutableListOf<Triple<ManagedTransport, Boolean, Boolean>>()
        val selections = mutableListOf<String>()

        private val monitor = ManagedTransportFailover(
            status = WdttFailoverStatus(),
            setRunning = { transport, needed, _, manual ->
                running += Triple(transport, needed, manual)
                true
            },
            vlessProbe = { _, _, _, _ -> vlessHealthy },
            probe = { proxy ->
                when {
                    !backupsHealthy -> false
                    proxy.startsWith(OLCRTC.proxy("[1]")) -> olcrtcHealthy
                    proxy.startsWith(WDTT.proxy("[1]")) -> wdttHealthy
                    else -> true
                }
            },
            readProxies = { proxies() },
            select = { _, proxy ->
                selections += proxy
                currentRoute = proxy
            },
            autoWdttEnabled = { autoWdtt },
        )

        fun proxies(): JsonObject = JsonParser.parseString(
            """{
                "VLESS / olcRTC / WDTT [1]":{"now":"$mode"},
                "Active transport [1]":{
                    "now":"$currentRoute",
                    "all":["vless route [1]","olcrtc route [1]","wdtt route [1]"]
                },
                "VLESS transport [1]":{"all":["node"],"testUrl":"https://example.com/check"}
            }""".trimIndent(),
        ).asJsonObject

        suspend fun tick(now: Long, networkChanged: Boolean = false) {
            monitor.tick(
                proxies = proxies(),
                route = "VLESS / olcRTC / WDTT [1]",
                revision = 1,
                networkChanged = networkChanged,
                now = now,
                mode = ConnectionMode.fastRecovery,
                current = { true },
            )
        }
    }
}
