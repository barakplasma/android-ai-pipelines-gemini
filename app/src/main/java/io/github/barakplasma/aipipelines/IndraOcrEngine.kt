package io.github.barakplasma.aipipelines

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device Indra OCR inference engine backed by ONNX Runtime (`datalab-to/indra-ocr`, non-math bundle).
 *
 * Memory & reliability design:
 * - Only one [OrtSession] is loaded at a time and closed immediately after its stage.
 * - CPU arena allocation is disabled so dynamic-shape tensors release RAM immediately.
 * - Images are converted row-by-row into compact 1-byte/pixel grayscale arrays (75% less RAM than ARGB bitmaps).
 * - Line crops are width-sorted and micro-batched under a strict pixel budget.
 * - Non-critical stages (orientation, adaptive det pass, layout/order, neural TSR) degrade gracefully on OOM/error.
 */
object IndraOcrEngine {
    private const val ORIENT_SIZE = 768
    private const val ORIENT_MIN_PROB = 0.95f
    private const val PAD_Y = 0.2f
    private const val PAD_X = 0.3f
    private const val WIDTH_MULTIPLE = 8
    private const val MIN_BATCH_WIDTH = 32
    private const val MAX_CROP_WIDTH = 3072
    private const val MAX_BATCH_SIZE = 16
    private const val MAX_BATCH_PIXELS = 3_500_000
    private const val MAX_LINES_PER_PAGE = 1024
    private const val MAX_ORDER_LINES = 512
    private const val MAX_TSR_WORDS = 400
    private const val ROUTE_SURE = 0.95f
    private const val MIN_CONF = 0.5f

    private val inferenceMutex = Mutex()

    private class GrayImage(val width: Int, val height: Int, val data: ByteArray)

    private data class Meta(
        val detLongSide: Int,
        val recHeight: Int,
        val recWindow: Int,
        val recHwHeight: Int,
        val recHwWindow: Int,
        val hwRouteMin: Float,
        val recXScaleRtl: Float,
        val scriptGroups: List<String>,
        val vocabs: Map<String, IndraVocab>,
    )

    private data class Crop(
        val index: Int,
        val ink: FloatArray,
        val width: Int,
        val height: Int,
        val ix0: Float,
        val xFactor: Float,
    )

    private data class RecResult(
        val text: String,
        val conf: Float,
        val tokenChars: List<String>,
        val tokenXs: FloatArray,
    )

    suspend fun recognize(
        context: Context,
        bitmap: Bitmap,
        format: IndraFormat,
        parseTables: Boolean,
        onProgress: suspend (String) -> Unit = {},
    ): String = inferenceMutex.withLock {
        withContext(Dispatchers.Default) {
            require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0) {
                "The image couldn't be read."
            }
            val dir = IndraModels.modelDir(context)
            check(IndraModels.isInstalled(dir)) {
                "Indra OCR models are not installed."
            }

            val meta = try {
                loadMeta(File(dir, "meta.json"))
            } catch (e: Exception) {
                IndraModels.invalidate(context)
                throw IllegalStateException("Indra OCR metadata was corrupted and will be repaired on the next run.", e)
            }

            val env = OrtEnvironment.getEnvironment()
            suspend fun report(msg: String) {
                withContext(Dispatchers.Main) { onProgress(msg) }
            }

            try {
                // Convert bitmap row-by-row into compact 1-byte/pixel grayscale
                var gray = bitmapToGray(bitmap)
                coroutineContext.ensureActive()

                // Stage 1: Orientation
                report("Indra OCR: checking orientation…")
                val orientResult = runCatchingNonFatal { detectOrientation(env, dir, gray) }
                val orientationDegrees = orientResult?.first ?: 0
                if (orientResult != null && orientResult.second != 0) {
                    gray = rotateGray(gray, orientResult.second)
                }
                coroutineContext.ensureActive()

                // Stage 2: Line detection (+ adaptive high-res pass for small print)
                report("Indra OCR: detecting text lines…")
                val boxes = detectLines(env, dir, gray, meta.detLongSide)
                    .take(MAX_LINES_PER_PAGE)
                if (boxes.isEmpty()) error("No text found in the image")
                coroutineContext.ensureActive()

                // Stage 3: Script / handwriting routing + CTC recognition
                report("Indra OCR: recognizing ${boxes.size} lines…")
                val rawLines = recognizeLines(env, dir, gray, boxes, meta)
                val nonEmpty = rawLines.filter { it.text.isNotBlank() }
                if (nonEmpty.isEmpty()) error("No text found in the image")
                coroutineContext.ensureActive()

                // Split multi-column lines on wide gaps / gutters and tidy bullets & leaders
                val split = IndraLayoutPost.splitGutterLines(nonEmpty)
                val lines = IndraLayoutPost.tidyLines(split).ifEmpty { nonEmpty }
                val (nRtl, nLtr) = IndraRtl.countDirections(lines.map { it.text })
                val rtlPage = nRtl > nLtr
                coroutineContext.ensureActive()

                // Stage 4: Layout classification & reading order
                report("Indra OCR: ordering layout…")
                var blocks = runCatchingNonFatal {
                    if (lines.size <= MAX_ORDER_LINES) {
                        runOrder(env, dir, gray, lines, rtlPage)
                    } else null
                } ?: fallbackBlocks(lines, rtlPage)
                coroutineContext.ensureActive()

                // Stage 5: Optional table structure recognition
                if (parseTables && blocks.any { it.type == "Table" }) {
                    report("Indra OCR: parsing tables…")
                    blocks = blocks.map { block ->
                        coroutineContext.ensureActive()
                        if (block.type != "Table") block
                        else block.copy(table = parseTableBlock(env, dir, gray, block, rtlPage))
                    }
                }

                IndraLayoutPost.formatPage(
                    format = format,
                    orientationDegrees = orientationDegrees,
                    pageWidth = gray.width,
                    pageHeight = gray.height,
                    blocks = blocks,
                ).trim().ifEmpty { error("No text found in the image") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                throw IllegalStateException("Not enough memory to run Indra OCR on this image. Try a smaller image or disable table parsing.", e)
            } catch (e: OrtException) {
                if (e.message?.contains("protobuf", ignoreCase = true) == true ||
                    e.message?.contains("invalid", ignoreCase = true) == true
                ) {
                    IndraModels.invalidate(context)
                }
                throw IllegalStateException("Indra OCR inference error: ${e.message ?: "ONNX Runtime failed"}", e)
            }
        }
    }

