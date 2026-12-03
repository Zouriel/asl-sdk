package com.zouriel.asl.phone.handlers

import com.zouriel.asl.phone.PhoneCommandHandler
import com.zouriel.asl.phone.PhoneError
import com.zouriel.asl.phone.PhoneEvents
import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.needsPermission
import com.zouriel.asl.phone.phoneFail
import com.zouriel.asl.phone.android.hasPermission
import com.zouriel.asl.phone.android.needPermission

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class BleFound(val address: String, val name: String?, val dbm: Int, val services: List<String>)
data class BleCharacteristic(val uuid: String, val properties: List<String>)
data class BleService(val uuid: String, val characteristics: List<BleCharacteristic>)

/** Addresses, UUIDs and hex for `phone ble`: pure, so they are unit-tested. */
object BleText {
    private const val BASE = "-0000-1000-8000-00805f9b34fb"
    const val USAGE = "usage: phone ble scan [secs] | list | connect <addr> | disconnect <addr> | services <addr> | " +
        "read <addr> <service> <char> | write <addr> <service> <char> <hex> [--no-response] | " +
        "notify <addr> <service> <char> [off]"

    fun address(text: String): String {
        val upper = text.uppercase()
        if (!Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}").matches(upper)) phoneFail("'$text' is not a Bluetooth address (AA:BB:CC:DD:EE:FF)")
        return upper
    }

    /** A full UUID, or the short 16 or 32 bit form ("180f", "0x2a19"). */
    fun uuid(text: String): UUID {
        val t = text.lowercase().removePrefix("0x")
        val full = when {
            Regex("[0-9a-f]{4}").matches(t) -> "0000$t$BASE"
            Regex("[0-9a-f]{8}").matches(t) -> "$t$BASE"
            Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}").matches(t) -> t
            else -> phoneFail("'$text' is not a UUID (use 180f or the full form)")
        }
        return UUID.fromString(full)
    }

    fun short(uuid: UUID): String {
        val s = uuid.toString()
        return if (s.endsWith(BASE) && s.startsWith("0000")) s.substring(4, 8) else s
    }

    /** "0aff", "0A FF", "0a:ff" or "0x0AFF" as bytes. */
    fun bytes(hex: String): ByteArray {
        val clean = hex.trim().removePrefix("0x").removePrefix("0X").filterNot { it == ' ' || it == ':' || it == '-' }
        if (clean.isEmpty() || clean.length % 2 != 0 || !clean.all { it.digitToIntOrNull(16) != null }) {
            phoneFail("'$hex' is not hex bytes (like 0aff)")
        }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** BluetoothGattCharacteristic.PROPERTY_* bits. */
    fun properties(bits: Int): List<String> = listOf(
        0x02 to "read", 0x08 to "write", 0x04 to "write-no-response", 0x10 to "notify", 0x20 to "indicate",
    ).filter { bits and it.first != 0 }.map { it.second }

    /** GATT status numbers worth explaining. */
    fun status(code: Int): String = when (code) {
        2 -> "reading is not allowed"
        3 -> "writing is not allowed"
        5, 15 -> "the device wants pairing; pair it in Android's Bluetooth settings"
        6 -> "the device doesn't support that"
        8 -> "the connection timed out"
        13 -> "wrong value length"
        19 -> "the device disconnected"
        133 -> "Android's Bluetooth failed (133); try again, closer to the device"
        else -> "status $code"
    }

    fun found(list: List<BleFound>) = PhoneReply.list(
        list.sortedByDescending { it.dbm }, "no BLE devices found (is it advertising and not connected elsewhere?)",
        { mapOf("address" to it.address, "name" to it.name, "dbm" to it.dbm, "services" to it.services) },
        {
            "${RadioText.bars(it.dbm)} ${it.dbm} dBm  ${it.address}  ${it.name ?: "(no name)"}" +
                if (it.services.isEmpty()) "" else "  [${it.services.joinToString(",")}]"
        },
    )

    fun services(list: List<BleService>) = PhoneReply.list(
        list, "the device offers no services",
        { s -> mapOf("uuid" to s.uuid, "characteristics" to s.characteristics.map { mapOf("uuid" to it.uuid, "properties" to it.properties) }) },
        { s -> "service ${s.uuid}" + s.characteristics.joinToString("") { "\n  ${it.uuid}  ${it.properties.joinToString(",")}" } },
    )
}

/**
 * `phone ble`: a GATT client. Connections live in the launcher's process, so
 * they stay open between commands until `ble disconnect` or the device leaves.
 */
@SuppressLint("MissingPermission")
class BleCommands(private val context: Context) : PhoneCommandHandler {
    override val names = setOf("ble")

    /** One request in flight: Android allows only one per connection. */
    private class Op(val kind: String, val key: String) {
        val done = CountDownLatch(1)
        @Volatile var status = -1
        @Volatile var value = ByteArray(0)
    }

