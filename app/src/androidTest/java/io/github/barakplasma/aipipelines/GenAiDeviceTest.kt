package io.github.barakplasma.aipipelines

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.barakplasma.aipipelines.AppTest.Companion.awaitRun
import io.github.barakplasma.aipipelines.AppTest.Companion.launch
import io.github.barakplasma.aipipelines.AppTest.Companion.pipeline
import io.github.barakplasma.aipipelines.AppTest.Companion.seed
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real Gemini Nano inference for every GenAI node. Skipped (assumption) where AICore can't run them,
 * e.g. the CI emulator; meant for Firebase Test Lab's Pixel 10 (frankel).
 */
@RunWith(AndroidJUnit4::class)
class GenAiDeviceTest {
    private val sloppy = "I has went to the store yesterday and buyed three apple, then I goed home because it were raining very hard outside."

    @Test fun geminiNanoNodesRunOnDevice() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val steps = listOf(
            Step(Kind.PROMPT, prompt = "Reply with one short sentence about this text: {text}"),
            Step(Kind.PROMPT, prompt = "Extract the fields item, quantity and weather from: {text}", output = OutputType.FIELDS), // ML Kit Structured Output
            Step(Kind.PROMPT, prompt = "Classify as one of: shopping, travel, work. Text: {text}", output = OutputType.CLASSIFICATION),
            Step(Kind.REWRITE, language = "en", style = "SHORTEN"),
            Step(Kind.PROOFREAD, language = "en"),
            Step(Kind.SUMMARIZE, language = "en", bullets = 1),
        )
        val runnable = steps.filter { s ->
            val r = runBlocking { Runners.readiness(ctx, s) }
            Log.i("GenAiDeviceTest", "${Build.MODEL} ${s.kind}: ${r.state} ${r.message}")
            r.state != Ready.UNAVAILABLE
        }
        assumeTrue("Gemini Nano features unavailable on ${Build.MODEL}", runnable.isNotEmpty())
        for (s in runnable) {
            val p = pipeline(s.kind.name, s)
            seed(p)
            // Launched activity keeps the app in the foreground, which GenAI inference requires. First run may download via AICore.
            launch(p, sloppy).use { awaitRun(it, 900_000) }
        }
    }
}