    private inline fun <T> runCatchingNonFatal(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: OutOfMemoryError) {
        null
    } catch (_: Exception) {
        null
    }

    private fun loadMeta(file: File): Meta {
        val obj = JSONObject(file.readText(Charsets.UTF_8))
        val groupsArr = obj.optJSONArray("script_groups")
        val groups = if (groupsArr != null && groupsArr.length() > 0) {
            List(groupsArr.length()) { groupsArr.getString(it) }
        } else {
            listOf("base", "cjk", "rtl", "world")
        }
        val vocabs = LinkedHashMap<String, IndraVocab>()
        vocabs["base"] = IndraVocab.fromJson(obj.getString("vocab"))
        if (obj.has("vocab_cjk")) vocabs["cjk"] = IndraVocab.fromJson(obj.getString("vocab_cjk"))
        if (obj.has("vocab_rtl")) vocabs["rtl"] = IndraVocab.fromJson(obj.getString("vocab_rtl"))
        if (obj.has("vocab_world")) vocabs["world"] = IndraVocab.fromJson(obj.getString("vocab_world"))
        return Meta(
            detLongSide = obj.optInt("det_long_side", 1024),
            recHeight = obj.optInt("rec_height", 32),
            recWindow = obj.optInt("rec_window", 3),
            recHwHeight = obj.optInt("rec_hw_height", 48),
            recHwWindow = obj.optInt("rec_hw_window", 3),
            hwRouteMin = obj.optDouble("hw_route_min", 0.95).toFloat(),
            recXScaleRtl = obj.optDouble("rec_xscale_rtl", 1.5).toFloat(),
            scriptGroups = groups,
            vocabs = vocabs,
        )
    }

