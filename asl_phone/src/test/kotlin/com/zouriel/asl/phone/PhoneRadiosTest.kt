package com.zouriel.asl.phone

import com.zouriel.asl.phone.handlers.*

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneRadiosTest {
    private val actions = PhoneBridgeServerTest.RecordingActions()
    private fun run(vararg args: String) = PhoneBridgeServer.handle(args.toList(), actions, PhoneCommandRegistry(emptyList())) { it }

    @Test fun wifiAndBtCommandsReachTheirActions() {
        run("wifi")
        run("wifi", "scan")
        run("bt")
        run("bt", "paired")
        run("bluetooth", "scan", "12")
        assertEquals(listOf("wifi:", "wifi:scan", "bt:", "bt:paired", "bt:scan,12"), actions.calls.toList())
    }

    @Test fun unknownSubcommandsAreUsageErrors() {
        for (bad in listOf(listOf("wifi", "hack"), listOf("wifi", "scan", "x"), listOf("bt", "scan", "soon"), listOf("bt", "pair", "x"))) {
            val e = assertThrows(IllegalArgumentException::class.java) { PhoneBridgeServer.handle(bad, actions, PhoneCommandRegistry(emptyList())) { it } }
            assertTrue(e.message!!, e.message!!.contains("wifi [status|scan|on|off]"))
        }
        assertTrue(actions.calls.isEmpty())
    }

    @Test fun wifiScanIsStrongestFirstOneRowPerNetwork() {
        val text = RadioText.wifiScan(
            listOf(
                WifiNetwork("Home", "aa:01", -70, 2437, "wpa2"),
                WifiNetwork("Home", "aa:02", -48, 5180, "wpa2"),
                WifiNetwork("Cafe", "bb:01", -81, 2412, "open"),
                WifiNetwork("", "cc:01", -60, 5745, "wpa3"),
            ),
        )
        val lines = text.lines()
        assertEquals(3, lines.size)
        assertTrue(lines[0], lines[0].endsWith("Home") && lines[0].contains("-48 dBm") && lines[0].contains("5G"))
        assertTrue(lines[1], lines[1].endsWith("(hidden) cc:01"))
        assertTrue(lines[2], lines[2].endsWith("Cafe") && lines[2].contains("2.4G") && lines[2].contains("open"))
        assertEquals("no networks found", RadioText.wifiScan(emptyList()))
    }

    @Test fun securityLabels() {
        assertEquals("wpa3", RadioText.security("[RSN-SAE-CCMP][ESS]"))
        assertEquals("wpa2", RadioText.security("[WPA2-PSK-CCMP][ESS]"))
        assertEquals("802.1x", RadioText.security("[WPA2-EAP-CCMP][ESS]"))
        assertEquals("open", RadioText.security("[ESS]"))
    }

    @Test fun btDevicesListConnectedFirstThenBySignal() {
        val text = RadioText.btDevices(
            listOf(
                BtDevice("Speaker", "00:11", "classic", dbm = -80),
                BtDevice("Buds", "00:22", "le", paired = true, connected = true),
                BtDevice(null, "00:33", "le", dbm = -50),
            ),
            "none",
        )
        val lines = text.lines()
        assertTrue(lines[0], lines[0].contains("connected") && lines[0].endsWith("Buds"))
        assertTrue(lines[1], lines[1].endsWith("(no name)") && lines[1].contains("-50 dBm"))
        assertTrue(lines[2], lines[2].endsWith("Speaker"))
        assertEquals("none", RadioText.btDevices(emptyList(), "none"))
    }
}
