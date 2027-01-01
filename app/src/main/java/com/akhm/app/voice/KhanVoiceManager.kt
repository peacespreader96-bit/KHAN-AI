package com.akhm.app.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class VoiceUiState(
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val partialTranscript: String = "",
    val ttsReady: Boolean = false,
    val voiceStatusMessage: String? = null
)

/**
 * Zero-bloat on-device Voice I/O manager:
 * - Free offline-preferred STT via Android SpeechRecognizer (API 31+ on-device recognizer when available).
 * - Free hands-free streaming sentence-chunked TTS via Android TextToSpeech.
 * - Clean storage inspection for optional downloaded Whisper/Kokoro voice packs.
 */
class KhanVoiceManager(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private val ttsGenerationId = AtomicLong(0L)
    private val utteranceCounter = AtomicInteger(0)

    private val streamBuffer = StringBuilder()
    private val streamLock = Any()

    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    private var watchdogRunnable: Runnable? = null

    fun initTtsIfNeeded() {
        if (tts != null) return
        mainHandler.post {
            if (tts != null) return@post
            try {
                tts = TextToSpeech(appContext) { status ->
                    val ready = status == TextToSpeech.SUCCESS
                    if (ready) {
                        val res = tts?.setLanguage(Locale.getDefault())
                        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts?.setLanguage(Locale.US)
                        }
                        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                _state.value = _state.value.copy(isSpeaking = true)
                            }
                            override fun onDone(utteranceId: String?) {
                                _state.value = _state.value.copy(isSpeaking = false)
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                _state.value = _state.value.copy(isSpeaking = false)
                            }
                        })
                    }
                    _state.value = _state.value.copy(ttsReady = ready)
                }
            } catch (_: Throwable) {
                _state.value = _state.value.copy(ttsReady = false)
            }
        }
    }

    /** Start free offline-preferred voice input. Caller must verify RECORD_AUDIO permission first. */
    fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        stopSpeaking()
        mainHandler.post {
            try {
                cancelWatchdogLocked()
                destroyRecognizerLocked()

                val recognizer = if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                } else if (SpeechRecognizer.isRecognitionAvailable(appContext)) {
                    SpeechRecognizer.createSpeechRecognizer(appContext)
                } else {
                    onError("On-device speech recognition is unavailable on this phone.")
                    return@post
                }
                speechRecognizer = recognizer
                var latestPartial = ""

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _state.value = _state.value.copy(isListening = true, partialTranscript = "", voiceStatusMessage = "Listening...")
                        scheduleWatchdog(15_000L) {
                            val fallback = latestPartial.trim()
                            stopListening()
                            if (fallback.isNotEmpty()) onFinal(fallback)
                        }
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        scheduleWatchdog(5_000L) {
                            val fallback = latestPartial.trim()
                            stopListening()
                            if (fallback.isNotEmpty()) onFinal(fallback)
                        }
                    }
                    override fun onError(error: Int) {
                        cancelWatchdogLocked()
                        _state.value = _state.value.copy(isListening = false, voiceStatusMessage = null)
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that. Tap mic to try again."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice engine busy. Tap mic again."
                            else -> "Voice input error ($error)."
                        }
                        if (latestPartial.isNotBlank() && error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            onFinal(latestPartial.trim())
                        } else {
                            onError(msg)
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        cancelWatchdogLocked()
                        _state.value = _state.value.copy(isListening = false, voiceStatusMessage = null)
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        val resolved = text.ifEmpty { latestPartial.trim() }
                        if (resolved.isNotEmpty()) onFinal(resolved)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (p.isNotEmpty()) {
                            latestPartial = p
                            _state.value = _state.value.copy(partialTranscript = p)
                            onPartial(p)
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                }
                recognizer.startListening(intent)
            } catch (t: Throwable) {
                _state.value = _state.value.copy(isListening = false, voiceStatusMessage = null)
                onError("Voice input failed: ${t.message ?: "unavailable"}")
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            cancelWatchdogLocked()
            try { speechRecognizer?.stopListening() } catch (_: Throwable) {}
            _state.value = _state.value.copy(isListening = false, voiceStatusMessage = null)
        }
    }

    // ---- Sentence-Chunked Streaming TTS ----

    fun beginSpeechStream() {
        initTtsIfNeeded()
        ttsGenerationId.incrementAndGet()
        synchronized(streamLock) { streamBuffer.setLength(0) }
        mainHandler.post {
            try { tts?.stop() } catch (_: Throwable) {}
        }
    }

    fun appendSpeechToken(delta: String) {
        if (delta.isEmpty()) return
        val toSpeak = synchronized(streamLock) {
            streamBuffer.append(delta)
            extractReadyChunk(streamBuffer)
        }
        if (toSpeak.isNotEmpty()) speakSanitized(toSpeak)
    }

    fun flushSpeechStream() {
        val remaining = synchronized(streamLock) {
            val s = streamBuffer.toString()
            streamBuffer.setLength(0)
            s
        }
        if (remaining.isNotBlank()) speakSanitized(remaining)
    }

    fun stopSpeaking() {
        ttsGenerationId.incrementAndGet()
        synchronized(streamLock) { streamBuffer.setLength(0) }
        mainHandler.post {
            try { tts?.stop() } catch (_: Throwable) {}
            _state.value = _state.value.copy(isSpeaking = false)
        }
    }

    private fun speakSanitized(raw: String) {
        val clean = sanitizeForSpeech(raw)
        if (clean.isBlank()) return
        val genId = ttsGenerationId.get()
        mainHandler.post {
            if (genId != ttsGenerationId.get()) return@post
            val engine = tts ?: return@post
            val id = "khan_tts_${genId}_${utteranceCounter.incrementAndGet()}"
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
            }
            try {
                engine.speak(clean.take(400), TextToSpeech.QUEUE_ADD, params, id)
            } catch (_: Throwable) {}
        }
    }

    fun release() {
        stopSpeaking()
        mainHandler.post {
            cancelWatchdogLocked()
            destroyRecognizerLocked()
            try { tts?.shutdown() } catch (_: Throwable) {}
            tts = null
        }
    }

    fun hasDownloadedVoicePack(fileName: String): Boolean {
        val voiceDir = File(appContext.filesDir, "voice")
        val f = File(voiceDir, fileName)
        return f.isFile && f.length() > 1024L
    }

    private fun scheduleWatchdog(delayMs: Long, action: () -> Unit) {
        cancelWatchdogLocked()
        val r = Runnable { action() }
        watchdogRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelWatchdogLocked() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun destroyRecognizerLocked() {
        try { speechRecognizer?.cancel() } catch (_: Throwable) {}
        try { speechRecognizer?.destroy() } catch (_: Throwable) {}
        speechRecognizer = null
    }

    companion object {
        private val THINK_RE = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
        private val TOOL_RE = Regex("<tool_call>[\\s\\S]*?</tool_call>", RegexOption.IGNORE_CASE)
        private val FENCE_RE = Regex("```[\\s\\S]*?```")
        private val URL_RE = Regex("https?://\\S+")
        private val MD_SYMBOL_RE = Regex("[*_`#~>]+")

        fun sanitizeForSpeech(raw: String): String {
            var s = THINK_RE.replace(raw, " ")
            s = TOOL_RE.replace(s, " ")
            s = FENCE_RE.replace(s, " code block omitted. ")
            s = URL_RE.replace(s, " link ")
            s = MD_SYMBOL_RE.replace(s, "")
            return s.replace(Regex("\\s+"), " ").trim()
        }

        internal fun extractReadyChunk(buf: StringBuilder): String {
            if (buf.length < 24) return ""
            // Look for sentence boundary
            for (i in 20 until buf.length - 1) {
                val c = buf[i]
                val next = buf[i + 1]
                if ((c == '.' || c == '!' || c == '?' || c == '\n') && next.isWhitespace()) {
                    // Avoid splitting decimal numbers like 3.14
                    if (c == '.' && i > 0 && buf[i - 1].isDigit() && next.isDigit()) continue
                    val out = buf.substring(0, i + 1)
                    buf.delete(0, i + 1)
                    return out
                }
            }
            // Soft clause split if very long
            if (buf.length >= 160) {
                val commaIdx = buf.lastIndexOf(',', 150)
                val splitAt = if (commaIdx >= 60) commaIdx + 1 else 150
                val out = buf.substring(0, splitAt)
                buf.delete(0, splitAt)
                return out
            }
            return ""
        }
    }
}
