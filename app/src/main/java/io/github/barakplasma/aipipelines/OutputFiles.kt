package io.github.barakplasma.aipipelines

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

internal object OutputFiles {
    fun directory(context: Context) = File(context.cacheDir, "pipeline-outputs")

    fun stage(context: Context, extension: String): File {
        val directory = directory(context)
        directory.mkdirs()
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        directory.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        return File.createTempFile("output-", extension, directory)
    }

    suspend fun synthesize(context: Context, text: String, language: String): File {
        require(text.isNotBlank()) { "There is no text to read aloud." }
        require(text.length <= TextToSpeech.getMaxSpeechInputLength()) {
            "This text is too long for Android speech synthesis. Shorten it with a preceding step."
        }
        val initialized = CompletableDeferred<Int>()
        val engine = TextToSpeech(context.applicationContext) { initialized.complete(it) }
        try {
            check(withTimeoutOrNull(15_000) { initialized.await() } == TextToSpeech.SUCCESS) {
                "Android couldn't start its text-to-speech engine."
            }
            val locale = Locale.forLanguageTag(language)
            val voice = engine.voices.orEmpty()
                .filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired && "notInstalled" !in it.features }
                .maxWithOrNull(compareBy({ it.locale == locale }, { it.quality }))
            check(voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS) {
                "No installed offline voice for ${locale.displayName}. Install one in Android's text-to-speech settings."
            }
            val file = stage(context, ".wav")
            var keep = false
            try {
                val spoken = CompletableDeferred<Boolean>()
                val done = CompletableDeferred<Boolean>()
                fun complete(id: String?, success: Boolean) {
                    when (id) {
                        "play" -> spoken.complete(success)
                        "file" -> done.complete(success)
                    }
                }
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) { complete(utteranceId, true) }
                    @Deprecated("Older TTS engines still use this callback")
                    override fun onError(utteranceId: String?) { complete(utteranceId, false) }
                    override fun onError(utteranceId: String?, errorCode: Int) { complete(utteranceId, false) }
                })
                // Speak directly so the engine can play samples as it generates them.
                // File synthesis happens afterward on the same engine for replay and export.
                if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "play") == TextToSpeech.SUCCESS) {
                    if (withTimeoutOrNull(600_000) { spoken.await() } == null) engine.stop()
                }
                check(engine.synthesizeToFile(text, Bundle(), file, "file") == TextToSpeech.SUCCESS &&
                    withTimeoutOrNull(120_000) { done.await() } == true && file.length() > 0
                ) { "Android couldn't generate the speech audio." }
                keep = true
                return file
            } finally {
                if (!keep) file.delete()
            }
        } finally {
            engine.shutdown()
        }
    }
}
