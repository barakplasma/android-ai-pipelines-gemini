package io.github.barakplasma.aipipelines

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StepsTest {
    private val chat = Step(Kind.OPENAI, baseUrl = "http://10.0.0.5:11434/v1/", model = "llama3.2", apiKey = "k")
    private val responses = chat.copy(responsesApi = true, baseUrl = "https://api.openai.com/v1")

    @Test fun roundTripsAllFields() {
        val steps = listOf(Step(Kind.TRANSLATE, language = "he"), Step(Kind.REWRITE, language = "fr", style = "EMOJIFY"), Step(Kind.SUMMARIZE, false, "ja", 2), Step(Kind.PROMPT, prompt = "x {text}", output = OutputType.FIELDS), responses)
        assertEquals(steps, StepsJson.decode(StepsJson.encode(steps)))
        assertEquals(StepsJson.defaults, StepsJson.decode(null))
    }

    @Test fun fillsPlaceholderOrAppends() {
        assertEquals("A hi B", Templates.fill("A {text} B", "hi"))
        assertEquals("Do it\n\nhi", Templates.fill("Do it  ", "hi"))
    }

    @Test fun buildsUrlsAndBodies() {
        assertEquals("http://10.0.0.5:11434/v1/chat/completions", OpenAi.url(chat))
        assertEquals("https://api.openai.com/v1/responses", OpenAi.url(responses))
        assertThrows(IllegalArgumentException::class.java) { OpenAi.url(chat.copy(baseUrl = "10.0.0.5")) }
        assertEquals("p", JSONObject(OpenAi.body(chat, "p")).getJSONArray("messages").getJSONObject(0).getString("content"))
        assertEquals("p", JSONObject(OpenAi.body(responses, "p")).getString("input"))
    }

    @Test fun parsesBothShapes() {
        assertEquals("hello", OpenAi.parse(chat, """{"choices":[{"message":{"role":"assistant","content":" hello "}}]}"""))
        assertEquals("ab", OpenAi.parse(responses, """{"output":[{"type":"reasoning"},{"type":"message","content":[{"type":"output_text","text":"a"},{"type":"output_text","text":"b"}]}]}"""))
        assertEquals("c", OpenAi.parse(responses, """{"output_text":"c","output":[]}"""))
        assertThrows(IllegalArgumentException::class.java) { OpenAi.parse(responses, """{"output":[]}""") }
    }

    @Test fun unsupportedLanguageIsAllowedButExplained() {
        Support.check("Summarize", "ja", Support.SUMMARIZE)
        val e = assertThrows(IllegalArgumentException::class.java) { Support.check("Summarize", "he", Support.SUMMARIZE) }
        assertEquals("Summarize doesn't support Hebrew yet. Google supports: English, Japanese, Korean.", e.message)
    }

    @Test fun gateAsksBeforeMobileDataDownloads() {
        assertEquals(Gate.RUN, Gate.of(Ready.READY, online = false, metered = true))
        assertEquals(Gate.RUN, Gate.of(Ready.DOWNLOAD, online = true, metered = false))
        assertEquals(Gate.ASK_MOBILE_DATA, Gate.of(Ready.DOWNLOAD, online = true, metered = true))
        assertEquals(Gate.NO_INTERNET, Gate.of(Ready.DOWNLOAD, online = false, metered = false))
        assertEquals(Gate.FAIL, Gate.of(Ready.UNAVAILABLE, online = true, metered = false))
    }

    @Test fun roundTripsPipelines() {
        val ps = listOf(Pipeline("a", "Hebrew → English", listOf(Step(Kind.TRANSLATE), Step(Kind.SUMMARIZE, enabled = false)), "שלום"), Pipeline("b", "Empty", emptyList()))
        assertEquals(ps, PipelinesJson.decode(PipelinesJson.encode(ps)))
        assertEquals("Translate", PipelinesJson.decode(null).single().summary())
        assertEquals("No enabled steps", ps[1].summary())
    }

    @Test fun sendsStructuredOutputForBothApiShapes() {
        val c = JSONObject(OpenAi.body(chat.copy(output = OutputType.BULLETS), "p")).getJSONObject("response_format")
        assertEquals("json_schema", c.getString("type"))
        assertEquals("array", c.getJSONObject("json_schema").getJSONObject("schema").getJSONObject("properties").getJSONObject("items").getString("type"))
        val r = JSONObject(OpenAi.body(responses.copy(output = OutputType.CLASSIFICATION), "p")).getJSONObject("text").getJSONObject("format")
        assertEquals("output", r.getString("name"))
        assertTrue(r.getBoolean("strict"))
        assertTrue(!JSONObject(OpenAi.body(chat, "p")).has("response_format"))
    }

    /** Remote schemas are hand-written copies of the @Generable classes; keep names in sync with Nano's JSON. */
    @Test fun remoteSchemasMirrorGenerableClasses() {
        val samples = mapOf(
            OutputType.FIELDS to NamedFields(listOf(Field("amount", "42"))),
            OutputType.CLASSIFICATION to Classification("spam", 0.9, "promo"),
            OutputType.BULLETS to BulletList(listOf("a", "b")),
        )
        for (t in OutputType.entries - OutputType.NONE) {
            val props = t.schema!!.getJSONObject("properties")
            val fields = t.generable!!.java.declaredFields.filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet()
            assertEquals(t.name, fields, props.keys().asSequence().toSet())
            assertEquals(t.name, fields, JSONObject(OutputType.toJson(samples.getValue(t))).keys().asSequence().toSet())
        }
        val field = OutputType.FIELDS.schema!!.getJSONObject("properties").getJSONObject("fields").getJSONObject("items").getJSONObject("properties")
        assertEquals(Field::class.java.declaredFields.filterNot { it.isSynthetic }.map { it.name }.toSet(), field.keys().asSequence().toSet())
        assertEquals("""{"fields":[{"name":"amount","value":"42"}]}""", OutputType.toJson(samples.getValue(OutputType.FIELDS)))
        assertEquals(OutputType.NONE, OutputType.of("bogus"))
    }

    @Test fun explainsAiCoreErrorsInPlainLanguage() {
        for (code in listOf(601, 8, 16, -101)) assertTrue(GenAiErrors.explain(code, "Pixel 7a").startsWith("Gemini Nano isn't available on this phone (Pixel 7a)"))
        assertTrue(GenAiErrors.explain(604, "x").contains("update"))
        assertEquals("Gemini Nano error 42", GenAiErrors.explain(42, "x"))
    }

    private val catalog = Models.catalog(listOf("en", "he", "fr", "de"), listOf("ja", "en"), entityTag = { it })

    @Test fun catalogListsEveryModelOnce() {
        assertEquals(listOf("translate:fr", "translate:de", "translate:he"), catalog.filter { it.group == ModelGroup.TRANSLATE }.map { it.id }) // English is built in; the rest sorted by language name (French, German, Hebrew)
        assertEquals(listOf("entity:en", "entity:ja"), catalog.filter { it.group == ModelGroup.ENTITIES }.map { it.id })
        assertEquals(listOf("nano:prompt", "nano:summarize", "nano:rewrite", "nano:proofread", "nano:describe"), catalog.filter { it.group == ModelGroup.NANO }.map { it.id })
        assertEquals(listOf("vision:ocr-en", "vision:ocr-zh", "vision:ocr-hi", "vision:ocr-ja", "vision:ocr-ko", "vision:indra-ocr", "vision:labels", "vision:barcodes", "vision:faces"), catalog.filter { it.group == ModelGroup.VISION }.map { it.id })
        val speech = catalog.filter { it.group == ModelGroup.SPEECH }
        assertEquals(Support.SPEECH.toSet(), speech.map { it.step?.language }.toSet())
        assertTrue(speech.all { it.step?.kind == Kind.TRANSCRIBE })
        assertEquals(catalog.size, catalog.map { it.id }.toSet().size)
    }

    @Test fun pendingSkipsDownloadedAndUnsupported() {
        val states = mapOf("translate:de" to ModelState.DOWNLOADED, "translate:fr" to ModelState.MISSING, "translate:he" to ModelState.MISSING,
            "entity:en" to ModelState.MISSING, "entity:ja" to ModelState.DOWNLOADED, "nano:prompt" to ModelState.UNSUPPORTED, "nano:summarize" to ModelState.MISSING)
        val todo = Models.pending(catalog, states)
        assertEquals(listOf("translate:fr", "translate:he", "entity:en", "nano:summarize"), todo.map { it.id })
        assertEquals(30 + 30 + 5, Models.totalMb(todo)) // Nano's size is unknown, so it adds nothing
    }

    @Test fun sizeText() {
        assertEquals("65 MB", Models.sizeText(65, false))
        assertEquals("1.7 GB plus models sized by Google", Models.sizeText(1740, true))
    }

    @Test fun imagesOnlyGoToTheFirstStep() {
        val ocr = Step(Kind.OCR); val translate = Step(Kind.TRANSLATE)
        assertEquals(null, inputProblem(listOf(ocr, translate), hasImage = true, text = ""))
        assertEquals(null, inputProblem(listOf(Step(Kind.PROMPT), translate), hasImage = true, text = "")) // Nano and remote take the image with their prompt
        assertEquals(null, inputProblem(listOf(Step(Kind.OPENAI)), hasImage = true, text = ""))
        assertTrue(inputProblem(listOf(translate), hasImage = true, text = "")!!.startsWith("Step 1 (ML Kit Translate) reads text, not images"))
        assertTrue(inputProblem(listOf(ocr), hasImage = false, text = "hi")!!.contains("needs an image"))
        assertTrue(inputProblem(listOf(translate, ocr), hasImage = true, text = "hi")!!.contains("must be the first enabled step"))
        assertEquals("Enter text.", inputProblem(listOf(translate), hasImage = false, text = ""))
        assertEquals("Enable at least one step.", inputProblem(emptyList(), hasImage = true, text = ""))
    }
    @Test fun documentScannerNeedsAnImageCapableFirstStep() {
        assertNotNull(documentScannerProblem(emptyList()))
        assertNotNull(documentScannerProblem(listOf(Step(Kind.TRANSLATE))))
        assertNotNull(documentScannerProblem(listOf(Step(Kind.OCR), Step(Kind.FACES))))
        assertNull(documentScannerProblem(listOf(Step(Kind.OCR), Step(Kind.TRANSLATE))))
        assertNull(documentScannerProblem(listOf(Step(Kind.OPENAI))))
    }

    @Test fun scannerSettingSurvivesSaveAndOlderPipelinesDefaultToOff() {
        val pipeline = Pipeline("scan", "Scan", listOf(Step(Kind.OCR)), scanDocument = true)
        assertEquals(pipeline, PipelinesJson.decode(PipelinesJson.encode(listOf(pipeline))).single())
        val legacy = """[{"id":"scan","name":"Scan","steps":[{"kind":"OCR"}]}]"""
        assertEquals(pipeline.copy(scanDocument = false), PipelinesJson.decode(legacy).single())
    }

    @Test fun pageOutputKeepsScanOrderAndSinglePageText() {
        assertEquals("Only page", joinPageOutputs(listOf("Only page")))
        assertEquals("--- Page 1 ---\nFirst\n\n--- Page 2 ---\nSecond", joinPageOutputs(listOf("First", "Second")))
    }

    @org.junit.Test fun audioNeedsSpeechRecognitionBeforeTextSteps() {
        val speech = Step(Kind.TRANSCRIBE, language = "en-US")
        val translate = Step(Kind.TRANSLATE)
        org.junit.Assert.assertNull(inputProblem(listOf(speech, translate), false, "", hasAudio = true))
        org.junit.Assert.assertNotNull(inputProblem(listOf(translate), false, "", hasAudio = true))
        org.junit.Assert.assertNotNull(inputProblem(listOf(translate, speech), false, "", hasAudio = true))
        org.junit.Assert.assertNotNull(inputProblem(listOf(speech, Step(Kind.OCR)), false, "", hasAudio = true))
        org.junit.Assert.assertNotNull(inputProblem(listOf(speech), false, "test text"))
        org.junit.Assert.assertNotNull(documentScannerProblem(listOf(speech)))
    }
    @Test fun outputNodesValidateTheirPosition() {
        val speak = Step(Kind.SPEAK)
        val save = Step(Kind.SAVE_FILE)
        val translate = Step(Kind.TRANSLATE)
        assertNull(inputProblem(listOf(speak, save), false, "test text"))
        assertNull(inputProblem(listOf(save), false, "test text"))
        assertNotNull(inputProblem(listOf(speak, translate), false, "test text"))
        assertNotNull(inputProblem(listOf(save, translate), false, "test text"))
        assertNull(documentScannerProblem(listOf(Step(Kind.OCR), speak, save)))
    }
    @Test fun generatedDraftUsesOnlyTheConfiguredRemoteEndpoint() {
        val imported = Backup.export(
            listOf(Pipeline("id", "Draft", listOf(Step(Kind.OPENAI, baseUrl = "https://example.com/v1", apiKey = "secret")))),
            null, null, withKeys = true,
        )
        val step = PipelineDraft.read(imported).steps.single()
        assertEquals("", step.baseUrl)
        assertEquals("", step.apiKey)
    }

    @Test fun chatStreamingEmitsPartialTextAndReturnsTheCompleteResponse() {
        val stream = """
            data: {"choices":[{"delta":{"content":"Hello"}}]}

            data: {"choices":[{"delta":{"content":" there"}}]}

            data: [DONE]

        """.trimIndent() + "\n"
        val partial = mutableListOf<String>()
        val result = kotlinx.coroutines.runBlocking {
            OpenAi.readStream(Step(Kind.OPENAI), stream.reader().buffered()) { partial.add(it) }
        }
        assertEquals(listOf("Hello", "Hello there"), partial)
        assertEquals("Hello there", result)
    }

    @Test fun indraOcrRoundTripsAndValidatesAsImageFirstStep() {
        val indra = Step(Kind.INDRA_OCR, indraFormat = IndraFormat.JSON, indraTables = false)
        assertEquals(listOf(indra), StepsJson.decode(StepsJson.encode(listOf(indra))))

        // Older exports without indraFormat/indraTables default cleanly
        val legacy = StepsJson.decode("""[{"kind":"INDRA_OCR"}]""").single()
        assertEquals(IndraFormat.MARKDOWN, legacy.indraFormat)
        assertEquals(true, legacy.indraTables)
        assertEquals(IndraFormat.MARKDOWN, IndraFormat.of("UNKNOWN"))

        // Image-only first step & Document Scanner compatibility
        val translate = Step(Kind.TRANSLATE)
        assertNull(inputProblem(listOf(indra, translate), hasImage = true, text = ""))
        assertNotNull(inputProblem(listOf(indra), hasImage = false, text = "hi"))
        assertNotNull(inputProblem(listOf(translate, indra), hasImage = true, text = "hi"))
        assertNull(documentScannerProblem(listOf(indra, translate)))

        // PipelineDraft accepts INDRA_OCR pipelines
        val draftJson = Backup.export(
            listOf(Pipeline("id", "Scan tables", listOf(indra, translate), scanDocument = true)),
            null, null, withKeys = false,
        )
        val parsed = PipelineDraft.read(draftJson)
        assertEquals(Kind.INDRA_OCR, parsed.steps.first().kind)
        assertEquals(IndraFormat.JSON, parsed.steps.first().indraFormat)
        assertEquals(false, parsed.steps.first().indraTables)
    }
}
