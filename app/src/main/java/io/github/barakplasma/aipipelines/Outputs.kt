package io.github.barakplasma.aipipelines

import com.google.mlkit.genai.schema.annotations.Generable
import com.google.mlkit.genai.schema.annotations.Guide
import org.json.JSONArray
import org.json.JSONObject
import kotlin.reflect.KClass

// Built-in structured outputs. Gemini Nano uses ML Kit's Structured Output API on these @Generable classes
// (schemas generated at compile time by KSP); remote nodes send the equivalent JSON schema in [OutputType.schema].

@Generable("Fields extracted from the text, as requested in the prompt")
data class NamedFields(
    @Guide(description = "The requested fields, in the order the prompt lists them", minItems = 1, maxItems = 30)
    val fields: List<Field>,
)

@Generable("One extracted field")
data class Field(
    @Guide(description = "The field name, as written in the prompt")
    val name: String,
    @Guide(description = "The field value taken from the text; empty if not present")
    val value: String,
)

@Generable("Classification of the text into one of the labels the prompt lists")
data class Classification(
    @Guide(description = "The chosen label, exactly as written in the prompt")
    val label: String,
    @Guide(description = "Confidence in the label, from 0 to 1", minimum = 0.0, maximum = 1.0)
    val confidence: Double,
    @Guide(description = "One short sentence explaining the choice")
    val reason: String,
)

@Generable("A list of short items taken from the text")
data class BulletList(
    @Guide(description = "The items, each one short", minItems = 1, maxItems = 10)
    val items: List<String>,
)

/** Output type of a PROMPT/OPENAI step. [NONE] = plain text. Stored by name. */
enum class OutputType(val label: String, val generable: KClass<*>?, private val schemaJson: String?) {
    NONE("Plain text", null, null),
    FIELDS("Named fields", NamedFields::class, """{"type":"object","properties":{"fields":{"type":"array","minItems":1,"maxItems":30,"items":{"type":"object","properties":{"name":{"type":"string"},"value":{"type":"string"}},"required":["name","value"],"additionalProperties":false}}},"required":["fields"],"additionalProperties":false}"""),
    CLASSIFICATION("Classification", Classification::class, """{"type":"object","properties":{"label":{"type":"string"},"confidence":{"type":"number","minimum":0,"maximum":1},"reason":{"type":"string"}},"required":["label","confidence","reason"],"additionalProperties":false}"""),
    BULLETS("Bullet list", BulletList::class, """{"type":"object","properties":{"items":{"type":"array","minItems":1,"maxItems":10,"items":{"type":"string"}}},"required":["items"],"additionalProperties":false}""");

    /** OpenAI structured-output schema mirroring [generable]. */
    val schema: JSONObject? get() = schemaJson?.let(::JSONObject)

    companion object {
        fun of(name: String) = entries.firstOrNull { it.name == name } ?: NONE
        /** Same JSON shape the remote schema produces, so later steps see one format from either node. */
        fun toJson(value: Any): String = when (value) {
            is NamedFields -> JSONObject().put("fields", JSONArray(value.fields.map { JSONObject().put("name", it.name).put("value", it.value) }))
            is Classification -> JSONObject().put("label", value.label).put("confidence", value.confidence).put("reason", value.reason)
            is BulletList -> JSONObject().put("items", JSONArray(value.items))
            else -> error("Unknown output ${value.javaClass.simpleName}")
        }.toString()
    }
}
