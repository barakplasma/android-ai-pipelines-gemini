package io.github.barakplasma.aipipelines

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.android.gms.common.api.OptionalModuleApi
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import com.google.mlkit.genai.imagedescription.ImageDescription
import com.google.mlkit.genai.imagedescription.ImageDescriberOptions
import com.google.mlkit.genai.imagedescription.ImageDescriptionRequest
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import java.io.ByteArrayOutputStream
import java.io.Closeable
import com.google.common.util.concurrent.ListenableFuture
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.genai.common.DownloadCallback
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.StreamingCallback
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.prompt.generateTypedContentRequest
import com.google.mlkit.genai.proofreading.Proofreading
import com.google.mlkit.genai.proofreading.ProofreaderOptions
import com.google.mlkit.genai.proofreading.ProofreadingRequest
import com.google.mlkit.genai.rewriting.Rewriting
import com.google.mlkit.genai.rewriting.RewriterOptions
import com.google.mlkit.genai.rewriting.RewritingRequest
import com.google.mlkit.genai.summarization.Summarization
import com.google.mlkit.genai.summarization.SummarizationRequest
import com.google.mlkit.genai.summarization.SummarizerOptions
import com.google.mlkit.nl.entityextraction.Entity
import com.google.mlkit.nl.entityextraction.EntityExtraction
import com.google.mlkit.nl.entityextraction.EntityExtractionRemoteModel
import com.google.mlkit.nl.entityextraction.EntityExtractorOptions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.smartreply.SmartReply
import com.google.mlkit.nl.smartreply.SmartReplySuggestionResult
import com.google.mlkit.nl.smartreply.TextMessage
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Runs one step on its input. GenAI steps require this app in the foreground (Google's rule), which a share target is. */
object Runners {
    /** [image] is only given to the first step (see [inputProblem]). */
    suspend fun run(context: Context, step: Step, text: String, image: Bitmap? = null, audio: Uri? = null, onDownload: suspend (Int?) -> Unit = {}, onText: suspend (String) -> Unit = {}): String = when (step.kind) {
        Kind.OCR, Kind.IMAGE_LABELS, Kind.BARCODES, Kind.OBJECTS, Kind.FACES -> see(context, step, requireNotNull(image) { "This step needs an image" })
        Kind.INDRA_OCR -> {
            val img = requireNotNull(image) { "This step needs an image" }
            if (!IndraModels.isInstalled(context)) IndraModels.download(context, onDownload)
            IndraOcrEngine.recognize(context, img, step.indraFormat, step.indraTables, onText)
        }
        Kind.DESCRIBE_IMAGE -> describe(context, requireNotNull(image) { "This step needs an image" }, onText)
        Kind.SPEAK, Kind.SAVE_FILE -> error("Output steps are handled by PipelineActivity")
        Kind.TRANSCRIBE -> Speech.transcribe(context, step, requireNotNull(audio) { "This step needs an audio file" }, onDownload, onText)
        Kind.TRANSLATE -> translate(text, step.language)
        Kind.SUMMARIZE -> summarize(context, text, step, onText)
        Kind.PROMPT -> prompt(Templates.fill(step.prompt, text), step.output, image, onText)
        Kind.REWRITE -> rewrite(context, text, step, onText)
        Kind.PROOFREAD -> proofread(context, text, step, onText)
        Kind.ENTITIES -> entities(text)
        Kind.LANGUAGE_ID -> detect(text).let { "${Locale.forLanguageTag(it).displayLanguage} ($it)" }
        Kind.SMART_REPLY -> smartReply(text)
        Kind.OPENAI -> openAi(Provider.load(context).apply(step), Templates.fill(step.prompt, text), image?.let(::dataUrl), onText) // server enforces step.output's schema
    }

    /** Shared/picked image, EXIF-rotated, scaled to at most [MAX_SIDE] px and in software memory (ML Kit reads its pixels). */
    suspend fun loadImage(context: Context, uri: Uri): Bitmap = withContext(Dispatchers.IO) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val scale = MAX_SIDE.toFloat() / maxOf(info.size.width, info.size.height)
            if (scale < 1) d.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
        }
    }
    private const val MAX_SIDE = 2048
    private fun dataUrl(b: Bitmap) = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray())

    private fun name(code: String) = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)

    /** Whether [step] can run now without a download. [text] (when known) refines translate/entity source models. */
    suspend fun readiness(context: Context, step: Step, text: String? = null): Readiness = try {
        when (step.kind) {
            Kind.SPEAK -> Readiness(Ready.READY, "Uses an installed Android voice")
            Kind.SAVE_FILE -> Readiness(Ready.READY, "Choose a destination when the run finishes")
            Kind.TRANSCRIBE -> status("Speech Recognition", Speech.checkStatus(step))
            Kind.TRANSLATE -> {
                val codes = setOfNotNull(step.language, text?.let { TranslateLanguage.fromLanguageTag(detect(it)) }) - TranslateLanguage.ENGLISH
                val missing = codes.filterNot { downloaded(TranslateRemoteModel.Builder(it).build()) }
                if (missing.isEmpty()) Readiness(Ready.READY, "Ready")
                else Readiness(Ready.DOWNLOAD, "Translation model not downloaded: ${missing.joinToString { name(it) }} (~30 MB each)")
            }
            Kind.ENTITIES -> {
                val model = entityModel(text)
                if (downloaded(EntityExtractionRemoteModel.Builder(model).build())) Readiness(Ready.READY, "Ready")
                else Readiness(Ready.DOWNLOAD, "Entity model not downloaded: ${name(EntityExtractorOptions.toLanguageTag(model))} (a few MB)")
            }
            Kind.SUMMARIZE -> summarizer(context, step).let { c -> try { genAiStatus("Summarization", c.checkFeatureStatus()) } finally { c.close() } }
            Kind.REWRITE -> rewriter(context, step).let { c -> try { genAiStatus("Rewriting", c.checkFeatureStatus()) } finally { c.close() } }
            Kind.PROOFREAD -> proofreader(context, step).let { c -> try { genAiStatus("Proofreading", c.checkFeatureStatus()) } finally { c.close() } }
            Kind.PROMPT -> Generation.getClient().let { m ->
                try {
                    val r = status("Gemini Nano", withTimeout(15_000) { m.checkStatus() })
                    if (r.state == Ready.READY && step.output != OutputType.NONE && !withTimeout(15_000) { m.isStructuredOutputFeatureAvailable() })
                        Readiness(Ready.UNAVAILABLE, "Structured output (${step.output.label}) isn't available on this device; use Plain text")
                    else r
                } finally { m.close() }
            }
            Kind.LANGUAGE_ID, Kind.SMART_REPLY, Kind.OBJECTS -> Readiness(Ready.READY, "Ready (built in)")
            Kind.OCR, Kind.IMAGE_LABELS, Kind.BARCODES, Kind.FACES -> vision(step).use {
                if (ModuleInstall.getClient(context).areModulesAvailable(it as OptionalModuleApi).await().areModulesAvailable()) Readiness(Ready.READY, "Ready")
                else Readiness(Ready.DOWNLOAD, "Model not downloaded yet (Google Play services, a few MB)")
            }
            Kind.INDRA_OCR -> if (IndraModels.isInstalled(context)) Readiness(Ready.READY, "Ready")
                else Readiness(Ready.DOWNLOAD, "Indra OCR model bundle not downloaded yet (~${IndraModels.APPROX_MB} MB)")
            Kind.DESCRIBE_IMAGE -> describer(context).let { c -> try { genAiStatus("Image Description", c.checkFeatureStatus()) } finally { c.close() } }
            Kind.OPENAI -> Provider.load(context).apply(step).let {
                if (it.baseUrl.isBlank() || it.model.isBlank()) Readiness(Ready.UNAVAILABLE, "Set the base URL and model on the step, or sign in under Remote AI on the main screen")
                else Readiness(Ready.READY, "Remote: needs network when run")
            }
        }
    } catch (e: CancellationException) { throw e }
    catch (e: GenAiException) { Readiness(Ready.UNAVAILABLE, GenAiErrors.explain(e.errorCode, android.os.Build.MODEL)) }
    catch (e: Exception) { Readiness(Ready.UNAVAILABLE, e.message ?: e.javaClass.simpleName) }

    /** Downloads what [step] needs (no inference). */
    suspend fun prepare(context: Context, step: Step, onDownload: suspend (Int?) -> Unit = {}) {
        when (step.kind) {
            Kind.TRANSCRIBE -> Speech.prepare(step, onDownload)
            Kind.TRANSLATE -> if (step.language != TranslateLanguage.ENGLISH) {
                val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(step.language).build())
                try { withTimeout(600_000) { t.downloadModelIfNeeded().await() } } finally { t.close() }
            }
            Kind.ENTITIES -> EntityExtraction.getClient(EntityExtractorOptions.Builder(entityModel(null)).build()).let { x ->
                try { withTimeout(600_000) { x.downloadModelIfNeeded().await() } } finally { x.close() } }
            Kind.SUMMARIZE -> summarizer(context, step).let { c -> try { genAiReady("Summarization", c::checkFeatureStatus, c::downloadFeature) } finally { c.close() } }
            Kind.REWRITE -> rewriter(context, step).let { c -> try { genAiReady("Rewriting", c::checkFeatureStatus, c::downloadFeature) } finally { c.close() } }
            Kind.PROOFREAD -> proofreader(context, step).let { c -> try { genAiReady("Proofreading", c::checkFeatureStatus, c::downloadFeature) } finally { c.close() } }
            Kind.PROMPT -> Generation.getClient().let { m -> try { nanoReady(m) } finally { m.close() } }
            Kind.OCR, Kind.IMAGE_LABELS, Kind.BARCODES, Kind.FACES -> vision(step).use { install(context, it as OptionalModuleApi) }
            Kind.INDRA_OCR -> { IndraModels.download(context, onDownload) }
            Kind.DESCRIBE_IMAGE -> describer(context).let { c -> try { genAiReady("Image Description", c::checkFeatureStatus, c::downloadFeature) } finally { c.close() } }
            Kind.LANGUAGE_ID, Kind.SMART_REPLY, Kind.OPENAI, Kind.OBJECTS, Kind.SPEAK, Kind.SAVE_FILE -> Unit
        }
    }

    /** Asks Google Play services for an unbundled ML Kit vision model and waits until it's installed. */
    private suspend fun install(context: Context, api: OptionalModuleApi) {
        val client = ModuleInstall.getClient(context)
        val done = CompletableDeferred<Unit>()
        val listener = InstallStatusListener { u ->
            when (u.installState) {
                InstallState.STATE_COMPLETED -> done.complete(Unit)
                InstallState.STATE_FAILED, InstallState.STATE_CANCELED -> done.completeExceptionally(IllegalStateException("Google Play services couldn't download the model (error ${u.errorCode})"))
            }
        }
        try {
            val r = client.installModules(ModuleInstallRequest.newBuilder().addApi(api).setListener(listener).build()).await()
            if (!r.areModulesAlreadyInstalled()) withTimeout(600_000) { done.await() }
        } finally { client.unregisterListener(listener) }
    }

    // --- image steps ---
    private fun vision(step: Step): Closeable = when (step.kind) {
        Kind.OCR -> TextRecognition.getClient(when (step.language) {
            "zh" -> ChineseTextRecognizerOptions.Builder().build(); "hi" -> DevanagariTextRecognizerOptions.Builder().build()
            "ja" -> JapaneseTextRecognizerOptions.Builder().build(); "ko" -> KoreanTextRecognizerOptions.Builder().build()
            else -> TextRecognizerOptions.DEFAULT_OPTIONS
        })
        Kind.IMAGE_LABELS -> ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
        Kind.BARCODES -> BarcodeScanning.getClient()
        Kind.FACES -> FaceDetection.getClient(FaceDetectorOptions.Builder().setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL).build())
        Kind.OBJECTS -> ObjectDetection.getClient(ObjectDetectorOptions.Builder().setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE).enableMultipleObjects().enableClassification().build())
        else -> error("${step.kind} has no vision client")
    }
    private fun pct(f: Float) = "${(f * 100).toInt()}%"

    private suspend fun see(context: Context, step: Step, image: Bitmap): String {
        if (step.kind != Kind.OBJECTS) prepare(context, step) // no-op once Play services has the model
        val input = InputImage.fromBitmap(image, 0)
        return vision(step).use { d -> withTimeout(60_000) { when (d) {
            is TextRecognizer -> d.process(input).await().text.trim().ifEmpty { error("No text found in the image") }
            is ImageLabeler -> d.process(input).await().joinToString("\n") { "${it.text} (${pct(it.confidence)})" }.ifEmpty { "No labels found." }
            is BarcodeScanner -> d.process(input).await().mapNotNull { it.rawValue }.joinToString("\n").ifEmpty { "No barcodes or QR codes found." }
            is ObjectDetector -> d.process(input).await().withIndex().joinToString("\n") { (n, o) ->
                val what = o.labels.maxByOrNull { it.confidence }?.let { "${it.text} (${pct(it.confidence)})" } ?: "Unclassified object"
                "${n + 1}. $what at ${o.boundingBox.left},${o.boundingBox.top} size ${o.boundingBox.width()}×${o.boundingBox.height()}"
            }.ifEmpty { "No objects found." }
            is FaceDetector -> d.process(input).await().let { faces ->
                if (faces.isEmpty()) "No faces found."
                else "${faces.size} face(s)\n" + faces.withIndex().joinToString("\n") { (n, f) ->
                    "Face ${n + 1}: " + listOfNotNull(f.smilingProbability?.let { "smiling ${pct(it)}" }, f.leftEyeOpenProbability?.let { "left eye open ${pct(it)}" },
                        f.rightEyeOpenProbability?.let { "right eye open ${pct(it)}" }).joinToString().ifEmpty { "found" }
                }
            }
            else -> error("Unknown vision client")
        } } }
    }

    private fun describer(context: Context) = ImageDescription.getClient(ImageDescriberOptions.builder(context).build())
    private suspend fun describe(context: Context, image: Bitmap, onText: suspend (String) -> Unit): String {
        val c = describer(context)
        try {
            genAiReady("Image Description", c::checkFeatureStatus, c::downloadFeature)
            return streamInference(onText) { callback -> c.runInference(ImageDescriptionRequest.builder(image).build(), callback) }.description.trim()
        } finally { c.close() }
    }

    // --- Models screen: what's on the phone, and fetch a single model ---
    suspend fun downloadedTranslation(): Set<String> =
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java).await().map { it.language }.toSet()
    suspend fun downloadedEntities(): Set<String> =
        RemoteModelManager.getInstance().getDownloadedModels(EntityExtractionRemoteModel::class.java).await().map { it.modelIdentifier }.toSet()
    // Default conditions: any network, including mobile data (the app asks the user first).
    suspend fun downloadTranslation(code: String) = withTimeout(600_000) {
        RemoteModelManager.getInstance().download(TranslateRemoteModel.Builder(code).build(), com.google.mlkit.common.model.DownloadConditions.Builder().build()).await()
    }
    suspend fun downloadEntity(id: String) = withTimeout(600_000) {
        RemoteModelManager.getInstance().download(EntityExtractionRemoteModel.Builder(id).build(), com.google.mlkit.common.model.DownloadConditions.Builder().build()).await()
    }
    val translationLanguages: List<String> get() = TranslateLanguage.getAllLanguages()
    val entityModelIds: List<String> get() = EntityExtractorOptions.getAllModelIdentifiers()
    fun entityTag(id: String): String = EntityExtractorOptions.toLanguageTag(id)

    private suspend fun downloaded(model: com.google.mlkit.common.model.RemoteModel) =
        withTimeout(15_000) { RemoteModelManager.getInstance().isModelDownloaded(model).await() }
    private suspend fun entityModel(text: String?) =
        EntityExtractorOptions.fromLanguageTag(text?.let { runCatching { detect(it) }.getOrNull() } ?: "en") ?: EntityExtractorOptions.ENGLISH
    private suspend fun genAiStatus(name: String, f: ListenableFuture<Int>) = status(name, withTimeout(15_000) { f.await() })
    private fun status(name: String, s: Int) = when (s) {
        FeatureStatus.AVAILABLE -> Readiness(Ready.READY, "Ready")
        FeatureStatus.DOWNLOADABLE -> Readiness(Ready.DOWNLOAD, "$name model not downloaded yet (size set by Google AICore)")
        FeatureStatus.DOWNLOADING -> Readiness(Ready.DOWNLOAD, "$name model downloading…")
        else -> Readiness(Ready.UNAVAILABLE, GenAiErrors.unsupported(android.os.Build.MODEL))
    }

    private fun summarizer(context: Context, step: Step): com.google.mlkit.genai.summarization.Summarizer {
        Support.check("Summarize", step.language, Support.SUMMARIZE)
        return Summarization.getClient(SummarizerOptions.builder(context).setInputType(SummarizerOptions.InputType.CONVERSATION)
            .setOutputType(when (step.bullets) { 1 -> SummarizerOptions.OutputType.ONE_BULLET; 2 -> SummarizerOptions.OutputType.TWO_BULLETS; else -> SummarizerOptions.OutputType.THREE_BULLETS })
            .setLanguage(when (step.language) { "ja" -> SummarizerOptions.Language.JAPANESE; "ko" -> SummarizerOptions.Language.KOREAN; else -> SummarizerOptions.Language.ENGLISH })
            .setLongInputAutoTruncationEnabled(false).build())
    }
    private fun rewriter(context: Context, step: Step): com.google.mlkit.genai.rewriting.Rewriter {
        val type = when (step.style) {
            "SHORTEN" -> RewriterOptions.OutputType.SHORTEN; "ELABORATE" -> RewriterOptions.OutputType.ELABORATE
            "FRIENDLY" -> RewriterOptions.OutputType.FRIENDLY; "PROFESSIONAL" -> RewriterOptions.OutputType.PROFESSIONAL
            "EMOJIFY" -> RewriterOptions.OutputType.EMOJIFY; else -> RewriterOptions.OutputType.REPHRASE
        }
        return Rewriting.getClient(RewriterOptions.builder(context).setOutputType(type).setLanguage(genAiLanguage("Rewrite", step.language)).build())
    }
    // ProofreaderOptions.Language uses the same int values as RewriterOptions.Language (checked with javap -constants).
    private fun proofreader(context: Context, step: Step) = Proofreading.getClient(ProofreaderOptions.builder(context)
        .setInputType(ProofreaderOptions.InputType.KEYBOARD).setLanguage(genAiLanguage("Proofread", step.language)).build())
    private suspend fun nanoReady(model: com.google.mlkit.genai.prompt.GenerativeModel) {
        when (withTimeout(15_000) { model.checkStatus() }) {
            FeatureStatus.AVAILABLE -> Unit
            FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING ->
                withTimeout(600_000) { model.download().collect { if (it is DownloadStatus.DownloadFailed) throw it.e } }
            else -> error("Gemini Nano Prompt API unavailable on this device")
        }
    }

    private fun genAiLanguage(feature: String, code: String) = Support.check(feature, code, Support.REWRITE_PROOFREAD).let { when (code) {
        "ja" -> RewriterOptions.Language.JAPANESE; "ko" -> RewriterOptions.Language.KOREAN; "de" -> RewriterOptions.Language.GERMAN
        "fr" -> RewriterOptions.Language.FRENCH; "it" -> RewriterOptions.Language.ITALIAN; "es" -> RewriterOptions.Language.SPANISH
        else -> RewriterOptions.Language.ENGLISH
    } }

    private suspend fun detect(text: String): String {
        val id = LanguageIdentification.getClient()
        val tag = try { withTimeout(15_000) { id.identifyLanguage(text).await() } } finally { id.close() }
        require(tag != "und") { "Could not identify the language" }
        return tag
    }

    private suspend fun translate(text: String, target: String): String {
        val tag = detect(text)
        val source = TranslateLanguage.fromLanguageTag(tag) ?: error("Translation does not support detected language ($tag)")
        if (source == target) return text
        val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build())
        try {
            withTimeout(600_000) { t.downloadModelIfNeeded().await() } // any network, ~30 MB per language
            return withTimeout(90_000) { t.translate(text).await() }
        } finally { t.close() }
    }

    /** Shared readiness check for the GenAI feature clients (Summarization, Rewriting, Proofreading). */
    private suspend fun genAiReady(name: String, status: () -> ListenableFuture<Int>, download: (DownloadCallback) -> ListenableFuture<Void>) {
        when (withTimeout(15_000) { status().await() }) {
            FeatureStatus.AVAILABLE -> Unit
            FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> withTimeout(600_000) { download(NoopDownload).await() }
            else -> error("$name unavailable on this device/language")
        }
    }

    private suspend fun <T> streamInference(
        onText: suspend (String) -> Unit,
        infer: (StreamingCallback) -> ListenableFuture<T>,
    ): T = coroutineScope {
        val chunks = Channel<String>(Channel.UNLIMITED)
        val preview = launch {
            val text = StringBuilder()
            for (chunk in chunks) onText(text.append(chunk).toString())
        }
        val result = try {
            withTimeout(90_000) {
                infer(StreamingCallback { chunk -> chunks.trySend(chunk) }).await()
            }
        } finally {
            chunks.close()
        }
        preview.join()
        result
    }

    private suspend fun summarize(context: Context, text: String, step: Step, onText: suspend (String) -> Unit): String {
        val s = summarizer(context, step)
        try {
            genAiReady("Summarization", s::checkFeatureStatus, s::downloadFeature)
            return streamInference(onText) { callback -> s.runInference(SummarizationRequest.builder(text).build(), callback) }.summary.trim()
        } finally { s.close() }
    }

    private suspend fun rewrite(context: Context, text: String, step: Step, onText: suspend (String) -> Unit): String {
        val r = rewriter(context, step)
        try {
            genAiReady("Rewriting", r::checkFeatureStatus, r::downloadFeature)
            return streamInference(onText) { callback -> r.runInference(RewritingRequest.builder(text).build(), callback) }.results.firstOrNull()?.text?.trim() ?: error("No rewrite returned")
        } finally { r.close() }
    }

    private suspend fun proofread(context: Context, text: String, step: Step, onText: suspend (String) -> Unit): String {
        val p = proofreader(context, step)
        try {
            genAiReady("Proofreading", p::checkFeatureStatus, p::downloadFeature)
            return streamInference(onText) { callback -> p.runInference(ProofreadingRequest.builder(text).build(), callback) }.results.firstOrNull()?.text?.trim() ?: error("No proofreading result")
        } finally { p.close() }
    }

    private suspend fun entities(text: String): String {
        val x = EntityExtraction.getClient(EntityExtractorOptions.Builder(entityModel(text)).build())
        try {
            withTimeout(600_000) { x.downloadModelIfNeeded().await() }
            val found = withTimeout(30_000) { x.annotate(text).await() }.flatMap { a -> a.entities.map { "${entityName(it.type)}: ${a.annotatedText}" } }
            return found.distinct().joinToString("\n").ifEmpty { "No entities found." }
        } finally { x.close() }
    }
    private fun entityName(type: Int) = when (type) {
        Entity.TYPE_ADDRESS -> "Address"; Entity.TYPE_DATE_TIME -> "Date/time"; Entity.TYPE_EMAIL -> "Email"
        Entity.TYPE_FLIGHT_NUMBER -> "Flight"; Entity.TYPE_IBAN -> "IBAN"; Entity.TYPE_ISBN -> "ISBN"
        Entity.TYPE_MONEY -> "Money"; Entity.TYPE_PAYMENT_CARD -> "Payment card"; Entity.TYPE_PHONE -> "Phone"
        Entity.TYPE_TRACKING_NUMBER -> "Tracking number"; Entity.TYPE_URL -> "URL"; else -> "Entity"
    }

    private suspend fun smartReply(text: String): String {
        val client = SmartReply.getClient()
        try {
            val r = withTimeout(30_000) { client.suggestReplies(listOf(TextMessage.createForRemoteUser(text, System.currentTimeMillis(), "sender"))).await() }
            return when (r.status) {
                SmartReplySuggestionResult.STATUS_SUCCESS -> r.suggestions.joinToString("\n") { it.text }
                SmartReplySuggestionResult.STATUS_NOT_SUPPORTED_LANGUAGE -> error("Smart Reply supports English only")
                else -> error("No reply suggestions for this text")
            }
        } finally { client.close() }
    }

    private suspend fun prompt(prompt: String, output: OutputType, image: Bitmap?, onText: suspend (String) -> Unit): String {
        val model = Generation.getClient()
        try {
            nanoReady(model)
            val config: com.google.mlkit.genai.prompt.GenerateContentRequest.Builder.() -> Unit = { temperature = 0.2f; maxOutputTokens = 1024 }
            val request = if (image == null) generateContentRequest(TextPart(prompt), config) else generateContentRequest(ImagePart(image), TextPart(prompt), config)
            val generable = output.generable
            if (generable == null) {
                val outputText = StringBuilder()
                withTimeout(90_000) {
                    model.generateContentStream(request).collect { chunk ->
                        chunk.candidates.firstOrNull()?.text?.let { outputText.append(it) }
                        if (outputText.isNotEmpty()) onText(outputText.toString())
                    }
                }
                return outputText.toString().trim().ifBlank { error("Empty Nano response") }
            }
            // ML Kit Structured Output: the response is parsed into the @Generable class, or null with a finish reason.
            @Suppress("UNCHECKED_CAST")
            val typed = generateTypedContentRequest(request, generable as kotlin.reflect.KClass<Any>)
            val candidate = withTimeout(90_000) { model.generateContent(typed) }.candidates.firstOrNull()
            val value = candidate?.response ?: error("Nano output didn't fit ${output.label} (finish reason ${candidate?.finishReason})")
            return OutputType.toJson(value)
        } finally { model.close() }
    }

    /** Model ids the step's server offers, so the editor can show a picker. [step] must already be resolved against the Remote AI default. */
    suspend fun models(step: Step): List<String> = withContext(Dispatchers.IO) {
        val c = URL(OpenAi.modelsUrl(step)).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            if (step.apiKey.isNotBlank()) c.setRequestProperty("Authorization", "Bearer ${step.apiKey.trim()}")
            val body = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}: ${body.take(200)}")
            OpenAi.parseModels(body)
        } finally { c.disconnect() }
    }

    private suspend fun openAi(step: Step, prompt: String, image: String?, onText: suspend (String) -> Unit): String =
        withContext(Dispatchers.IO) {
            suspend fun request(streaming: Boolean): String? {
                val c = URL(OpenAi.url(step)).openConnection() as HttpURLConnection
                try {
                    c.requestMethod = "POST"
                    c.connectTimeout = 15_000
                    c.readTimeout = 180_000
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    if (step.apiKey.isNotBlank()) c.setRequestProperty("Authorization", "Bearer ${step.apiKey.trim()}")
                    val payload = OpenAi.body(step, prompt, image)
                    val body = if (streaming) org.json.JSONObject(payload).put("stream", true).toString() else payload
                    c.outputStream.use { it.write(body.toByteArray()) }
                    val code = c.responseCode
                    if (code !in 200..299) {
                        val errorBody = c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        if (streaming && code in listOf(400, 422, 501) && errorBody.contains("stream", ignoreCase = true)) return null
                        error("HTTP $code: ${errorBody.take(300)}")
                    }
                    return c.inputStream.bufferedReader().use { input ->
                        if (streaming && c.contentType.orEmpty().startsWith("text/event-stream", ignoreCase = true)) {
                            OpenAi.readStream(step, input) { partial ->
                                withContext(Dispatchers.Main) { onText(partial) }
                            }
                        } else OpenAi.parse(step, input.readText())
                    }
                } finally {
                    c.disconnect()
                }
            }
            request(true) ?: checkNotNull(request(false))
        }

    private object NoopDownload : DownloadCallback {
        override fun onDownloadStarted(bytesToDownload: Long) = Unit
        override fun onDownloadProgress(totalBytesDownloaded: Long) = Unit
        override fun onDownloadCompleted() = Unit
        override fun onDownloadFailed(e: GenAiException) = Unit
    }
}
