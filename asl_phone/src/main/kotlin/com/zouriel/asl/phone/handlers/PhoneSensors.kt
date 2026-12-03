package com.zouriel.asl.phone.handlers

import com.zouriel.asl.phone.PhoneCommandHandler
import com.zouriel.asl.phone.PhoneError
import com.zouriel.asl.phone.PhoneJson
import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.phoneFail

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class SensorInfo(val name: String, val type: String, val vendor: String)

/** Sensor names: pure, so it is unit-tested. */
object SensorText {
    /** "android.sensor.accelerometer" -> "accelerometer". */
    fun shortType(type: String) = type.substringAfterLast('.')

    /** By short type, then exact name, then part of either. The first of equals is Android's default one. */
    fun pick(query: String, sensors: List<SensorInfo>): Int {
        val q = query.trim()
        val tests = listOf<(SensorInfo) -> Boolean>(
            { it.type.equals(q, true) },
            { it.name.equals(q, true) },
            { it.type.contains(q, true) || it.name.contains(q, true) },
        )
        if (q.isNotEmpty()) {
            for (test in tests) {
                val index = sensors.indexOfFirst(test)
                if (index >= 0) return index
            }
        }
        phoneFail("no sensor called '$query'; see: phone sensors")
    }

    fun list(sensors: List<SensorInfo>) = PhoneReply.list(
        sensors, "this phone reports no sensors",
        { mapOf("name" to it.name, "type" to it.type, "vendor" to it.vendor) },
        { "${it.type.padEnd(28)} ${it.name}" },
    )

    fun reading(values: List<Float>) = values.joinToString("  ") { "%.3f".format(java.util.Locale.US, it) }
}

/** `phone sensors`, `phone sensor <name> [samples]` and `phone events sensor:<name>`. */
class SensorCommands(private val context: Context) : PhoneCommandHandler {
    override val names = setOf("sensors", "sensor")
    private val manager by lazy { context.getSystemService(SensorManager::class.java) }
    private val handler by lazy { Handler(HandlerThread("phone-sensors").apply { start() }.looper) }

    private fun all(): List<Sensor> = manager.getSensorList(Sensor.TYPE_ALL)
    private fun info(s: Sensor) = SensorInfo(s.name, SensorText.shortType(s.stringType.orEmpty()), s.vendor.orEmpty())
    private fun find(query: String): Sensor {
        val sensors = all()
        return sensors[SensorText.pick(query, sensors.map(::info))]
    }

    private fun listen(sensor: Sensor, onValues: (SensorEvent) -> Unit): Closeable {
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) = onValues(event)
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (!manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)) {
            phoneFail("Android won't let the launcher read ${sensor.name}")
        }
        return Closeable { manager.unregisterListener(listener) }
    }

    fun stream(kind: String, query: String, emit: (String) -> Unit): Closeable =
        listen(find(query)) { event ->
            emit(
                PhoneJson.jsonObject(
                    mapOf("kind" to kind, "values" to event.values.toList(), "accuracy" to event.accuracy, "time" to System.currentTimeMillis()),
                ),
            )
        }

    override fun handle(args: List<String>): PhoneReply {
        if (args[0] == "sensors") {
            if (args.size != 1) phoneFail("usage: phone sensors")
            return SensorText.list(all().map(::info))
        }
        val usage = "usage: phone sensor <name> [samples, up to 100]"
        if (args.size !in 2..3) phoneFail(usage)
        val count = if (args.size == 2) 1 else args[2].toIntOrNull()?.takeIf { it in 1..100 } ?: phoneFail(usage)
        val sensor = find(args[1])
        val samples = CopyOnWriteArrayList<List<Float>>()
        val done = CountDownLatch(count)
        listen(sensor) { event ->
            if (samples.size < count) {
                samples += event.values.toList()
                done.countDown()
            }
        }.use { done.await(5 + count / 2L, TimeUnit.SECONDS) }
        if (samples.isEmpty()) {
            phoneFail("${sensor.name} sent nothing; some sensors only report a change (try moving the phone), others need a permission the launcher doesn't have")
        }
        val type = info(sensor).type
        return PhoneReply(
            samples.joinToString("\n") { SensorText.reading(it) },
            mapOf("name" to sensor.name, "type" to type, "samples" to samples.toList()),
        )
    }
}