    private inner class Link(val address: String) : BluetoothGattCallback() {
        @Volatile var gatt: BluetoothGatt? = null
        @Volatile var name: String? = null
        @Volatile var pending: Op? = null
        @Volatile var connected = false
        val turn = Any()

        fun await(kind: String, key: String, seconds: Long, start: () -> Boolean): Op = synchronized(turn) {
            val op = Op(kind, key)
            pending = op
            try {
                if (!start()) phoneFail("Android couldn't start the $kind; try again")
                if (!op.done.await(seconds, TimeUnit.SECONDS)) phoneFail("the $kind timed out; is the device still near?")
                if (op.status != BluetoothGatt.GATT_SUCCESS) phoneFail("the $kind failed: ${BleText.status(op.status)}")
                op
            } finally {
                pending = null
            }
        }

        private fun finish(kind: String, key: String, status: Int, value: ByteArray? = null) {
            val op = pending?.takeIf { it.kind == kind && it.key == key } ?: return
            op.status = status
            if (value != null) op.value = value
            op.done.countDown()
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected = true
                finish("connection", "", status)
                return
            }
            val was = connected
            connected = false
            // Whatever was waiting has failed.
            pending?.let { op ->
                op.status = if (status == BluetoothGatt.GATT_SUCCESS) 19 else status
                op.done.countDown()
            }
            links.remove(address, this)
            g.close()
            if (was) PhoneEvents.hub.emit("ble", mapOf("event" to "disconnected", "addr" to address))
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = finish("service discovery", "", status)
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = finish("size request", "", status)

        // Android 13 passes the value; older ones leave it on the characteristic.
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            finish("read", key(c), status, value)

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            finish("read", key(c), status, c.value ?: ByteArray(0))

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            finish("write", key(c), status)

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            finish("subscription", key(d.characteristic), status)

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = changed(c, value)

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) = changed(c, c.value ?: ByteArray(0))

