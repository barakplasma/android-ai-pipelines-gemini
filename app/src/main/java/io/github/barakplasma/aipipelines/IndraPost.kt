package io.github.barakplasma.aipipelines

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Selectable output format for the Indra OCR pipeline step. */
enum class IndraFormat(val label: String) {
    MARKDOWN("Markdown"),
    PLAIN_TEXT("Plain text"),
    JSON("JSON");

    companion object {
        fun of(name: String?): IndraFormat = entries.firstOrNull { it.name == name } ?: MARKDOWN
    }
}

/** Axis-aligned bounding box in page pixel coordinates. */
data class IndraBox(val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
    val width: Float get() = max(0f, x1 - x0)
    val height: Float get() = max(0f, y1 - y0)
    val xc: Float get() = 0.5f * (x0 + x1)
    val yc: Float get() = 0.5f * (y0 + y1)
}

/** One recognized text line with per-token horizontal positions for gutter & word splitting. */
data class IndraLine(
    val box: IndraBox,
    val text: String,
    val conf: Float,
    val tokenChars: List<String> = emptyList(),
    val tokenXs: FloatArray = FloatArray(0),
)

/** One word extracted from a line inside a Table block. */
data class IndraWord(
    val text: String,
    val box: IndraBox,
    val lineIndex: Int,
    val wordIndex: Int,
)

/** One structured cell in a decoded table. */
data class IndraCell(
    val row: Int,
    val col: Int,
    val rowSpan: Int,
    val colSpan: Int,
    val isHeader: Boolean,
    val text: String,
)

/** Decoded table grid. */
data class IndraTable(
    val numRows: Int,
    val numCols: Int,
    val headerRows: Int,
    val cells: List<IndraCell>,
)

/** One ordered semantic block on a page. */
data class IndraBlock(
    val type: String,
    val box: IndraBox,
    val lines: List<IndraLine>,
    val table: IndraTable? = null,
)

/** CTC character vocabulary loaded from `meta.json`. */
class IndraVocab(val chars: List<String>, val blankId: Int = 0) {
    fun charFor(id: Int): String? {
        if (id == blankId) return null
        val idx = if (blankId == 0) id - 1 else if (id < blankId) id else id - 1
        return chars.getOrNull(idx)
    }

    data class Decoded(
        val text: String,
        val conf: Float,
        val tokenChars: List<String>,
        val tokenXs: FloatArray,
    )

    /**
     * Collapses raw CTC argmax IDs into text, mean token confidence, and per-token page x-coordinates.
     */
    fun ctcDecode(
        ids: IntArray,
        confs: FloatArray?,
        length: Int,
        stride: Float,
        ix0: Float,
        xFactor: Float,
    ): Decoded {
        val lim = min(length, ids.size)
        val tokens = ArrayList<String>(lim)
        val xs = ArrayList<Float>(lim)
        var confSum = 0f
        var confCount = 0
        var prev = -1
        for (t in 0 until lim) {
            val id = ids[t]
            if (id != blankId && id != prev) {
                val ch = charFor(id)
                if (ch != null) {
                    tokens.add(ch)
                    xs.add(ix0 + (t + 0.5f) * stride * xFactor)
                    if (confs != null && t < confs.size) {
                        confSum += confs[t]
                        confCount++
                    }
                }
            }
            prev = id
        }
        val raw = tokens.joinToString("")
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val meanConf = if (confCount > 0) confSum / confCount else 1f
        return Decoded(normalized, meanConf, tokens, xs.toFloatArray())
    }

    companion object {
        fun fromJson(vocabJson: String): IndraVocab {
            val obj = JSONObject(vocabJson)
            val blank = obj.optInt("blank", 0)
            val arr = obj.getJSONArray("chars")
            val list = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) list.add(arr.getString(i))
            return IndraVocab(list, blank)
        }

        /** Computes softmax peak probability for [chosenId] at timestep offset [offset]. */
        fun peakProb(logits: FloatArray, offset: Int, numClasses: Int, chosenId: Int): Float {
            if (numClasses <= 0 || chosenId !in 0 until numClasses || offset < 0 || offset + numClasses > logits.size) return 0f
            var maxV = Float.NEGATIVE_INFINITY
            for (c in 0 until numClasses) {
                val v = logits[offset + c]
                if (v.isFinite() && v > maxV) maxV = v
            }
            if (!maxV.isFinite()) return 0f
            val chosen = logits[offset + chosenId]
            if (!chosen.isFinite()) return 0f
            var sum = 0.0
            for (c in 0 until numClasses) {
                val v = logits[offset + c]
                if (v.isFinite()) sum += exp((v - maxV).toDouble())
            }
            if (sum <= 0.0) return 0f
            return (exp((chosen - maxV).toDouble()) / sum).toFloat().coerceIn(0f, 1f)
        }
    }
}

/** Visual-to-logical reordering for RTL scripts (Arabic, Hebrew, Syriac, Thaana, etc.). */
object IndraRtl {
    private val MIRROR = mapOf(
        '(' to ')', ')' to '(',
        '[' to ']', ']' to '[',
        '{' to '}', '}' to '{',
        '<' to '>', '>' to '<',
        '«' to '»', '»' to '«',
        '‹' to '›', '›' to '‹',
    )

    fun isRtlChar(cp: Int): Boolean {
        val dir = Character.getDirectionality(cp)
        return dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
            dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    }

    fun isLtrChar(cp: Int): Boolean =
        Character.getDirectionality(cp) == Character.DIRECTIONALITY_LEFT_TO_RIGHT

