package com.zouriel.asl.phone

/**
 * What a `phone` command answers: [text] for people, [data] for `--json`
 * (maps, lists, strings, numbers). A failure has [failed] set and its text is
 * "error: why and how to fix it".
 */
class PhoneReply(val text: String, val data: Any?, val failed: Boolean = false, val exitCode: Int = 0) {

    companion object {
        /** Something was done: `{"ok":true,"message":...}` plus [extra]. */
        fun done(message: String, extra: Map<String, Any?> = emptyMap()) =
            PhoneReply(message, linkedMapOf<String, Any?>("ok" to true, "message" to message) + extra)

        fun fail(why: String) = PhoneReply("error: ${why.removePrefix("error: ")}", null, true)

        /** A command-specific, non-error terminal result (for example a user timeout). */
        fun exit(code: Int, message: String) = PhoneReply("", mapOf("message" to message), false, code)

        /** A list: a JSON array, or one line per item ([empty] when there are none). */
        fun <T> list(items: List<T>, empty: String, json: (T) -> Any?, line: (T) -> String) =
            PhoneReply(if (items.isEmpty()) empty else items.joinToString("\n", transform = line), items.map(json))
    }
}

/** A command that can't run: the message says why and how to fix it. */
class PhoneError(message: String) : Exception(message)

fun phoneFail(why: String): Nothing = throw PhoneError(why)

/** The words that send someone to the right switch. */
fun needsPermission(what: String, name: String) = "$what is not allowed yet; in the ~ tab run: permissions $name"

/** Small JSON writer for the bridge; keeps protocol output independent of Android code. */
object PhoneJson {
    fun jsonObject(values: Map<String, Any?>): String = encode(values)

    fun encode(value: Any?): String = when (value) {
        null -> "null"
        is Boolean, is Int, is Long -> value.toString()
        // JSON has no NaN or Infinity.
        is Float -> if (value.isFinite()) value.toString() else "null"
        is Double -> if (value.isFinite()) value.toString() else "null"
        is Number -> value.toString()
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { "\"${escape(it.key.toString())}\":${encode(it.value)}" }
        is Iterable<*> -> value.joinToString(",", "[", "]") { encode(it) }
        else -> "\"${escape(value.toString())}\""
    }

    private fun escape(value: String): String = buildString {
        value.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}
