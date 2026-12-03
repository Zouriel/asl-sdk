package com.zouriel.asl.phone

import java.io.Closeable
import java.util.concurrent.CopyOnWriteArraySet

/** Process-local event fanout. Each `phone events` connection owns one subscriber. */
class PhoneEventHub {
    private class Subscriber(val kinds: Set<String>, val emit: (String) -> Unit)
    private val subscribers = CopyOnWriteArraySet<Subscriber>()

    /** No kinds means every hub event. */
    fun subscribe(kinds: List<String>, emit: (String) -> Unit): Closeable {
        val sub = Subscriber(kinds.toSet(), emit)
        subscribers += sub
        return Closeable { subscribers -= sub }
    }

    val subscriberCount: Int get() = subscribers.size

    fun emit(kind: String, fields: Map<String, Any?> = emptyMap()) {
        val matching = subscribers.filter { it.kinds.isEmpty() || kind in it.kinds }
        if (matching.isEmpty()) return
        val json = PhoneJson.jsonObject(linkedMapOf<String, Any?>("kind" to kind) + fields)
        matching.forEach { try { it.emit(json) } catch (_: Throwable) { subscribers -= it } }
    }
}

object PhoneEventKinds {
    /** Events that come through the shared hub. */
    val HUB = listOf("notification", "sms", "notify-button", "media", "screen", "ble")
    private const val SENSOR = "sensor:"

    fun sensorName(kind: String): String? =
        if (kind.startsWith(SENSOR)) kind.removePrefix(SENSOR).takeIf { it.isNotBlank() } else null

    /** Null when every kind exists, else what is wrong. */
    fun problem(kinds: List<String>): String? {
        val bad = kinds.firstOrNull { it !in HUB && sensorName(it) == null } ?: return null
        return "unknown event '$bad'; use: ${HUB.joinToString(", ")}, sensor:<name> (see: phone sensors)"
    }
}

/** The app in front, reported only when it changes. */
class ForegroundTracker {
    private var last: String? = null

    /** True when [pkg] is a new foreground app. A keyboard popping up is not one. */
    @Synchronized fun changed(pkg: String, keyboard: () -> String?): Boolean {
        if (pkg == last || pkg == keyboard()) return false
        last = pkg
        return true
    }
}

/** Media session updates, reported only when the track or play state changes (not on every position tick). */
class MediaChanges {
    private var last: List<Any?>? = null

    /** [state] is the launcher's music state map, or null when nothing plays. Null result: nothing new. */
    @Synchronized fun next(state: Map<String, Any?>?): Map<String, Any?>? {
        val key = state?.let { listOf(it["package"], it["title"], it["artist"], it["playing"]) }
        if (key == last) return null
        last = key
        if (state == null) return mapOf("active" to false)
        return linkedMapOf(
            "active" to true, "app" to state["package"], "title" to state["title"], "artist" to state["artist"],
            "playing" to state["playing"], "positionMs" to state["positionMs"], "durationMs" to state["durationMs"],
        )
    }
}

/** The one event source every bridge connection listens to. */
object PhoneEvents {
    val hub = PhoneEventHub()
    private val media = MediaChanges()
    private val foreground = ForegroundTracker()

    fun mediaState(state: Map<String, Any?>?) {
        media.next(state)?.let { hub.emit("media", it) }
    }

    fun windowChanged(pkg: String, keyboard: () -> String?) {
        if (foreground.changed(pkg, keyboard)) hub.emit("screen", mapOf("app" to pkg))
    }
}
