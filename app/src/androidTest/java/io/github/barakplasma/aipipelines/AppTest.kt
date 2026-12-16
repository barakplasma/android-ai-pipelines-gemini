package io.github.barakplasma.aipipelines

import android.content.Intent
import android.graphics.Point
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Device tests that need no Gemini Nano: run on the CI emulator and on Firebase Test Lab. */
@RunWith(AndroidJUnit4::class)
class AppTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val french = "Bonjour tout le monde, comment allez-vous aujourd'hui ? Merci beaucoup."

    @Test fun firstLaunchOpensTheDefaultPipeline() {
        ctx.getSharedPreferences("pipelines", 0).edit().clear().putString("mobileData", "allow").commit()
        ActivityScenario.launch(MainActivity::class.java).use {
            await("default pipeline on Home", Until.hasObject(By.text("Translate")), 10_000)
            device.findObject(By.text("Translate")).click()
            await("default pipeline opens", Until.hasObject(By.text("▶ Run")), 10_000)
            device.pressBack()
        }
    }

    @Test fun homeShowsPipelinesBeforeSettingsAndModels() {
        seed(pipeline("Detect", Step(Kind.LANGUAGE_ID)))
        ActivityScenario.launch(MainActivity::class.java).use {
            await("pipeline listed on Home", Until.hasObject(By.text("Detect")), 10_000)
            assertNotNull(device.findObject(By.text("Models")))
            assertNull(device.findObject(By.text("Remote AI (default for all remote steps)")))
            device.findObject(By.desc("More actions for Detect")).click()
            await("duplicate action", Until.hasObject(By.text("Duplicate")), 10_000)
            device.findObject(By.text("Duplicate")).click()
            await("duplicate listed", Until.hasObject(By.text("Detect copy")), 10_000)
            device.findObject(By.text("Settings")).click()
            await("Remote AI in Settings", Until.hasObject(By.text("Remote AI (default for all remote steps)")), 10_000)
            device.pressBack()
        }
    }

    @Test fun stepDetailsAreVisibleAndCanBeCollapsed() {
        val p = pipeline("Detect", Step(Kind.LANGUAGE_ID), test = french)
        seed(p)
        launch(p).use { s ->
            click(s, "▶ Run")
            awaitRun(s, 30_000)
            await("final output visible", Until.hasObject(By.text("French (fr)")), 10_000)
            assertNotNull(device.findObject(By.text("Copy final output")))
            await("step results expanded by default", Until.hasObject(By.text("Hide step results")), 10_000)
            click(s, "Hide step results")
            await("step results collapsed", Until.hasObject(By.text("Show step results")), 10_000)
        }
    }

    @Test fun sharedTextGoesToThePickedPipeline() {
        seed(pipeline("Alpha", Step(Kind.TRANSLATE)), pipeline("Beta", Step(Kind.LANGUAGE_ID)))
        ctx.startActivity(Intent(Intent.ACTION_SEND).setClass(ctx, MainActivity::class.java).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, french).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        await("picker shown", Until.hasObject(By.text("Run which pipeline?")), 15_000)
        device.findObject(By.textStartsWith("Beta")).click()
        await("Language ID result", Until.hasObject(By.text("French (fr)")), 30_000)
        assertNotNull("final output can be shared onwards", device.findObject(By.text("Share final output")))
    }

    @Test fun testTextRunsRepeatedly() {
        val p = pipeline("Detect", Step(Kind.LANGUAGE_ID), test = french)
        seed(p)
        launch(p).use { s ->
            repeat(3) {
                click(s, "▶ Run")
                val out = awaitRun(s, 30_000)
                assertTrue("run ${it + 1}: $out", "French (fr)" in out)
            }
        }
    }

    @Test fun translateDownloadsItsModelAndRuns() {
        val p = pipeline("Translate", Step(Kind.TRANSLATE, language = "en"))
        seed(p)
        launch(p, french).use { s ->
            val out = awaitRun(s, 300_000) // first run downloads the French model
            assertTrue("English translation expected: $out", out.any { it.contains("hello", true) || it.contains("thank", true) })
        }
    }

    @Test fun modelsScreenOffersEveryModel() {
        seed(pipeline("Detect", Step(Kind.LANGUAGE_ID)))
        ActivityScenario.launch(ModelsActivity::class.java).use {
            await("download-everything button", Until.hasObject(By.text("Download everything not yet downloaded")), 15_000)
            await("translation group", Until.hasObject(By.text("Translation languages")), 15_000)
            await("models counted", Until.hasObject(By.textStartsWith("On this phone:")), 30_000)
        }
    }

    @Test fun dragReordersSteps() {
        val p = pipeline("Order", Step(Kind.LANGUAGE_ID), Step(Kind.ENTITIES))
        seed(p)
        launch(p).use {
            await("drag handles shown", Until.hasObject(By.desc("Drag to reorder")), 10_000)
            // Rows rebind when their readiness status arrives; drag only once every status has loaded.
            await("statuses loaded", Until.gone(By.text("Checking…")), 30_000)
            device.waitForIdle()
            val handles = device.findObjects(By.desc("Drag to reorder"))
            assertEquals(2, handles.size)
            val target = handles[1].visibleBounds
            handles[0].drag(Point(target.centerX(), target.bottom + target.height() / 2), 600)
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && stored().steps.first().kind != Kind.ENTITIES) Thread.sleep(200)
            assertEquals(listOf(Kind.ENTITIES, Kind.LANGUAGE_ID), stored().steps.map { it.kind })
        }
    }

    @Test fun imageRunsThroughAnImageStep() {
        val p = pipeline("Objects", Step(Kind.OBJECTS), Step(Kind.LANGUAGE_ID, enabled = false))
        seed(p)
        launch(p, "", image("Hello")).use { s ->
            val out = awaitRun(s, 60_000) // Object Detection is bundled: no download, works offline
            assertTrue("object detection output expected: $out", out.any { it.startsWith("No objects found.") || it.startsWith("1. ") })
        }
    }

    @Test fun imageToATextStepExplainsWhy() {
        val p = pipeline("Translate", Step(Kind.TRANSLATE))
        seed(p)
        launch(p, "", image("Hello")).use { s ->
            await("input problem shown", Until.hasObject(By.textStartsWith("Step 1 (ML Kit Translate) reads text, not images")), 15_000)
        }
    }

    @Test fun inputControlsMatchTheFirstEnabledStep() {
        val image = pipeline("Image", Step(Kind.OCR))
        val prompt = pipeline("Prompt", Step(Kind.PROMPT))
        val audio = pipeline("Audio", Step(Kind.TRANSCRIBE, language = "en-US"))
        seed(image, prompt, audio)
        launch(image).use {
            assertTrue("OCR should offer image input", device.hasObject(By.text("Choose image…")))
            assertNull(device.findObject(By.text("Test text")))
        }
        launch(prompt).use {
            assertNotNull(device.findObject(By.text("Test text")))
            assertTrue(device.hasObject(By.text("Choose image…")))
        }
        launch(audio).use {
            assertTrue(device.hasObject(By.text("Record audio")))
            assertNull(device.findObject(By.text("Test text")))
            assertNull(device.findObject(By.text("Choose image…")))
        }
    }

    @Test fun scannerRequiresAnImageCapableFirstStep() {
        val p = pipeline("Scan", Step(Kind.TRANSLATE)).copy(scanDocument = true)
        seed(p)
        launch(p).use { s ->
            click(s, "Scan and run")
            await("scanner validation", Until.hasObject(By.textStartsWith("Put an image-capable step after Document Scanner")), 15_000)
        }
    }

    @Test fun scannedPagesRunTheWholeChainIndependently() {
        org.junit.Assume.assumeTrue("needs Google Play services", com.google.android.gms.common.GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == com.google.android.gms.common.ConnectionResult.SUCCESS)
        val p = pipeline("OCR", Step(Kind.OCR), Step(Kind.LANGUAGE_ID)).copy(scanDocument = true)
        seed(p)
        val pages = listOf(image("Bonjour tout le monde", "french.jpg"), image("Hello from the pipeline", "english.jpg"))
        launch(p).use { s ->
            s.onActivity { it.runPages(pages, scanned = true) }
            val out = awaitRun(s, 300_000)
            val actual = out.filter { it in listOf("Page 1 of 2", "Bonjour tout le monde", "French (fr)", "Page 2 of 2", "Hello from the pipeline", "English (en)") }
            assertEquals(listOf("Page 1 of 2", "Bonjour tout le monde", "French (fr)", "Page 2 of 2", "Hello from the pipeline", "English (en)"), actual)
        }
    }

    @Test fun indraOcrUiAndModelsCatalogAreWired() {
        val p = pipeline("Indra", Step(Kind.INDRA_OCR, indraFormat = IndraFormat.MARKDOWN, indraTables = true))
        seed(p)
        launch(p).use {
            await("Indra step shown", Until.hasObject(By.text("1. Indra OCR (image)")), 10_000)
            assertTrue("Indra OCR should offer image input", device.hasObject(By.text("Choose image…")))
            assertNull(device.findObject(By.text("Test text")))
            assertNotNull(device.findObject(By.text("Markdown · tables")))
            device.findObject(By.text("1. Indra OCR (image)")).click()
            await("Indra editor shows tables toggle", Until.hasObject(By.text("Parse tables")), 10_000)
            assertNotNull(device.findObject(By.text("Output format:")))
            device.findObject(By.text("Cancel")).click()
        }
        ActivityScenario.launch(ModelsActivity::class.java).use { scenario ->
            await("Models screen loaded", Until.hasObject(By.textStartsWith("On this phone:")), 30_000)
            var allTexts = emptyList<String>()
            scenario.onActivity { allTexts = texts(it.window.decorView) }
            assertTrue("Models screen should list Indra OCR: $allTexts", allTexts.any { it.startsWith("Indra OCR") })
        }
    }

    /** Black text on white, saved as JPEG in the app's cache; file:// is fine in-process. */
    private fun image(text: String, filename: String = "test-image.jpg"): android.net.Uri {
        val b = android.graphics.Bitmap.createBitmap(1200, 400, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(b).apply {
            drawColor(android.graphics.Color.WHITE)
            drawText(text, 60f, 240f, android.graphics.Paint().apply { color = android.graphics.Color.BLACK; textSize = 85f; isAntiAlias = true })
        }
        val f = java.io.File(ctx.cacheDir, filename)
        f.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it) }
        return android.net.Uri.fromFile(f)
    }

    /** device.wait that, on timeout, fails with what was actually on screen (window hierarchy). */
    private fun await(what: String, condition: androidx.test.uiautomator.SearchCondition<Boolean>, timeoutMs: Long) {
        if (device.wait(condition, timeoutMs) == true) return
        val dump = java.io.ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }.toString()
        val texts = Regex("""(?:text|content-desc|package)="([^"]+)"""").findAll(dump).map { it.groupValues[1] }.distinct().joinToString(" | ")
        fail("$what: timed out after ${timeoutMs}ms. On screen: ${texts.take(3000)}")
    }

    // --- helpers shared with GenAiDeviceTest ---
    companion object {
        private val prefs get() = InstrumentationRegistry.getInstrumentation().targetContext.getSharedPreferences("pipelines", 0)
        fun pipeline(name: String, vararg steps: Step, test: String = "") = Pipeline(name.lowercase(), name, steps.toList(), test)
        // "allow": emulators often report a metered network, which would otherwise show the mobile-data dialog.
        fun seed(vararg p: Pipeline) = prefs.edit().clear().putString("pipelines", PipelinesJson.encode(p.toList())).putString("mobileData", "allow").commit()
        fun stored() = PipelinesJson.decode(prefs.getString("pipelines", null)).first()
        fun launch(p: Pipeline, text: String? = null, image: android.net.Uri? = null): ActivityScenario<PipelineActivity> = ActivityScenario.launch(
            Intent(InstrumentationRegistry.getInstrumentation().targetContext, PipelineActivity::class.java).putExtra("id", p.id).putExtra("text", text).putExtra("image", image))

        private fun texts(v: View): List<String> = when (v) {
            is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
            is TextView -> listOf(v.text.toString())
            else -> emptyList()
        }
        fun texts(s: ActivityScenario<PipelineActivity>): List<String> { var out = emptyList<String>(); s.onActivity { out = texts(it.window.decorView) }; return out }
        fun click(s: ActivityScenario<PipelineActivity>, label: String) = s.onActivity { a ->
            fun find(v: View): View? = if (v is TextView && v.text.toString() == label) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
            find(a.window.decorView)!!.performClick()
        }
        /** Waits for the chain to finish; returns every visible text. Fails on a "Failed:" result card. */
        fun awaitRun(s: ActivityScenario<PipelineActivity>, timeoutMs: Long): List<String> {
            val deadline = System.currentTimeMillis() + timeoutMs
            var t = emptyList<String>()
            while (System.currentTimeMillis() < deadline) {
                t = texts(s)
                t.firstOrNull { it.startsWith("Failed:") }?.let { fail(it) }
                if ("Share final output" in t) return t
                Thread.sleep(500)
            }
            fail("Timed out after ${timeoutMs}ms: $t"); error("unreachable")
        }
    }
}