    fun hasRtl(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isRtlChar(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    fun countDirections(texts: Iterable<String>): Pair<Int, Int> {
        var rtl = 0
        var ltr = 0
        for (t in texts) {
            var i = 0
            while (i < t.length) {
                val cp = t.codePointAt(i)
                if (isRtlChar(cp)) rtl++ else if (isLtrChar(cp)) ltr++
                i += Character.charCount(cp)
            }
        }
        return rtl to ltr
    }

    private fun isCombining(cp: Int): Boolean {
        val t = Character.getType(cp)
        return t == Character.NON_SPACING_MARK.toInt() ||
            t == Character.COMBINING_SPACING_MARK.toInt() ||
            t == Character.ENCLOSING_MARK.toInt()
    }

    /** Reverses grapheme clusters (keeping combining marks attached after their base char) and mirrors brackets. */
    private fun reverseClusters(s: String, mirrorBrackets: Boolean): String {
        val clusters = ArrayList<String>()
        var i = 0
        while (i < s.length) {
            val start = i
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            while (i < s.length) {
                val nextCp = s.codePointAt(i)
                if (!isCombining(nextCp)) break
                i += Character.charCount(nextCp)
            }
            var cluster = s.substring(start, i)
            if (mirrorBrackets && cluster.length == 1) {
                MIRROR[cluster[0]]?.let { cluster = it.toString() }
            }
            clusters.add(cluster)
        }
        return clusters.asReversed().joinToString("")
    }

    private enum class RunType { RTL, LTR, NEUTRAL }

    private fun charType(cp: Int): RunType = when {
        isRtlChar(cp) -> RunType.RTL
        isLtrChar(cp) -> RunType.LTR
        Character.isDigit(cp) -> RunType.LTR
        else -> RunType.NEUTRAL
    }

    /**
     * Converts CTC visual-order text containing RTL characters into logical reading order.
     * Preserves internal LTR order for embedded numbers and Latin words.
     */
    fun flip(text: String, baseRtl: Boolean? = null): String {
        if (text.isEmpty() || !hasRtl(text)) return text
        val (nRtl, nLtr) = countDirections(listOf(text))
        val isBaseRtl = baseRtl ?: (nRtl >= nLtr)

        // Split into typed runs, attaching combining marks to the preceding run.
        val runs = ArrayList<Pair<RunType, StringBuilder>>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charStr = String(Character.toChars(cp))
            val type = if (isCombining(cp) && runs.isNotEmpty()) runs.last().first else charType(cp)
            if (runs.isNotEmpty() && runs.last().first == type) {
                runs.last().second.append(charStr)
            } else {
                runs.add(type to StringBuilder(charStr))
            }
            i += Character.charCount(cp)
        }

        // Resolve single-character numeric separators (.,:/-) sandwiched between LTR/digit runs as LTR.
        for (idx in 1 until runs.lastIndex) {
            val (t, sb) = runs[idx]
            if (t == RunType.NEUTRAL && sb.length == 1 && sb[0] in ".,:/-+" &&
                runs[idx - 1].first == RunType.LTR && runs[idx + 1].first == RunType.LTR
            ) {
                runs[idx] = RunType.LTR to sb
            }
        }
        // Merge adjacent runs of identical resolved type.
        val merged = ArrayList<Pair<RunType, String>>()
        for ((t, sb) in runs) {
            if (merged.isNotEmpty() && merged.last().first == t) {
                merged[merged.lastIndex] = t to (merged.last().second + sb.toString())
            } else {
                merged.add(t to sb.toString())
            }
        }

        return if (isBaseRtl) {
            // Visual order is left-to-right; logical RTL order reverses the sequence of runs,
            // reverses RTL & neutral runs internally (mirroring brackets), and keeps LTR/number runs intact.
            merged.asReversed().joinToString("") { (t, s) ->
                when (t) {
                    RunType.RTL, RunType.NEUTRAL -> reverseClusters(s, mirrorBrackets = true)
                    RunType.LTR -> s
                }
            }
        } else {
            // LTR base line with embedded RTL spans: keep run order LTR, reverse only RTL runs.
            merged.joinToString("") { (t, s) ->
                when (t) {
                    RunType.RTL -> reverseClusters(s, mirrorBrackets = true)
                    RunType.LTR, RunType.NEUTRAL -> s
                }
            }
        }
    }
}

/** Connected-component line box decoder for `det.onnx`. */
object IndraDetPost {
    const val OUT_STRIDE = 2
    const val INPUT_MULTIPLE = 32
    const val ADAPTIVE_MIN_H = 9.0f
    const val ADAPTIVE_TARGET_H = 12.0f
    const val ADAPTIVE_MAX_SIDE = 2048

    /**
     * Decodes `[C, h, w]` detection logits (`C >= 3`: core logit, top dist, bottom dist) into
     * page-coordinate [IndraBox]es.
     */
    fun decodeBoxes(
        out: FloatArray,
        channels: Int,
        h: Int,
        w: Int,
        scale: Float,
        pageW: Int,
        pageH: Int,
        minArea: Int = 2,
        stride: Int = OUT_STRIDE,
    ): List<IndraBox> {
        if (channels < 3 || h <= 0 || w <= 0 || scale <= 0f) return emptyList()
        val hw = h * w
        if (out.size < 3 * hw) return emptyList()

        val visited = BooleanArray(hw)
        val queue = IntArray(hw)
        val boxes = ArrayList<IndraBox>()

        fun isCore(idx: Int): Boolean {
            val v = out[idx]
            return v.isFinite() && v > 0f
        }

        for (start in 0 until hw) {
            if (visited[start] || !isCore(start)) continue
            var head = 0
            var tail = 0
            visited[start] = true
            queue[tail++] = start

            var minX = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var y0Sum = 0.0
            var y1Sum = 0.0
            var validY = 0

            while (head < tail) {
                val idx = queue[head++]
                val r = idx / w
                val c = idx - r * w
                if (c < minX) minX = c
                if (c > maxX) maxX = c

                val ys = (r + 0.5) * stride
                val topD = out[hw + idx]
                val botD = out[2 * hw + idx]
                if (topD.isFinite() && botD.isFinite()) {
                    y0Sum += ys - topD
                    y1Sum += ys + botD
                    validY++
                }

                if (r > 0) {
                    val up = idx - w
                    if (!visited[up] && isCore(up)) { visited[up] = true; queue[tail++] = up }
                }
                if (r + 1 < h) {
                    val dn = idx + w
                    if (!visited[dn] && isCore(dn)) { visited[dn] = true; queue[tail++] = dn }
                }
                if (c > 0) {
                    val lf = idx - 1
                    if (!visited[lf] && isCore(lf)) { visited[lf] = true; queue[tail++] = lf }
                }
                if (c + 1 < w) {
                    val rt = idx + 1
                    if (!visited[rt] && isCore(rt)) { visited[rt] = true; queue[tail++] = rt }
                }
            }

            if (tail < minArea || validY == 0) continue
            val y0In = (y0Sum / validY).toFloat()
            val y1In = (y1Sum / validY).toFloat()
            val lh = max(1f, y1In - y0In)
            val ex = min(0.15f * lh, 0.5f * lh)
            val x0In = minX * stride - ex
            val x1In = (maxX + 1) * stride + ex

            val x0 = (x0In / scale).coerceIn(0f, pageW.toFloat())
            val y0 = (y0In / scale).coerceIn(0f, pageH.toFloat())
            val x1 = (x1In / scale).coerceIn(0f, pageW.toFloat())
            val y1 = (y1In / scale).coerceIn(0f, pageH.toFloat())
            if (x1 - x0 >= 1f && y1 - y0 >= 1f) {
                boxes.add(IndraBox(x0, y0, x1, y1))
            }
        }
        return boxes
    }
}

/** Reading order, block classification, and clustering post-processing for `order.onnx`. */
object IndraOrderPost {
    val BLOCK_CLASSES = listOf(
        "Text",
        "Section-Header",
        "Page-Header",
        "Page-Footer",
        "List-Group",
        "Table",
        "Caption",
        "Footnote",
        "Table-Of-Contents",
        "Form",
    )

    val GRID_LABELS = setOf("Table", "Form", "Table-Of-Contents")

    private val LIST_MARKER_RE = Regex("""^(\s*([•‣▪▫◦●○–—\-*]|\(?\d+[.)]|\(?[a-zA-Z][.)])\s+)""")

    /** Builds the `[N, 16]` float32 feature tensor expected by `order.onnx`. */
    fun lineFeatures(
        lines: List<IndraLine>,
        pageW: Int,
        pageH: Int,
        rtlPage: Boolean,
    ): FloatArray {
        val n = lines.size
        val out = FloatArray(n * 16)
        if (n == 0) return out
        val pw = max(1f, pageW.toFloat())
        val ph = max(1f, pageH.toFloat())
        val heights = lines.map { it.box.height }.sorted()
        val medH = max(1f, heights[heights.size / 2])

        for (i in 0 until n) {
            val line = lines[i]
            val b = line.box
            val x0 = if (rtlPage) pw - b.x1 else b.x0
            val x1 = if (rtlPage) pw - b.x0 else b.x1
            val w = max(1f, x1 - x0)
            val h = max(1f, b.height)
            val base = i * 16

            // 10 geometric features
            out[base + 0] = x0 / pw
            out[base + 1] = b.y0 / ph
            out[base + 2] = x1 / pw
            out[base + 3] = b.y1 / ph
            out[base + 4] = 0.5f * (x0 + x1) / pw
            out[base + 5] = b.yc / ph
            out[base + 6] = w / pw
            out[base + 7] = h / ph
            out[base + 8] = ln(1.0 + (w / h).toDouble()).toFloat()
            out[base + 9] = (h / medH).coerceAtMost(6f)

            // 6 text features
            val t = line.text.trim()
            val len = t.length
            var upper = 0
            var digit = 0
            var punct = 0
            for (ch in t) {
                when {
                    ch.isUpperCase() -> upper++
                    ch.isDigit() -> digit++
                    !ch.isLetterOrDigit() && !ch.isWhitespace() -> punct++
                }
            }
            val denom = max(1, len).toFloat()
            out[base + 10] = min(len / 80f, 1f)
            out[base + 11] = upper / denom
            out[base + 12] = digit / denom
            out[base + 13] = punct / denom
            out[base + 14] = if (t.isNotEmpty() && t.last() in ".!?。！？…") 1f else 0f
            out[base + 15] = if (LIST_MARKER_RE.containsMatchIn(t)) 1f else 0f
        }
        return out
    }

