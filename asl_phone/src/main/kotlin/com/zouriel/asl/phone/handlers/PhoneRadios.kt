package com.zouriel.asl.phone.handlers

import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.phoneFail

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One wifi network seen in a scan. */
data class WifiNetwork(val ssid: String, val bssid: String, val dbm: Int, val mhz: Int, val security: String)

/** One Bluetooth device: paired, or seen in a scan. */
data class BtDevice(val name: String?, val address: String, val kind: String, val dbm: Int? = null, val paired: Boolean = false, val connected: Boolean? = null)

/** Text for `phone wifi` and `phone bt`: pure, so it is unit-tested. */
object RadioText {
    const val WIFI_PERMISSION = "error: allow Location for the launcher first: in the ~ tab run: permissions wifi"
    const val BT_PERMISSION = "error: allow Nearby devices for the launcher first: in the ~ tab run: permissions bluetooth"

    fun bars(dbm: Int) = when {
        dbm >= -55 -> "▂▄▆█"
        dbm >= -67 -> "▂▄▆_"
        dbm >= -78 -> "▂▄__"
        else -> "▂___"
    }

    fun band(mhz: Int) = when {
        mhz in 2400..2500 -> "2.4G"
        mhz in 4900..5900 -> "5G"
        mhz in 5925..7125 -> "6G"
        else -> "${mhz}MHz"
    }

    /** Strongest first, one row per network name (hidden networks by address). */
    fun wifiScan(networks: List<WifiNetwork>): String {
        if (networks.isEmpty()) return "no networks found"
        val best = networks
            .groupBy { it.ssid.ifEmpty { it.bssid } }
            .map { (_, same) -> same.maxBy { it.dbm } }
            .sortedByDescending { it.dbm }
        return best.joinToString("\n") { n ->
            "%s %4d dBm  %-4s  %-8s  %s".format(bars(n.dbm), n.dbm, band(n.mhz), n.security, n.ssid.ifEmpty { "(hidden) ${n.bssid}" })
        }
    }

    fun btDevices(devices: List<BtDevice>, empty: String): String {
        if (devices.isEmpty()) return empty
        return devices
            .sortedWith(compareByDescending<BtDevice> { it.connected == true }.thenByDescending { it.dbm ?: -999 }.thenBy { it.name ?: "~" })
            .joinToString("\n") { d ->
                val state = when {
                    d.connected == true -> "connected"
                    d.paired -> "paired"
                    else -> ""
                }
                val signal = d.dbm?.let { "${bars(it)} %4d dBm  ".format(it) } ?: ""
                "$signal${d.address}  %-7s %-9s %s".format(d.kind, state, d.name ?: "(no name)").trimEnd()
            }
    }

    /** "wpa2" style label from Android's capability string ("[WPA2-PSK-CCMP][ESS]"). */
    fun security(capabilities: String): String = when {
        "SAE" in capabilities -> "wpa3"
        "EAP" in capabilities -> "802.1x"
        "WPA2" in capabilities || "RSN" in capabilities -> "wpa2"
        "WPA" in capabilities -> "wpa"
        "WEP" in capabilities -> "wep"
        else -> "open"
    }
}

