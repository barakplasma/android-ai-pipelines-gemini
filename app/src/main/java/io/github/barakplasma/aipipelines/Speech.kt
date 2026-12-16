package io.github.barakplasma.aipipelines

import android.content.Context
import android.net.Uri
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

internal object Speech {
    private fun client(step: Step) = SpeechRecognition.getClient(speechRecognizerOptions {
        locale = Locale.forLanguageTag(step.language)
        preferredMode = SpeechRecognizerOptions.Mode.MODE_ADVANCED
    })

    suspend fun checkStatus(step: Step): Int {
        val recognizer = client(step)
        return try { checkStatus(recognizer) } finally { recognizer.close() }
    }

    suspend fun prepare(step: Step, onDownload: suspend (Int?) -> Unit) {
        val recognizer = client(step)
        try { ensureReady(recognizer, onDownload) } finally { recognizer.close() }
    }

    suspend fun transcribe(context: Context, step: Step, uri: Uri, onDownload: suspend (Int?) -> Unit, onText: suspend (String) -> Unit): String = withContext(Dispatchers.IO) {
        val recognizer = client(step)
        try {
            ensureReady(recognizer) { percent -> withContext(Dispatchers.Main) { onDownload(percent) } }
            val source = AudioSource.fromUri(context, uri)
            try {
                val transcript = mutableListOf<String>()
                val request = speechRecognizerRequest { audioSource = source }
                recognizer.startRecognition(request).collect { response ->
                    when (response) {
                        is SpeechRecognizerResponse.FinalTextResponse -> {
                            response.text.trim().takeIf { it.isNotEmpty() }?.let(transcript::add)
                            withContext(Dispatchers.Main) { onText(transcript.joinToString(" ")) }
                        }
                        is SpeechRecognizerResponse.PartialTextResponse -> {
                            val preview = (transcript + response.text).joinToString(" ")
                            withContext(Dispatchers.Main) { onText(preview) }
                        }
                        is SpeechRecognizerResponse.ErrorResponse -> throw response.e
                        else -> Unit
                    }
                }
                check(transcript.isNotEmpty()) { "No speech was recognized in this audio file." }
                transcript.joinToString(" ")
            } finally {
                source.close()
            }
        } finally {
            recognizer.close()
        }
    }

    private suspend fun checkStatus(recognizer: SpeechRecognizer) =
        withTimeoutOrNull(15_000) { recognizer.checkStatus() }
            ?: error("Google AICore did not respond to the speech model status check.")

    private suspend fun ensureReady(recognizer: SpeechRecognizer, onDownload: suspend (Int?) -> Unit) {
        val status = checkStatus(recognizer)
        if (status == FeatureStatus.AVAILABLE) return
        check(status == FeatureStatus.DOWNLOADABLE || status == FeatureStatus.DOWNLOADING) {
            "Gemini Nano Speech Recognition is unavailable for this language or device."
        }
        onDownload(null)
        val ready = withTimeoutOrNull(600_000) {
            var total = 0L
            recognizer.download().firstOrNull { event ->
                when (event) {
                    is DownloadStatus.DownloadStarted -> total = event.bytesToDownload
                    is DownloadStatus.DownloadProgress -> if (total > 0L) {
                        onDownload((event.totalBytesDownloaded * 100.0 / total).toInt().coerceIn(0, 100))
                    }
                    is DownloadStatus.DownloadFailed -> throw event.e
                    else -> Unit
                }
                event is DownloadStatus.DownloadCompleted
            }
            var current = checkStatus(recognizer)
            while (current == FeatureStatus.DOWNLOADING) {
                delay(1_000)
                current = checkStatus(recognizer)
            }
            current == FeatureStatus.AVAILABLE
        }
        check(ready == true) {
            if (ready == null) "The speech model download timed out. Check Models and try again."
            else "Google AICore didn't finish installing the speech model. Check Models and try again."
        }
    }
}
