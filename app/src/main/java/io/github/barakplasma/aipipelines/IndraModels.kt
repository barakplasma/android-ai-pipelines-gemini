package io.github.barakplasma.aipipelines

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * On-demand downloader and integrity verifier for Datalab's Indra OCR ONNX models
 * (`datalab-to/indra-ocr`, pinned revision, non-math multilingual bundle: orientation,
 * detection, script/handwriting routing, 80+ language recognizers, layout/reading order,
 * and table structure). Weights are governed by `datalab-openrail-m`.
 */
object IndraModels {
    const val REPO = "datalab-to/indra-ocr"
    const val REVISION = "7b8dfd312a0da369f097a2a06972a7c3795c9236"
    const val LICENSE_NOTE = "Indra OCR weights (datalab-to/indra-ocr) are licensed under datalab-openrail-m."
    private const val BASE_URL = "https://huggingface.co/$REPO/resolve/$REVISION/"
    private const val READY_MARKER = ".ready"
    private const val STORAGE_HEADROOM_BYTES = 20_000_000L
    private const val MAX_ATTEMPTS = 3
    private val downloadMutex = Mutex()

    data class Artifact(val name: String, val sizeBytes: Long, val sha256: String)

    /** Non-math default multilingual bundle (~43 MB total). */
    val MANIFEST: List<Artifact> = listOf(
        Artifact("meta.json", 212_035L, "8c28c6f0aeb81fa23b39ba4e5a89279a19755719fde5b948e0c8dacd71700115"),
        Artifact("orient.onnx", 371_802L, "20eaf670f55a7cf9facfe1bdd6c7b8e40be75bbf4d48a3df43f66aa3bbd874fd"),
        Artifact("det.onnx", 389_948L, "f2bd4cba23e9c328cf7ec824634e423e191a2c6aacbbf35c62bd79dd70f62f59"),
        Artifact("script.onnx", 191_630L, "b6ce4e926e19c243faaf37bd46880398bf2cb4ae56a29e1177a3b017c1280e36"),
        Artifact("hw.onnx", 191_005L, "a93343c37e5566669252b718145bc6419b359a3bc44c4e22121a12a6d76fec4a"),
        Artifact("rec.onnx", 5_040_846L, "f70335cbbe4162130a414d6c360857f05b6380d4f9af5d8980685508be7bb0f7"),
        Artifact("rec_cjk.onnx", 10_174_686L, "e4703a817d413713089a078acbb2ba022dc20e6d688abfa1e2ff3a3bcb904f61"),
        Artifact("rec_hw.onnx", 5_073_807L, "727feec5fa3f0258e74194e55a6904b9d588a0943e79496b09db24602c9c489b"),
        Artifact("rec_rtl.onnx", 4_811_378L, "4e03410c5c8bc403597073b6f33c5f8e3bdcaa51094702ec36e6dfd7b599d267"),
        Artifact("rec_world.onnx", 5_626_675L, "050392e23392bee3bd40509689319f204372947d145d10ce4dd3026cf091d544"),
        Artifact("order.onnx", 3_025_760L, "39e88629bca761896834379e33e65ffbf5a4b92bb937d60a73797cf8d23a7fc0"),
        Artifact("tsr_split.onnx", 1_521_197L, "1df1e71a0da41251d3da15f1e61b9426ab9b83454674e8a5f43ac1461d309454"),
        Artifact("tsr_rel.onnx", 5_632_014L, "013cc764c34978cf762c59e1c774f643112b8afd7a3409a1ae840da0ff8f59fc"),
        Artifact("tsr_refine.onnx", 472_688L, "742c4f35c44935f723e24ec0d41361b0ac7d8de72372c0812a9730356db34f8e"),
    )

    val TOTAL_BYTES: Long = MANIFEST.sumOf { it.sizeBytes }
    val APPROX_MB: Int = ((TOTAL_BYTES + 500_000L) / 1_000_000L).toInt()

    fun urlFor(name: String): String = BASE_URL + name

    fun modelDir(context: Context): File = File(File(context.filesDir, "models/indra-ocr"), REVISION)

    fun isInstalled(dir: File): Boolean =
        File(dir, READY_MARKER).isFile && MANIFEST.all { artifact ->
            val f = File(dir, artifact.name)
            f.isFile && f.length() == artifact.sizeBytes
        }

    fun isInstalled(context: Context): Boolean = isInstalled(modelDir(context))

