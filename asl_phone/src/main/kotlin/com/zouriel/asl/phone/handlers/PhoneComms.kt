package com.zouriel.asl.phone.handlers

import com.zouriel.asl.phone.PhoneCommandHandler
import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.phoneFail
import com.zouriel.asl.phone.android.needPermission

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class PhoneContact(val name: String, val numbers: List<String>)
data class CallEntry(val number: String, val name: String?, val type: String, val seconds: Long, val at: Long)
data class SmsEntry(val address: String, val text: String, val at: Long, val sent: Boolean)

/** Text and matching for contacts, the call log and messages: pure, so it is unit-tested. */
object CommsText {
    fun time(at: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(at))

    fun duration(seconds: Long): String = when {
        seconds >= 3600 -> "%dh %02dm".format(seconds / 3600, seconds % 3600 / 60)
        seconds >= 60 -> "%dm %02ds".format(seconds / 60, seconds % 60)
        else -> "${seconds}s"
    }

    /** Android's CallLog.Calls.TYPE values. */
    fun callType(type: Int): String = when (type) {
        1 -> "in"
        2 -> "out"
        3 -> "missed"
        4 -> "voicemail"
        5 -> "rejected"
        6 -> "blocked"
        7 -> "in"
        else -> "unknown"
    }

    private fun digits(s: String) = s.filter { it.isDigit() }

    /** [names] and [numbers] are (contact id, value) rows. [query] matches a name or part of a number. */
    fun contacts(names: List<Pair<Long, String>>, numbers: List<Pair<Long, String>>, query: String?): List<PhoneContact> {
        val byId = numbers.groupBy({ it.first }, { it.second })
        val all = names.map { (id, name) ->
            // The same number often comes from several accounts, spaced differently.
            PhoneContact(name, byId[id].orEmpty().distinctBy { digits(it).ifEmpty { it } })
        }
        val wanted = query?.trim().orEmpty()
        if (wanted.isEmpty()) return all
        val number = if (wanted.all { it.isDigit() || it in " +-()" }) digits(wanted) else ""
        return all.filter { c ->
            c.name.contains(wanted, ignoreCase = true) || (number.length >= 3 && c.numbers.any { number in digits(it) })
        }
    }

    fun contactsReply(list: List<PhoneContact>) = PhoneReply.list(
        list, "no contacts found",
        { mapOf("name" to it.name, "numbers" to it.numbers) },
        { "${it.name}  ${it.numbers.joinToString(", ").ifEmpty { "(no number)" }}" },
    )

    fun callsReply(list: List<CallEntry>) = PhoneReply.list(
        list, "no calls",
        {
            mapOf(
                "number" to it.number, "name" to it.name, "type" to it.type, "durationSeconds" to it.seconds,
                "time" to it.at, "when" to time(it.at),
            )
        },
        {
            "${time(it.at)}  ${it.type.padEnd(8)}  ${it.name?.let { n -> "$n " }.orEmpty()}" +
                "${it.number.ifEmpty { "(hidden number)" }}  ${duration(it.seconds)}"
        },
    )

    fun smsReply(list: List<SmsEntry>) = PhoneReply.list(
        list, "no messages",
        { mapOf("address" to it.address, "text" to it.text, "sent" to it.sent, "time" to it.at, "when" to time(it.at)) },
        { "${time(it.at)}  ${if (it.sent) "to" else "from"} ${it.address}: ${it.text.replace('\n', ' ')}" },
    )

    /** Why Android didn't send (SmsManager result codes). */
    fun smsFailure(code: Int): String = when (code) {
        1 -> "the network or SIM refused it"
        2 -> "mobile radio is off (flight mode?)"
        3 -> "the message was malformed"
        4 -> "no mobile service"
        5 -> "too many messages queued"
        else -> "error code $code"
    }
}

/** `phone call | contacts | calllog | sms`. */
class CommsCommands(private val context: Context) : PhoneCommandHandler {
    override val names = setOf("call", "contacts", "calllog", "sms")

    override fun handle(args: List<String>): PhoneReply = when (args[0]) {
        "call" -> if (args.size == 2) call(args[1]) else usage()
        "contacts" -> contacts(args.drop(1).joinToString(" "))
        "calllog" -> if (args.size <= 2) callLog(count(args.getOrNull(1))) else usage()
        "sms" -> when {
            args.getOrNull(1) == "list" && args.size <= 3 -> smsList(count(args.getOrNull(2)))
            args.getOrNull(1) == "send" && args.size >= 4 -> smsSend(args[2], args.drop(3).joinToString(" "))
            else -> usage()
        }
        else -> usage()
    }

