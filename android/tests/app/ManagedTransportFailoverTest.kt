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
    fun `WARP stops a running WDTT`() = runTest {
        val f = Fixture()
        f.mode = "WARP [1]"
        f.currentRoute = WDTT.route("[1]")
        f.tick(0)
        assertTrue(f.running.any { it.first == WDTT && !it.second })
    }

    private class Fixture {
        var mode = "Auto [1]"
        var currentRoute = "REJECT"
        var vlessHealthy = false
        var backupsHealthy = true
        val running = mutableListOf<Triple<ManagedTransport, Boolean, Boolean>>()
        val selections = mutableListOf<String>()

        private val monitor = ManagedTransportFailover(
            status = WdttFailoverStatus(),
            setRunning = { transport, needed, _, manual ->
                running += Triple(transport, needed, manual)
                true
            },
            vlessProbe = { _, _, _, _ -> vlessHealthy },
            probe = { backupsHealthy },
            readProxies = { proxies() },
            select = { _, proxy ->
                selections += proxy
                currentRoute = proxy
            },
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
