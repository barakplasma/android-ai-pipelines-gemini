package io.github.barakplasma.aipipelines

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteAiTest {
    private val global = Provider("https://openrouter.ai/api/v1", "sk-or-global", "openai/gpt-4o-mini")

    @Test fun blankStepInheritsEndpointKeyAndModel() {
        val s = global.apply(Step(Kind.OPENAI))
        assertEquals(global, Provider(s.baseUrl, s.apiKey, s.model))
    }

    @Test fun stepModelOverrideKeepsGlobalEndpoint() =
        assertEquals("llama3", global.apply(Step(Kind.OPENAI, model = "llama3")).model)

    @Test fun ownBaseUrlNeverReceivesGlobalKeyOrModel() {
        val own = Step(Kind.OPENAI, baseUrl = "http://10.0.0.5:11434/v1")
        assertEquals(own, global.apply(own))
    }

    @Test fun otherKindsUntouched() = Step(Kind.TRANSLATE).let { assertEquals(it, global.apply(it)) }

    @Test fun listsModels() {
        assertEquals("https://openrouter.ai/api/v1/models", OpenAi.modelsUrl(global.apply(Step(Kind.OPENAI, responsesApi = true))))
        assertEquals(listOf("a/x", "b/y"), OpenAi.parseModels("""{"data":[{"id":"b/y"},{"id":"a/x"}]}"""))
    }

    private val flow = Pipeline("old-id", "Mine", listOf(Step(Kind.OPENAI, baseUrl = "http://h/v1", apiKey = "secret", model = "m")), "hi")

    @Test fun exportLeavesKeysOutByDefault() {
        val text = Backup.export(listOf(flow), global, "ask", withKeys = false)
        assertEquals(false, "secret" in text || "sk-or-global" in text)
        val back = Backup.read(text)
        assertEquals("", back.pipelines[0].steps[0].apiKey)
        assertEquals(global.copy(apiKey = ""), back.remote)
        assertEquals("ask", back.mobileData)
    }

    @Test fun exportCanIncludeKeysAndImportGivesFreshIds() {
        val back = Backup.read(Backup.export(listOf(flow), global, null, withKeys = true))
        assertEquals("secret", back.pipelines[0].steps[0].apiKey)
        assertEquals(global, back.remote)
        assertNull(back.mobileData)
        assertEquals(flow.copy(id = back.pipelines[0].id), back.pipelines[0])
        assertEquals(false, back.pipelines[0].id == "old-id")
    }

    @Test fun flowsOnlyExportHasNoSettings() = Backup.read(Backup.export(listOf(flow), null, null, false)).let { assertNull(it.remote) }

    @Test fun importRejectsForeignJson() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { Backup.read("""{"pipelines":[]}""") }
        org.junit.Assert.assertThrows(org.json.JSONException::class.java) { Backup.read("nope") }
    }

    @Test fun pkceChallengeMatchesRfc7636Vector() =
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", OpenRouterAuth.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))

    @Test fun parsesCallbackCode() {
        assertEquals("a b", OpenRouterAuth.parseCode("GET /callback?code=a%20b&x=1 HTTP/1.1"))
        assertNull(OpenRouterAuth.parseCode("GET /favicon.ico HTTP/1.1"))
        assertNull(OpenRouterAuth.parseCode("GET /callback?error=denied HTTP/1.1"))
    }

    @Test fun imageGoesWithThePromptInBothApis() {
        val step = Step(Kind.OPENAI, model = "m")
        val chat = org.json.JSONObject(OpenAi.body(step, "Describe", "data:image/jpeg;base64,AA")).getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("Describe", chat.getJSONObject(0).getString("text"))
        assertEquals("data:image/jpeg;base64,AA", chat.getJSONObject(1).getJSONObject("image_url").getString("url"))
        val responses = org.json.JSONObject(OpenAi.body(step.copy(responsesApi = true), "Describe", "data:image/jpeg;base64,AA")).getJSONArray("input").getJSONObject(0).getJSONArray("content")
        assertEquals("input_image", responses.getJSONObject(1).getString("type"))
        assertEquals("data:image/jpeg;base64,AA", responses.getJSONObject(1).getString("image_url"))
        assertEquals("Describe", org.json.JSONObject(OpenAi.body(step, "Describe")).getJSONArray("messages").getJSONObject(0).getString("content")) // text-only unchanged
    }
}