    /**
     * Exact average-linkage agglomerative clustering in O(n^2) time using Lance-Williams
     * incremental mean updates and per-cluster best-neighbor tracking.
     */
    fun cluster(sameLogits: FloatArray, n: Int, threshold: Float = 0f): List<List<Int>> {
        if (n <= 0) return emptyList()
        if (n == 1) return listOf(listOf(0))
        if (sameLogits.size < n * n) return (0 until n).map { listOf(it) }

        val sim = FloatArray(n * n)
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val a = sameLogits[i * n + j]
                val b = sameLogits[j * n + i]
                val v = if (a.isFinite() && b.isFinite()) 0.5f * (a + b) else Float.NEGATIVE_INFINITY
                sim[i * n + j] = v
                sim[j * n + i] = v
            }
        }

        val active = BooleanArray(n) { true }
        val sizes = IntArray(n) { 1 }
        val members = Array(n) { mutableListOf(it) }
        val bestNbr = IntArray(n) { -1 }
        val bestVal = FloatArray(n) { Float.NEGATIVE_INFINITY }

        fun recomputeBest(u: Int) {
            var bn = -1
            var bv = Float.NEGATIVE_INFINITY
            val row = u * n
            for (v in 0 until n) {
                if (v != u && active[v]) {
                    val s = sim[row + v]
                    if (s > bv) { bv = s; bn = v }
                }
            }
            bestNbr[u] = bn
            bestVal[u] = bv
        }

        for (i in 0 until n) recomputeBest(i)

        var activeCount = n
        while (activeCount > 1) {
            var bestA = -1
            var bestB = -1
            var bestScore = Float.NEGATIVE_INFINITY
            for (i in 0 until n) {
                if (active[i] && bestVal[i] > bestScore) {
                    bestScore = bestVal[i]
                    bestA = i
                    bestB = bestNbr[i]
                }
            }
            if (bestA < 0 || bestB < 0 || bestScore <= threshold) break

            val sa = sizes[bestA]
            val sb = sizes[bestB]
            val newSize = sa + sb
            val invSize = 1f / newSize
            active[bestB] = false
            sizes[bestA] = newSize
            members[bestA].addAll(members[bestB])
            members[bestB].clear()
            activeCount--

            val rowA = bestA * n
            val rowB = bestB * n
            for (c in 0 until n) {
                if (!active[c] || c == bestA) continue
                val merged = (sa * sim[rowA + c] + sb * sim[rowB + c]) * invSize
                sim[rowA + c] = merged
                sim[c * n + bestA] = merged
                if (bestNbr[c] == bestA || bestNbr[c] == bestB) {
                    recomputeBest(c)
                } else if (merged > bestVal[c]) {
                    bestVal[c] = merged
                    bestNbr[c] = bestA
                }
            }
            recomputeBest(bestA)
        }

        val out = ArrayList<List<Int>>(activeCount)
        for (i in 0 until n) if (active[i]) out.add(members[i])
        return out
    }

    /**
     * Decodes a linear reading order over [indices] from a pairwise preference logit matrix
     * (`logits[i * n + j]` > `logits[j * n + i]` prefers `i` before `j`) using Borda init + insertion sweep.
     */
    fun decodeOrder(logits: FloatArray, n: Int, indices: List<Int> = (0 until n).toList()): List<Int> {
        val m = indices.size
        if (m <= 1) return indices
        if (logits.size < n * n) return indices

        // Flat anti-symmetric preference matrix p[a * m + b] in [-0.5, 0.5]
        val pref = FloatArray(m * m)
        val borda = FloatArray(m)
        for (a in 0 until m) {
            val ia = indices[a]
            val rowA = a * m
            for (b in a + 1 until m) {
                val ib = indices[b]
                val la = logits[ia * n + ib]
                val lb = logits[ib * n + ia]
                val d = if (la.isFinite() && lb.isFinite()) la - lb else 0f
                val p = sigmoid(d) - 0.5f
                pref[rowA + b] = p
                pref[b * m + a] = -p
                borda[a] += p
                borda[b] -= p
            }
        }

        val order = IntArray(m) { it }.sortedByDescending { borda[it] }.toMutableList()

        // Insertion-sweep local search to maximize pairwise agreement
        for (pass in 0 until 6) {
            var moved = false
            for (pos in 0 until m) {
                val item = order.removeAt(pos)
                var bestIdx = pos
                var bestGain = Float.NEGATIVE_INFINITY
                val itemRow = item * m
                var score = 0f
                for (t in 0 until order.size) score += pref[itemRow + order[t]]
                if (score > bestGain) { bestGain = score; bestIdx = 0 }
                for (k in 0 until order.size) {
                    val other = order[k]
                    score += pref[other * m + item] - pref[itemRow + other]
                    if (score > bestGain + 1e-6f) {
                        bestGain = score
                        bestIdx = k + 1
                    }
                }
                order.add(bestIdx, item)
                if (bestIdx != pos) moved = true
            }
            if (!moved) break
        }

        return order.map { indices[it] }
    }

    /** Orders line indices within a block top-to-bottom (with same-baseline tiebreak). */
    fun orderTopDown(indices: List<Int>, lines: List<IndraLine>, rtlPage: Boolean): List<Int> {
        if (indices.size <= 1) return indices
        val medH = lines.map { it.box.height }.sorted().let { it[it.size / 2] }.coerceAtLeast(1f)
        val tol = 0.5f * medH
        return indices.sortedWith { a, b ->
            val ba = lines[a].box
            val bb = lines[b].box
            if (abs(ba.yc - bb.yc) <= tol) {
                if (rtlPage) bb.xc.compareTo(ba.xc) else ba.xc.compareTo(bb.xc)
            } else {
                ba.yc.compareTo(bb.yc)
            }
        }
    }

    /** Recursive XY-cut ordering for multi-line blocks. */
    fun orderXyCut(indices: List<Int>, lines: List<IndraLine>, rtlPage: Boolean): List<Int> {
        if (indices.size <= 2) return orderTopDown(indices, lines, rtlPage)
        // Try horizontal cut first (bands separated vertically)
        val byY = indices.sortedBy { lines[it].box.y0 }
        var maxYEnd = lines[byY[0]].box.y1
        val hBands = ArrayList<MutableList<Int>>()
        hBands.add(mutableListOf(byY[0]))
        for (k in 1 until byY.size) {
            val idx = byY[k]
            val b = lines[idx].box
            if (b.y0 >= maxYEnd - 0.15f * min(b.height, lines[byY[k - 1]].box.height)) {
                hBands.add(mutableListOf(idx))
                maxYEnd = b.y1
            } else {
                hBands.last().add(idx)
                maxYEnd = max(maxYEnd, b.y1)
            }
        }
        if (hBands.size > 1) {
            return hBands.flatMap { orderXyCut(it, lines, rtlPage) }
        }
        // Try vertical cut (columns separated horizontally)
        val byX = indices.sortedBy { lines[it].box.x0 }
        var maxXEnd = lines[byX[0]].box.x1
        val vBands = ArrayList<MutableList<Int>>()
        vBands.add(mutableListOf(byX[0]))
        for (k in 1 until byX.size) {
            val idx = byX[k]
            val b = lines[idx].box
            if (b.x0 >= maxXEnd) {
                vBands.add(mutableListOf(idx))
                maxXEnd = b.x1
            } else {
                vBands.last().add(idx)
                maxXEnd = max(maxXEnd, b.x1)
            }
        }
        if (vBands.size > 1) {
            val orderedBands = if (rtlPage) vBands.asReversed() else vBands
            return orderedBands.flatMap { orderXyCut(it, lines, rtlPage) }
        }
        return orderTopDown(indices, lines, rtlPage)
    }

    /** Decodes layout blocks, their semantic labels, and reading order from `order.onnx` outputs. */
    fun decodeBlocks(
        lines: List<IndraLine>,
        orderLogits: FloatArray,
        clsLogits: FloatArray,
        sameLogits: FloatArray,
        rtlPage: Boolean,
    ): List<IndraBlock> {
        val n = lines.size
        if (n == 0) return emptyList()
        val numClasses = BLOCK_CLASSES.size
        val rawClusters = cluster(sameLogits, n, threshold = 0f)
        val m = rawClusters.size

        // Compute block-level pairwise order logits by averaging member pairwise logits
        val blockOrderLogits = FloatArray(m * m)
        for (a in 0 until m) {
            val ga = rawClusters[a]
            for (b in 0 until m) {
                if (a == b) continue
                val gb = rawClusters[b]
                var sum = 0f
                for (i in ga) {
                    val row = i * n
                    for (j in gb) sum += orderLogits[row + j]
                }
                blockOrderLogits[a * m + b] = sum / (ga.size * gb.size)
            }
        }
        val orderedClusterIds = decodeOrder(blockOrderLogits, m)

        return orderedClusterIds.map { cid ->
            val members = rawClusters[cid]
            // Vote class by summing class logits across lines in the block
            val classScores = FloatArray(numClasses)
            for (i in members) {
                val off = i * numClasses
                if (off + numClasses <= clsLogits.size) {
                    for (c in 0 until numClasses) classScores[c] += clsLogits[off + c]
                }
            }
            var bestClass = 0
            for (c in 1 until numClasses) if (classScores[c] > classScores[bestClass]) bestClass = c
            val label = BLOCK_CLASSES[bestClass]

            val orderedMembers = if (label in GRID_LABELS) {
                orderTopDown(members, lines, rtlPage)
            } else {
                orderXyCut(members, lines, rtlPage)
            }
            val blockLines = orderedMembers.map { lines[it] }
            val box = unionBox(blockLines.map { it.box })
            IndraBlock(type = label, box = box, lines = blockLines)
        }
    }

    internal fun unionBox(boxes: List<IndraBox>): IndraBox {
        var x0 = Float.POSITIVE_INFINITY
        var y0 = Float.POSITIVE_INFINITY
        var x1 = Float.NEGATIVE_INFINITY
        var y1 = Float.NEGATIVE_INFINITY
        for (b in boxes) {
            if (b.x0 < x0) x0 = b.x0
            if (b.y0 < y0) y0 = b.y0
            if (b.x1 > x1) x1 = b.x1
            if (b.y1 > y1) y1 = b.y1
        }
        return if (x0.isFinite()) IndraBox(x0, y0, x1, y1) else IndraBox(0f, 0f, 0f, 0f)
    }

    internal fun sigmoid(x: Float): Float = when {
        x >= 20f -> 1f
        x <= -20f -> 0f
        else -> (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()
    }
}

