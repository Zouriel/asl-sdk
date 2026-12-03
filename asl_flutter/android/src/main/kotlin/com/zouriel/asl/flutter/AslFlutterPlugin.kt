package com.zouriel.asl.flutter

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.zouriel.asl.core.AslCommand
import com.zouriel.asl.core.AslConfig
import com.zouriel.asl.core.AslRuntime
import com.zouriel.asl.core.AslRuntimeRegistry
import com.zouriel.asl.core.InstallProgress
import com.zouriel.asl.core.RootfsSource
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.net.URL
import java.util.concurrent.Executors

/** Flutter's Android endpoint for a host-registered ASL runtime. */
class AslFlutterPlugin : FlutterPlugin, MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler, ActivityAware {
    companion object {
        private const val channelName = "com.zouriel.asl/runtime"

        @Volatile
        private var runtimeUsed: (() -> Unit)? = null

        /** Registers Android-only host configuration before Flutter starts. */
        fun registerHostConfig(config: AslConfig) {
            AslRuntimeRegistry.register(config)
        }

        /** Sets a host composition hook, such as starting a phone bridge. */
        fun setRuntimeUsedListener(listener: (() -> Unit)?) {
            runtimeUsed = listener
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var context: Context
    private lateinit var methods: MethodChannel
    private lateinit var events: EventChannel
    private var sink: EventChannel.EventSink? = null
    private var runtime: AslRuntime? = null
    private var activity: Activity? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, channelName).also {
            it.setMethodCallHandler(this)
        }
        events = EventChannel(binding.binaryMessenger, "$channelName/events").also {
            it.setStreamHandler(this)
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        runtime?.close()
        runtime = null
        executor.shutdown()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "configure" -> respondSuccess(result, null)
            "isInstalled" -> async(result) { runtime().isInstalled() }
            "install" -> async(result) {
                runtime().install(
                    RootfsSource(
                        URL(call.argument<String>("url").orEmpty()),
                        call.argument<String>("sha256").orEmpty(),
                    ),
                    ::emitProgress,
                )
                runtimeUsed?.invoke()
                null
            }
            "shellCommand" -> async(result) { command(runtime().shellCommand(call.argument("cwd"))) }
            "execCommand" -> async(result) {
                runtime().execCommand(
                    call.argument<List<String>>("argv").orEmpty(),
                    call.argument("cwd"),
                )?.let(::command)
            }
            "prepare" -> async(result) {
                runtime().prepare()
                runtimeUsed?.invoke()
                context.applicationInfo.nativeLibraryDir
            }
            "setActiveSessions" -> async(result) {
                val count = call.argument<Int>("count") ?: 0
                requestNotificationPermission(count)
                runtime().setActiveSessions(count)
            }
            else -> respondNotImplemented(result)
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        onMain { sink = events }
    }

    override fun onCancel(arguments: Any?) {
        onMain { sink = null }
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onDetachedFromActivityForConfigChanges() { activity = null }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onDetachedFromActivity() { activity = null }

    private fun runtime(): AslRuntime {
        val config = AslRuntimeRegistry.config ?: error("ASL host configuration was not registered")
        return runtime ?: AslRuntime.create(context, config).also { runtime = it }
    }

    private fun command(command: AslCommand): Map<String, Any> = mapOf(
        "executable" to command.executable,
        "arguments" to command.arguments,
        "environment" to command.environment,
        "workingDirectory" to command.workingDirectory,
    )

    private fun emitProgress(progress: InstallProgress) {
        val event = when (progress) {
            InstallProgress.Downloading -> mapOf("kind" to "download")
            is InstallProgress.DownloadPercent -> mapOf("kind" to "download", "percent" to progress.percent)
            InstallProgress.Extracting -> mapOf("kind" to "extract")
            is InstallProgress.ExtractPercent -> mapOf("kind" to "extract", "percent" to progress.percent)
            InstallProgress.Preparing -> mapOf("kind" to "preparing")
            InstallProgress.Complete -> mapOf("kind" to "installed")
            is InstallProgress.Failed -> mapOf("kind" to "failed", "message" to progress.message)
        }
        onMain { sink?.success(event) }
    }

    private fun <T> async(result: MethodChannel.Result, action: () -> T) {
        executor.execute {
            try {
                respondSuccess(result, action())
            } catch (error: Throwable) {
                respondError(result, "ASL_ERROR", error.message, null)
            }
        }
    }

    /** Delivers Flutter channel callbacks on Android's main thread. */
    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    private fun respondSuccess(result: MethodChannel.Result, value: Any?) {
        onMain { result.success(value) }
    }

    private fun respondError(result: MethodChannel.Result, code: String, message: String?, details: Any?) {
        onMain { result.error(code, message, details) }
    }

    private fun respondNotImplemented(result: MethodChannel.Result) {
        onMain { result.notImplemented() }
    }

    private fun requestNotificationPermission(count: Int) {
        val currentActivity = activity ?: return
        if (
            count <= 0 ||
            Build.VERSION.SDK_INT < 33 ||
            currentActivity.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val preferences = currentActivity.getSharedPreferences(
            runtime().config.keepAlivePrefsName,
            Context.MODE_PRIVATE,
        )
        if (!preferences.getBoolean("asked_notifications", false)) {
            preferences.edit().putBoolean("asked_notifications", true).apply()
            currentActivity.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7781)
        }
    }
}
