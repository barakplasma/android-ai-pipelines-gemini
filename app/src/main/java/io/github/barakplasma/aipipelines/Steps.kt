package io.github.barakplasma.aipipelines

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** [image] kinds read only an image, so they must be the first enabled step. */
enum class Kind(val label: String, val image: Boolean = false) {
    TRANSLATE("ML Kit Translate"), SUMMARIZE("ML Kit Summarize"), PROMPT("ML Kit Prompt (Gemini Nano)"),
    REWRITE("ML Kit Rewrite"), PROOFREAD("ML Kit Proofread"), ENTITIES("ML Kit Entity Extraction"),
    LANGUAGE_ID("ML Kit Language ID"), SMART_REPLY("ML Kit Smart Reply"), OPENAI("OpenAI-compatible API (remote)"),
    OCR("ML Kit Text Recognition (image)", true), INDRA_OCR("Indra OCR (image)", true), IMAGE_LABELS("ML Kit Image Labeling (image)", true),
    BARCODES("ML Kit Barcode Scanning (image)", true), OBJECTS("ML Kit Object Detection (image)", true),
    FACES("ML Kit Face Detection (image)", true), DESCRIBE_IMAGE("ML Kit Image Description (Gemini Nano, image)", true),
    TRANSCRIBE("ML Kit Speech Recognition (Gemini Nano)"),
    SPEAK("Text to speech"), SAVE_FILE("Save to file");

    /** Prompt and remote steps also take the image along with their prompt when they come first. */
    val acceptsImage get() = image || this == PROMPT || this == OPENAI

    val outputDescription: String get() = when (this) {
        SPEAK -> "Turn text into a WAV audio file on-device"
        SAVE_FILE -> "Save text or audio to a location you choose"
        TRANSCRIBE -> "Transcribe speech from an audio file on-device"
        TRANSLATE -> "Translate text to another language"
        SUMMARIZE -> "Summarize text in up to three bullets"
        PROMPT -> "Generate text or JSON from instructions"
        REWRITE -> "Rewrite text in a different style"
        PROOFREAD -> "Correct spelling and grammar"
        ENTITIES -> "Extract dates, addresses, links, and more"
        LANGUAGE_ID -> "Identify the language of text"
        SMART_REPLY -> "Suggest replies to an English message"
        OCR -> "Extract text from an image"
        INDRA_OCR -> "Extract structured text and tables (80+ languages)"
        IMAGE_LABELS -> "List labels for an image"
        BARCODES -> "Read barcode and QR code values"
        OBJECTS -> "List objects and their positions"
        FACES -> "Count faces and estimate smiles and eyes open"
        DESCRIBE_IMAGE -> "Describe an image in English"
        OPENAI -> "Generate text or JSON with a remote model"
    }

}

/** One pipeline step. Flat on purpose: each kind reads only its own fields. */
data class Step(
    val kind: Kind,
    val enabled: Boolean = true,
    val language: String = "en", // TRANSLATE target; SUMMARIZE/REWRITE/PROOFREAD language; OCR script (see [OCR_SCRIPTS])
    val bullets: Int = 3,
    val prompt: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val responsesApi: Boolean = false,
    val style: String = REWRITE_STYLES.first(), // REWRITE output type
    val output: OutputType = OutputType.NONE, // PROMPT/OPENAI: built-in structured output
    val indraFormat: IndraFormat = IndraFormat.MARKDOWN, // INDRA_OCR output format
    val indraTables: Boolean = true, // INDRA_OCR table structure recognition
)

/** Languages Google's on-device SDKs accept. Shown as guidance; other picks fail with [check]'s message. */
object Support {
    val SPEECH = listOf("en-US", "ar-SA", "cmn-Hans-CN", "cmn-Hant-TW", "da-DK", "de-DE", "es-ES", "fr-FR", "hi-IN", "id-ID", "it-IT", "ja-JP", "ko-KR", "nl-NL", "pl-PL", "pt-PT", "ru-RU", "sv-SE", "th-TH", "tr-TR", "vi-VN")
    val SUMMARIZE = listOf("en", "ja", "ko")
    val REWRITE_PROOFREAD = listOf("en", "ja", "ko", "de", "fr", "it", "es")
    fun names(codes: List<String>) = codes.joinToString { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }
    fun hint(supported: List<String>) = "Google supports: ${names(supported)}. Other languages can be picked, but this step will fail with an explanation."
    fun check(feature: String, code: String, supported: List<String>) =
        require(code in supported) { "$feature doesn't support ${names(listOf(code))} yet. Google supports: ${names(supported)}." }
}

enum class Ready { READY, DOWNLOAD, UNAVAILABLE }
data class Readiness(val state: Ready, val message: String)