    private inline fun <T> withSession(env: OrtEnvironment, modelFile: File, block: (OrtSession) -> T): T {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        OrtSession.SessionOptions().use { opts ->
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            opts.setInterOpNumThreads(1)
            opts.setMemoryPatternOptimization(true)
            opts.setCPUArenaAllocator(false)
            // Enable ARM NEON XNNPACK acceleration when compiled into the runtime; fall back silently to CPU EP.
            runCatching { opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString())) }
            env.createSession(modelFile.absolutePath, opts).use { session ->
                return block(session)
            }
        }
    }

    /**
     * Runs [session] with a [OrtSession.RunOptions] handle wired to the calling coroutine's [Job]
     * so cancelling a pipeline aborts long native ONNX calls immediately.
     */
    private inline fun <T> runSession(
        session: OrtSession,
        inputs: Map<String, OnnxTensor>,
        job: Job?,
        block: (OrtSession.Result) -> T,
    ): T {
        val runOpts = OrtSession.RunOptions()
        var closed = false
        val lock = Any()
        val handle = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                synchronized(lock) {
                    if (!closed) runCatching { runOpts.setTerminate(true) }
                }
            }
        }
        try {
            if (job?.isCancelled == true) throw CancellationException()
            session.run(inputs, runOpts).use { res ->
                return block(res)
            }
        } finally {
            handle?.dispose()
            synchronized(lock) {
                closed = true
                runCatching { runOpts.close() }
            }
        }
    }

    /** Creates a zero-copy native-order direct float tensor (avoids doubling heap+native RAM). */
    private fun directFloatTensor(env: OrtEnvironment, data: FloatArray, shape: LongArray): OnnxTensor {
        val buf = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(data).rewind()
        return OnnxTensor.createTensor(env, buf, shape)
    }

    /** Creates a zero-copy native-order direct int64 tensor. */
    private fun directLongTensor(env: OrtEnvironment, data: LongArray, shape: LongArray): OnnxTensor {
        val buf = ByteBuffer.allocateDirect(data.size * 8).order(ByteOrder.nativeOrder()).asLongBuffer()
        buf.put(data).rewind()
        return OnnxTensor.createTensor(env, buf, shape)
    }

    // --- Stage 1: Orientation ---

    /** Returns `(reportedDegrees, cwQuarterTurnsToUndo)` where `cwQuarterTurnsToUndo` is in `0..3`. */
    private suspend fun detectOrientation(env: OrtEnvironment, dir: File, gray: GrayImage): Pair<Int, Int> {
        val longSide = max(gray.width, gray.height)
        val scale = ORIENT_SIZE.toFloat() / max(1, longSide)
        val nw = max(1, (gray.width * scale).roundToInt()).coerceAtMost(ORIENT_SIZE)
        val nh = max(1, (gray.height * scale).roundToInt()).coerceAtMost(ORIENT_SIZE)
        val resized = resizeGray(gray, nw, nh)

        val buf = ByteBuffer.allocateDirect(ORIENT_SIZE * ORIENT_SIZE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (y in 0 until nh) {
            val srcOff = y * nw
            val dstOff = y * ORIENT_SIZE
            for (x in 0 until nw) {
                val g = resized[srcOff + x].toInt() and 0xFF
                buf.put(dstOff + x, (255 - g) / 255f)
            }
        }
        buf.rewind()

        val job = coroutineContext[Job]
        val probs = withSession(env, File(dir, "orient.onnx")) { session ->
            val inName = session.inputNames.first()
            OnnxTensor.createTensor(env, buf, longArrayOf(1L, 1L, ORIENT_SIZE.toLong(), ORIENT_SIZE.toLong())).use { t ->
                runSession(session, mapOf(inName to t), job) { res ->
                    readFloatTensor(res[0] as OnnxTensor).first
                }
            }
        }
        if (probs.isEmpty()) return 0 to 0

        // Check whether outputs are already probabilities or raw logits
        val sum = probs.sum()
        val p = if (probs.all { it in 0f..1f } && sum in 0.9f..1.1f) probs else softmax(probs)
        var best = 0
        for (i in 1 until p.size) if (p[i] > p[best]) best = i
        if (best == 0 || p[best] <= ORIENT_MIN_PROB) return 0 to 0
        return when (best) {
            1 -> 90 to 1   // page rotated 90 CCW -> rotate 90 CW to upright
            2 -> 180 to 2
            3 -> 270 to 3
            4 -> 270 to 3  // VERTICAL class -> rotate 90 CCW (= 270 CW)
            else -> 0 to 0
        }
    }

    // --- Stage 2: Detection ---

    private suspend fun detectLines(
        env: OrtEnvironment,
        dir: File,
        gray: GrayImage,
        baseLongSide: Int,
    ): List<IndraBox> {
        return withSession(env, File(dir, "det.onnx")) { session ->
            val first = runDetOnce(env, session, gray, baseLongSide)
            if (first.isEmpty()) return@withSession first
            val scale1 = baseLongSide.toFloat() / max(1, max(gray.width, gray.height))
            val medHIn = first.map { it.height * scale1 }.sorted()[first.size / 2]
            if (medHIn >= IndraDetPost.ADAPTIVE_MIN_H) return@withSession first

            val targetSide = min(
                IndraDetPost.ADAPTIVE_MAX_SIDE,
                (baseLongSide * IndraDetPost.ADAPTIVE_TARGET_H / max(1f, medHIn)).roundToInt(),
            )
            if (targetSide <= baseLongSide) return@withSession first

            try {
                val refined = runDetOnce(env, session, gray, targetSide)
                if (refined.isNotEmpty()) refined else first
            } catch (_: OutOfMemoryError) {
                first
            }
        }
    }

    private suspend fun runDetOnce(
        env: OrtEnvironment,
        session: OrtSession,
        gray: GrayImage,
        longSide: Int,
    ): List<IndraBox> {
        val scale = longSide.toFloat() / max(1, max(gray.width, gray.height))
        val nw = max(1, (gray.width * scale).roundToInt())
        val nh = max(1, (gray.height * scale).roundToInt())
        val mult = IndraDetPost.INPUT_MULTIPLE
        val pw = ((nw + mult - 1) / mult) * mult
        val ph = ((nh + mult - 1) / mult) * mult
        val resized = resizeGray(gray, nw, nh)

        val buf = ByteBuffer.allocateDirect(ph * pw * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (y in 0 until nh) {
            val srcOff = y * nw
            val dstOff = y * pw
            for (x in 0 until nw) {
                val g = resized[srcOff + x].toInt() and 0xFF
                buf.put(dstOff + x, (255 - g) / 255f)
            }
        }
        buf.rewind()

        val inName = session.inputNames.first()
        val job = coroutineContext[Job]
        val (out, shape) = OnnxTensor.createTensor(env, buf, longArrayOf(1L, 1L, ph.toLong(), pw.toLong())).use { t ->
            runSession(session, mapOf(inName to t), job) { res ->
                readFloatTensor(res[0] as OnnxTensor)
            }
        }
        if (shape.size < 4) return emptyList()
        val channels = shape[1].toInt()
        val oh = shape[2].toInt()
        val ow = shape[3].toInt()
        return IndraDetPost.decodeBoxes(out, channels, oh, ow, scale, gray.width, gray.height)
    }

    // --- Stage 3: Routing & Recognition ---

    private suspend fun recognizeLines(
        env: OrtEnvironment,
        dir: File,
        gray: GrayImage,
        boxes: List<IndraBox>,
        meta: Meta,
    ): List<IndraLine> {
        val n = boxes.size
        val allIndices = (0 until n).toList()

        // 3a. Script routing (lazy per-batch cropping keeps RAM bounded regardless of line count)
        val groupIdx = IntArray(n) { 0 }
        val groupProb = FloatArray(n) { 1f }
        runCatchingNonFatal {
            withSession(env, File(dir, "script.onnx")) { session ->
                for (idxBatch in widthIndexBatches(boxes, allIndices, meta.recHeight, window = 1, xScale = 1f)) {
                    coroutineContext.ensureActive()
                    val batch = idxBatch.map { idx -> cropLine(gray, boxes[idx], idx, meta.recHeight, window = 1, xScale = 1f) }
                    val (arr, widths, wm) = padBatch(batch)
                    val (out, shape) = runWidthModel(env, session, arr, widths, batch.size, meta.recHeight, wm)
                    val numGroups = if (shape.size >= 2) shape[1].toInt() else meta.scriptGroups.size
                    for (b in batch.indices) {
                        val off = b * numGroups
                        if (off + numGroups > out.size) continue
                        var best = 0
                        for (g in 1 until numGroups) if (out[off + g] > out[off + best]) best = g
                        val p = if (out[off + best] in 0f..1f && (0 until numGroups).sumOf { out[off + it].toDouble() } in 0.9..1.1) {
                            out[off + best]
                        } else {
                            IndraVocab.peakProb(out, off, numGroups, best)
                        }
                        val idx = batch[b].index
                        groupIdx[idx] = best
                        groupProb[idx] = p
                    }
                }
            }
        }

        // Collect indices routed to base vs specialized script groups
        val baseIndices = LinkedHashSet<Int>()
        val groupIndices = LinkedHashMap<String, MutableList<Int>>()
        for (i in 0 until n) {
            val gName = meta.scriptGroups.getOrElse(groupIdx[i]) { "base" }
            if (gName == "base" || !meta.vocabs.containsKey(gName)) {
                baseIndices.add(i)
            } else {
                groupIndices.getOrPut(gName) { mutableListOf() }.add(i)
                if (groupProb[i] <= ROUTE_SURE) baseIndices.add(i) // uncertain route: also compare with base
            }
        }

        // 3b. Handwriting routing (for base lines)
        val hwIndices = ArrayList<Int>()
        val printedBaseIndices = ArrayList<Int>()
        if (baseIndices.isNotEmpty()) {
            val hwProb = FloatArray(n) { 0f }
            val baseList = baseIndices.toList()
            runCatchingNonFatal {
                withSession(env, File(dir, "hw.onnx")) { session ->
                    for (idxBatch in widthIndexBatches(boxes, baseList, meta.recHeight, window = 1, xScale = 1f)) {
                        coroutineContext.ensureActive()
                        val batch = idxBatch.map { idx -> cropLine(gray, boxes[idx], idx, meta.recHeight, window = 1, xScale = 1f) }
                        val (arr, widths, wm) = padBatch(batch)
                        val (out, _) = runWidthModel(env, session, arr, widths, batch.size, meta.recHeight, wm)
                        for (b in batch.indices) {
                            if (b < out.size) {
                                val raw = out[b]
                                hwProb[batch[b].index] = if (raw in 0f..1f) raw else IndraOrderPost.sigmoid(raw)
                            }
                        }
                    }
                }
            }
            for (idx in baseIndices) {
                if (hwProb[idx] >= meta.hwRouteMin) hwIndices.add(idx) else printedBaseIndices.add(idx)
            }
        }

        // 3c. Run each needed recognizer sequentially (one session and one micro-batch in RAM at a time)
        val bestResults = arrayOfNulls<RecResult>(n)
        fun updateBest(idx: Int, cand: RecResult) {
            val prev = bestResults[idx]
            if (prev == null || cand.conf > prev.conf) bestResults[idx] = cand
        }

        if (printedBaseIndices.isNotEmpty()) {
            val vocab = meta.vocabs.getValue("base")
            runRecognizer(env, File(dir, "rec.onnx"), gray, boxes, printedBaseIndices, meta.recHeight, meta.recWindow, 1f, vocab, flipRtl = false)
                .forEach { (idx, r) -> updateBest(idx, r) }
        }

        if (hwIndices.isNotEmpty()) {
            val vocab = meta.vocabs.getValue("base")
            runRecognizer(env, File(dir, "rec_hw.onnx"), gray, boxes, hwIndices, meta.recHwHeight, meta.recHwWindow, 1f, vocab, flipRtl = false)
                .forEach { (idx, r) -> updateBest(idx, r) }
        }

        for ((gName, idxs) in groupIndices) {
            if (idxs.isEmpty()) continue
            val vocab = meta.vocabs[gName] ?: continue
            val modelFile = File(dir, "rec_$gName.onnx")
            if (!modelFile.isFile) continue
            val xScale = if (gName == "rtl") meta.recXScaleRtl else 1f
            runRecognizer(env, modelFile, gray, boxes, idxs, meta.recHeight, window = 1, xScale = xScale, vocab = vocab, flipRtl = true)
                .forEach { (idx, r) -> updateBest(idx, r) }
        }

        val lines = ArrayList<IndraLine>(n)
        for (i in 0 until n) {
            val r = bestResults[i] ?: continue
            val text = if (r.conf >= MIN_CONF) r.text.trim() else ""
            if (text.isNotEmpty()) {
                lines.add(IndraLine(boxes[i], text, r.conf, r.tokenChars, r.tokenXs))
            }
        }
        return lines
    }

    private suspend fun runRecognizer(
        env: OrtEnvironment,
        modelFile: File,
        gray: GrayImage,
        boxes: List<IndraBox>,
        indices: List<Int>,
        baseHeight: Int,
        window: Int,
        xScale: Float,
        vocab: IndraVocab,
        flipRtl: Boolean,
    ): Map<Int, RecResult> {
        val outMap = HashMap<Int, RecResult>(indices.size)
        val job = coroutineContext[Job]
        withSession(env, modelFile) { session ->
            val outNames = session.outputNames.toList()
            for (idxBatch in widthIndexBatches(boxes, indices, baseHeight, window, xScale)) {
                coroutineContext.ensureActive()
                val batch = idxBatch.map { idx -> cropLine(gray, boxes[idx], idx, baseHeight, window, xScale) }
                val (arr, widths, wm) = padBatch(batch)
                val bSize = batch.size
                val h = batch[0].height
                val inputs = buildWidthInputs(env, session, arr, widths, bSize, h, wm)
                try {
                    runSession(session, inputs, job) { res ->
                        val byName = HashMap<String, OnnxTensor>()
                        for (name in outNames) {
                            res.get(name).ifPresent { v ->
                                if (v is OnnxTensor) byName[name] = v
                            }
                        }
                        val idsTensor = byName["ids"] ?: (res[0] as OnnxTensor)
                        val (idsAll, idsShape) = readIntTensor(idsTensor)
                        val lengthsTensor = byName["lengths"] ?: if (res.size() >= 3 && byName["conf"] != null) res[2] as OnnxTensor else res[1] as OnnxTensor
                        val (lengthsAll, _) = readIntTensor(lengthsTensor)
                        val confTensor = byName["conf"]
                        val logitsTensor = byName["logits"] ?: if (confTensor == null && res.size() >= 3) res[2] as OnnxTensor else null

                        val timeSteps = if (idsShape.size >= 2) idsShape[1].toInt() else (idsAll.size / max(1, bSize))
                        val confsAll = confTensor?.let { readFloatTensor(it).first }
                        val logitsPair = logitsTensor?.let { readFloatTensor(it) }
                        val numClasses = logitsPair?.second?.lastOrNull()?.toInt() ?: 0

                        for (b in 0 until bSize) {
                            val crop = batch[b]
                            val rowOff = b * timeSteps
                            if (rowOff + timeSteps > idsAll.size) continue
                            val len = lengthsAll.getOrElse(b) { timeSteps }.coerceIn(0, timeSteps)
                            val idsRow = idsAll.copyOfRange(rowOff, rowOff + len)

                            val confRow = when {
                                confsAll != null && rowOff + len <= confsAll.size ->
                                    confsAll.copyOfRange(rowOff, rowOff + len)
                                logitsPair != null && numClasses > 0 -> {
                                    val logits = logitsPair.first
                                    FloatArray(len) { t ->
                                        val off = (b * timeSteps + t) * numClasses
                                        IndraVocab.peakProb(logits, off, numClasses, idsRow[t])
                                    }
                                }
                                else -> null
                            }

                            val stride = wm.toFloat() / max(1, timeSteps)
                            val dec = vocab.ctcDecode(idsRow, confRow, len, stride, crop.ix0, crop.xFactor)
                            val finalText = if (flipRtl && IndraRtl.hasRtl(dec.text)) {
                                IndraRtl.flip(dec.text)
                            } else {
                                dec.text
                            }
                            outMap[crop.index] = RecResult(finalText, dec.conf, dec.tokenChars, dec.tokenXs)
                        }
                    }
                } finally {
                    inputs.values.forEach { it.close() }
                }
            }
        }
        return outMap
    }

    // --- Stage 4: Layout & Reading Order ---

    private suspend fun runOrder(
        env: OrtEnvironment,
        dir: File,
        gray: GrayImage,
        lines: List<IndraLine>,
        rtlPage: Boolean,
    ): List<IndraBlock> {
        val n = lines.size
        val feats = IndraOrderPost.lineFeatures(lines, gray.width, gray.height, rtlPage)
        val job = coroutineContext[Job]

        return withSession(env, File(dir, "order.onnx")) { session ->
            val inputNames = session.inputNames
            val inputs = LinkedHashMap<String, OnnxTensor>()
            try {
                val featName = inputNames.firstOrNull { it == "feats" } ?: inputNames.first()
                inputs[featName] = directFloatTensor(env, feats, longArrayOf(1L, n.toLong(), 16L))
                if ("mask" in inputNames) {
                    inputs["mask"] = OnnxTensor.createTensor(env, arrayOf(BooleanArray(n) { true }))
                }
                if ("thumbs" in inputNames) {
                    val thumbs = buildLineThumbs(gray, lines)
                    inputs["thumbs"] = directFloatTensor(env, thumbs, longArrayOf(1L, n.toLong(), 1L, 16L, 64L))
                }
                if ("has_img" in inputNames) {
                    inputs["has_img"] = directFloatTensor(env, FloatArray(n) { 1f }, longArrayOf(1L, n.toLong()))
                }

                runSession(session, inputs, job) { res ->
                    if (res.size() < 3) return@runSession fallbackBlocks(lines, rtlPage)
                    val orderLogits = readFloatTensor(res[0] as OnnxTensor).first
                    val clsLogits = readFloatTensor(res[1] as OnnxTensor).first
                    val sameLogits = readFloatTensor(res[2] as OnnxTensor).first
                    IndraOrderPost.decodeBlocks(lines, orderLogits, clsLogits, sameLogits, rtlPage)
                }
            } finally {
                inputs.values.forEach { it.close() }
            }
        }
    }

    private fun fallbackBlocks(lines: List<IndraLine>, rtlPage: Boolean): List<IndraBlock> {
        val ordered = IndraOrderPost.orderTopDown(lines.indices.toList(), lines, rtlPage).map { lines[it] }
        return listOf(IndraBlock("Text", IndraOrderPost.unionBox(ordered.map { it.box }), ordered))
    }

    /** Builds `[N, 1, 16, 64]` grayscale ink thumbnails with 25% vertical/horizontal context padding. */
    private fun buildLineThumbs(gray: GrayImage, lines: List<IndraLine>): FloatArray {
        val tw = 64
        val th = 16
        val out = FloatArray(lines.size * th * tw)
        for (i in lines.indices) {
            val b = lines[i].box
            val pad = 0.25f * max(1f, b.height)
            val x0 = b.x0 - pad
            val y0 = b.y0 - pad
            val cw = max(1f, b.width + 2f * pad)
            val ch = max(1f, b.height + 2f * pad)
            val off = i * th * tw
            for (ty in 0 until th) {
                val sy = y0 + (ty + 0.5f) * ch / th
                for (tx in 0 until tw) {
                    val sx = x0 + (tx + 0.5f) * cw / tw
                    val g = sampleBilinear(gray, sx, sy, 255f)
                    out[off + ty * tw + tx] = (255f - g) / 255f
                }
            }
        }
        return out
    }

    // --- Stage 5: Table Structure Recognition ---

    private suspend fun parseTableBlock(
        env: OrtEnvironment,
        dir: File,
        gray: GrayImage,
        block: IndraBlock,
        rtlPage: Boolean,
    ): IndraTable? {
        val words = IndraTablePost.wordsOf(block.lines)
        if (words.size < 2) return null
        if (words.size > MAX_TSR_WORDS) return IndraTablePost.geometricTable(words, rtlPage)

        val job = coroutineContext[Job]
        val neural = runCatchingNonFatal {
            val n = words.size
            val tableBox = IndraOrderPost.unionBox(words.map { it.box })
            val base33 = IndraTablePost.wordFeatures(words, tableBox, gray.data, gray.width, gray.height)
            val boxes4 = IndraTablePost.normBoxes(words, tableBox)

            val relFile = File(dir, "tsr_rel.onnx")
            val splitFile = File(dir, "tsr_split.onnx")
            val refineFile = File(dir, "tsr_refine.onnx")

            // Run tsr_split BEFORE opening tsr_rel so only one ONNX session is resident in RAM at a time.
            val split8 = if (splitFile.isFile) {
                runCatchingNonFatal { runTsrSplit(env, splitFile, gray, words, tableBox, job) }
            } else null

            val (pairLogits, initialTagLogits, finalFeats, featDim) = withSession(env, relFile) { relSession ->
                val featInfo = relSession.inputInfo["feat"] ?: relSession.inputInfo.values.first()
                val tensorInfo = featInfo.info as? ai.onnxruntime.TensorInfo
                val expectedDim = tensorInfo?.shape?.lastOrNull()?.toInt()?.takeIf { it > 0 } ?: 33
                val featData: FloatArray
                val actualDim: Int
                if (expectedDim > 33 && split8 != null) {
                    featData = IndraTablePost.concatFeatures(base33, split8, n)
                    actualDim = 41
                } else {
                    featData = base33
                    actualDim = 33
                }

                val inputs = LinkedHashMap<String, OnnxTensor>()
                try {
                    val featName = if ("feat" in relSession.inputNames) "feat" else relSession.inputNames.first()
                    inputs[featName] = directFloatTensor(env, featData, longArrayOf(1L, n.toLong(), actualDim.toLong()))
                    if ("box" in relSession.inputNames) {
                        inputs["box"] = directFloatTensor(env, boxes4, longArrayOf(1L, n.toLong(), 4L))
                    }
                    if ("wid" in relSession.inputNames) {
                        val nVocab = relSession.metadata.customMetadata["n_vocab"]?.toIntOrNull() ?: 4096
                        val wids = IndraTablePost.wordIds(words, nVocab)
                        inputs["wid"] = directLongTensor(env, wids, longArrayOf(1L, n.toLong()))
                    }
                    runSession(relSession, inputs, job) { res ->
                        val pair = readFloatTensor(res[0] as OnnxTensor).first
                        val tags = readFloatTensor(res[1] as OnnxTensor).first
                        Quad(pair, tags, featData, actualDim)
                    }
                } finally {
                    inputs.values.forEach { it.close() }
                }
            }

            // Optional tsr_refine pass to sharpen header/outside tags
            val refinedTags = if (refineFile.isFile) {
                runCatchingNonFatal {
                    withSession(env, refineFile) { refSession ->
                        val tfeat = IndraTablePost.refineTextFeatures(words)
                        val inputs = LinkedHashMap<String, OnnxTensor>()
                        try {
                            if ("pair" in refSession.inputNames) inputs["pair"] = directFloatTensor(env, pairLogits, longArrayOf(1L, 3L, n.toLong(), n.toLong()))
                            if ("tag" in refSession.inputNames) inputs["tag"] = directFloatTensor(env, initialTagLogits, longArrayOf(1L, n.toLong(), 2L))
                            if ("box" in refSession.inputNames) inputs["box"] = directFloatTensor(env, boxes4, longArrayOf(1L, n.toLong(), 4L))
                            if ("feat" in refSession.inputNames) inputs["feat"] = directFloatTensor(env, finalFeats, longArrayOf(1L, n.toLong(), featDim.toLong()))
                            if ("tfeat" in refSession.inputNames) inputs["tfeat"] = directFloatTensor(env, tfeat, longArrayOf(1L, n.toLong(), 13L))
                            runSession(refSession, inputs, job) { res ->
                                readFloatTensor(res[0] as OnnxTensor).first
                            }
                        } finally {
                            inputs.values.forEach { it.close() }
                        }
                    }
                } ?: initialTagLogits
            } else {
                initialTagLogits
            }

            IndraTablePost.decodeTable(words, pairLogits, refinedTags, rtlPage)
        }

        return neural ?: IndraTablePost.geometricTable(words, rtlPage)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun runTsrSplit(
        env: OrtEnvironment,
        splitFile: File,
        gray: GrayImage,
        words: List<IndraWord>,
        tableBox: IndraBox,
        job: Job?,
    ): FloatArray {
        val medH = words.map { it.box.height }.sorted().let { it[it.size / 2] }.coerceAtLeast(1f)
        val margin = 1.5f * medH
        val cx0 = floor(tableBox.x0 - margin).toInt().coerceIn(0, max(0, gray.width - 1))
        val cy0 = floor(tableBox.y0 - margin).toInt().coerceIn(0, max(0, gray.height - 1))
        val cx1 = ceil(tableBox.x1 + margin).toInt().coerceIn(cx0 + 1, gray.width)
        val cy1 = ceil(tableBox.y1 + margin).toInt().coerceIn(cy0 + 1, gray.height)
        val cw = cx1 - cx0
        val ch = cy1 - cy0

        val rawScale = 12f / medH
        val maxScale = 1024f / max(1, max(cw, ch))
        val scale = min(rawScale, maxScale).coerceIn(0.1f, 4f)
        val nw = max(1, (cw * scale).roundToInt())
        val nh = max(1, (ch * scale).roundToInt())
        val pw = ((nw + 31) / 32) * 32
        val ph = ((nh + 31) / 32) * 32

        val cropBytes = ByteArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(gray.data, (cy0 + y) * gray.width + cx0, cropBytes, y * cw, cw)
        }
        val resized = resizeGray(GrayImage(cw, ch, cropBytes), nw, nh)
        val buf = ByteBuffer.allocateDirect(ph * pw * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (y in 0 until nh) {
            val sOff = y * nw
            val dOff = y * pw
            for (x in 0 until nw) {
                buf.put(dOff + x, (255 - (resized[sOff + x].toInt() and 0xFF)) / 255f)
            }
        }
        buf.rewind()

        val (out, shape) = withSession(env, splitFile) { session ->
            val inName = session.inputNames.first()
            OnnxTensor.createTensor(env, buf, longArrayOf(1L, 1L, ph.toLong(), pw.toLong())).use { t ->
                runSession(session, mapOf(inName to t), job) { res ->
                    readFloatTensor(res[0] as OnnxTensor)
                }
            }
        }
        if (shape.size < 4 || shape[1] < 3L) return FloatArray(words.size * 8)
        val vh = shape[2].toInt()
        val vw = shape[3].toInt()
        for (i in out.indices) out[i] = IndraOrderPost.sigmoid(out[i])
        return IndraTablePost.splitFeatures(words, out, vh, vw, cx0.toFloat(), cy0.toFloat(), scale, stride = 2)
    }

    // --- Line cropping, dark-line inversion, and width-grouped micro-batching ---

    private fun isDarkLine(gray: GrayImage, box: IndraBox): Boolean {
        val x0 = floor(box.x0).toInt().coerceIn(0, max(0, gray.width - 1))
        val y0 = floor(box.y0).toInt().coerceIn(0, max(0, gray.height - 1))
        val x1 = ceil(box.x1).toInt().coerceIn(x0 + 1, gray.width)
        val y1 = ceil(box.y1).toInt().coerceIn(y0 + 1, gray.height)
        val hist = IntArray(256)
        var total = 0
        for (y in y0 until y1) {
            val row = y * gray.width
            for (x in x0 until x1) {
                hist[gray.data[row + x].toInt() and 0xFF]++
                total++
            }
        }
        if (total == 0) return false
        fun pct(p: Float): Int {
            val target = (total * p).toInt().coerceIn(0, total - 1)
            var acc = 0
            for (v in 0..255) {
                acc += hist[v]
                if (acc > target) return v
            }
            return 255
        }
        val lo = pct(0.02f)
        val med = pct(0.50f)
        val hi = pct(0.98f)
        return (hi - med) > 2 * (med - lo) + 8
    }

    private fun cropLine(
        gray: GrayImage,
        box: IndraBox,
        index: Int,
        baseHeight: Int,
        window: Int,
        xScale: Float,
    ): Crop {
        val dark = isDarkLine(gray, box)
        val padBg = if (dark) 0f else 255f
        val lh = max(1f, box.height)
        val padYRatio = if (window <= 1) PAD_Y else (window * (1f + 2f * PAD_Y) - 1f) / 2f
        val outH = baseHeight * max(1, window)

        val ix0 = box.x0 - PAD_X * lh
        val ix1 = box.x1 + PAD_X * lh
        val iy0 = box.y0 - padYRatio * lh
        val iy1 = box.y1 + padYRatio * lh

        val cw = max(1f, ix1 - ix0)
        val ch = max(1f, iy1 - iy0)
        val rawW = (cw * (outH / ch) * xScale).roundToInt().coerceIn(1, MAX_CROP_WIDTH)

        val ink = FloatArray(outH * rawW)
        val invScaleX = cw / rawW
        val invScaleY = ch / outH

        for (y in 0 until outH) {
            val sy = iy0 + (y + 0.5f) * invScaleY
            val rowOff = y * rawW
            for (x in 0 until rawW) {
                val sx = ix0 + (x + 0.5f) * invScaleX
                val g = sampleBilinear(gray, sx, sy, padBg)
                ink[rowOff + x] = if (dark) g / 255f else (255f - g) / 255f
            }
        }
        val xFactor = cw / max(1, rawW)
        return Crop(index, ink, rawW, outH, ix0, xFactor)
    }

    /** Computes estimated resized crop width for width-grouped micro-batching without allocating pixel arrays. */
    private fun estimateCropWidth(box: IndraBox, baseHeight: Int, window: Int, xScale: Float): Int {
        val lh = max(1f, box.height)
        val padYRatio = if (window <= 1) PAD_Y else (window * (1f + 2f * PAD_Y) - 1f) / 2f
        val outH = baseHeight * max(1, window)
        val cw = max(1f, box.width + 2f * PAD_X * lh)
        val ch = max(1f, box.height + 2f * padYRatio * lh)
        return (cw * (outH / ch) * xScale).roundToInt().coerceIn(1, MAX_CROP_WIDTH)
    }

    /** Groups line indices sorted by estimated crop width under strict batch count and peak pixel RAM caps. */
    private fun widthIndexBatches(
        boxes: List<IndraBox>,
        indices: List<Int>,
        baseHeight: Int,
        window: Int,
        xScale: Float,
    ): List<List<Int>> {
        if (indices.isEmpty()) return emptyList()
        val outH = baseHeight * max(1, window)
        val sorted = indices.map { it to estimateCropWidth(boxes[it], baseHeight, window, xScale) }
            .sortedBy { it.second }
        val batches = ArrayList<List<Int>>()
        var start = 0
        while (start < sorted.size) {
            var end = start + 1
            val minW = sorted[start].second
            while (end < sorted.size && end - start < MAX_BATCH_SIZE) {
                val maxW = sorted[end].second
                val padW = max(MIN_BATCH_WIDTH, ((maxW + WIDTH_MULTIPLE - 1) / WIDTH_MULTIPLE) * WIDTH_MULTIPLE)
                val count = end - start + 1
                if (count.toLong() * outH * padW > MAX_BATCH_PIXELS) break
                if (maxW > minW * 2 && count >= 4) break
                end++
            }
            batches.add(sorted.subList(start, end).map { it.first })
            start = end
        }
        return batches
    }

    private fun padBatch(batch: List<Crop>): Triple<FloatArray, LongArray, Int> {
        val bSize = batch.size
        val h = batch[0].height
        val maxW = batch.maxOf { it.width }
        val wm = max(MIN_BATCH_WIDTH, ((maxW + WIDTH_MULTIPLE - 1) / WIDTH_MULTIPLE) * WIDTH_MULTIPLE)
        val arr = FloatArray(bSize * h * wm)
        val widths = LongArray(bSize)
        for (b in 0 until bSize) {
            val c = batch[b]
            widths[b] = c.width.toLong()
            val dstBase = b * h * wm
            for (y in 0 until h) {
                System.arraycopy(c.ink, y * c.width, arr, dstBase + y * wm, c.width)
            }
        }
        return Triple(arr, widths, wm)
    }

    private fun buildWidthInputs(
        env: OrtEnvironment,
        session: OrtSession,
        arr: FloatArray,
        widths: LongArray,
        bSize: Int,
        h: Int,
        wm: Int,
    ): Map<String, OnnxTensor> {
        val map = LinkedHashMap<String, OnnxTensor>(2)
        val inNames = session.inputNames
        val xName = if ("x" in inNames) "x" else inNames.first()
        map[xName] = directFloatTensor(env, arr, longArrayOf(bSize.toLong(), 1L, h.toLong(), wm.toLong()))
        if ("widths" in inNames) {
            map["widths"] = directLongTensor(env, widths, longArrayOf(bSize.toLong()))
        }
        return map
    }

    private suspend fun runWidthModel(
        env: OrtEnvironment,
        session: OrtSession,
        arr: FloatArray,
        widths: LongArray,
        bSize: Int,
        h: Int,
        wm: Int,
    ): Pair<FloatArray, LongArray> {
        val inputs = buildWidthInputs(env, session, arr, widths, bSize, h, wm)
        val job = coroutineContext[Job]
        try {
            return runSession(session, inputs, job) { res ->
                readFloatTensor(res[0] as OnnxTensor)
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    // --- Fast low-RAM image primitives ---

    /** Converts a Bitmap to compact 1-byte/pixel grayscale row-by-row (avoids allocating full-image ARGB IntArray). */
    private fun bitmapToGray(bitmap: Bitmap): GrayImage {
        val w = bitmap.width
        val h = bitmap.height
        val rowBuf = IntArray(w)
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            bitmap.getPixels(rowBuf, 0, w, 0, y, w, 1)
            val dst = y * w
            for (x in 0 until w) {
                val px = rowBuf[x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                // ITU-R BT.601 integer approximation: (77*R + 150*G + 29*B) >> 8
                out[dst + x] = ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
            }
        }
        return GrayImage(w, h, out)
    }

    /** Rotates a compact grayscale image clockwise by `cwQuarterTurns * 90°`. */
    private fun rotateGray(src: GrayImage, cwQuarterTurns: Int): GrayImage {
        val turns = ((cwQuarterTurns % 4) + 4) % 4
        if (turns == 0) return src
        val w = src.width
        val h = src.height
        val s = src.data
        return when (turns) {
            1 -> {
                val dst = ByteArray(w * h)
                for (y in 0 until h) {
                    val sRow = y * w
                    val dx = h - 1 - y
                    for (x in 0 until w) dst[x * h + dx] = s[sRow + x]
                }
                GrayImage(h, w, dst)
            }
            2 -> {
                val dst = ByteArray(w * h)
                val last = w * h - 1
                for (i in 0 until w * h) dst[last - i] = s[i]
                GrayImage(w, h, dst)
            }
            else -> {
                val dst = ByteArray(w * h)
                for (y in 0 until h) {
                    val sRow = y * w
                    for (x in 0 until w) dst[(w - 1 - x) * h + y] = s[sRow + x]
                }
                GrayImage(h, w, dst)
            }
        }
    }

    /** Bilinear grayscale resizer (handles both up- and down-sampling cleanly without allocating Bitmaps). */
    private fun resizeGray(src: GrayImage, dstW: Int, dstH: Int): ByteArray {
        val sw = src.width
        val sh = src.height
        if (sw == dstW && sh == dstH) return src.data.copyOf()
        val out = ByteArray(dstW * dstH)
        val scaleX = sw.toFloat() / dstW
        val scaleY = sh.toFloat() / dstH

        // Precompute horizontal indices and weights
        val x0s = IntArray(dstW)
        val x1s = IntArray(dstW)
        val wxs = FloatArray(dstW)
        for (x in 0 until dstW) {
            val sx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (sw - 1).toFloat())
            val ix = sx.toInt()
            x0s[x] = ix
            x1s[x] = min(ix + 1, sw - 1)
            wxs[x] = sx - ix
        }

        val s = src.data
        for (y in 0 until dstH) {
            val sy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = sy.toInt()
            val y1 = min(y0 + 1, sh - 1)
            val wy = sy - y0
            val wy0 = 1f - wy
            val row0 = y0 * sw
            val row1 = y1 * sw
            val dstRow = y * dstW
            for (x in 0 until dstW) {
                val x0 = x0s[x]
                val x1 = x1s[x]
                val wx = wxs[x]
                val v00 = s[row0 + x0].toInt() and 0xFF
                val v01 = s[row0 + x1].toInt() and 0xFF
                val v10 = s[row1 + x0].toInt() and 0xFF
                val v11 = s[row1 + x1].toInt() and 0xFF
                val top = v00 + (v01 - v00) * wx
                val bot = v10 + (v11 - v10) * wx
                out[dstRow + x] = (top * wy0 + bot * wy).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    private fun sampleBilinear(img: GrayImage, x: Float, y: Float, pad: Float): Float {
        val w = img.width
        val h = img.height
        val sx = x - 0.5f
        val sy = y - 0.5f
        val x0 = floor(sx).toInt()
        val y0 = floor(sy).toInt()
        val fx = sx - x0
        val fy = sy - y0

        fun px(px: Int, py: Int): Float =
            if (px in 0 until w && py in 0 until h) (img.data[py * w + px].toInt() and 0xFF).toFloat() else pad

        val v00 = px(x0, y0)
        val v01 = px(x0 + 1, y0)
        val v10 = px(x0, y0 + 1)
        val v11 = px(x0 + 1, y0 + 1)
        val top = v00 + (v01 - v00) * fx
        val bot = v10 + (v11 - v10) * fx
        return top + (bot - top) * fy
    }

    // --- Fast zero-copy direct-buffer ONNX tensor readers ---

    private fun readFloatTensor(tensor: OnnxTensor): Pair<FloatArray, LongArray> {
        val info = tensor.info
        val shape = info.shape
        val fb = tensor.floatBuffer
        if (fb != null) {
            val out = if (fb.hasArray() && fb.arrayOffset() == 0 && fb.remaining() == fb.array().size) {
                fb.array()
            } else {
                FloatArray(fb.remaining()).also { fb.get(it) }
            }
            return out to shape
        }
        return when (info.type) {
            OnnxJavaType.DOUBLE -> {
                val buf = tensor.doubleBuffer
                val n = buf.remaining()
                FloatArray(n) { buf.get().toFloat() } to shape
            }
            OnnxJavaType.INT64 -> {
                val buf = tensor.longBuffer
                val n = buf.remaining()
                FloatArray(n) { buf.get().toFloat() } to shape
            }
            OnnxJavaType.INT32 -> {
                val buf = tensor.intBuffer
                val n = buf.remaining()
                FloatArray(n) { buf.get().toFloat() } to shape
            }
            else -> FloatArray(0) to shape
        }
    }

    private fun readIntTensor(tensor: OnnxTensor): Pair<IntArray, LongArray> {
        val info = tensor.info
        val shape = info.shape
        return when (info.type) {
            OnnxJavaType.INT64 -> {
                val buf = tensor.longBuffer
                val n = buf.remaining()
                IntArray(n) { buf.get().toInt() } to shape
            }
            OnnxJavaType.INT32 -> {
                val buf = tensor.intBuffer
                val out = if (buf.hasArray() && buf.arrayOffset() == 0 && buf.remaining() == buf.array().size) {
                    buf.array()
                } else {
                    IntArray(buf.remaining()).also { buf.get(it) }
                }
                out to shape
            }
            else -> {
                val (floats, _) = readFloatTensor(tensor)
                IntArray(floats.size) { floats[it].roundToInt() } to shape
            }
        }
    }

    private fun softmax(logits: FloatArray): FloatArray {
        val out = FloatArray(logits.size)
        var maxV = Float.NEGATIVE_INFINITY
        for (v in logits) if (v.isFinite() && v > maxV) maxV = v
        if (!maxV.isFinite()) return out
        var sum = 0.0
        for (i in logits.indices) {
            val e = if (logits[i].isFinite()) exp((logits[i] - maxV).toDouble()) else 0.0
            out[i] = e.toFloat()
            sum += e
        }
        if (sum > 0.0) {
            val inv = (1.0 / sum).toFloat()
            for (i in out.indices) out[i] *= inv
        }
        return out
    }
}
