package com.zouriel.asl.phone.android

import android.app.ActivityManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.zouriel.asl.phone.PhoneBridgeActions
import com.zouriel.asl.phone.PhoneCommandRegistry
import com.zouriel.asl.phone.PhoneError
import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.needsPermission
import com.zouriel.asl.phone.phoneFail
import com.zouriel.asl.phone.handlers.PhoneRadios
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Throws a [PhoneError] naming `permissions [name]` unless every one of [permissions] is granted. */
fun Context.needPermission(what: String, name: String, vararg permissions: String) {
    if (permissions.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
        phoneFail(needsPermission(what, name))
    }
}

fun Context.hasPermission(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Camera and microphone work only while the launcher is the app on screen. */
fun needOnScreen(what: String) {
    val info = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(info)
    if (info.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
        phoneFail("$what only works while the launcher is on screen; open a terminal tab and keep it in front")
    }
}

fun appLabel(context: Context, pkg: String): String = try {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
} catch (_: Exception) {
    pkg
}

class AndroidPhoneActions(
    private val context: Context,
    private val mainHandler: Handler,
    private val registry: PhoneCommandRegistry,
    private val phoneRadios: PhoneRadios,
    private val eventSource: (List<String>, (String) -> Unit) -> Closeable,
) : PhoneBridgeActions {

    private inline fun guard(what: String, block: () -> PhoneReply): PhoneReply = try {
        block()
    } catch (e: PhoneError) {
        PhoneReply.fail(e.message.orEmpty())
    } catch (e: Exception) {
        PhoneReply.fail("$what failed: ${e.message ?: e.javaClass.simpleName}")
    }

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        val latch = CountDownLatch(1)
        mainHandler.post { value = runCatching(block); latch.countDown() }
        if (!latch.await(3, TimeUnit.SECONDS)) phoneFail("the launcher was too busy; try again")
        return value!!.getOrThrow()
    }

    private fun fileUri(path: String): Uri {
        val file = File(path)
        if (!file.isFile) phoneFail("file not found: $path")
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    override fun open(target: String) = guard("open") {
        val intent = Intent(Intent.ACTION_VIEW)
        if (Regex("(?i)^(https?|mailto|tel|geo|sms):").containsMatchIn(target)) {
            intent.data = Uri.parse(target)
        } else {
            val uri = fileUri(target)
            intent.setDataAndType(uri, context.contentResolver.getType(uri) ?: "application/octet-stream")
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        PhoneReply.done("opened")
    }

    override fun share(text: String?, path: String?) = guard("share") {
        val send = Intent(Intent.ACTION_SEND).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (path != null) {
            val uri = fileUri(path)
            send.type = context.contentResolver.getType(uri) ?: "application/octet-stream"
            send.putExtra(Intent.EXTRA_STREAM, uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            send.type = "text/plain"
            send.putExtra(Intent.EXTRA_TEXT, text.orEmpty())
        }
        context.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        PhoneReply.done("shared")
    }

    override fun clipboardGet() = guard("clip") {
        val value = onMain {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        }
        PhoneReply(value, mapOf("text" to value))
    }

    override fun clipboardSet(text: String) = guard("clip set") {
        onMain {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("phone", text))
        }
        PhoneReply.done("copied")
    }

    override fun battery() = guard("battery") {
        val bm = context.getSystemService(BatteryManager::class.java)
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        PhoneReply("$level% ${if (charging) "charging" else "not charging"}", mapOf("level" to level, "charging" to charging))
    }

    override fun vibrate(ms: Long) = guard("vibrate") {
        val v = if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java).defaultVibrator
        else context.getSystemService(Vibrator::class.java)
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        PhoneReply.done("vibrated")
    }

    override fun torch(on: Boolean) = guard("torch") {
        val cm = context.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: phoneFail("this phone has no camera flash")
        cm.setTorchMode(id, on)
        PhoneReply.done("torch ${if (on) "on" else "off"}")
    }

    override fun info(): PhoneReply {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown ABI"
        return PhoneReply(
            "${Build.MODEL}, Android ${Build.VERSION.RELEASE}, $abi",
            mapOf("model" to Build.MODEL, "android" to Build.VERSION.RELEASE, "sdk" to Build.VERSION.SDK_INT, "abi" to abi),
        )
    }

    override fun wifi(args: List<String>) = guard("wifi") { phoneRadios.wifi(args) }
    override fun bluetooth(args: List<String>) = guard("bt") { phoneRadios.bluetooth(args) }

    override fun events(kinds: List<String>, emit: (String) -> Unit): Closeable {
        return eventSource(kinds, emit)
    }
}
