package io.github.barakplasma.aipipelines

import java.util.Locale

/** One downloadable ML Kit model/feature, shown as a checkbox on the Models screen. */
data class ModelItem(
    val id: String,          // stable key, e.g. "translate:he"
    val group: ModelGroup,
    val label: String,
    val approxMb: Int?,      // null = size chosen by Google (AICore)
    val step: Step? = null,  // Gemini Nano and image items: the step whose readiness/prepare covers it
)

enum class ModelGroup(val title: String, val blurb: String) {
    TRANSLATE("Translation languages", "About 30 MB each. English is built in."),
    ENTITIES("Entity Extraction languages", "About 5 MB each."),
    NANO("Gemini Nano (on-device AI)", "Downloaded by Google AICore, so sizes vary. Only on supported phones."),
    VISION("Image models", "ML Kit models download via Google Play services (~a few MB each). Indra OCR downloads from Hugging Face (datalab-openrail-m). Object Detection is built in."),
    SPEECH("Speech Recognition", "Choose the same spoken language as your pipeline. Available on supported Gemini Nano phones."),
}

/** Download state of an item right now. */
enum class ModelState { DOWNLOADED, MISSING, UNSUPPORTED }

object Models {
    const val TRANSLATE_MB = 30
    const val ENTITY_MB = 5

    private fun name(tag: String) = "${Locale.forLanguageTag(tag).getDisplayLanguage(Locale.ENGLISH)} ($tag)"

    /** [translateCodes] / [entityIds] come from ML Kit's own lists, so this stays correct as Google adds languages. */
    fun catalog(translateCodes: Collection<String>, entityIds: Collection<String>, entityTag: (String) -> String): List<ModelItem> =
        Support.SPEECH.sortedBy(::name).map {
            ModelItem("speech:$it", ModelGroup.SPEECH, "Speech Recognition · ${name(it)}", null, Step(Kind.TRANSCRIBE, language = it))
        } + translateCodes.filter { it != "en" }.sortedBy(::name).map { ModelItem("translate:$it", ModelGroup.TRANSLATE, name(it), TRANSLATE_MB) } +
        entityIds.map { it to name(entityTag(it)) }.sortedBy { it.second }.map { (id, label) -> ModelItem("entity:$id", ModelGroup.ENTITIES, label, ENTITY_MB) } +
        listOf(
            ModelItem("nano:prompt", ModelGroup.NANO, "Prompt (Gemini Nano)", null, Step(Kind.PROMPT)),
            ModelItem("nano:summarize", ModelGroup.NANO, "Summarize", null, Step(Kind.SUMMARIZE)),
            ModelItem("nano:rewrite", ModelGroup.NANO, "Rewrite", null, Step(Kind.REWRITE)),
            ModelItem("nano:proofread", ModelGroup.NANO, "Proofread", null, Step(Kind.PROOFREAD)),
            ModelItem("nano:describe", ModelGroup.NANO, "Image Description", null, Step(Kind.DESCRIBE_IMAGE)),
        ) + OCR_SCRIPTS.map { (code, name) -> ModelItem("vision:ocr-$code", ModelGroup.VISION, "Text Recognition: ${name.substringBefore(" (")}", null, Step(Kind.OCR, language = code)) } +
        listOf(
            ModelItem("vision:indra-ocr", ModelGroup.VISION, "Indra OCR (80+ languages, layout, tables)", IndraModels.APPROX_MB, Step(Kind.INDRA_OCR)),
            ModelItem("vision:labels", ModelGroup.VISION, "Image Labeling", null, Step(Kind.IMAGE_LABELS)),
            ModelItem("vision:barcodes", ModelGroup.VISION, "Barcode Scanning", null, Step(Kind.BARCODES)),
            ModelItem("vision:faces", ModelGroup.VISION, "Face Detection", null, Step(Kind.FACES)),
        )

    /** Items worth downloading: not on the phone yet and not unsupported. */
    fun pending(items: List<ModelItem>, states: Map<String, ModelState>) = items.filter { states[it.id] == ModelState.MISSING }

    /** Known download size in MB (Google-managed items have none). */
    fun totalMb(items: Collection<ModelItem>) = items.sumOf { it.approxMb ?: 0 }

    fun sizeText(mb: Int, hasUnknown: Boolean): String {
        val base = if (mb >= 1000) "%.1f GB".format(Locale.US, mb / 1000.0) else "$mb MB"
        return if (hasUnknown) "$base plus models sized by Google" else base
    }
}