    private fun count(text: String?) = if (text == null) 20 else text.toIntOrNull()?.coerceIn(1, 500) ?: usage()

    private fun usage(): Nothing =
        phoneFail("usage: phone call <number> | contacts [query] | calllog [n] | sms list [n] | sms send <number> <text>")

    private fun call(number: String): PhoneReply {
        context.needPermission("calling", "phone", Manifest.permission.CALL_PHONE)
        context.startActivity(
            Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return PhoneReply.done("calling $number", mapOf("number" to number))
    }

    private fun rows(uri: Uri, idColumn: String, valueColumn: String, order: String?): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        context.contentResolver.query(uri, arrayOf(idColumn, valueColumn), null, null, order)?.use { cur ->
            while (cur.moveToNext()) out += cur.getLong(0) to (cur.getString(1) ?: continue)
        }
        return out
    }

    private fun contacts(query: String): PhoneReply {
        context.needPermission("reading contacts", "contacts", Manifest.permission.READ_CONTACTS)
        val names = rows(
            ContactsContract.Contacts.CONTENT_URI, ContactsContract.Contacts._ID,
            ContactsContract.Contacts.DISPLAY_NAME, ContactsContract.Contacts.DISPLAY_NAME,
        )
        val numbers = rows(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.NUMBER, null,
        )
        return CommsText.contactsReply(CommsText.contacts(names, numbers, query))
    }

    private fun callLog(n: Int): PhoneReply {
        context.needPermission("reading the call log", "call log", Manifest.permission.READ_CALL_LOG)
        val out = ArrayList<CallEntry>()
        val columns = arrayOf(
            CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DURATION, CallLog.Calls.DATE,
        )
        context.contentResolver.query(CallLog.Calls.CONTENT_URI, columns, null, null, "${CallLog.Calls.DATE} DESC")?.use { cur ->
            while (out.size < n && cur.moveToNext()) {
                out += CallEntry(
                    cur.getString(0).orEmpty(), cur.getString(1)?.takeIf { it.isNotBlank() },
                    CommsText.callType(cur.getInt(2)), cur.getLong(3), cur.getLong(4),
                )
            }
        }
        return CommsText.callsReply(out)
    }

    private fun smsList(n: Int): PhoneReply {
        context.needPermission("reading messages", "sms", Manifest.permission.READ_SMS)
        val out = ArrayList<SmsEntry>()
        context.contentResolver.query(
            Uri.parse("content://sms"), arrayOf("address", "body", "date", "type"), null, null, "date DESC",
        )?.use { cur ->
            while (out.size < n && cur.moveToNext()) {
                out += SmsEntry(cur.getString(0).orEmpty(), cur.getString(1).orEmpty(), cur.getLong(2), cur.getInt(3) != 1)
            }
        }
        return CommsText.smsReply(out)
    }

    private fun smsSend(number: String, text: String): PhoneReply {
        context.needPermission("sending messages", "sms", Manifest.permission.SEND_SMS)
        val manager = (if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java) else null)
            ?: @Suppress("DEPRECATION") SmsManager.getDefault()
        val parts = manager.divideMessage(text)
        val action = "${context.packageName}.SMS_SENT.${UUID.randomUUID()}"
        val waiting = CountDownLatch(parts.size)
        val failure = AtomicInteger(Activity.RESULT_OK)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (resultCode != Activity.RESULT_OK) failure.set(resultCode)
                waiting.countDown()
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val confirmed = try {
            val sentIntents = ArrayList(
                parts.indices.map {
                    PendingIntent.getBroadcast(
                        context, it, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE,
                    )
                },
            )
            manager.sendMultipartTextMessage(number, null, parts, sentIntents, null)
            waiting.await(30, TimeUnit.SECONDS)
        } finally {
            context.unregisterReceiver(receiver)
        }
        if (failure.get() != Activity.RESULT_OK) phoneFail("the message was not sent: ${CommsText.smsFailure(failure.get())}")
        val status = if (confirmed) "sent" else "unconfirmed"
        val message = if (confirmed) "sent to $number" else "handed to Android for $number; no send confirmation after 30 s"
        return PhoneReply.done(message, mapOf("to" to number, "parts" to parts.size, "status" to status))
    }
}