/** Table structure feature builders, decoders, and renderers for `tsr_split`, `tsr_rel`, `tsr_refine`. */
object IndraTablePost {
    /** Splits table lines into word-level bounding boxes using token x-positions (or proportional fallback). */
    fun wordsOf(lines: List<IndraLine>): List<IndraWord> {
        val out = ArrayList<IndraWord>()
        for ((lineIdx, line) in lines.withIndex()) {
            val text = line.text.trim()
            if (text.isEmpty()) continue
            val b = line.box
            val hasTokens = line.tokenChars.isNotEmpty() && line.tokenChars.size == line.tokenXs.size

            if (hasTokens) {
                var wIdx = 0
                val cur = StringBuilder()
                var minX = Float.POSITIVE_INFINITY
                var maxX = Float.NEGATIVE_INFINITY
                val charW = (b.width / max(1, line.tokenChars.size)).coerceIn(1f, b.height)

                fun flush() {
                    val s = cur.toString().trim()
                    if (s.isNotEmpty()) {
                        val wx0 = (minX - 0.4f * charW).coerceIn(b.x0, b.x1)
                        val wx1 = (maxX + 0.4f * charW).coerceIn(wx0 + 1f, max(b.x1, wx0 + 1f))
                        out.add(IndraWord(s, IndraBox(wx0, b.y0, wx1, b.y1), lineIdx, wIdx++))
                    }
                    cur.setLength(0)
                    minX = Float.POSITIVE_INFINITY
                    maxX = Float.NEGATIVE_INFINITY
                }

                for (t in line.tokenChars.indices) {
                    val ch = line.tokenChars[t]
                    if (ch.isBlank()) {
                        flush()
                    } else {
                        cur.append(ch)
                        val tx = line.tokenXs[t]
                        if (tx < minX) minX = tx
                        if (tx > maxX) maxX = tx
                    }
                }
                flush()
            } else {
                val parts = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val totalChars = max(1, text.length).toFloat()
                var cursor = 0
                for ((wIdx, part) in parts.withIndex()) {
                    val start = text.indexOf(part, cursor).coerceAtLeast(cursor)
                    val end = start + part.length
                    cursor = end
                    val wx0 = b.x0 + b.width * (start / totalChars)
                    val wx1 = b.x0 + b.width * (end / totalChars)
                    out.add(IndraWord(part, IndraBox(wx0, b.y0, max(wx1, wx0 + 1f), b.y1), lineIdx, wIdx))
                }
            }
        }
        return out
    }