        private fun changed(c: BluetoothGattCharacteristic, value: ByteArray) = PhoneEvents.hub.emit(
            "ble",
            mapOf(
                "event" to "value", "addr" to address, "service" to BleText.short(c.service.uuid),
                "char" to BleText.short(c.uuid), "hex" to BleText.hex(value),
            ),
        )
    }

    private val links = ConcurrentHashMap<String, Link>()
    private val connecting = Any()

    private fun key(c: BluetoothGattCharacteristic) = "${c.service.uuid}/${c.uuid}"

    private fun adapter(): BluetoothAdapter {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: phoneFail("this phone has no bluetooth")
        if (Build.VERSION.SDK_INT >= 31) {
            context.needPermission(
                "bluetooth", "bluetooth", Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            )
        } else {
            context.needPermission("bluetooth", "bluetooth", Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (!adapter.isEnabled) phoneFail("bluetooth is off; run: phone bt on")
        return adapter
    }

    private fun link(address: String): Link =
        links[address]?.takeIf { it.connected } ?: phoneFail("not connected to $address; run: phone ble connect $address")

    override fun handle(args: List<String>): PhoneReply {
        val sizes = mapOf(
            "scan" to 2..3, "list" to 2..2, "connect" to 3..3, "disconnect" to 3..3, "services" to 3..3,
            "read" to 5..5, "write" to 6..7, "notify" to 5..6,
        )
        val action = args.getOrNull(1) ?: phoneFail(BleText.USAGE)
        if (args.size !in (sizes[action] ?: phoneFail(BleText.USAGE))) phoneFail(BleText.USAGE)
        return when (action) {
            "scan" -> scan(if (args.size == 2) 5 else args[2].toIntOrNull()?.coerceIn(2, 30) ?: phoneFail(BleText.USAGE))
            "list" -> PhoneReply.list(
                links.values.filter { it.connected }.sortedBy { it.address }, "no BLE connections",
                { mapOf("address" to it.address, "name" to it.name) },
                { "${it.address}  ${it.name ?: "(no name)"}" },
            )
            "connect" -> connect(BleText.address(args[2]))
            "disconnect" -> {
                val address = BleText.address(args[2])
                val link = links.remove(address) ?: phoneFail("not connected to $address")
                link.connected = false
                link.pending?.let { it.status = 19; it.done.countDown() }
                link.gatt?.disconnect()
                link.gatt?.close()
                PhoneReply.done("disconnected $address", mapOf("address" to address))
            }
            "services" -> services(link(BleText.address(args[2])))
            else -> {
                val address = BleText.address(args[2])
                val service = BleText.uuid(args[3])
                val characteristic = BleText.uuid(args[4])
                val data = if (action == "write") BleText.bytes(args[5]) else null
                if (args.size == 7 && args[6] != "--no-response") phoneFail(BleText.USAGE)
                if (action == "notify" && args.size == 6 && args[5] != "off") phoneFail(BleText.USAGE)
                val link = link(address)
                val gatt = link.gatt ?: phoneFail("not connected to $address")
                val c = gatt.getService(service)?.getCharacteristic(characteristic)
                    ?: phoneFail("no such service and characteristic; see: phone ble services $address")
                when (action) {
                    "read" -> read(link, gatt, c)
                    "write" -> write(link, gatt, c, data!!, args.size == 7)
                    else -> notify(link, gatt, c, args.size == 5)
                }
            }
        }
    }

    private fun scan(seconds: Int): PhoneReply {
        val adapter = adapter()
        // Without Location, Android 12+ runs the scan but hands back nothing.
        if (!context.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            phoneFail(needsPermission("seeing BLE scan results (Android ties them to Location)", "location"))
        }
        val scanner = adapter.bluetoothLeScanner ?: phoneFail("the BLE scanner isn't available; switch bluetooth off and on")
        val found = ConcurrentHashMap<String, BleFound>()
        var failure: Int? = null
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val address = result.device.address
                found[address] = BleFound(
                    address, result.scanRecord?.deviceName ?: result.device.name ?: found[address]?.name, result.rssi,
                    result.scanRecord?.serviceUuids.orEmpty().map { BleText.short(it.uuid) },
                )
            }

            override fun onScanFailed(errorCode: Int) { failure = errorCode }
        }
        scanner.startScan(callback)
        try {
            Thread.sleep(seconds * 1000L)
        } finally {
            try { scanner.stopScan(callback) } catch (_: Exception) { }
        }
        failure?.let { phoneFail("the scan failed (code $it); Android limits how often apps scan, wait a moment") }
        return BleText.found(found.values.toList())
    }

    private fun connect(address: String): PhoneReply = synchronized(connecting) {
        val adapter = adapter()
        links[address]?.takeIf { it.connected }?.let {
            return PhoneReply.done("already connected to $address", mapOf("address" to address, "name" to it.name))
        }
        if (links.size >= 7) phoneFail("too many BLE connections; disconnect one (phone ble list)")
        val device = adapter.getRemoteDevice(address)
        val link = Link(address)
        var ready = false
        try {
            link.await("connection", "", 20) {
                link.gatt = device.connectGatt(context, false, link, BluetoothDevice.TRANSPORT_LE)
                link.gatt != null
            }
            val gatt = link.gatt!!
            link.await("service discovery", "", 15) { gatt.discoverServices() }
            // Longer values in one piece; a device that refuses is fine.
            try { link.await("size request", "", 4) { gatt.requestMtu(517) } } catch (_: PhoneError) { }
            link.name = device.name
            links[address] = link
            if (!link.connected) {
                links.remove(address, link)
                phoneFail("$address disconnected right away; try again")
            }
            ready = true
        } finally {
            if (!ready) link.gatt?.let { it.disconnect(); it.close() }
        }
        PhoneReply.done("connected to ${link.name ?: address}", mapOf("address" to address, "name" to link.name))
    }

    private fun services(link: Link): PhoneReply = BleText.services(
        link.gatt?.services.orEmpty().map { s ->
            BleService(
                BleText.short(s.uuid),
                s.characteristics.map { BleCharacteristic(BleText.short(it.uuid), BleText.properties(it.properties)) },
            )
        },
    )

    private fun read(link: Link, gatt: BluetoothGatt, c: BluetoothGattCharacteristic): PhoneReply {
        val value = link.await("read", key(c), 10) { gatt.readCharacteristic(c) }.value
        val hex = BleText.hex(value)
        val text = String(value, Charsets.UTF_8).takeIf { s -> s.isNotEmpty() && s.all { !it.isISOControl() && it != '\uFFFD' } }
        return PhoneReply(hex + (text?.let { "  \"$it\"" } ?: ""), mapOf("hex" to hex, "text" to text))
    }

    @Suppress("DEPRECATION")
    private fun write(link: Link, gatt: BluetoothGatt, c: BluetoothGattCharacteristic, data: ByteArray, noResponse: Boolean): PhoneReply {
        val type = if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        link.await("write", key(c), 10) {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(c, data, type) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = type
                c.value = data
                gatt.writeCharacteristic(c)
            }
        }
        return PhoneReply.done("wrote ${data.size} byte${if (data.size == 1) "" else "s"}", mapOf("bytes" to data.size))
    }

    @Suppress("DEPRECATION")
    private fun notify(link: Link, gatt: BluetoothGatt, c: BluetoothGattCharacteristic, on: Boolean): PhoneReply {
        val canNotify = c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        if (!canNotify && c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE == 0) {
            phoneFail("that characteristic doesn't send notifications")
        }
        if (!gatt.setCharacteristicNotification(c, on)) phoneFail("Android refused the subscription")
        val descriptor = c.getDescriptor(BleText.uuid("2902")) ?: phoneFail("that characteristic can't be subscribed to")
        val value = when {
            !on -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            canNotify -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        link.await("subscription", key(c), 10) {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = value
                gatt.writeDescriptor(descriptor)
            }
        }
        return PhoneReply.done(
            if (on) "subscribed; watch the values with: phone events ble" else "unsubscribed",
            mapOf("subscribed" to on),
        )
    }
}
