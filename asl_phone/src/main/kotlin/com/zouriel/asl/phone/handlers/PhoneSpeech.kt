package com.zouriel.asl.phone.handlers

import com.zouriel.asl.phone.PhoneCommandHandler
import com.zouriel.asl.phone.PhoneReply
import com.zouriel.asl.phone.needsPermission
import com.zouriel.asl.phone.phoneFail
import com.zouriel.asl.phone.android.needOnScreen
import com.zouriel.asl.phone.android.needPermission

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

object SpeechText {
    /** SpeechRecognizer.ERROR_* by number, with what to do about it. */
    fun listenError(code: Int): String = when (code) {
        1, 2 -> "speech recognition couldn't reach its server; check the internet connection"
        3 -> "the microphone couldn't be recorded; close other apps using it"
        4 -> "the speech service failed; try again"
        5 -> "speech recognition stopped; try again"
        6 -> "heard nothing; speak after starting phone listen"
        7 -> "didn't catch any words; try again"
        8 -> "speech recognition is busy; try again in a moment"
        9 -> needsPermission("the microphone", "mic") + " (the speech app, e.g. Google, needs the microphone too)"
        12, 13 -> "speech recognition has no model for the phone's language; add it in the speech app's settings"
        else -> "speech recognition failed (code $code)"
    }

    /** How long saying [length] characters may take before giving up, in seconds. */
    fun speakTimeout(length: Int): Long = 20L + length / 8
}

/** `phone say <text>` and `phone listen [secs]`. */
class SpeechCommands(private val context: Context, private val mainHandler: Handler) : PhoneCommandHandler {
    override val names = setOf("say", "listen")
    private var tts: TextToSpeech? = null
    private val speaking = ReentrantLock()
    private val listening = ReentrantLock()

    override fun handle(args: List<String>): PhoneReply = when (args[0]) {
        "say" -> say(args.drop(1).joinToString(" ").ifBlank { phoneFail("usage: phone say <text>") })
        else -> {
            val usage = "usage: phone listen [seconds, 2 to 60]"
            if (args.size > 2) phoneFail(usage)
            listen(if (args.size == 1) 10 else args[1].toIntOrNull()?.takeIf { it in 2..60 } ?: phoneFail(usage))
        }
    }

    /** Stops anything being said now (voice mode switched off mid-answer). */
    fun stop() {
        mainHandler.post { tts?.stop() }
    }

    private fun engine(): TextToSpeech {
        tts?.let { return it }
        val ready = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        var created: TextToSpeech? = null
        mainHandler.post { created = TextToSpeech(context) { status = it; ready.countDown() } }
        if (!ready.await(10, TimeUnit.SECONDS) || status != TextToSpeech.SUCCESS) {
            mainHandler.post { created?.shutdown() }
            phoneFail("no text-to-speech engine answered; set one up in Android Settings > Text-to-speech")
        }
        return created!!.also { tts = it }
    }

    private fun say(text: String): PhoneReply {
        if (text.length > TextToSpeech.getMaxSpeechInputLength()) {
            phoneFail("that is too long to say at once (limit ${TextToSpeech.getMaxSpeechInputLength()} characters)")
        }
        // One at a time: a second `say` waits its turn.
        speaking.lock()
        try {
            val engine = engine()
            val id = UUID.randomUUID().toString()
            val done = CountDownLatch(1)
            var problem: String? = null
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { if (utteranceId == id) done.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == id) { problem = "the speech engine failed"; done.countDown() }
                }
                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId == id) { problem = "speech was interrupted"; done.countDown() }
                }
            })
            if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
                tts = null
                engine.shutdown()
                phoneFail("the speech engine refused; try again")
            }
            if (!done.await(SpeechText.speakTimeout(text.length), TimeUnit.SECONDS)) {
                engine.stop()
                phoneFail("speaking took too long and was stopped")
            }
            problem?.let { phoneFail(it) }
            return PhoneReply.done("said it")
        } finally {
            speaking.unlock()
        }
    }

    private fun listen(seconds: Int): PhoneReply {
        context.needPermission("the microphone", "mic", Manifest.permission.RECORD_AUDIO)
        needOnScreen("listening")
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            phoneFail("this phone has no speech recognition service; install one (e.g. the Google app)")
        }
        if (!listening.tryLock()) phoneFail("already listening")
        try {
            val done = CountDownLatch(1)
            var heard: String? = null
            var partial: String? = null
            var error: Int? = null
            var recognizer: SpeechRecognizer? = null
            fun first(bundle: Bundle?) =
                bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }
            val listener = object : RecognitionListener {
                override fun onResults(results: Bundle?) { heard = first(results); done.countDown() }
                override fun onPartialResults(partialResults: Bundle?) { first(partialResults)?.let { partial = it } }
                override fun onError(code: Int) { error = code; done.countDown() }
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            }
            mainHandler.post {
                try {
                    val created = SpeechRecognizer.createSpeechRecognizer(context)
                    recognizer = created
                    created.setRecognitionListener(listener)
                    created.startListening(
                        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
                    )
                } catch (_: Exception) {
                    error = 5
                    done.countDown()
                }
            }
            try {
                if (!done.await(seconds.toLong(), TimeUnit.SECONDS)) {
                    mainHandler.post { recognizer?.stopListening() }
                    done.await(8, TimeUnit.SECONDS)
                }
            } finally {
                mainHandler.post { recognizer?.destroy() }
            }
            val text = heard ?: partial ?: phoneFail(SpeechText.listenError(error ?: 6))
            return PhoneReply(text, mapOf("text" to text))
        } finally {
            listening.unlock()
        }
    }
}
