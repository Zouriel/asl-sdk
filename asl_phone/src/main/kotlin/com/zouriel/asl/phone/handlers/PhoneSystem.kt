package com.zouriel.asl.phone.handlers

import com.zouriel.asl.phone.PhoneCommandHandler
import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.needsPermission
import com.zouriel.asl.phone.phoneFail
import com.zouriel.asl.phone.android.appLabel
import com.zouriel.asl.phone.android.hasPermission
import com.zouriel.asl.phone.android.needPermission

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Process
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

data class CalendarEntry(
    val title: String, val start: Long, val end: Long, val allDay: Boolean, val location: String, val calendar: String,
)

/** One app moving to or from the front. [type] is UsageEvents.Event's number. */
data class UsageEvent(val pkg: String, val activity: String, val type: Int, val time: Long)

/** Parsing and sums for volume, alarms, calendar and usage: pure, so they are unit-tested. */
object SystemText {
    /** Percent to a stream step: 0 is the quietest the stream allows, 100 the loudest. */
    fun volumeStep(percent: Int, min: Int, max: Int): Int = min + Math.round((max - min) * percent / 100f)

    fun volumePercent(step: Int, min: Int, max: Int): Int =
        if (max <= min) 0 else Math.round((step - min) * 100f / (max - min)).coerceIn(0, 100)

    fun percent(text: String): Int =
        text.removeSuffix("%").toIntOrNull()?.takeIf { it in 0..100 } ?: phoneFail("'$text' is not a number from 0 to 100")

    /** "7:05" or "19:30" as (hour, minute). */
    fun clock(text: String): Pair<Int, Int> {
        val match = Regex("(\\d{1,2}):(\\d{2})").matchEntire(text) ?: phoneFail("'$text' is not a time; use HH:MM, like 07:30")
        val (h, m) = match.destructured
        if (h.toInt() > 23 || m.toInt() > 59) phoneFail("'$text' is not a time; use HH:MM, like 07:30")
        return h.toInt() to m.toInt()
    }

    /** ISO date and time, in [zone] unless it names its own offset. */
    fun instant(text: String, zone: ZoneId): Long {
        val iso = text.trim().replace(' ', 'T')
        try {
            return OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
        }
        return try {
            LocalDateTime.parse(iso).atZone(zone).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            phoneFail("'$text' is not a date and time; use 2026-11-29T15:00 (or add +05:00)")
        }
    }

    fun calendar(list: List<CalendarEntry>, days: Int) = PhoneReply.list(
        list.sortedBy { it.start }, "nothing in the calendar for the next $days day${if (days == 1) "" else "s"}",
        {
            mapOf(
                "title" to it.title, "start" to it.start, "end" to it.end, "allDay" to it.allDay,
                "location" to it.location, "calendar" to it.calendar,
            )
        },
        {
            val time = if (it.allDay) {
                // All-day events are stored as midnight UTC.
                java.time.Instant.ofEpochMilli(it.start).atZone(ZoneId.of("UTC")).toLocalDate().toString() + " all day"
            } else {
                "${CommsText.time(it.start)} to ${CommsText.time(it.end).takeLast(5)}"
            }
            "$time  ${it.title}${if (it.location.isEmpty()) "" else " @ ${it.location}"}"
        },
    )

    private const val RESUMED = 1
    private const val PAUSED = 2
    private const val SCREEN_OFF = 16
    private const val STOPPED = 23
    private const val SHUTDOWN = 26

    /** Milliseconds each app was in front between [start] and [end], longest first. */
    fun foreground(events: List<UsageEvent>, start: Long, end: Long): List<Pair<String, Long>> {
        val open = HashMap<String, HashSet<String>>()
        val since = HashMap<String, Long>()
        val seen = HashSet<String>()
        val total = HashMap<String, Long>()
        fun close(pkg: String, at: Long) {
            val from = since.remove(pkg) ?: return
            total[pkg] = (total[pkg] ?: 0) + (at - from).coerceAtLeast(0)
        }
        for (e in events.sortedBy { it.time }) {
            when (e.type) {
                RESUMED -> {
                    seen += e.pkg
                    open.getOrPut(e.pkg) { HashSet() } += e.activity
                    since.putIfAbsent(e.pkg, e.time)
                }
                PAUSED, STOPPED -> {
                    // Already in front when the period began.
                    if (e.type == PAUSED && seen.add(e.pkg)) since[e.pkg] = start
                    val activities = open[e.pkg]
                    activities?.remove(e.activity)
                    if (activities.isNullOrEmpty()) close(e.pkg, e.time)
                }
                SCREEN_OFF, SHUTDOWN -> {
                    since.keys.toList().forEach { close(it, e.time) }
                    open.clear()
                }
            }
        }
        since.keys.toList().forEach { close(it, end) }
        return total.entries.filter { it.value > 0 }.sortedByDescending { it.value }.map { it.key to it.value }
    }
}