/** `phone wifi` and `phone bt` on the real phone. Runs on a bridge worker thread (may block). */
class PhoneRadios(private val context: Context) {
    private fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    private fun wifiAllowed() = granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
        (Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.NEARBY_WIFI_DEVICES))

    private fun btAllowed() = if (Build.VERSION.SDK_INT >= 31) {
        granted(Manifest.permission.BLUETOOTH_CONNECT) && granted(Manifest.permission.BLUETOOTH_SCAN)
    } else {
        granted(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun startActivity(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Throwable) {
        false
    }

    // ---------------------------------------------------------------- wifi

    fun wifi(args: List<String>): PhoneReply {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: phoneFail("this phone has no wifi")
        return when (args.firstOrNull() ?: "status") {
            "status" -> wifiStatus(wm)
            "scan" -> if (!wifiAllowed()) PhoneReply.fail(RadioText.WIFI_PERMISSION) else wifiScan(wm)
            "on", "off" -> {
                // Android 10+ never lets an app switch wifi itself.
                val panel = if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)
                if (!startActivity(panel)) phoneFail("could not open the wifi settings")
                PhoneReply.done("Android doesn't let apps switch wifi: opened the wifi switch on the phone")
            }
            else -> phoneFail("usage: phone wifi [status|scan|on|off]")
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiStatus(wm: WifiManager): PhoneReply {
        if (!wm.isWifiEnabled) return PhoneReply("wifi: off", mapOf("enabled" to false, "connected" to false))
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifiNet = cm?.allNetworks?.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        if (wifiNet == null) return PhoneReply("wifi: on, not connected", mapOf("enabled" to true, "connected" to false))
        val info = wm.connectionInfo
        val ssid = info?.ssid?.removeSurrounding("\"")
        val known = ssid != null && ssid != WifiManager.UNKNOWN_SSID.removeSurrounding("<", ">") && ssid != "<unknown ssid>"
        val ip = cm.getLinkProperties(wifiNet)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress
        val lines = mutableListOf("wifi: connected")
        lines += "network: " + if (known) ssid!! else "hidden from apps (allow it: in the ~ tab run: permissions wifi)"
        if (info != null && info.rssi > -127) lines += "signal: ${RadioText.bars(info.rssi)} ${info.rssi} dBm"
        if (info != null && info.frequency > 0) lines += "band: ${RadioText.band(info.frequency)} (${info.frequency} MHz)"
        if (info != null && info.linkSpeed > 0) lines += "speed: ${info.linkSpeed} Mbps"
        if (ip != null) lines += "ip: $ip"
        val signal = info?.rssi?.takeIf { it > -127 }
        return PhoneReply(
            lines.joinToString("\n"),
            mapOf(
                "enabled" to true, "connected" to true, "network" to if (known) ssid else null, "dbm" to signal,
                "mhz" to info?.frequency?.takeIf { it > 0 }, "linkMbps" to info?.linkSpeed?.takeIf { it > 0 }, "ip" to ip,
            ),
        )
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun wifiScan(wm: WifiManager): PhoneReply {
        if (!wm.isWifiEnabled) phoneFail("wifi is off (phone wifi on)")
        val done = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) = done.countDown()
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        try {
            // Android allows a few scans per two minutes; when it refuses, the
            // last results (usually seconds old) are shown.
            if (wm.startScan()) done.await(6, TimeUnit.SECONDS)
        } finally {
            try { context.unregisterReceiver(receiver) } catch (_: Throwable) {}
        }
        val results = wm.scanResults.orEmpty().map {
            WifiNetwork(it.SSID.orEmpty(), it.BSSID.orEmpty(), it.level, it.frequency, RadioText.security(it.capabilities.orEmpty()))
        }
        return PhoneReply(
            RadioText.wifiScan(results),
            results.sortedByDescending { it.dbm }.map {
                mapOf("ssid" to it.ssid, "bssid" to it.bssid, "dbm" to it.dbm, "mhz" to it.mhz, "security" to it.security)
            },
        )
    }

    // ---------------------------------------------------------------- bluetooth

    private fun adapter(): BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    fun bluetooth(args: List<String>): PhoneReply {
        val adapter = adapter() ?: phoneFail("this phone has no bluetooth")
        return when (args.firstOrNull() ?: "status") {
            "status" -> btStatus(adapter)
            "paired" -> if (!btAllowed()) PhoneReply.fail(RadioText.BT_PERMISSION) else btPaired(adapter)
            "scan" -> {
                val secs = args.getOrNull(1)?.toIntOrNull()?.coerceIn(2, 30) ?: 8
                if (!btAllowed()) PhoneReply.fail(RadioText.BT_PERMISSION) else btScan(adapter, secs)
            }
            "on" -> if (adapter.isEnabled) PhoneReply.done("bluetooth is already on")
                else if (startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))) {
                    PhoneReply.done("asked the phone to turn bluetooth on (answer on screen)")
                } else phoneFail("could not ask to turn bluetooth on; allow it: in the ~ tab run: permissions bluetooth")
            "off" -> if (!adapter.isEnabled) PhoneReply.done("bluetooth is already off")
                else if (startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))) {
                    PhoneReply.done("Android doesn't let apps switch bluetooth off: opened bluetooth settings")
                } else phoneFail("could not open bluetooth settings")
            else -> phoneFail("usage: phone bt [status|paired|scan [secs]|on|off]")
        }
    }

    private fun devices(list: List<BtDevice>, empty: String) = PhoneReply(
        RadioText.btDevices(list, empty),
        list.map {
            mapOf("name" to it.name, "address" to it.address, "kind" to it.kind, "dbm" to it.dbm, "paired" to it.paired, "connected" to it.connected)
        },
    )

    @SuppressLint("MissingPermission")
    private fun btStatus(adapter: BluetoothAdapter): PhoneReply {
        if (!adapter.isEnabled) return PhoneReply("bluetooth: off", mapOf("enabled" to false))
        if (!btAllowed()) {
            return PhoneReply(
                "bluetooth: on\n(device names need Nearby devices: in the ~ tab run: permissions bluetooth)",
                mapOf("enabled" to true),
            )
        }
        val bonded = adapter.bondedDevices.orEmpty()
        val connected = bonded.filter { isConnected(it) == true }
        val lines = mutableListOf("bluetooth: on", "name: ${adapter.name ?: "?"}", "paired: ${bonded.size}")
        lines += if (connected.isEmpty()) "connected: none" else "connected: " + connected.joinToString(", ") { it.name ?: it.address }
        return PhoneReply(
            lines.joinToString("\n"),
            mapOf("enabled" to true, "name" to adapter.name, "paired" to bonded.size, "connected" to connected.map { it.name ?: it.address }),
        )
    }

    @SuppressLint("MissingPermission")
    private fun btPaired(adapter: BluetoothAdapter): PhoneReply {
        if (!adapter.isEnabled) phoneFail("bluetooth is off (phone bt on)")
        val devices = adapter.bondedDevices.orEmpty().map {
            BtDevice(it.name, it.address, kind(it.type), paired = true, connected = isConnected(it))
        }
        return devices(devices, "no paired devices")
    }

    @SuppressLint("MissingPermission")
    private fun btScan(adapter: BluetoothAdapter, secs: Int): PhoneReply {
        if (!adapter.isEnabled) phoneFail("bluetooth is off (phone bt on)")
        val found = ConcurrentHashMap<String, BtDevice>()
        val bonded = adapter.bondedDevices.orEmpty().map { it.address }.toSet()
        fun add(device: BluetoothDevice, dbm: Int?) {
            val old = found[device.address]
            found[device.address] = BtDevice(
                device.name ?: old?.name,
                device.address,
                kind(device.type),
                dbm ?: old?.dbm,
                paired = device.address in bonded,
            )
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                i ?: return
                val d = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                d ?: return
                val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                add(d, if (rssi == Short.MIN_VALUE) null else rssi.toInt())
            }
        }
        // Classic devices (speakers, cars, PCs) and low energy ones (earbuds, watches, tags).
        val le = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = add(result.device, result.rssi)
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_FOUND), ContextCompat.RECEIVER_EXPORTED)
        val scanner = adapter.bluetoothLeScanner
        try {
            adapter.startDiscovery()
            try { scanner?.startScan(le) } catch (_: Throwable) {}
            Thread.sleep(secs * 1000L)
        } finally {
            try { adapter.cancelDiscovery() } catch (_: Throwable) {}
            try { scanner?.stopScan(le) } catch (_: Throwable) {}
            try { context.unregisterReceiver(receiver) } catch (_: Throwable) {}
        }
        return devices(found.values.toList(), "no devices found (is the other device discoverable?)")
    }

    private fun kind(type: Int) = when (type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
        BluetoothDevice.DEVICE_TYPE_LE -> "le"
        BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
        else -> "?"
    }

    /** Android has no public "is this paired device connected"; its hidden one, when present. */
    private fun isConnected(device: BluetoothDevice): Boolean? = try {
        device.javaClass.getMethod("isConnected").invoke(device) as? Boolean
    } catch (_: Throwable) {
        null
    }
}