    /** Marks the installed bundle dirty so the next run re-verifies SHA-256 and repairs any corrupt file. */
    fun invalidate(context: Context) {
        File(modelDir(context), READY_MARKER).delete()
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(65_536).use { input ->
            val buf = ByteArray(65_536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return bytesToHex(digest.digest())
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    fun verifyFile(file: File, artifact: Artifact): Boolean =
        file.isFile && file.length() == artifact.sizeBytes && sha256Hex(file).equals(artifact.sha256, ignoreCase = true)

    /**
     * Downloads any missing or unverified artifacts from Hugging Face into [modelDir]
     * with mutex serialization, free-space checks, streaming SHA-256 verification, retries,
     * and atomic `.part` -> rename writes.
     */
    suspend fun download(
        context: Context,
        onProgress: suspend (Int?) -> Unit = {},
    ): File = downloadMutex.withLock {
        withContext(Dispatchers.IO) {
            val dir = modelDir(context)
            if (!dir.exists() && !dir.mkdirs()) {
                error("Couldn't create model directory for Indra OCR.")
            }
            // Clean up older pinned revisions and stray .part files.
            dir.parentFile?.listFiles()?.filter { it.isDirectory && it.name != REVISION }?.forEach { it.deleteRecursively() }
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".part") }?.forEach { it.delete() }

            val marker = File(dir, READY_MARKER)
            if (isInstalled(dir)) {
                withContext(Dispatchers.Main) { onProgress(100) }
                return@withContext dir
            }
            marker.delete()

            var completedBytes = 0L
            val todo = mutableListOf<Artifact>()
            for (artifact in MANIFEST) {
                coroutineContext.ensureActive()
                val target = File(dir, artifact.name)
                if (verifyFile(target, artifact)) {
                    completedBytes += artifact.sizeBytes
                } else {
                    target.delete()
                    todo += artifact
                }
            }

            val neededBytes = todo.sumOf { it.sizeBytes }
            val usable = dir.usableSpace
            if (usable > 0L && usable < neededBytes + STORAGE_HEADROOM_BYTES) {
                val needMb = ((neededBytes + STORAGE_HEADROOM_BYTES) / 1_000_000L).coerceAtLeast(1L)
                error("Not enough free storage to download Indra OCR (needs about $needMb MB free).")
            }

            var lastPercent = -1
            suspend fun report(bytes: Long) {
                val pct = ((bytes * 100L) / TOTAL_BYTES.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                if (pct != lastPercent) {
                    lastPercent = pct
                    withContext(Dispatchers.Main) { onProgress(pct) }
                }
            }
            report(completedBytes)

            for (artifact in todo) {
                coroutineContext.ensureActive()
                val target = File(dir, artifact.name)
                val part = File(dir, "${artifact.name}.part")
                downloadWithRetry(artifact, part) { fileBytes ->
                    report(completedBytes + fileBytes)
                }
                if (target.exists() && !target.delete()) {
                    part.delete()
                    error("Couldn't replace ${artifact.name} on disk.")
                }
                if (!part.renameTo(target)) {
                    part.delete()
                    error("Couldn't finalize ${artifact.name} on disk.")
                }
                completedBytes += artifact.sizeBytes
                report(completedBytes)
            }

            val markerPart = File(dir, "$READY_MARKER.part")
            markerPart.writeText("$REVISION\n")
            if (marker.exists()) marker.delete()
            if (!markerPart.renameTo(marker)) {
                markerPart.delete()
                marker.writeText("$REVISION\n")
            }
            report(TOTAL_BYTES)
            dir
        }
    }

    private suspend fun downloadWithRetry(
        artifact: Artifact,
        part: File,
        onFileBytes: suspend (Long) -> Unit,
    ) {
        var lastError: Exception? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            coroutineContext.ensureActive()
            part.delete()
            try {
                val (written, actualHash) = downloadArtifactAndHash(urlFor(artifact.name), part, onFileBytes)
                check(written == artifact.sizeBytes && actualHash.equals(artifact.sha256, ignoreCase = true)) {
                    "Checksum mismatch for ${artifact.name} (expected ${artifact.sha256.take(12)}, got ${actualHash.take(12)})."
                }
                return
            } catch (e: CancellationException) {
                part.delete()
                throw e
            } catch (e: Exception) {
                part.delete()
                lastError = e
                val retryable = e is IOException || e.message?.startsWith("HTTP 429") == true || e.message?.startsWith("HTTP 5") == true
                if (!retryable || attempt == MAX_ATTEMPTS) break
                delay(attempt * 1_000L)
            }
        }
        throw IllegalStateException(
            "Couldn't download Indra OCR (${artifact.name}): ${lastError?.message ?: lastError?.javaClass?.simpleName}",
            lastError,
        )
    }

    /** Downloads [initialUrl] to [destination] while computing SHA-256 in a single pass. */
    private suspend fun downloadArtifactAndHash(
        initialUrl: String,
        destination: File,
        onFileBytes: suspend (Long) -> Unit,
    ): Pair<Long, String> {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            coroutineContext.ensureActive()
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "android-ai-pipelines/indra-ocr")
            }
            try {
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location") ?: error("Redirect missing Location header")
                    check(++redirects <= 8) { "Too many redirects downloading model file" }
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    continue
                }
                if (code !in 200..299) {
                    val snippet = conn.errorStream?.bufferedReader()?.use { it.readText().take(200) }.orEmpty()
                    error("HTTP $code${if (snippet.isNotBlank()) ": $snippet" else ""}")
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                var lastReported = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(destination).buffered(65_536).use { out ->
                        val buf = ByteArray(65_536)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            total += n
                            if (total - lastReported >= 131_072L) {
                                lastReported = total
                                onFileBytes(total)
                            }
                        }
                        out.flush()
                    }
                }
                if (total != lastReported) onFileBytes(total)
                return total to bytesToHex(digest.digest())
            } finally {
                conn.disconnect()
            }
        }
    }
}