/** What to do before running a step, given its readiness and the current network. */
enum class Gate {
    RUN, ASK_MOBILE_DATA, NO_INTERNET, FAIL;
    companion object {
        fun of(state: Ready, online: Boolean, metered: Boolean) = when {
            state == Ready.UNAVAILABLE -> FAIL
            state == Ready.READY -> RUN
            !online -> NO_INTERNET
            metered -> ASK_MOBILE_DATA
            else -> RUN
        }
    }
}

/** Text Recognition scripts, keyed by the language code stored in [Step.language]; "en" = Latin, the default. */
val OCR_SCRIPTS = linkedMapOf("en" to "Latin (English, Spanish, French, German…)", "zh" to "Chinese", "hi" to "Devanagari (Hindi, Marathi, Nepali…)", "ja" to "Japanese", "ko" to "Korean")

/** Why the enabled [steps] can't run on this input, or null. Only the first step sees an image; the rest of the chain is text. */
fun inputProblem(steps: List<Step>, hasImage: Boolean, text: String, hasAudio: Boolean = false): String? {
    val first = steps.firstOrNull() ?: return "Enable at least one step."
    if (steps.dropLast(1).any { it.kind == Kind.SAVE_FILE }) return "Save to file must be the last enabled step."
    val speech = steps.indexOfFirst { it.kind == Kind.SPEAK }
    if (speech >= 0 && steps.drop(speech + 1).any { it.kind != Kind.SAVE_FILE }) {
        return "Text to speech must be last or followed only by Save to file."
    }
    if (steps.drop(1).any { it.kind == Kind.TRANSCRIBE }) return "Speech Recognition must be the first enabled step."
    steps.drop(1).firstOrNull { it.kind.image }?.let { return "${it.kind.label} reads an image, so it must be the first enabled step. Only step 1 gets the image." }
    return when {
        hasAudio && first.kind == Kind.TRANSCRIBE -> null
        hasAudio -> "Put Speech Recognition first to run a pipeline on audio."
        first.kind == Kind.TRANSCRIBE -> "Record audio here or share an audio file to AI Pipelines."
        hasImage && !first.kind.acceptsImage -> "Step 1 (${first.kind.label}) reads text, not images. Put an image step first: Text Recognition, Indra OCR, Image Labeling, Image Description, Prompt (Gemini Nano) or a remote step."
        !hasImage && first.kind.image -> "Step 1 (${first.kind.label}) needs an image. Share an image to AI Pipelines, or tap Choose image."
        !hasImage && text.isEmpty() -> "Enter text."
        else -> null
    }
}

val REWRITE_STYLES = listOf("REPHRASE", "SHORTEN", "ELABORATE", "FRIENDLY", "PROFESSIONAL", "EMOJIFY")

object Templates {
    const val TRANSLATE = "Translate the following text to English. Keep numbers, names and links unchanged. Output only the translation.\n\n{text}"
    const val SUMMARIZE = "Summarize the following text in at most 3 short bullet points. Output only the bullets.\n\n{text}"
    const val IMAGE = "Describe this image. If it contains text, transcribe it exactly.\n\n{text}"
    /** `{text}` marks where the input goes; without it the input is appended. */
    fun fill(prompt: String, text: String) =
        if ("{text}" in prompt) prompt.replace("{text}", text) else prompt.trimEnd() + "\n\n" + text
}

fun documentScannerProblem(steps: List<Step>): String? =
    if (steps.firstOrNull()?.kind?.acceptsImage == true) inputProblem(steps, hasImage = true, text = "")
    else "Put an image-capable step after Document Scanner, such as Text Recognition."

fun joinPageOutputs(outputs: List<String>): String =
    if (outputs.size == 1) outputs.single()
    else outputs.mapIndexed { index, output -> "--- Page ${index + 1} ---\n$output" }.joinToString("\n\n")

/** A named chain of steps. [testText] is the saved example for the in-app Run button. */
data class Pipeline(
    val id: String,
    val name: String,
    val steps: List<Step>,
    val testText: String = "",
    val scanDocument: Boolean = false,
) {
    fun summary(): String {
        val chain = steps.filter { it.enabled }.joinToString(" → ") { it.kind.label.removePrefix("ML Kit ") }
        return if (scanDocument) "Document Scanner → ${chain.ifEmpty { "No enabled steps" }}"
        else chain.ifEmpty { "No enabled steps" }
    }
}

object PipelinesJson {
    fun defaults() = listOf(Pipeline(java.util.UUID.randomUUID().toString(), "Translate", StepsJson.defaults))
    fun encode(pipelines: List<Pipeline>) = JSONArray(pipelines.map {
        JSONObject().put("id", it.id).put("name", it.name).put("testText", it.testText).put("scanDocument", it.scanDocument).put("steps", JSONArray(StepsJson.encode(it.steps)))
    }).toString()
    fun decode(json: String?): List<Pipeline> {
        if (json.isNullOrBlank()) return defaults()
        val a = JSONArray(json)
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Pipeline(o.getString("id"), o.optString("name", "Pipeline"), StepsJson.decode(o.getJSONArray("steps").toString()), o.optString("testText"), o.optBoolean("scanDocument"))
        }
    }
}

