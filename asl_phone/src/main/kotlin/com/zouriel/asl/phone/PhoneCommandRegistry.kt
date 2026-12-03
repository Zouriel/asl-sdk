package com.zouriel.asl.phone

/** A set of related `phone` commands. Add features here, not in the socket server. */
interface PhoneCommandHandler {
    val names: Set<String>

    /** [args] starts with the command name. May throw [PhoneError]. */
    fun handle(args: List<String>): PhoneReply
}

class PhoneCommandRegistry(private val groups: List<PhoneCommandHandler>) {
    /** Null when no group knows the command. */
    fun dispatch(args: List<String>): PhoneReply? {
        val name = args.firstOrNull() ?: return null
        val group = groups.firstOrNull { name in it.names } ?: return null
        return try {
            group.handle(args)
        } catch (e: PhoneError) {
            PhoneReply.fail(e.message.orEmpty())
        } catch (e: SecurityException) {
            val permission = PERMISSION_FOR[name]
            PhoneReply.fail(
                if (permission != null) needsPermission("phone $name", permission)
                else "Android refused phone $name: ${e.message ?: "not allowed"}",
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            PhoneReply.fail("phone $name was interrupted; try again")
        } catch (e: Exception) {
            PhoneReply.fail("phone $name failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    companion object {
        /** The `permissions <name>` to suggest when Android refuses a command. */
        val PERMISSION_FOR = mapOf(
            "call" to "phone", "contacts" to "contacts", "calllog" to "call log", "sms" to "sms",
            "location" to "location", "signal" to "phone", "media" to "music", "notif" to "music",
            "screen" to "accessibility", "ble" to "bluetooth", "listen" to "mic", "record" to "mic",
            "photo" to "camera", "dnd" to "dnd", "volume" to "dnd", "brightness" to "settings",
            "calendar" to "calendar", "usage" to "usage",
        )
    }
}
