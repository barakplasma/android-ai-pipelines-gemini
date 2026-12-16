package io.github.barakplasma.aipipelines

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class IndraOcrTest {
    @Test fun manifestExcludesMathModelsAndVerifiesSha256() {
        val names = IndraModels.MANIFEST.map { it.name }
        assertEquals(14, names.size)
        assertTrue(names.none { it.startsWith("math") })
        assertTrue(IndraModels.TOTAL_BYTES > 40_000_000L)
        assertEquals(43, IndraModels.APPROX_MB)
        assertTrue(IndraModels.urlFor("det.onnx").contains(IndraModels.REVISION))

        val tmpDir = Files.createTempDirectory("indra-test").toFile()
        try {
            val sample = File(tmpDir, "sample.bin").apply { writeBytes("indra-ocr".toByteArray()) }
            val hash = IndraModels.sha256Hex(sample)
            val good = IndraModels.Artifact("sample.bin", sample.length(), hash)
            val badHash = IndraModels.Artifact("sample.bin", sample.length(), "0".repeat(64))
            val badSize = IndraModels.Artifact("sample.bin", sample.length() + 1, hash)
            assertTrue(IndraModels.verifyFile(sample, good))
            assertFalse(IndraModels.verifyFile(sample, badHash))
            assertFalse(IndraModels.verifyFile(sample, badSize))
            assertFalse(IndraModels.isInstalled(tmpDir))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test fun vocabCtcDecodeAndPeakProbHandleDuplicatesBlanksAndNans() {
        val vocab = IndraVocab.fromJson("""{"blank":0,"chars":["H","i","!"]}""")
        val ids = intArrayOf(0, 1, 1, 0, 2, 2, 3, 0)
        val confs = floatArrayOf(0.9f, 0.8f, 0.7f, 0.9f, 0.9f, 0.6f, 1.0f, 0.9f)
        val dec = vocab.ctcDecode(ids, confs, ids.size, stride = 4f, ix0 = 10f, xFactor = 1f)
        assertEquals("Hi!", dec.text)
        assertEquals(3, dec.tokenXs.size)
        assertEquals(0.9f, dec.conf, 1e-4f)

        // Peak probability handles finite & NaN inputs safely
        val p = IndraVocab.peakProb(floatArrayOf(0f, 2f, 0f), 0, 3, 1)
        assertTrue(p > 0.7f && p < 0.8f)
        assertEquals(0f, IndraVocab.peakProb(floatArrayOf(Float.NaN, 1f), 0, 2, 0), 1e-6f)
    }

    @Test fun rtlFlipReordersHebrewAndPreservesEmbeddedNumbers() {
        assertFalse(IndraRtl.hasRtl("Hello 123"))
        assertTrue(IndraRtl.hasRtl("שלום"))
        // Visual CTC output of "שלום 2026" is "2026 םולש" (left-to-right visual order)
        val flipped = IndraRtl.flip("2026 םולש", baseRtl = true)
        assertEquals("שלום 2026", flipped)
        // Visual order of "שלום (12)" is "(12) םולש" on screen; flipping restores logical order & mirrors brackets
        assertEquals("שלום (12)", IndraRtl.flip("(12) םולש", baseRtl = true))
    }

    @Test fun detPostDecodesConnectedComponentsAndIgnoresNans() {
        val h = 10
        val w = 20
        val hw = h * w
        val out = FloatArray(3 * hw) { -5f }
        // Draw a horizontal 1x5 core component at row 4, cols 5..9
        for (c in 5..9) {
            val idx = 4 * w + c
            out[idx] = 2.0f            // core logit > 0
            out[hw + idx] = 4.0f       // top dist
            out[2 * hw + idx] = 4.0f   // bottom dist
        }
        // Inject a NaN pixel to verify resilience
        out[0] = Float.NaN
        val boxes = IndraDetPost.decodeBoxes(out, 3, h, w, scale = 0.5f, pageW = 200, pageH = 100)
        assertEquals(1, boxes.size)
        val b = boxes.single()
        assertTrue(b.x0 < b.x1 && b.y0 < b.y1)
        assertTrue(b.y0 in 8f..12f)
        assertTrue(b.y1 in 24f..28f)
    }

    @Test fun orderPostClustersAndSortsFastEvenForLargePages() {
        // 4 lines: (0,1) form block A, (2,3) form block B, with B ordered before A
        val n = 4
        val same = FloatArray(n * n) { -3f }
        same[0 * n + 1] = 4f; same[1 * n + 0] = 4f
        same[2 * n + 3] = 4f; same[3 * n + 2] = 4f

        val clusters = IndraOrderPost.cluster(same, n, threshold = 0f)
        assertEquals(2, clusters.size)
        assertEquals(setOf(setOf(0, 1), setOf(2, 3)), clusters.map { it.toSet() }.toSet())

        val orderLogits = FloatArray(n * n)
        // Prefer 2,3 before 0,1
        for (i in listOf(2, 3)) for (j in listOf(0, 1)) {
            orderLogits[i * n + j] = 3f
            orderLogits[j * n + i] = -3f
        }
        val lines = listOf(
            IndraLine(IndraBox(10f, 50f, 100f, 65f), "Body 1", 0.95f),
            IndraLine(IndraBox(10f, 70f, 100f, 85f), "Body 2", 0.95f),
            IndraLine(IndraBox(10f, 10f, 100f, 25f), "Title 1", 0.98f),
            IndraLine(IndraBox(10f, 30f, 100f, 45f), "Title 2", 0.98f),
        )
        val cls = FloatArray(n * IndraOrderPost.BLOCK_CLASSES.size) { -1f }
        cls[2 * 10 + 1] = 5f; cls[3 * 10 + 1] = 5f // Section-Header
        cls[0 * 10 + 0] = 5f; cls[1 * 10 + 0] = 5f // Text

        val blocks = IndraOrderPost.decodeBlocks(lines, orderLogits, cls, same, rtlPage = false)
        assertEquals(2, blocks.size)
        assertEquals("Section-Header", blocks[0].type)
        assertEquals("Text", blocks[1].type)

        // Verify O(n^2) clustering stays fast on 160 items
        val bigN = 160
        val bigSame = FloatArray(bigN * bigN) { idx ->
            val r = idx / bigN
            val c = idx % bigN
            if (r / 4 == c / 4) 3f else -3f
        }
        val bigClusters = IndraOrderPost.cluster(bigSame, bigN)
        assertEquals(40, bigClusters.size)
    }

    @Test fun tablePostDecodesAndFormatsMarkdownPlainTextAndJson() {
        val words = listOf(
            IndraWord("Item", IndraBox(0f, 0f, 40f, 12f), 0, 0),
            IndraWord("Price", IndraBox(80f, 0f, 120f, 12f), 0, 1),
            IndraWord("Apple", IndraBox(0f, 20f, 45f, 32f), 1, 0),
            IndraWord("$2", IndraBox(80f, 20f, 100f, 32f), 1, 1),
        )
        val n = words.size
        val pair = FloatArray(3 * n * n) { -3f }
        // same_cell diagonal
        for (i in 0 until n) pair[0 * n * n + i * n + i] = 4f
        // same_row: (0,1) and (2,3)
        pair[1 * n * n + 0 * n + 1] = 4f; pair[1 * n * n + 1 * n + 0] = 4f
        pair[1 * n * n + 2 * n + 3] = 4f; pair[1 * n * n + 3 * n + 2] = 4f
        // same_col: (0,2) and (1,3)
        pair[2 * n * n + 0 * n + 2] = 4f; pair[2 * n * n + 2 * n + 0] = 4f
        pair[2 * n * n + 1 * n + 3] = 4f; pair[2 * n * n + 3 * n + 1] = 4f
        // header tags: row 0 is header
        val tags = floatArrayOf(3f, -3f, 3f, -3f, -3f, -3f, -3f, -3f)

        val table = IndraTablePost.decodeTable(words, pair, tags)
        assertNotNull(table)
        assertEquals(2, table!!.numRows)
        assertEquals(2, table.numCols)
        assertEquals(1, table.headerRows)

        val mdTable = IndraTablePost.formatMarkdown(table)
        assertEquals("| Item | Price |\n| --- | --- |\n| Apple | $2 |", mdTable)
        assertEquals("Item\tPrice\nApple\t$2", IndraTablePost.formatPlainText(table))

        val blocks = listOf(
            IndraBlock("Section-Header", IndraBox(0f, 0f, 120f, 15f), listOf(IndraLine(IndraBox(0f, 0f, 120f, 15f), "Receipt", 0.99f))),
            IndraBlock("Table", IndraBox(0f, 20f, 120f, 60f), emptyList(), table),
        )

        val md = IndraLayoutPost.formatPage(IndraFormat.MARKDOWN, 0, 200, 100, blocks)
        assertTrue(md.startsWith("## Receipt\n\n| Item | Price |"))

        val txt = IndraLayoutPost.formatPage(IndraFormat.PLAIN_TEXT, 0, 200, 100, blocks)
        assertEquals("Receipt\n\nItem\tPrice\nApple\t$2", txt)

        val json = JSONObject(IndraLayoutPost.formatPage(IndraFormat.JSON, 90, 200, 100, blocks))
        assertEquals(90, json.getInt("orientationDegrees"))
        assertEquals(2, json.getJSONArray("blocks").length())
        val tblJson = json.getJSONArray("blocks").getJSONObject(1).getJSONObject("table")
        assertEquals(2, tblJson.getInt("rows"))
        assertEquals(2, tblJson.getInt("cols"))
        assertEquals(4, tblJson.getJSONArray("cells").length())
    }
}
