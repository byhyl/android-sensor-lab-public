package com.sensorlab.android.transfer.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanAddressPickerTest {

    private fun candidate(
        name: String,
        address: String,
        up: Boolean = true,
        loopback: Boolean = false,
        ipv4: Boolean = true,
    ) = LanAddressCandidate(name, address, up, loopback, ipv4)

    @Test
    fun prefersWifiOverOtherInterfaces() {
        val chosen = LanAddressPicker.choose(
            listOf(
                candidate("rmnet_data0", "10.20.30.40"),
                candidate("lo", "127.0.0.1", loopback = true),
                candidate("wlan0", "192.168.1.7"),
            )
        )
        assertEquals("192.168.1.7", chosen)
    }

    @Test
    fun skipsLoopbackLinkLocalAndDownInterfaces() {
        val chosen = LanAddressPicker.choose(
            listOf(
                candidate("lo", "127.0.0.1", loopback = true),
                candidate("wlan0", "169.254.10.1"),
                candidate("wlan0", "192.168.1.7", up = false),
                candidate("eth0", "192.168.0.9"),
            )
        )
        assertEquals("192.168.0.9", chosen)
    }

    @Test
    fun returnsNullWhenNoUsableIpv4Exists() {
        assertNull(LanAddressPicker.choose(emptyList()))
        assertNull(
            LanAddressPicker.choose(
                listOf(candidate("lo", "127.0.0.1", loopback = true))
            )
        )
        assertNull(
            LanAddressPicker.choose(
                listOf(candidate("wlan0", "fe80::1", ipv4 = false))
            )
        )
    }
}