fun hasUsageAccess(context: Context): Boolean {
    val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
    val mode = if (Build.VERSION.SDK_INT >= 29) {
        ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
    } else {
        @Suppress("DEPRECATION")
        ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
    }
    return if (mode == AppOpsManager.MODE_DEFAULT) context.hasPermission(Manifest.permission.PACKAGE_USAGE_STATS)
    else mode == AppOpsManager.MODE_ALLOWED
}

/** `phone volume | dnd | brightness | alarm | timer | calendar | usage`. */
class SystemCommands(private val context: Context) : PhoneCommandHandler {
    override val names = setOf("volume", "dnd", "brightness", "alarm", "timer", "calendar", "usage")

    override fun handle(args: List<String>): PhoneReply = when (args[0]) {
        "volume" -> volume(args.drop(1))
        "dnd" -> dnd(args.drop(1))
        "brightness" -> brightness(args.drop(1))
        "alarm" -> if (args.size >= 2) alarm(args[1], args.drop(2).joinToString(" ")) else phoneFail("usage: phone alarm <HH:MM> [label]")
        "timer" -> timer(args.drop(1))
        "calendar" -> calendar(args.drop(1))
        else -> usage(args.drop(1))
    }

    private val streams = linkedMapOf(
        "media" to AudioManager.STREAM_MUSIC,
        "ring" to AudioManager.STREAM_RING,
        "alarm" to AudioManager.STREAM_ALARM,
        "notification" to AudioManager.STREAM_NOTIFICATION,
        "call" to AudioManager.STREAM_VOICE_CALL,
    )

    private fun volume(args: List<String>): PhoneReply {
        val usage = "usage: phone volume [media|ring|alarm|notification|call] [0-100]"
        val audio = context.getSystemService(AudioManager::class.java)
        fun min(stream: Int) = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
        fun read(name: String): Int {
            val stream = streams.getValue(name)
            return SystemText.volumePercent(audio.getStreamVolume(stream), min(stream), audio.getStreamMaxVolume(stream))
        }
        if (args.isEmpty()) {
            val all = streams.keys.associateWith { read(it) }
            return PhoneReply(all.entries.joinToString("\n") { "${it.key}: ${it.value}%" }, all)
        }
        val name = args[0]
        if (name !in streams || args.size > 2) phoneFail(usage)
        if (args.size == 2) {
            val stream = streams.getValue(name)
            audio.setStreamVolume(stream, SystemText.volumeStep(SystemText.percent(args[1]), min(stream), audio.getStreamMaxVolume(stream)), 0)
        }
        val now = read(name)
        return PhoneReply("$name: $now%", mapOf("stream" to name, "percent" to now))
    }

    private fun dnd(args: List<String>): PhoneReply {
        val manager = context.getSystemService(NotificationManager::class.java)
        fun status(): PhoneReply {
            val mode = when (manager.currentInterruptionFilter) {
                NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
                NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
                NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
                NotificationManager.INTERRUPTION_FILTER_NONE -> "silent"
                else -> "unknown"
            }
            return PhoneReply("do not disturb: $mode", mapOf("mode" to mode, "on" to (mode != "off" && mode != "unknown")))
        }
        if (args.isEmpty()) return status()
        val filter = when (args.singleOrNull()) {
            "on", "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
            else -> phoneFail("usage: phone dnd [on|off|priority|alarms]")
        }
        if (!manager.isNotificationPolicyAccessGranted) phoneFail(needsPermission("changing do not disturb", "dnd"))
        manager.setInterruptionFilter(filter)
        Thread.sleep(300)
        return status()
    }