    /** Normalized `[N, 4]` boxes relative to the table bounding box. */
    fun normBoxes(words: List<IndraWord>, tableBox: IndraBox): FloatArray {
        val n = words.size
        val out = FloatArray(n * 4)
        val tw = max(1f, tableBox.width)
        val th = max(1f, tableBox.height)
        for (i in 0 until n) {
            val b = words[i].box
            out[i * 4 + 0] = ((b.x0 - tableBox.x0) / tw).coerceIn(0f, 1f)
            out[i * 4 + 1] = ((b.y0 - tableBox.y0) / th).coerceIn(0f, 1f)
            out[i * 4 + 2] = ((b.x1 - tableBox.x0) / tw).coerceIn(0f, 1f)
            out[i * 4 + 3] = ((b.y1 - tableBox.y0) / th).coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Builds the `[N, 33]` base word feature tensor for `tsr_rel.onnx` using word geometry,
     * character classes, same-line neighbor gaps, integral-image ink strips, and horizontal rule checks.
     */
    fun wordFeatures(
        words: List<IndraWord>,
        tableBox: IndraBox,
        gray: ByteArray?,
        pageW: Int,
        pageH: Int,
    ): FloatArray {
        val n = words.size
        val out = FloatArray(n * 33)
        if (n == 0) return out

        val tw = max(1f, tableBox.width)
        val th = max(1f, tableBox.height)
        val medH = words.map { it.box.height }.sorted().let { it[it.size / 2] }.coerceAtLeast(1f)

        // Group word indices by line for left/right neighbor gap calculation
        val byLine = words.withIndex().groupBy { it.value.lineIndex }

        // Precompute crop integral image of ink (`1 - gray/255`) around tableBox if pixels provided
        val cropX0 = floor(tableBox.x0).toInt().coerceIn(0, max(0, pageW - 1))
        val cropY0 = floor(tableBox.y0).toInt().coerceIn(0, max(0, pageH - 1))
        val cropX1 = ceil(tableBox.x1).toInt().coerceIn(cropX0 + 1, max(cropX0 + 1, pageW))
        val cropY1 = ceil(tableBox.y1).toInt().coerceIn(cropY0 + 1, max(cropY0 + 1, pageH))
        val cw = cropX1 - cropX0
        val ch = cropY1 - cropY0
        val integral: FloatArray? = if (gray != null && pageW > 0 && pageH > 0 && gray.size >= pageW * pageH) {
            val ii = FloatArray((ch + 1) * (cw + 1))
            for (y in 0 until ch) {
                var rowSum = 0f
                val srcRow = (cropY0 + y) * pageW + cropX0
                val dstRow = (y + 1) * (cw + 1)
                val prevRow = y * (cw + 1)
                for (x in 0 until cw) {
                    val g = gray[srcRow + x].toInt() and 0xFF
                    rowSum += (255 - g) / 255f
                    ii[dstRow + x + 1] = ii[prevRow + x + 1] + rowSum
                }
            }
            ii
        } else null

        fun meanInk(x0: Float, y0: Float, x1: Float, y1: Float): Float {
            val ii = integral ?: return 0f
            val rx0 = (floor(x0).toInt() - cropX0).coerceIn(0, cw)
            val ry0 = (floor(y0).toInt() - cropY0).coerceIn(0, ch)
            val rx1 = (ceil(x1).toInt() - cropX0).coerceIn(rx0, cw)
            val ry1 = (ceil(y1).toInt() - cropY0).coerceIn(ry0, ch)
            val area = (rx1 - rx0) * (ry1 - ry0)
            if (area <= 0) return 0f
            val stride = cw + 1
            val sum = ii[ry1 * stride + rx1] - ii[ry0 * stride + rx1] - ii[ry1 * stride + rx0] + ii[ry0 * stride + rx0]
            return (sum / area).coerceIn(0f, 1f)
        }

        for (i in 0 until n) {
            val w = words[i]
            val b = w.box
            val base = i * 33

            // [0..7] Normalized geometry (8)
            out[base + 0] = (b.x0 - tableBox.x0) / tw
            out[base + 1] = (b.y0 - tableBox.y0) / th
            out[base + 2] = (b.x1 - tableBox.x0) / tw
            out[base + 3] = (b.y1 - tableBox.y0) / th
            out[base + 4] = (b.xc - tableBox.x0) / tw
            out[base + 5] = (b.yc - tableBox.y0) / th
            out[base + 6] = b.width / tw
            out[base + 7] = b.height / th

            // [8..11] Relative scale & aspect (4)
            out[base + 8] = (b.height / medH).coerceAtMost(4f)
            out[base + 9] = (b.width / medH).coerceAtMost(20f)
            out[base + 10] = ln(1.0 + (b.width / max(1f, b.height)).toDouble()).toFloat()
            out[base + 11] = min(w.text.length / 20f, 1f)

            // [12..19] Character class shares (8)
            val t = w.text
            var alpha = 0; var upper = 0; var digit = 0; var punct = 0; var currency = 0
            for (c in t) {
                when {
                    c.isLetter() -> { alpha++; if (c.isUpperCase()) upper++ }
                    c.isDigit() -> digit++
                    c in "$€£¥₹%" -> currency++
                    !c.isWhitespace() -> punct++
                }
            }
            val denom = max(1, t.length).toFloat()
            out[base + 12] = alpha / denom
            out[base + 13] = upper / denom
            out[base + 14] = digit / denom
            out[base + 15] = punct / denom
            out[base + 16] = currency / denom
            out[base + 17] = if (t.all { it.isDigit() || it in ".,+-%$€£¥()" }) 1f else 0f
            out[base + 18] = if (t.firstOrNull()?.isUpperCase() == true) 1f else 0f
            out[base + 19] = if (t.endsWith(":")) 1f else 0f

            // [20..21] Left & right neighbor gaps on the same line (2)
            val linePeers = byLine[w.lineIndex].orEmpty()
            val posInLine = linePeers.indexOfFirst { it.index == i }
            val leftGap = if (posInLine > 0) (b.x0 - linePeers[posInLine - 1].value.box.x1) / medH else 4f
            val rightGap = if (posInLine in 0 until linePeers.lastIndex) (linePeers[posInLine + 1].value.box.x0 - b.x1) / medH else 4f
            out[base + 20] = leftGap.coerceIn(0f, 8f) / 8f
            out[base + 21] = rightGap.coerceIn(0f, 8f) / 8f

            // [22..25] 4 integral-image ink density strips around word (top, bottom, left, right)
            val strip = max(2f, 0.35f * medH)
            out[base + 22] = meanInk(b.x0, b.y0 - strip, b.x1, b.y0)
            out[base + 23] = meanInk(b.x0, b.y1, b.x1, b.y1 + strip)
            out[base + 24] = meanInk(b.x0 - strip, b.y0, b.x0, b.y1)
            out[base + 25] = meanInk(b.x1, b.y0, b.x1 + strip, b.y1)

            // [26..31] 6 horizontal rule / divider reach indicators above and below word
            out[base + 26] = meanInk(tableBox.x0, b.y0 - 2f, tableBox.x1, b.y0)
            out[base + 27] = meanInk(tableBox.x0, b.y1, tableBox.x1, b.y1 + 2f)
            out[base + 28] = meanInk(b.x0 - medH, b.y0 - 2f, b.x1 + medH, b.y0)
            out[base + 29] = meanInk(b.x0 - medH, b.y1, b.x1 + medH, b.y1 + 2f)
            out[base + 30] = meanInk(b.x0, b.y0, b.x1, b.y1)
            out[base + 31] = if (posInLine == 0) 1f else 0f

            // [32] Visual feature presence flag
            out[base + 32] = if (integral != null) 1f else 0f
        }
        return out
    }

    /**
     * Samples 8 border split probabilities per word from `tsr_split.onnx` output `[3, vh, vw]`
     * (channel 0: row split, channel 1: col split, channel 2: header/rule).
     */
    fun splitFeatures(
        words: List<IndraWord>,
        splitProb: FloatArray,
        vh: Int,
        vw: Int,
        cropX0: Float,
        cropY0: Float,
        scale: Float,
        stride: Int = 2,
    ): FloatArray {
        val n = words.size
        val out = FloatArray(n * 8)
        if (n == 0 || vh <= 0 || vw <= 0 || splitProb.size < 3 * vh * vw) return out
        val hw = vh * vw
        val inv = scale / stride

        fun sample(ch: Int, px: Float, py: Float): Float {
            val gx = ((px - cropX0) * inv).roundToInt().coerceIn(0, vw - 1)
            val gy = ((py - cropY0) * inv).roundToInt().coerceIn(0, vh - 1)
            return splitProb[ch * hw + gy * vw + gx]
        }

        for (i in 0 until n) {
            val b = words[i].box
            val base = i * 8
            out[base + 0] = sample(0, b.xc, b.y0)
            out[base + 1] = sample(0, b.xc, b.y1)
            out[base + 2] = sample(1, b.x0, b.yc)
            out[base + 3] = sample(1, b.x1, b.yc)
            out[base + 4] = sample(2, b.xc, b.y0)
            out[base + 5] = sample(2, b.xc, b.y1)
            out[base + 6] = sample(0, b.xc, b.yc)
            out[base + 7] = sample(1, b.xc, b.yc)
        }
        return out
    }

    /** Concatenates `[N, 33]` base features and `[N, 8]` split features into `[N, 41]`. */
    fun concatFeatures(base33: FloatArray, split8: FloatArray, n: Int): FloatArray {
        val out = FloatArray(n * 41)
        for (i in 0 until n) {
            System.arraycopy(base33, i * 33, out, i * 41, 33)
            System.arraycopy(split8, i * 8, out, i * 41 + 33, 8)
        }
        return out
    }

    /** Computes CRC32 hashed word IDs in `1..(nVocab - 1)` for `tsr_rel.onnx`'s `"wid"` input. */
    fun wordIds(words: List<IndraWord>, nVocab: Int): LongArray {
        val out = LongArray(words.size)
        if (nVocab <= 1) return out
        val mod = (nVocab - 1).toLong()
        val crc = CRC32()
        for (i in words.indices) {
            val norm = words[i].text.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
            if (norm.isEmpty()) {
                out[i] = 0L
            } else {
                crc.reset()
                crc.update(norm.toByteArray(Charsets.UTF_8))
                out[i] = (crc.value % mod) + 1L
            }
        }
        return out
    }

    /** Builds `[N, 13]` text features for `tsr_refine.onnx`'s `"tfeat"` input. */
    fun refineTextFeatures(words: List<IndraWord>): FloatArray {
        val n = words.size
        val out = FloatArray(n * 13)
        for (i in 0 until n) {
            val t = words[i].text
            val denom = max(1, t.length).toFloat()
            var alpha = 0; var upper = 0; var lower = 0; var digit = 0; var punct = 0; var sym = 0
            for (c in t) {
                when {
                    c.isUpperCase() -> { alpha++; upper++ }
                    c.isLowerCase() -> { alpha++; lower++ }
                    c.isLetter() -> alpha++
                    c.isDigit() -> digit++
                    c in "$€£¥₹%" -> sym++
                    !c.isWhitespace() -> punct++
                }
            }
            val base = i * 13
            out[base + 0] = min(t.length / 20f, 1f)
            out[base + 1] = alpha / denom
            out[base + 2] = upper / denom
            out[base + 3] = lower / denom
            out[base + 4] = digit / denom
            out[base + 5] = punct / denom
            out[base + 6] = sym / denom
            out[base + 7] = if (t.all { it.isDigit() || it in ".,+-%$€£¥()" }) 1f else 0f
            out[base + 8] = if (t.all { it.isUpperCase() || !it.isLetter() } && upper > 0) 1f else 0f
            out[base + 9] = if (t.firstOrNull()?.isUpperCase() == true) 1f else 0f
            out[base + 10] = if (t.endsWith("%")) 1f else 0f
            out[base + 11] = if (t.endsWith(":")) 1f else 0f
            out[base + 12] = if (t.length == 1 && t[0] in "-–—") 1f else 0f
        }
        return out
    }

    /**
     * Decodes a structured [IndraTable] from `tsr_rel` / `tsr_refine` outputs:
     * `pairLogits` `[3, N, N]` (same_cell, same_row, same_col) and `tagLogits` `[N, 2]` (head, outside).
     */
    fun decodeTable(
        words: List<IndraWord>,
        pairLogits: FloatArray,
        tagLogits: FloatArray,
        rtlPage: Boolean = false,
    ): IndraTable? {
        val n = words.size
        if (n == 0 || pairLogits.size < 3 * n * n || tagLogits.size < 2 * n) return null

        // Filter out words classified as outside-table unless that would drop all words
        val keep = (0 until n).filter {
            val v = tagLogits[it * 2 + 1]
            !v.isFinite() || v <= 0f
        }.ifEmpty { (0 until n).toList() }
        val m = keep.size
        if (m == 0) return null

        fun subMatrix(channel: Int): FloatArray {
            val mat = FloatArray(m * m)
            val chOff = channel * n * n
            for (a in 0 until m) {
                val ia = keep[a]
                for (b in 0 until m) {
                    val ib = keep[b]
                    mat[a * m + b] = pairLogits[chOff + ia * n + ib]
                }
            }
            return mat
        }

        val sameCell = subMatrix(0)
        val sameRow = subMatrix(1)
        val sameCol = subMatrix(2)

        val rawRows = IndraOrderPost.cluster(sameRow, m, threshold = 0f)
            .sortedBy { g -> g.map { words[keep[it]].box.yc }.sorted()[g.size / 2] }
        val rawCols = IndraOrderPost.cluster(sameCol, m, threshold = 0f)
            .sortedBy { g ->
                val medX = g.map { words[keep[it]].box.xc }.sorted()[g.size / 2]
                if (rtlPage) -medX else medX
            }

        if (rawRows.size < 2 && rawCols.size < 2) return null

        val rowOf = IntArray(m)
        for ((r, grp) in rawRows.withIndex()) for (idx in grp) rowOf[idx] = r
        val colOf = IntArray(m)
        for ((c, grp) in rawCols.withIndex()) for (idx in grp) colOf[idx] = c

        // Determine leading header rows from header tag logits
        var headerRows = 0
        for (r in rawRows.indices) {
            val grp = rawRows[r]
            val headVotes = grp.count { tagLogits[keep[it] * 2] > 0f }
            if (headVotes * 2 >= grp.size) {
                if (r == headerRows) headerRows++ else break
            } else {
                break
            }
        }

        // Cluster words into cells; compute cell row/col spans
        val cellGroups = IndraOrderPost.cluster(sameCell, m, threshold = 0f)
        val cells = ArrayList<IndraCell>(cellGroups.size)
        val occupied = Array(rawRows.size) { BooleanArray(rawCols.size) }

        val sortedGroups = cellGroups.sortedWith(
            compareBy<List<Int>> { g -> g.minOf { rowOf[it] } }.thenBy { g -> g.minOf { colOf[it] } }
        )
        for (grp in sortedGroups) {
            val r0 = grp.minOf { rowOf[it] }
            val r1 = grp.maxOf { rowOf[it] }
            val c0 = grp.minOf { colOf[it] }
            val c1 = grp.maxOf { colOf[it] }
            val orderedWords = grp.sortedWith(
                compareBy<Int> { words[keep[it]].lineIndex }
                    .thenBy { words[keep[it]].wordIndex }
            )
            val text = orderedWords.joinToString(" ") { words[keep[it]].text }.trim()
            val isHead = r0 < headerRows
            cells.add(IndraCell(r0, c0, r1 - r0 + 1, c1 - c0 + 1, isHead, text))
            for (r in r0..r1) for (c in c0..c1) occupied[r][c] = true
        }

        // Fill any unoccupied grid coordinates with empty cells so rectangular renderers align cleanly
        for (r in rawRows.indices) {
            for (c in rawCols.indices) {
                if (!occupied[r][c]) {
                    cells.add(IndraCell(r, c, 1, 1, r < headerRows, ""))
                }
            }
        }
        cells.sortWith(compareBy<IndraCell> { it.row }.thenBy { it.col })
        return IndraTable(rawRows.size, rawCols.size, headerRows, cells)
    }

    /** Geometric fallback table assembly when neural TSR yields too few rows/columns. */
    fun geometricTable(words: List<IndraWord>, rtlPage: Boolean = false): IndraTable? {
        if (words.size < 2) return null
        val medH = words.map { it.box.height }.sorted().let { it[it.size / 2] }.coerceAtLeast(1f)
        // Group into rows by vertical proximity
        val sortedByY = words.sortedBy { it.box.yc }
        val rows = ArrayList<MutableList<IndraWord>>()
        for (w in sortedByY) {
            val last = rows.lastOrNull()
            if (last != null && abs(w.box.yc - last.map { it.box.yc }.average().toFloat()) <= 0.65f * medH) {
                last.add(w)
            } else {
                rows.add(mutableListOf(w))
            }
        }
        if (rows.size < 2) return null

        // Discover column x-intervals by merging overlapping word x-ranges across rows
        val intervals = words.map { it.box.x0 to it.box.x1 }.sortedBy { it.first }
        val cols = ArrayList<Pair<Float, Float>>()
        val gapTol = 0.4f * medH
        for ((x0, x1) in intervals) {
            val prev = cols.lastOrNull()
            if (prev != null && x0 <= prev.second + gapTol) {
                cols[cols.lastIndex] = prev.first to max(prev.second, x1)
            } else {
                cols.add(x0 to x1)
            }
        }
        if (cols.size < 2) return null
        val orderedCols = if (rtlPage) cols.asReversed() else cols

        val grid = Array(rows.size) { Array(orderedCols.size) { ArrayList<IndraWord>() } }
        for ((r, rowWords) in rows.withIndex()) {
            for (w in rowWords) {
                val c = orderedCols.indices.minByOrNull { idx ->
                    val (cx0, cx1) = orderedCols[idx]
                    abs(w.box.xc - 0.5f * (cx0 + cx1))
                } ?: 0
                grid[r][c].add(w)
            }
        }
        val cells = ArrayList<IndraCell>(rows.size * orderedCols.size)
        for (r in rows.indices) {
            for (c in orderedCols.indices) {
                val ws = grid[r][c].sortedBy { if (rtlPage) -it.box.xc else it.box.xc }
                cells.add(IndraCell(r, c, 1, 1, r == 0, ws.joinToString(" ") { it.text }.trim()))
            }
        }
        return IndraTable(rows.size, orderedCols.size, 1, cells)
    }

    /** Formats a table as a GitHub-Flavored Markdown pipe table (or HTML table when merged spans exist). */
    fun formatMarkdown(table: IndraTable): String {
        val hasSpans = table.cells.any { it.rowSpan > 1 || it.colSpan > 1 }
        if (hasSpans) return formatHtml(table)

        val grid = Array(table.numRows) { Array(table.numCols) { "" } }
        for (cell in table.cells) {
            if (cell.row in 0 until table.numRows && cell.col in 0 until table.numCols) {
                val existing = grid[cell.row][cell.col]
                val clean = cell.text.replace("|", "\\|").replace("\n", " ").trim()
                grid[cell.row][cell.col] = if (existing.isEmpty()) clean else "$existing $clean"
            }
        }

        val sb = StringBuilder()
        val headRow = grid.firstOrNull() ?: return ""
        sb.append("| ").append(headRow.joinToString(" | ")).append(" |\n")
        sb.append("| ").append(List(table.numCols) { "---" }.joinToString(" | ")).append(" |")
        for (r in 1 until table.numRows) {
            sb.append("\n| ").append(grid[r].joinToString(" | ")).append(" |")
        }
        return sb.toString()
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun formatHtml(table: IndraTable): String {
        val byRow = table.cells.groupBy { it.row }
        val sb = StringBuilder("<table>\n")
        for (r in 0 until table.numRows) {
            sb.append("  <tr>")
            for (cell in byRow[r].orEmpty().sortedBy { it.col }) {
                val tag = if (cell.isHeader) "th" else "td"
                sb.append("<$tag")
                if (cell.rowSpan > 1) sb.append(" rowspan=\"${cell.rowSpan}\"")
                if (cell.colSpan > 1) sb.append(" colspan=\"${cell.colSpan}\"")
                sb.append(">").append(escapeHtml(cell.text)).append("</$tag>")
            }
            sb.append("</tr>\n")
        }
        sb.append("</table>")
        return sb.toString()
    }

    /** Formats a table as tab-separated rows for plain text output. */
    fun formatPlainText(table: IndraTable): String {
        val grid = Array(table.numRows) { Array(table.numCols) { "" } }
        for (cell in table.cells) {
            if (cell.row in 0 until table.numRows && cell.col in 0 until table.numCols) {
                val existing = grid[cell.row][cell.col]
                val clean = cell.text.replace("\t", " ").replace("\n", " ").trim()
                grid[cell.row][cell.col] = if (existing.isEmpty()) clean else "$existing $clean"
            }
        }
        return grid.joinToString("\n") { row -> row.joinToString("\t").trimEnd() }.trimEnd()
    }
}

/** Line splitting, tidying, paragraph joining, and final Markdown / Plain text / JSON rendering. */
object IndraLayoutPost {
    const val SPLIT_GAP = 3.0f
    const val GUTTER_GAP = 1.6f
    const val GUTTER_EDGES = 3

    private val LEADER_ONLY_RE = Regex("""^[\s._\-–—·•…]+$""")
    private val BULLET_ONLY_RE = Regex("""^([•‣▪▫◦●○–—\-*]|\(?\d+[.)]|\(?[a-zA-Z][.)])$""")
    private val LIST_PREFIX_RE = Regex("""^([•‣▪▫◦●○–—\-*]|\(?\d+[.)]|\(?[a-zA-Z][.)])\s+""")

    /** Splits wide lines at extreme inter-token gaps (`>= SPLIT_GAP * lineH`) or recurring column gutters. */
    fun splitGutterLines(lines: List<IndraLine>): List<IndraLine> {
        if (lines.isEmpty()) return lines
        val medH = lines.map { it.box.height }.sorted().let { it[it.size / 2] }.coerceAtLeast(1f)
        val gutterCandidates = ArrayList<Float>()

        for (line in lines) {
            if (line.tokenXs.size < 2) continue
            val lh = max(1f, line.box.height)
            for (k in 0 until line.tokenXs.lastIndex) {
                val gap = line.tokenXs[k + 1] - line.tokenXs[k]
                if (gap >= GUTTER_GAP * lh) {
                    gutterCandidates.add(0.5f * (line.tokenXs[k] + line.tokenXs[k + 1]))
                }
            }
        }

        // Cluster gutter x-centers that appear on at least GUTTER_EDGES lines
        gutterCandidates.sort()
        val gutters = ArrayList<Float>()
        var i = 0
        while (i < gutterCandidates.size) {
            var j = i + 1
            while (j < gutterCandidates.size && gutterCandidates[j] - gutterCandidates[i] <= 1.2f * medH) j++
            if (j - i >= GUTTER_EDGES) {
                gutters.add(gutterCandidates.subList(i, j).average().toFloat())
            }
            i = j
        }

        val out = ArrayList<IndraLine>(lines.size)
        for (line in lines) {
            if (line.tokenChars.size < 2 || line.tokenChars.size != line.tokenXs.size) {
                out.add(line)
                continue
            }
            val lh = max(1f, line.box.height)
            val cuts = ArrayList<Int>()
            for (k in 0 until line.tokenXs.lastIndex) {
                val gap = line.tokenXs[k + 1] - line.tokenXs[k]
                val mid = 0.5f * (line.tokenXs[k] + line.tokenXs[k + 1])
                val onGutter = gap >= GUTTER_GAP * lh && gutters.any { abs(it - mid) <= 0.8f * medH }
                if (gap >= SPLIT_GAP * lh || onGutter) {
                    cuts.add(k + 1)
                }
            }
            if (cuts.isEmpty()) {
                out.add(line)
                continue
            }
            var start = 0
            val stops = cuts + line.tokenChars.size
            val charW = (line.box.width / max(1, line.tokenChars.size)).coerceIn(1f, lh)
            for (end in stops) {
                val subChars = line.tokenChars.subList(start, end)
                val subXs = line.tokenXs.copyOfRange(start, end)
                val subText = Normalizer.normalize(subChars.joinToString(""), Normalizer.Form.NFC).trim()
                if (subText.isNotEmpty()) {
                    val sx0 = (subXs.min() - 0.4f * charW).coerceIn(line.box.x0, line.box.x1)
                    val sx1 = (subXs.max() + 0.4f * charW).coerceIn(sx0 + 1f, max(line.box.x1, sx0 + 1f))
                    out.add(IndraLine(IndraBox(sx0, line.box.y0, sx1, line.box.y1), subText, line.conf, subChars, subXs))
                }
                start = end
            }
        }
        return out
    }

    /** Drops dot/dash leader-only lines and merges lone bullets/enumerators into their adjacent line. */
    fun tidyLines(lines: List<IndraLine>): List<IndraLine> {
        val filtered = lines.filter { it.text.isNotBlank() && !LEADER_ONLY_RE.matches(it.text.trim()) }
        if (filtered.size <= 1) return filtered

        val used = BooleanArray(filtered.size)
        val out = ArrayList<IndraLine>(filtered.size)
        for (i in filtered.indices) {
            if (used[i]) continue
            val line = filtered[i]
            val t = line.text.trim()
            if (BULLET_ONLY_RE.matches(t)) {
                val mate = filtered.indices
                    .filter { j ->
                        j != i && !used[j] &&
                            abs(filtered[j].box.yc - line.box.yc) <= 0.6f * max(line.box.height, filtered[j].box.height) &&
                            filtered[j].box.x0 >= line.box.x0 &&
                            filtered[j].box.x0 - line.box.x1 <= 4f * max(line.box.height, filtered[j].box.height)
                    }
                    .minByOrNull { filtered[it].box.x0 }
                if (mate != null) {
                    used[i] = true
                    used[mate] = true
                    val other = filtered[mate]
                    val mergedBox = IndraOrderPost.unionBox(listOf(line.box, other.box))
                    out.add(
                        IndraLine(
                            box = mergedBox,
                            text = "$t ${other.text.trim()}",
                            conf = 0.5f * (line.conf + other.conf),
                            tokenChars = line.tokenChars + " " + other.tokenChars,
                            tokenXs = line.tokenXs + floatArrayOf(0.5f * (line.box.x1 + other.box.x0)) + other.tokenXs,
                        )
                    )
                    continue
                }
            }
            used[i] = true
            out.add(line)
        }
        return out
    }

    /** Joins wrapped lines within a paragraph block, de-hyphenating soft line breaks. */
    fun joinParagraphLines(lines: List<IndraLine>): String {
        val sb = StringBuilder()
        for (line in lines) {
            val t = line.text.trim()
            if (t.isEmpty()) continue
            if (sb.isEmpty()) {
                sb.append(t)
            } else if (sb.length >= 2 && sb.last() == '-' && sb[sb.length - 2].isLetter() && t.first().isLowerCase()) {
                sb.setLength(sb.length - 1)
                sb.append(t)
            } else {
                val prev = sb.last()
                val next = t.first()
                // Avoid inserting spaces between CJK ideographs
                if (isCjk(prev) && isCjk(next)) sb.append(t) else sb.append(' ').append(t)
            }
        }
        return sb.toString()
    }

    private fun isCjk(ch: Char): Boolean {
        val ub = Character.UnicodeBlock.of(ch)
        return ub == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            ub == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            ub == Character.UnicodeBlock.HIRAGANA ||
            ub == Character.UnicodeBlock.KATAKANA ||
            ub == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
    }

    /** Serializes a recognized page in the requested [IndraFormat]. */
    fun formatPage(
        format: IndraFormat,
        orientationDegrees: Int,
        pageWidth: Int,
        pageHeight: Int,
        blocks: List<IndraBlock>,
    ): String = when (format) {
        IndraFormat.MARKDOWN -> formatMarkdown(blocks)
        IndraFormat.PLAIN_TEXT -> formatPlainText(blocks)
        IndraFormat.JSON -> formatJson(orientationDegrees, pageWidth, pageHeight, blocks)
    }

    private fun formatMarkdown(blocks: List<IndraBlock>): String {
        val parts = ArrayList<String>(blocks.size)
        for (b in blocks) {
            val rendered = when (b.type) {
                "Section-Header" -> {
                    val t = joinParagraphLines(b.lines)
                    if (t.isNotEmpty()) "## $t" else ""
                }
                "Table" -> {
                    b.table?.let { IndraTablePost.formatMarkdown(it) }
                        ?: b.lines.joinToString("\n") { it.text.trim() }
                }
                "List-Group" -> {
                    b.lines.map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString("\n") { line ->
                        if (LIST_PREFIX_RE.containsMatchIn(line)) {
                            line.replaceFirst(Regex("^[•‣▪▫◦●○–—]\\s+"), "- ")
                        } else {
                            "- $line"
                        }
                    }
                }
                "Table-Of-Contents", "Form" -> b.lines.joinToString("\n") { it.text.trim() }
                else -> joinParagraphLines(b.lines)
            }.trim()
            if (rendered.isNotEmpty()) parts.add(rendered)
        }
        return parts.joinToString("\n\n")
    }

    private fun formatPlainText(blocks: List<IndraBlock>): String {
        val parts = ArrayList<String>(blocks.size)
        for (b in blocks) {
            val rendered = when (b.type) {
                "Table" -> b.table?.let { IndraTablePost.formatPlainText(it) }
                    ?: b.lines.joinToString("\n") { it.text.trim() }
                "List-Group", "Table-Of-Contents", "Form" -> b.lines.joinToString("\n") { it.text.trim() }
                else -> joinParagraphLines(b.lines)
            }.trim()
            if (rendered.isNotEmpty()) parts.add(rendered)
        }
        return parts.joinToString("\n\n")
    }

    private fun boxJson(b: IndraBox): JSONArray = JSONArray()
        .put(b.x0.roundToInt())
        .put(b.y0.roundToInt())
        .put(b.x1.roundToInt())
        .put(b.y1.roundToInt())

    private fun formatJson(
        orientationDegrees: Int,
        pageWidth: Int,
        pageHeight: Int,
        blocks: List<IndraBlock>,
    ): String {
        val blocksArr = JSONArray()
        for (b in blocks) {
            val linesArr = JSONArray()
            for (l in b.lines) {
                linesArr.put(
                    JSONObject()
                        .put("text", l.text)
                        .put("box", boxJson(l.box))
                        .put("confidence", ((l.conf * 1000f).roundToInt() / 1000.0))
                )
            }
            val blockText = if (b.type == "Table" && b.table != null) {
                IndraTablePost.formatPlainText(b.table)
            } else {
                joinParagraphLines(b.lines)
            }
            val blockObj = JSONObject()
                .put("type", b.type)
                .put("box", boxJson(b.box))
                .put("text", blockText)
                .put("lines", linesArr)
            b.table?.let { tbl ->
                val cellsArr = JSONArray()
                for (c in tbl.cells) {
                    cellsArr.put(
                        JSONObject()
                            .put("row", c.row)
                            .put("col", c.col)
                            .put("rowSpan", c.rowSpan)
                            .put("colSpan", c.colSpan)
                            .put("isHeader", c.isHeader)
                            .put("text", c.text)
                    )
                }
                blockObj.put(
                    "table",
                    JSONObject()
                        .put("rows", tbl.numRows)
                        .put("cols", tbl.numCols)
                        .put("headerRows", tbl.headerRows)
                        .put("cells", cellsArr)
                )
            }
            blocksArr.put(blockObj)
        }
        return JSONObject()
            .put("orientationDegrees", orientationDegrees)
            .put("pageWidth", pageWidth)
            .put("pageHeight", pageHeight)
            .put("blocks", blocksArr)
            .toString(2)
    }
}