object StepsJson {
    val defaults = listOf(Step(Kind.TRANSLATE), Step(Kind.SUMMARIZE, enabled = false))
    fun encode(steps: List<Step>) = JSONArray(steps.map {
        JSONObject().put("kind", it.kind.name).put("enabled", it.enabled).put("language", it.language).put("bullets", it.bullets)
            .put("prompt", it.prompt).put("baseUrl", it.baseUrl).put("apiKey", it.apiKey).put("model", it.model).put("responsesApi", it.responsesApi)
            .put("style", it.style).put("output", it.output.name)
            .put("indraFormat", it.indraFormat.name).put("indraTables", it.indraTables)
    }).toString()
    fun decode(json: String?): List<Step> {
        if (json.isNullOrBlank()) return defaults
        val a = JSONArray(json)
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Step(Kind.valueOf(o.getString("kind")), o.optBoolean("enabled", true), o.optString("language", "en"), o.optInt("bullets", 3),
                o.optString("prompt"), o.optString("baseUrl"), o.optString("apiKey"), o.optString("model"), o.optBoolean("responsesApi"),
                o.optString("style", REWRITE_STYLES.first()), OutputType.of(o.optString("output")),
                IndraFormat.of(o.optString("indraFormat")), o.optBoolean("indraTables", true))
        }
    }
}

/** Export/import file. Keys are left out unless asked for, so a shared file can't spend someone's credits. */
object Backup {
    data class Imported(val pipelines: List<Pipeline>, val remote: Provider?, val mobileData: String?)

    fun export(pipelines: List<Pipeline>, remote: Provider?, mobileData: String?, withKeys: Boolean): String {
        val ps = if (withKeys) pipelines else pipelines.map { p -> p.copy(steps = p.steps.map { it.copy(apiKey = "") }) }
        return JSONObject().put("app", "ai-pipelines").put("version", 1).put("pipelines", JSONArray(PipelinesJson.encode(ps))).apply {
            remote?.let { put("remote", JSONObject().put("baseUrl", it.baseUrl).put("apiKey", if (withKeys) it.apiKey else "").put("model", it.model)) }
            mobileData?.let { put("mobileData", it) }
        }.toString(2)
    }

    /** Throws on anything that isn't a version-1 export. Pipelines get fresh ids so importing never overwrites. */
    fun read(json: String): Imported {
        val o = JSONObject(json)
        require(o.optString("app") == "ai-pipelines" && o.optInt("version") == 1) { "Not an AI Pipelines export" }
        val ps = PipelinesJson.decode(o.getJSONArray("pipelines").toString()).map { it.copy(id = java.util.UUID.randomUUID().toString()) }
        val r = o.optJSONObject("remote")?.let { Provider(it.optString("baseUrl"), it.optString("apiKey"), it.optString("model")) }
        return Imported(ps, r, o.optString("mobileData").takeIf { it.isNotEmpty() })
    }
}

/**
 * Global default remote endpoint ("Remote AI" on the main screen). An OPENAI step with a blank base URL inherits all of it;
 * a step that sets its own base URL inherits nothing, so the default key is never sent to a host the user didn't pick for it.
 * shortcut: key stored in app-private prefs like step keys are; move both to Android Keystore if backups/root become a concern.
 */
data class Provider(val baseUrl: String = "", val apiKey: String = "", val model: String = "") {
    fun apply(s: Step) = if (s.kind != Kind.OPENAI || s.baseUrl.isNotBlank()) s else s.copy(baseUrl = baseUrl, apiKey = apiKey, model = s.model.ifBlank { model })
    fun save(c: android.content.Context) { c.getSharedPreferences("pipelines", 0).edit().putString("remoteBaseUrl", baseUrl).putString("remoteKey", apiKey).putString("remoteModel", model).apply() }
    companion object {
        fun load(c: android.content.Context) = c.getSharedPreferences("pipelines", 0).let {
            Provider(it.getString("remoteBaseUrl", "").orEmpty(), it.getString("remoteKey", "").orEmpty(), it.getString("remoteModel", "").orEmpty())
        }
    }
}