    private fun brightness(args: List<String>): PhoneReply {
        val resolver = context.contentResolver
        if (args.isNotEmpty()) {
            if (args.size != 1) phoneFail("usage: phone brightness [0-100|auto]")
            val level = if (args[0] == "auto") null else SystemText.percent(args[0])
            if (!Settings.System.canWrite(context)) phoneFail(needsPermission("changing the brightness", "settings"))
            Settings.System.putInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                if (level == null) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            )
            if (level != null) {
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, SystemText.volumeStep(level, 1, 255))
            }
        }
        val auto = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) ==
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        val percent = SystemText.volumePercent(Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 0), 1, 255)
        return PhoneReply("brightness: $percent%${if (auto) " (auto)" else ""}", mapOf("percent" to percent, "auto" to auto))
    }

    private fun clockApp(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) == null) phoneFail("no clock app on this phone accepts that")
        context.startActivity(intent)
    }

    private fun alarm(time: String, label: String): PhoneReply {
        val (hour, minute) = SystemText.clock(time)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        clockApp(intent)
        val at = "%02d:%02d".format(hour, minute)
        // Android gives no answer back, so this reports what was asked for.
        return PhoneReply.done("asked the clock app for an alarm at $at", mapOf("time" to at, "label" to label))
    }

    private fun timer(args: List<String>): PhoneReply {
        val seconds = args.firstOrNull()?.toIntOrNull()?.takeIf { it in 1..86400 }
            ?: phoneFail("usage: phone timer <seconds, up to 86400> [label]")
        val label = args.drop(1).joinToString(" ")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        clockApp(intent)
        return PhoneReply.done(
            "asked the clock app for a timer of ${CommsText.duration(seconds.toLong())}",
            mapOf("seconds" to seconds, "label" to label),
        )
    }

    private fun calendar(args: List<String>): PhoneReply {
        val usage = "usage: phone calendar [days] | calendar add <start> <end> <title>"
        val adding = args.firstOrNull() == "add"
        if (adding && args.size < 4) phoneFail(usage)
        val days = if (adding || args.isEmpty()) 7
        else args.singleOrNull()?.toIntOrNull()?.takeIf { it in 1..90 } ?: phoneFail(usage)
        context.needPermission(
            "the calendar", "calendar", Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR,
        )
        return if (adding) addEvent(args[1], args[2], args.drop(3).joinToString(" ")) else agenda(days)
    }

    private fun agenda(days: Int): PhoneReply {
        val now = System.currentTimeMillis()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, now)
            ContentUris.appendId(it, now + days * 86_400_000L)
        }.build()
        val columns = arrayOf(
            CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )
        val out = ArrayList<CalendarEntry>()
        context.contentResolver.query(uri, columns, "${CalendarContract.Instances.VISIBLE} = 1", null, "begin ASC")?.use { c ->
            while (c.moveToNext() && out.size < 500) {
                out += CalendarEntry(
                    c.getString(0).orEmpty(), c.getLong(1), c.getLong(2), c.getInt(3) == 1,
                    c.getString(4).orEmpty(), c.getString(5).orEmpty(),
                )
            }
        }
        return SystemText.calendar(out, days)
    }

    private fun addEvent(startText: String, endText: String, title: String): PhoneReply {
        val zone = ZoneId.systemDefault()
        val start = SystemText.instant(startText, zone)
        val end = SystemText.instant(endText, zone)
        if (end <= start) phoneFail("the end must be after the start")
        var calendar: Long? = null
        var calendarName = ""
        // The main calendar the user may write to.
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR} " +
                "AND ${CalendarContract.Calendars.VISIBLE} = 1",
            null, "${CalendarContract.Calendars.IS_PRIMARY} DESC, ${CalendarContract.Calendars._ID} ASC",
        )?.use { c ->
            if (c.moveToFirst()) {
                calendar = c.getLong(0)
                calendarName = c.getString(1).orEmpty()
            }
        }
        val id = calendar ?: phoneFail("no calendar on this phone can be written to; add an account in a calendar app")
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, id)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.EVENT_TIMEZONE, zone.id)
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: phoneFail("the calendar refused the event")
        return PhoneReply.done(
            "added \"$title\" ${CommsText.time(start)} to $calendarName",
            mapOf("id" to ContentUris.parseId(uri), "title" to title, "start" to start, "end" to end, "calendar" to calendarName),
        )
    }

    private fun usage(args: List<String>): PhoneReply {
        val hours = if (args.isEmpty()) 24
        else args.singleOrNull()?.toIntOrNull()?.takeIf { it in 1..168 } ?: phoneFail("usage: phone usage [hours, up to 168]")
        if (!hasUsageAccess(context)) phoneFail(needsPermission("app usage", "usage"))
        val manager = context.getSystemService(UsageStatsManager::class.java)
        val end = System.currentTimeMillis()
        val start = end - hours * 3_600_000L
        val events = ArrayList<UsageEvent>()
        val raw = manager.queryEvents(start, end)
        val event = UsageEvents.Event()
        while (raw.hasNextEvent()) {
            raw.getNextEvent(event)
            events += UsageEvent(event.packageName.orEmpty(), event.className.orEmpty(), event.eventType, event.timeStamp)
        }
        val apps = SystemText.foreground(events, start, end).filter { it.second >= 1000 }
        return PhoneReply.list(
            apps.map { Triple(appLabel(context, it.first), it.first, it.second / 1000) },
            "no app use recorded in the last $hours h",
            { mapOf("label" to it.first, "package" to it.second, "seconds" to it.third) },
            { "${CommsText.duration(it.third).padStart(8)}  ${it.first}" },
        )
    }
}
