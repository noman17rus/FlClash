package com.follow.clash

import com.follow.clash.ManagedTransport.OLCRTC
import com.follow.clash.ManagedTransport.VLESS
import com.follow.clash.ManagedTransport.WDTT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransportRecoveryTest {
    private val mode = ConnectionMode.fastRecovery
    private val policy = TransportRecovery()
    private val automatic = listOf(VLESS, OLCRTC, WDTT)

    @Test
    fun `new automatic sessions use the configured order`() {
        policy.record(WDTT, true, 0)
        policy.record(OLCRTC, true, 0)
        assertEquals(OLCRTC, policy.choose(automatic, null, 0, mode))
        policy.record(VLESS, true, 1)
        assertEquals(VLESS, policy.choose(automatic, null, 1, mode))
        policy.reset()
        assertNull(policy.choose(automatic, null, 2, mode))
    }

    @Test
    fun `manual preference falls back after failure and requires stable recovery`() {
        val order = listOf(OLCRTC, VLESS, WDTT)
        policy.record(OLCRTC, false, 0)
        policy.record(VLESS, true, 0)
        assertEquals(OLCRTC, policy.choose(order, OLCRTC, 0, mode))
        policy.record(OLCRTC, false, 4_000)
        assertEquals(VLESS, policy.choose(order, OLCRTC, 4_000, mode))
        policy.switched(4_000, mode)
        policy.record(OLCRTC, true, 5_000)
        policy.record(OLCRTC, true, 10_000)
        policy.record(OLCRTC, false, 12_000)
        policy.record(OLCRTC, true, 14_000)
        policy.record(OLCRTC, true, 20_000)
        assertEquals(VLESS, policy.choose(order, VLESS, 20_000, mode))
        policy.record(OLCRTC, true, 24_000)
        assertEquals(OLCRTC, policy.choose(order, VLESS, 24_000, mode))
    }
}
