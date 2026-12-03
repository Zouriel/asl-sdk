package com.zouriel.asl.phone.handlers

import com.zouriel.asl.phone.PhoneCommandHandler
import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.phoneFail
import com.zouriel.asl.phone.android.needOnScreen
import com.zouriel.asl.phone.android.needPermission

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

object CaptureArgs {
    const val MAX_SECONDS = 600
    private const val PHOTO = "usage: phone photo [back|front] <path.jpg>"
    private const val RECORD = "usage: phone record <seconds, up to 600> <path.m4a>"

    /** What is wrong with `photo ...` or `record ...` (command name first), or null. */
    fun problem(args: List<String>): String? = when (args.firstOrNull()) {
        "photo" -> when {
            args.size == 2 && args[1] !in listOf("back", "front") -> null
            args.size == 3 && args[1] in listOf("back", "front") -> null
            else -> PHOTO
        }
        else -> if (args.size == 3 && args[1].toIntOrNull() in 1..MAX_SECONDS) null else RECORD
    }

    /** How far to turn the picture so it is upright; [device] is the screen's rotation in degrees. */
    fun jpegOrientation(sensor: Int, device: Int, front: Boolean): Int =
        (sensor - device * (if (front) -1 else 1) + 360) % 360
}

/** `phone photo` and `phone record`. */
class CaptureCommands(private val context: Context) : PhoneCommandHandler {
    override val names = setOf("photo", "record")
    private val camera = ReentrantLock()
    private val microphone = ReentrantLock()

    /** [args] were checked by [CaptureArgs.problem]; the last one is the real file path. */
    override fun handle(args: List<String>): PhoneReply {
        CaptureArgs.problem(args)?.let { phoneFail(it) }
        val file = File(args.last())
        return if (args[0] == "photo") {
            context.needPermission("the camera", "camera", Manifest.permission.CAMERA)
            needOnScreen("the camera")
            locked(camera, "the camera is already taking a photo") { photo(args.size == 3 && args[1] == "front", file) }
        } else {
            context.needPermission("the microphone", "mic", Manifest.permission.RECORD_AUDIO)
            needOnScreen("recording")
            locked(microphone, "already recording") { record(args[1].toInt(), file) }
        }
    }

    private fun <T> locked(lock: ReentrantLock, busy: String, block: () -> T): T {
        if (!lock.tryLock()) phoneFail(busy)
        try { return block() } finally { lock.unlock() }
    }

    private fun prepare(file: File) {
        val parent = file.parentFile
        if (file.isDirectory || parent == null || !(parent.isDirectory || parent.mkdirs()) || !parent.canWrite()) {
            phoneFail("can't write there; use a file inside Arch (like /root/x), or for /sdcard run: permissions files in the ~ tab")
        }
    }

    private fun record(seconds: Int, file: File): PhoneReply {
        prepare(file)
        val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context)
        else @Suppress("DEPRECATION") MediaRecorder()
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioSamplingRate(44_100)
            recorder.setAudioEncodingBitRate(128_000)
            recorder.setOutputFile(file.path)
            recorder.prepare()
            recorder.start()
            Thread.sleep(seconds * 1000L)
            recorder.stop()
        } catch (e: RuntimeException) {
            file.delete()
            phoneFail("recording failed (is another app using the microphone?): ${e.message ?: e.javaClass.simpleName}")
        } finally {
            recorder.release()
        }
        return PhoneReply.done("recorded ${seconds}s (${file.length() / 1024} KB)", mapOf("seconds" to seconds, "bytes" to file.length()))
    }

    private fun photo(front: Boolean, file: File): PhoneReply {
        prepare(file)
        val bytes = takePicture(front)
        val part = File(file.path + ".part")
        part.writeBytes(bytes)
        if (!part.renameTo(file)) {
            part.delete()
            phoneFail("couldn't save the photo there")
        }
        return PhoneReply.done("saved a photo (${bytes.size / 1024} KB)", mapOf("bytes" to bytes.size, "camera" to if (front) "front" else "back"))
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun takePicture(front: Boolean): ByteArray {
        val manager = context.getSystemService(CameraManager::class.java)
        val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
        } ?: phoneFail("this phone has no ${if (front) "front" else "back"} camera")
        val traits = manager.getCameraCharacteristics(id)
        val sizes = traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: phoneFail("the camera lists no sizes")
        val jpegSizes = sizes.getOutputSizes(ImageFormat.JPEG).sortedBy { it.width.toLong() * it.height }
        // About 12 megapixels is plenty, and quick to save.
        val still = jpegSizes.lastOrNull { it.width.toLong() * it.height <= 13_000_000 } ?: jpegSizes.first()
        val previews = sizes.getOutputSizes(ImageFormat.YUV_420_888).sortedBy { it.width * it.height }
        val small = previews.firstOrNull { it.width >= 320 && it.height >= 240 } ?: previews.first()

        val thread = HandlerThread("phone-camera").apply { start() }
        val handler = Handler(thread.looper)
        val jpeg = ImageReader.newInstance(still.width, still.height, ImageFormat.JPEG, 2)
        // A small live stream lets exposure and focus settle before the shot.
        val preview = ImageReader.newInstance(small.width, small.height, ImageFormat.YUV_420_888, 3)
        preview.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        try {
            val opened = CountDownLatch(1)
            var openError: String? = null
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { device = camera; opened.countDown() }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); openError = "another app took the camera"; opened.countDown() }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); openError = "camera error $error"; opened.countDown() }
            }, handler)
            if (!opened.await(6, TimeUnit.SECONDS) || openError != null) {
                phoneFail("the camera didn't open (${openError ?: "timed out"}); keep the launcher on screen and close other camera apps")
            }
            val camera = device!!
            val configured = CountDownLatch(1)
            camera.createCaptureSession(listOf(preview.surface, jpeg.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; configured.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) = configured.countDown()
            }, handler)
            if (!configured.await(6, TimeUnit.SECONDS) || session == null) phoneFail("the camera couldn't be set up")
            val live = session!!

            val settled = CountDownLatch(1)
            var frames = 0
            val warm = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            live.setRepeatingRequest(warm.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    val exposure = result.get(CaptureResult.CONTROL_AE_STATE)
                    if (++frames >= 12 && (exposure == null || exposure != CaptureResult.CONTROL_AE_STATE_SEARCHING)) settled.countDown()
                }
            }, handler)
            settled.await(3, TimeUnit.SECONDS)

            val shot = CountDownLatch(1)
            var bytes: ByteArray? = null
            jpeg.setOnImageAvailableListener({ reader ->
                reader.acquireNextImage()?.use { image ->
                    val buffer = image.planes[0].buffer
                    bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                }
                shot.countDown()
            }, handler)
            val rotation = when (context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpeg.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_QUALITY, 92.toByte())
                set(
                    CaptureRequest.JPEG_ORIENTATION,
                    CaptureArgs.jpegOrientation(traits.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0, rotation, front),
                )
            }
            live.capture(request.build(), null, handler)
            if (!shot.await(10, TimeUnit.SECONDS)) phoneFail("the camera didn't deliver the photo; try again")
            return bytes ?: phoneFail("the camera delivered an empty photo; try again")
        } finally {
            try { session?.close() } catch (_: Exception) { }
            device?.close()
            thread.quitSafely()
            jpeg.close()
            preview.close()
        }
    }
}