/** Request/response shapes for OpenAI-compatible servers (OpenAI, Ollama, vLLM, llama.cpp, LiteLLM, OpenRouter...). */
object OpenAi {
    /** Base URL is the API root, e.g. `http://192.168.1.10:11434/v1`. */
    fun url(step: Step): String {
        val base = step.baseUrl.trim().trimEnd('/')
        require(base.startsWith("http://") || base.startsWith("https://")) { "Base URL must start with http:// or https://" }
        return base + if (step.responsesApi) "/responses" else "/chat/completions"
    }
    /** Model list endpoint (`GET <base>/models`), shared by OpenAI, OpenRouter, Ollama and vLLM. */
    fun modelsUrl(step: Step) = url(step.copy(responsesApi = false)).removeSuffix("/chat/completions") + "/models"
    fun parseModels(response: String): List<String> = JSONObject(response).getJSONArray("data").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }.sorted()
    /** [image] is a `data:` URL sent with the prompt (vision models only). */
    fun body(step: Step, prompt: String, image: String? = null): String = JSONObject().put("model", step.model.trim()).apply {
        if (step.responsesApi) put("input", if (image == null) prompt else JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
            .put(JSONObject().put("type", "input_text").put("text", prompt)).put(JSONObject().put("type", "input_image").put("image_url", image)))))
        else put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", if (image == null) prompt else JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt)).put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", image))))))
        step.output.schema?.let { schema ->
            // Structured outputs: chat uses response_format, responses uses text.format.
            if (step.responsesApi) put("text", JSONObject().put("format", JSONObject().put("type", "json_schema").put("name", "output").put("schema", schema).put("strict", true)))
            else put("response_format", JSONObject().put("type", "json_schema").put("json_schema", JSONObject().put("name", "output").put("schema", schema).put("strict", true)))
        }
    }.toString()
    /** Read complete SSE events. The next node receives only the final, successfully completed output. */
    suspend fun readStream(step: Step, input: java.io.BufferedReader, onText: suspend (String) -> Unit): String {
        val output = StringBuilder()
        val data = mutableListOf<String>()
        var finished = false
        while (!finished) {
            val line = input.readLine() ?: break
            if (line.startsWith("data:")) data.add(line.removePrefix("data:").removePrefix(" "))
            if (line.isNotEmpty() || data.isEmpty()) continue
            val event = data.joinToString("\n")
            data.clear()
            if (event == "[DONE]") {
                finished = true
                continue
            }
            val chunk = JSONObject(event)
            val error = chunk.optJSONObject("error")
            val type = chunk.optString("type")
            check(error == null && type !in setOf("error", "response.failed", "response.incomplete")) {
                error?.optString("message") ?: "The remote model didn't complete its response."
            }
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0)
            val delta = if (step.responsesApi) {
                chunk.optString("delta").takeIf { type == "response.output_text.delta" }
            } else choice?.optJSONObject("delta")?.optString("content")?.takeUnless { it == "null" }
            if (!delta.isNullOrEmpty()) {
                output.append(delta)
                onText(output.toString())
            }
            finished = if (step.responsesApi) type == "response.completed"
                else choice?.optString("finish_reason")?.let { it.isNotEmpty() && it != "null" } == true
        }
        check(finished) { "The remote stream ended before the response completed." }
        return output.toString().trim().ifBlank { error("The remote model returned no text.") }
    }

    fun parse(step: Step, response: String): String {
        val o = JSONObject(response)
        if (!step.responsesApi) return o.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
        if (o.has("output_text")) return o.getString("output_text").trim()
        val out = StringBuilder()
        val items = o.getJSONArray("output")
        for (i in 0 until items.length()) {
            val content = items.getJSONObject(i).optJSONArray("content") ?: continue
            for (j in 0 until content.length()) content.getJSONObject(j).takeIf { it.optString("type") == "output_text" }?.let { out.append(it.getString("text")) }
        }
        require(out.isNotEmpty()) { "Response had no output_text" }
        return out.toString().trim()
    }
}



/** Plain-language readiness messages for ML Kit GenAI / AICore failures (raw codes like 601 mean nothing to users). */
object GenAiErrors {
    private const val BINDING_FAILURE = 601 // AICore service missing: device has no Gemini Nano
    fun unsupported(model: String) =
        "Gemini Nano isn't available on this phone ($model). It needs a device on Google's ML Kit GenAI supported list. Use an OpenAI-compatible (remote) step instead"
    fun explain(code: Int, model: String) = when (code) {
        BINDING_FAILURE, 8 /* NOT_AVAILABLE */, 16 /* NOT_SUPPORTED */, -101 /* AICORE_INCOMPATIBLE */ -> unsupported(model)
        604 /* NEEDS_SYSTEM_UPDATE */ -> "Gemini Nano needs a system or AICore update. Check Play Store and system updates, then try again"
        501 /* NOT_ENOUGH_DISK_SPACE */ -> "Not enough free storage to download the Gemini Nano model"
        27 /* PER_APP_BATTERY_USE_QUOTA_EXCEEDED */ -> "Gemini Nano battery quota reached for now; try again later or use a remote step"
        else -> "Gemini Nano error $code"
    }
}
