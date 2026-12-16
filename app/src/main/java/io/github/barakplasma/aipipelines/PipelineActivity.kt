package io.github.barakplasma.aipipelines

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaPlayer
import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.io.File
import java.net.URI
import java.util.Collections

/** One pipeline: test text + Run (repeatable), draggable step list, step editor dialogs. Also receives shared text. */
class PipelineActivity : BaseActivity() {
    private lateinit var pipelines: MutableList<Pipeline>
    private var index = -1
    private lateinit var steps: MutableList<Step>
    private lateinit var input: EditText
    private lateinit var textControls: LinearLayout
    private lateinit var imageControls: LinearLayout
    private lateinit var audioControls: LinearLayout
    private lateinit var recordButton: MaterialButton
    private lateinit var removeRecording: MaterialButton
    private lateinit var audioStatus: TextView
    private lateinit var runButton: MaterialButton
    private lateinit var scannerSwitch: MaterialSwitch
    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordedAudio: File? = null
    private lateinit var results: LinearLayout
    private lateinit var adapter: StepsAdapter
    private var job: Job? = null
    private val languages = TranslateLanguage.getAllLanguages().sortedBy(::languageLabel)
    private val statusCache = HashMap<Step, Readiness>()
    private val pending = HashSet<Step>()
    private var audio: Uri? = null
    private var image: Uri? = null // shared or picked; only step 1 sees it
    private lateinit var preview: ImageView
    private lateinit var imageTextHint: TextView
    private data class PageOutput(val text: String, val speech: File?)
    private var pendingOutput: File? = null
    private var player: MediaPlayer? = null
    private var scannerOpen = false
    private var scannerJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pipelines = loadPipelines()
        index = pipelines.indexOfFirst { it.id == intent.getStringExtra("id") }
        if (index < 0) { finish(); return }
        steps = pipelines[index].steps.toMutableList()
        pendingOutput = savedInstanceState?.getString("pendingOutput")?.let { File(OutputFiles.directory(this), it) }
        scannerOpen = savedInstanceState?.getBoolean("scannerOpen") == true
        val shared = intent.getStringExtra("text")
        recordedAudio = savedInstanceState?.getString("recordedAudio")?.let { File(OutputFiles.directory(this), it) }
            ?.takeIf { it.isFile }
        audio = recordedAudio?.let(Uri::fromFile) ?: intent.getParcelableExtra("audio", Uri::class.java)
        val root = screen()
        edit(root, "Pipeline name", pipelines[index].name) { v -> save { it.copy(name = v) } }.textSize = 24f
        textControls = column(root)
        input = edit(textControls, if (shared != null) "Shared text" else "Test text", shared ?: pipelines[index].testText, InputType.TYPE_TEXT_FLAG_MULTI_LINE) { v ->
            if (shared == null) save { it.copy(testText = v) }
        }
        audioControls = column(root)
        audioStatus = label(audioControls, "", 14f)
        val audioButtons = row(audioControls)
        recordButton = button(audioButtons, "Record audio", action = ::toggleRecording)
        removeRecording = button(audioButtons, "Remove recording") {
            job?.cancel()
            recordedAudio?.delete()
            recordedAudio = null
            audio = intent.getParcelableExtra("audio", Uri::class.java)
            updateInputControls()
        }
        imageTextHint = label(textControls, "Optional text for Prompt and remote steps", 13f)
        preview = ImageView(this).apply { adjustViewBounds = true; maxHeight = dp(240); contentDescription = "Input image" }
        root.addView(preview)
        imageControls = row(root)
        // Photo picker: no storage permission. shortcut: a picked image isn't saved with the pipeline; save a copy if test images should persist.
        button(imageControls, "Choose image…") { startActivityForResult(Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*"), PICK_IMAGE) }
        button(imageControls, "Remove image") { showImage(null) }
        runButton = button(root, "▶ Run", filled = true) {
            input.clearFocus()
            window.insetsController?.hide(WindowInsets.Type.ime())
            if (pipelines[index].scanDocument && !expectsAudio()) openScanner() else runPages(listOf(image.takeUnless { expectsAudio() }))
        }
        results = column(root)

        label(root, "Steps", 22f)
        scannerSwitch = MaterialSwitch(this).apply {
            text = "0. Document Scanner"
            isChecked = pipelines[index].scanDocument
            setOnCheckedChangeListener { _, enabled ->
                if (!enabled) scannerJob?.cancel()
                save { it.copy(scanDocument = enabled) }
                updateInputControls()
            }
        }
        root.addView(scannerSwitch)
        showImage(intent.getParcelableExtra("image", Uri::class.java))
        val hasSharedImage = shared != null && image != null
        label(root, "Drag ≡ to reorder. Tap a step to edit it. Each enabled step gets the previous step's output.", 14f)
        adapter = StepsAdapter()
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PipelineActivity)
            // shortcut: RecyclerView inside a ScrollView lays out every row; fine for short pipelines, use a single RecyclerView screen if pipelines grow to dozens of steps.
            isNestedScrollingEnabled = false
            adapter = this@PipelineActivity.adapter
            // Status updates rebind rows; without this the change animation swaps in a new view (flicker, stale handles).
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        root.addView(recycler)
        touchHelper.attachToRecyclerView(recycler)
        button(root, "+ Add step", action = ::pickStep)
        val status = label(root, "", 14f)
        button(root, "Download models for this pipeline") { scope.launch { status.text = prepare(steps) { status.text = it } } }
        button(root, "Delete pipeline") {
            MaterialAlertDialogBuilder(this).setMessage("Delete \"${pipelines[index].name}\"?").setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ -> pipelines.removeAt(index); savePipelines(pipelines); finish() }.show()
        }.setTextColor(danger)
        if (shared != null && savedInstanceState == null && (hasSharedImage || expectsAudio() || !pipelines[index].scanDocument)) {
            runPages(listOf(image))
        }
    }

    override fun onStop() {
        stopAudio()
        if (recorder != null) stopRecording(keep = false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("scannerOpen", scannerOpen)
        outState.putString("pendingOutput", pendingOutput?.name)
        outState.putString("recordedAudio", recordedAudio?.name)
    }

    private fun showImage(uri: Uri?) {
        image = uri; intent.putExtra("image", uri) // survives recreation
        updateInputControls()
        preview.setImageDrawable(null)
        if (uri != null) scope.launch { runCatching { Runners.loadImage(this@PipelineActivity, uri) }.onSuccess { if (image == uri) preview.setImageBitmap(it) } } // scaled, unlike setImageURI
    }

    private fun expectsAudio() = steps.firstOrNull { it.enabled }?.kind == Kind.TRANSCRIBE

    private fun updateInputControls() {
        val first = steps.firstOrNull { it.enabled }?.kind
        val speechInput = expectsAudio()
        val scanning = pipelines[index].scanDocument
        if (!speechInput && recorder != null) stopRecording(keep = false)
        textControls.visibility = if (speechInput || first?.image == true) View.GONE else View.VISIBLE
        imageTextHint.visibility = if (first?.acceptsImage == true && (image != null || scanning)) View.VISIBLE else View.GONE
        imageControls.visibility = if (!scanning && !speechInput && (first?.acceptsImage != false || image != null)) View.VISIBLE else View.GONE
        preview.visibility = if (!speechInput && image != null && (!scanning || intent.hasExtra("text"))) View.VISIBLE else View.GONE
        audioControls.visibility = if (speechInput) View.VISIBLE else View.GONE
        audioStatus.text = when {
            recorder != null -> "Recording…"
            recordedAudio != null -> "Recording ready"
            audio != null -> "Shared audio"
            else -> "Record or share an audio file"
        }
        recordButton.text = if (recorder == null) "Record audio" else "Stop recording"
        removeRecording.visibility = if (recordedAudio != null && recorder == null) View.VISIBLE else View.GONE
        runButton.isEnabled = recorder == null
        runButton.text = if (scanning && !speechInput) "Scan and run" else "▶ Run"
        scannerSwitch.visibility = if (speechInput) View.GONE else View.VISIBLE
    }

    private fun toggleRecording() {
        if (recorder != null) {
            stopRecording(keep = true)
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO)
        }
    }

    @Deprecated("Activity permission callback for the platform Activity")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RECORD_AUDIO || !expectsAudio()) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
        else Toast.makeText(this, "Microphone permission is needed to record audio.", Toast.LENGTH_LONG).show()
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (!expectsAudio() || recorder != null) return
        job?.cancel()
        stopAudio()
        var file: File? = null
        var capture: MediaRecorder? = null
        try {
            file = OutputFiles.stage(this, ".m4a")
            val target = file
            capture = MediaRecorder(this)
            with(capture) {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOutputFile(target.absolutePath)
            }
            capture.prepare()
            capture.start()
            recorder = capture
            recordingFile = target
        } catch (e: Exception) {
            capture?.release()
            file?.delete()
            Toast.makeText(this, "Couldn't start recording.", Toast.LENGTH_LONG).show()
        }
        updateInputControls()
    }

    private fun stopRecording(keep: Boolean) {
        val capture = recorder ?: return
        val file = recordingFile
        recorder = null
        recordingFile = null
        val stopped = runCatching { capture.stop() }.isSuccess
        capture.release()
        if (keep && stopped && file != null && file.length() > 0) {
            recordedAudio?.delete()
            recordedAudio = file
            audio = Uri.fromFile(file)
        } else {
            file?.delete()
            if (keep) Toast.makeText(this, "Couldn't keep this recording. Try recording a little longer.", Toast.LENGTH_LONG).show()
        }
        updateInputControls()
    }

    @Deprecated("Activity result API needs AndroidX; this app is plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SAVE_OUTPUT) finishSaving(resultCode, data?.data)
        if (requestCode == PICK_IMAGE && resultCode == RESULT_OK) data?.data?.let(::showImage)
        if (requestCode == SCAN_DOCUMENT) {
            scannerOpen = false
            if (resultCode != RESULT_OK || !pipelines[index].scanDocument) return
            val pages = GmsDocumentScanningResult.fromActivityResultIntent(data)?.pages.orEmpty()
            if (pages.isEmpty()) showRunProblem("The scanner returned no pages.")
            else runPages(pages.map { it.imageUri }, scanned = true)
        }
    }

    private fun save(change: (Pipeline) -> Pipeline) { pipelines[index] = change(pipelines[index]); savePipelines(pipelines) }
    private fun saveSteps() {
        save { it.copy(steps = steps.toList()) }
        updateInputControls()
    }

    // --- running ---
    private fun openScanner() {
        if (scannerOpen || scannerJob?.isActive == true) return
        job?.cancel()
        stopAudio()
        results.removeAllViews()
        documentScannerProblem(steps.filter { it.enabled })?.let { showRunProblem(it); return }
        val status = label(results, "Opening document scanner…")
        scannerJob = scope.launch {
            try {
                val options = GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(true)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                    .build()
                val sender = GmsDocumentScanning.getClient(options)
                    .getStartScanIntent(this@PipelineActivity).await()
                documentScannerProblem(steps.filter { it.enabled })?.let { showRunProblem(it); return@launch }
                startIntentSenderForResult(sender, SCAN_DOCUMENT, null, 0, 0, 0)
                scannerOpen = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showRunProblem("Couldn't open the document scanner: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                results.removeView(status)
            }
        }
    }

    private fun showRunProblem(message: String) {
        label(results, message).setTextColor(danger)
    }

    internal fun runPages(pages: List<Uri?>, scanned: Boolean = false) {
        job?.cancel()
        stopAudio()
        results.removeAllViews()
        val active = steps.filter { it.enabled }
        val initialText = if (textControls.visibility == View.VISIBLE) input.text.toString().trim() else ""
        val audioInput = if (!scanned && expectsAudio()) audio else null
        val problem = if (scanned) documentScannerProblem(active)
            else inputProblem(active, pages.first() != null, initialText, audioInput != null)
        if (problem != null) {
            showRunProblem(problem)
            return
        }
        job = scope.launch {
            val progress = label(results, "Running pipeline…", 14f).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            val bar = com.google.android.material.progressindicator.LinearProgressIndicator(this@PipelineActivity).apply {
                max = pages.size * active.size
                isIndeterminate = max == 1
                contentDescription = "Pipeline progress"
                results.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
            progress.post {
                if (progress.parent == results) progress.requestRectangleOnScreen(Rect(0, 0, progress.width, dp(130)))
            }
            val toggle = button(results, "Hide step results") { }
            val details = column(results)
            fun showDetails(show: Boolean) {
                details.visibility = if (show) View.VISIBLE else View.GONE
                toggle.text = if (show) "Hide step results" else "Show step results"
            }
            toggle.setOnClickListener { showDetails(details.visibility != View.VISIBLE) }
            val outputs = mutableListOf<PageOutput?>()
            for ((index, uri) in pages.withIndex()) {
                val page = if (scanned) "Page ${index + 1} of ${pages.size}" else null
                val heading = page?.let { label(details, it, 20f) }
                val output = runPage(details, active, initialText, uri, audioInput, onStepDone = { completed ->
                    bar.setProgressCompat(index * active.size + completed, true)
                }) { message ->
                    progress.text = if (page == null) message else "$page · $message"
                }
                bar.setProgressCompat((index + 1) * active.size, true)
                if (output == null) {
                    heading?.apply { text = "$page · Failed"; setTextColor(danger) }
                }
                outputs.add(output)
            }
            results.removeView(bar)
            val succeeded = outputs.count { it != null }
            if (succeeded == 0) {
                progress.text = if (scanned) "No pages completed." else "Pipeline failed."
                progress.setTextColor(danger)
                showDetails(true)
                return@launch
            }
            if (scanned) {
                progress.text = "$succeeded of ${pages.size} pages completed"
            } else {
                results.removeView(progress)
            }
            val final = joinPageOutputs(outputs.map { it?.text ?: "[Page failed]" })
            val speechFiles = outputs.mapIndexedNotNull { index, page -> page?.speech?.let { index + 1 to it } }
            val saveFile = active.last().kind == Kind.SAVE_FILE
            val name = pipelines[this@PipelineActivity.index].name.trim().ifBlank { "pipeline-output" }
                .replace('/', '_').replace('\\', '_').take(80)
            val output = LinearLayout(this@PipelineActivity).apply { orientation = LinearLayout.VERTICAL }
            results.addView(output, 0)
            val card = card(output)
            label(card, "Final output", 22f)
            if (scanned) {
                results.removeView(progress)
                card.addView(progress)
            }
            results.removeView(toggle)
            if (speechFiles.isEmpty()) {
                val actions = row(card)
                button(actions, "Copy final output") {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("result", final))
                }.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) }
                button(actions, "Share final output", filled = true) { share(final) }
                    .layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            } else {
                for ((page, file) in speechFiles) {
                    val suffix = if (scanned) " page $page" else ""
                    val filename = if (scanned) "$name-page-$page.wav" else "$name.wav"
                    button(card, "Play audio$suffix") { playAudio(file) }
                    button(card, "Share audio$suffix", filled = true) { shareAudio(file, filename) }
                    if (saveFile) button(card, "Save audio$suffix") { chooseDestination(file, filename) }
                }
            }
            if (saveFile && speechFiles.isEmpty()) {
                try {
                    val file = withContext(Dispatchers.IO) {
                        OutputFiles.stage(this@PipelineActivity, ".txt").apply { writeText(final) }
                    }
                    button(card, "Save text to file") { chooseDestination(file, "$name.txt") }
                    chooseDestination(file, "$name.txt")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    label(card, "Couldn't prepare the text file: ${e.message}").setTextColor(danger)
                }
            } else if (saveFile && speechFiles.size == 1) {
                val (page, file) = speechFiles.single()
                chooseDestination(file, if (scanned) "$name-page-$page.wav" else "$name.wav")
            }
            card.addView(toggle)
            results.removeView(details)
            label(card, final).setTextIsSelectable(true)
            card.addView(details)
            output.post {
                if (output.parent == results) output.requestRectangleOnScreen(Rect(0, 0, output.width, dp(140)))
            }
        }
        job?.invokeOnCompletion { statusCache.clear(); adapter.notifyDataSetChanged() } // downloads may have happened
    }
    private suspend fun runPage(
        details: LinearLayout, active: List<Step>, initialText: String, uri: Uri?, audio: Uri?,
        onStepDone: (Int) -> Unit, progress: (String) -> Unit,
    ): PageOutput? {
        var text = initialText
        var speech: File? = null
        var bitmap: Bitmap? = if (uri == null) null else try {
            Runners.loadImage(this, uri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            label(details, "Couldn't open the image: ${e.message ?: e.javaClass.simpleName}").setTextColor(danger)
            return null
        }
        try {
            for ((n, step) in active.withIndex()) {
                progress("Step ${n + 1} of ${active.size} · ${step.kind.label}")
                val body = resultCard(details, "${n + 1}. ${step.kind.label}", step.kind != Kind.SPEAK && step.kind != Kind.SAVE_FILE)
                val ready = Runners.readiness(this, step, text)
                val (online, metered) = network()
                val blocked = when (Gate.of(ready.state, online, metered)) {
                    Gate.FAIL -> ready.message
                    Gate.NO_INTERNET -> "${ready.message}. No internet connection to download it."
                    Gate.ASK_MOBILE_DATA -> if (allowMobileData("Step ${n + 1} (${step.kind.label}) isn't set up yet.\n\n${ready.message}")) null
                        else "Not downloaded: mobile data not allowed. Run again on Wi-Fi, or allow mobile data."
                    Gate.RUN -> null
                }
                if (blocked != null) {
                    fail(body, blocked)
                    return null
                }
                if (ready.state == Ready.DOWNLOAD) {
                    body.text = "Downloading model, then running…"
                    progress("Downloading model for ${step.kind.label}…")
                }
                try {
                    body.text = when (step.kind) {
                        Kind.SPEAK -> {
                            speech = OutputFiles.synthesize(this, text, step.language)
                            "Speech audio generated."
                        }
                        Kind.SAVE_FILE -> "Choose where to save the output from the final result."
                        else -> Runners.run(this, step, text, bitmap, audio.takeIf { n == 0 }, onDownload = { percent ->
                            val what = when (step.kind) {
                                Kind.TRANSCRIBE -> "speech model"
                                Kind.INDRA_OCR -> "Indra OCR model"
                                else -> "model"
                            }
                            val status = if (percent == null) "Downloading $what…" else "Downloading $what · $percent%"
                            body.text = status
                            progress(status)
                        }) { partial ->
                            when (step.kind) {
                                Kind.TRANSCRIBE -> progress("Transcribing audio…")
                                Kind.INDRA_OCR -> progress(partial)
                                else -> Unit
                            }
                            body.text = partial
                        }.also { text = it }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(body, e.message ?: e.javaClass.simpleName)
                    return null
                }
                bitmap?.recycle()
                bitmap = null
                onStepDone(n + 1)
            }
            return PageOutput(text, speech)
        } finally {
            bitmap?.recycle()
            bitmap = null
        }
    }

    private fun fail(body: TextView, why: String) { body.text = "Failed: $why\nLater steps skipped."; body.setTextColor(danger) }
    private fun share(text: String) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    private fun stopAudio() {
        player?.release()
        player = null
    }

    private fun playAudio(file: File) {
        stopAudio()
        try {
            val media = checkNotNull(MediaPlayer.create(this, Uri.fromFile(file)))
            player = media
            media.setOnCompletionListener { stopAudio() }
            media.start()
        } catch (e: Exception) {
            stopAudio()
            Toast.makeText(this, "Couldn't play this audio.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareAudio(file: File, name: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.outputs", file, name)
        val intent = Intent(Intent.ACTION_SEND).setType("audio/wav").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(name, uri) }
        startActivity(Intent.createChooser(intent, null))
    }

    private fun chooseDestination(file: File, name: String) {
        if (pendingOutput != null) return
        pendingOutput = file
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(if (file.extension == "wav") "audio/wav" else "text/plain")
                .putExtra(Intent.EXTRA_TITLE, name), SAVE_OUTPUT)
        } catch (e: android.content.ActivityNotFoundException) {
            pendingOutput = null
            Toast.makeText(this, "No file picker is available.", Toast.LENGTH_LONG).show()
        }
    }

    private fun finishSaving(resultCode: Int, destination: Uri?) {
        val file = pendingOutput
        pendingOutput = null
        if (resultCode != RESULT_OK || destination == null || file == null) return
        scope.launch {
            val message = try {
                withContext(Dispatchers.IO) {
                    file.inputStream().use { source ->
                        val target = checkNotNull(contentResolver.openOutputStream(destination, "wt")) { "Couldn't open destination." }
                        target.use { source.copyTo(it) }
                    }
                }
                "Output saved."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Couldn't save output: ${e.message}"
            }
            Toast.makeText(this@PipelineActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun resultCard(parent: LinearLayout, title: String, textActions: Boolean): TextView {
        val card = card(parent)
        label(card, title, 16f).setTextColor(accent)
        val body = label(card, "Running…", 15f).apply { setTextIsSelectable(true) }
        if (!textActions) return body
        val row = row(card)
        button(row, "Copy") { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("result", body.text)) }
        button(row, "Share") { share(body.text.toString()) }
        return body
    }

    // --- step list ---
    private fun pickStep() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(8))
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Add step")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Cancel", null).create()
        val groups = Kind.entries.groupBy {
            when {
                it == Kind.OPENAI -> "Remote"
                it.image -> "Image"
                it == Kind.TRANSCRIBE -> "Audio"
                it == Kind.SPEAK || it == Kind.SAVE_FILE -> "Output"
                else -> "Text"
            }
        }
        for (group in listOf("Text", "Image", "Audio", "Remote", "Output")) {
            label(content, group, 22f)
            for (kind in groups.getValue(group)) {
                val option = card(content, click = {
                    dialog.dismiss()
                    val prompt = if (kind == Kind.PROMPT || kind == Kind.OPENAI) Templates.TRANSLATE else ""
                    steps.add(Step(kind, prompt = prompt, language = if (kind == Kind.TRANSCRIBE) Support.SPEECH.first() else "en"))
                    saveSteps()
                    adapter.notifyItemInserted(steps.lastIndex)
                    editStep(steps.lastIndex)
                })
                label(option, kind.label, 16f)
                label(option, kind.outputDescription + if (kind.image || kind == Kind.TRANSCRIBE) " · First step only" else "", 14f)
            }
        }
        dialog.show()
    }

    private fun summary(s: Step) = when (s.kind) {
        Kind.SPEAK -> languageLabel(s.language)
        Kind.SAVE_FILE -> "Choose where to save"
        Kind.TRANSCRIBE -> java.util.Locale.forLanguageTag(s.language).displayName
        Kind.TRANSLATE -> "to ${languageLabel(s.language)}"
        Kind.SUMMARIZE -> "${s.bullets} bullet(s), ${languageLabel(s.language)}"
        Kind.REWRITE -> "${s.style.lowercase()}, ${languageLabel(s.language)}"
        Kind.PROOFREAD -> languageLabel(s.language)
        Kind.PROMPT -> s.prompt.replace('\n', ' ').take(60) + if (s.output == OutputType.NONE) "" else " · ${s.output.label}"
        Kind.OPENAI -> Provider.load(this).apply(s).let { r -> "${r.model.ifBlank { "no model" }} @ ${runCatching { URI(r.baseUrl.trim()).host }.getOrNull() ?: "no URL"}" } + if (s.output == OutputType.NONE) "" else " · ${s.output.label}"
        Kind.OCR -> OCR_SCRIPTS[s.language]?.substringBefore(" (") ?: s.language
        Kind.INDRA_OCR -> "${s.indraFormat.label}${if (s.indraTables) " · tables" else ""}"
        Kind.ENTITIES, Kind.LANGUAGE_ID, Kind.SMART_REPLY, Kind.IMAGE_LABELS, Kind.BARCODES, Kind.OBJECTS, Kind.FACES, Kind.DESCRIBE_IMAGE -> ""
    }

    private val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            Collections.swap(steps, from.bindingAdapterPosition, to.bindingAdapterPosition)
            adapter.notifyItemMoved(from.bindingAdapterPosition, to.bindingAdapterPosition); return true
        }
        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit
        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh); saveSteps(); adapter.notifyDataSetChanged() // renumber after a drop
        }
    })

    private class VH(val root: View, val handle: TextView, val check: CompoundButton, val title: TextView, val detail: TextView, val status: TextView, val delete: Button) : RecyclerView.ViewHolder(root)

    private inner class StepsAdapter : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = steps.size
        @SuppressLint("ClickableViewAccessibility") // long-press anywhere on the row also drags (ItemTouchHelper default)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val inner = LinearLayout(this@PipelineActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(6), dp(8), dp(6)) }
            val root = MaterialCardView(this@PipelineActivity).apply { layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }; addView(inner) }
            val handle = TextView(this@PipelineActivity).apply { text = "≡"; textSize = 26f; setPadding(dp(10), 0, dp(10), 0); contentDescription = "Drag to reorder" }
            val check = MaterialSwitch(this@PipelineActivity).apply { contentDescription = "Enabled" }
            val texts = LinearLayout(this@PipelineActivity).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            val title = TextView(this@PipelineActivity).apply { textSize = 16f }
            val detail = TextView(this@PipelineActivity).apply { textSize = 13f }
            val status = TextView(this@PipelineActivity).apply { textSize = 12f }
            texts.addView(title); texts.addView(detail); texts.addView(status)
            val delete = MaterialButton(this@PipelineActivity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply { text = "✕"; minWidth = dp(48); setTextColor(danger); contentDescription = "Remove step" }
            listOf(handle, check, texts, delete).forEach(inner::addView)
            val vh = VH(root, handle, check, title, detail, status, delete)
            handle.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN) touchHelper.startDrag(vh); false }
            texts.setOnClickListener { vh.bindingAdapterPosition.takeIf { it >= 0 }?.let(::editStep) }
            return vh
        }
        override fun onBindViewHolder(h: VH, position: Int) {
            val s = steps[position]
            h.title.text = "${position + 1}. ${s.kind.label}"
            h.detail.text = summary(s); h.detail.visibility = if (h.detail.text.isEmpty()) View.GONE else View.VISIBLE
            h.check.setOnCheckedChangeListener(null); h.check.isChecked = s.enabled
            h.check.setOnCheckedChangeListener { _, on -> h.bindingAdapterPosition.takeIf { it >= 0 }?.let { steps[it] = steps[it].copy(enabled = on); saveSteps() } }
            h.delete.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { steps.removeAt(it); saveSteps(); notifyItemRemoved(it); notifyItemRangeChanged(it, steps.size) } }
            val r = statusCache[s]
            h.status.text = when (r?.state) { null -> "Checking…"; Ready.READY -> "✓ ${r.message}"; Ready.DOWNLOAD -> "⬇ ${r.message}"; Ready.UNAVAILABLE -> "⚠ ${r.message}" }
            h.status.setTextColor(when (r?.state) { Ready.READY -> accent; Ready.UNAVAILABLE -> danger; else -> warn })
            if (r == null && pending.add(s)) scope.launch {
                statusCache[s] = Runners.readiness(this@PipelineActivity, s); pending.remove(s)
                steps.indices.filter { steps[it] == s }.forEach(::notifyItemChanged)
            }
        }
    }

    // --- step editor dialog ---
    private fun editStep(i: Int) {
        var draft = steps[i]
        val set: ((Step) -> Step) -> Unit = { change -> draft = change(draft) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        when (draft.kind) {
            Kind.SPEAK -> {
                label(box, "Choose the language of the text. Uses an installed offline Android voice.", 14f)
                spinner(box, languages.map(::languageLabel), languages.indexOf(draft.language).coerceAtLeast(0)) { p ->
                    set { it.copy(language = languages[p]) }
                }
            }
            Kind.SAVE_FILE -> label(box, "Put this step last to save a text file or the WAV from Text to speech. Android asks where to save it.", 14f)
            Kind.TRANSCRIBE -> {
                label(box, "Record or share audio to run this pipeline. Choose the spoken language.", 14f)
                val locales = Support.SPEECH
                spinner(box, locales.map { java.util.Locale.forLanguageTag(it).displayName }, locales.indexOf(draft.language).coerceAtLeast(0)) { p ->
                    set { it.copy(language = locales[p]) }
                }
            }
            Kind.TRANSLATE -> {
                label(box, "Source auto-detected. Target:", 14f)
                spinner(box, languages.map(::languageLabel), languages.indexOf(draft.language).coerceAtLeast(0)) { p -> set { it.copy(language = languages[p]) } }
            }
            Kind.SUMMARIZE -> {
                label(box, "Input must already be in the output language (put a Translate step first). " + Support.hint(Support.SUMMARIZE), 14f)
                spinner(box, languages.map(::languageLabel), languages.indexOf(draft.language).coerceAtLeast(0)) { p -> set { it.copy(language = languages[p]) } }
                spinner(box, listOf("1 bullet", "2 bullets", "3 bullets"), draft.bullets - 1) { p -> set { it.copy(bullets = p + 1) } }
            }
            Kind.PROMPT -> {
                label(box, "As step 1 with an image, Gemini Nano gets the image with the prompt (on phones that support image input).", 14f)
                promptEditor(box, draft, set); outputEditor(box, draft, set)
            }
            Kind.REWRITE, Kind.PROOFREAD -> {
                label(box, "Language of the input (Gemini Nano). " + Support.hint(Support.REWRITE_PROOFREAD), 14f)
                spinner(box, languages.map(::languageLabel), languages.indexOf(draft.language).coerceAtLeast(0)) { p -> set { it.copy(language = languages[p]) } }
                if (draft.kind == Kind.REWRITE) spinner(box, REWRITE_STYLES.map { it.lowercase().replaceFirstChar(Char::uppercase) }, REWRITE_STYLES.indexOf(draft.style).coerceAtLeast(0)) { p -> set { it.copy(style = REWRITE_STYLES[p]) } }
            }
            Kind.ENTITIES -> label(box, "Lists addresses, dates, phones, emails, URLs, money, IBANs, flight/tracking numbers. Language auto-detected.", 14f)
            Kind.LANGUAGE_ID -> label(box, "Outputs the detected language name and code.", 14f)
            Kind.SMART_REPLY -> label(box, "Suggests up to 3 short replies to the input as an incoming message. Google supports English only; other languages fail with an explanation.", 14f)
            Kind.OPENAI -> {
                label(box, "As step 1 with an image, the image is sent with the prompt; pick a vision model.", 14f)
                endpointEditor(box, draft, set) { draft }; promptEditor(box, draft, set); outputEditor(box, draft, set)
            }
            Kind.OCR -> {
                label(box, "Outputs the text in the image. Script:", 14f)
                val codes = OCR_SCRIPTS.keys.toList()
                spinner(box, OCR_SCRIPTS.values.toList(), codes.indexOf(draft.language).coerceAtLeast(0)) { p -> set { it.copy(language = codes[p]) } }
            }
            Kind.INDRA_OCR -> {
                label(box, "On-device document OCR supporting 80+ languages, auto-orientation, reading order, and tables (~${IndraModels.APPROX_MB} MB one-time download). ${IndraModels.LICENSE_NOTE}", 14f)
                label(box, "Output format:", 14f)
                val formats = IndraFormat.entries
                spinner(box, formats.map { it.label }, formats.indexOf(draft.indraFormat).coerceAtLeast(0)) { p ->
                    set { it.copy(indraFormat = formats[p]) }
                }
                box.addView(MaterialSwitch(this).apply {
                    text = "Parse tables"
                    isChecked = draft.indraTables
                    setOnCheckedChangeListener { _, checked -> set { it.copy(indraTables = checked) } }
                })
            }
            Kind.IMAGE_LABELS -> label(box, "Lists what's in the image (400+ everyday labels) with confidence.", 14f)
            Kind.BARCODES -> label(box, "Outputs the contents of every barcode and QR code in the image, one per line.", 14f)
            Kind.OBJECTS -> label(box, "Lists up to 5 prominent objects, with a coarse category (fashion, food, home, place, plant) and position.", 14f)
            Kind.FACES -> label(box, "Counts faces and gives smile and eyes-open likelihood. No identification.", 14f)
            Kind.DESCRIBE_IMAGE -> label(box, "A short English description of the image from Gemini Nano. For your own instructions, use ML Kit Prompt as step 1 instead.", 14f)
        }
        MaterialAlertDialogBuilder(this).setTitle(draft.kind.label).setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> if (i in steps.indices) { steps[i] = draft; saveSteps(); adapter.notifyItemChanged(i) } }.show()
    }

    /** Searchable model list; OpenRouter alone has hundreds. */
    private fun pickModel(ids: List<String>, onPick: (String) -> Unit) {
        val shown = ids.toMutableList()
        val modelAdapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, shown)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("${ids.size} models").setView(box).setNegativeButton("Cancel", null).create()
        edit(box, "Search", "") { q -> shown.clear(); shown.addAll(ids.filter { it.contains(q.trim(), ignoreCase = true) }); modelAdapter.notifyDataSetChanged() }
        box.addView(android.widget.ListView(this).apply {
            adapter = modelAdapter
            setOnItemClickListener { _, _, pos, _ -> onPick(shown[pos]); dialog.dismiss() }
        }, LinearLayout.LayoutParams(-1, dp(360)))
        dialog.show()
    }

    private fun endpointEditor(box: LinearLayout, s: Step, set: ((Step) -> Step) -> Unit, get: () -> Step) {
        val note = label(box, "⚠ http:// sends your API key and text unencrypted.", 13f).apply { setTextColor(warn) }
        fun warnFor(url: String) { note.visibility = if (url.trim().startsWith("http://")) View.VISIBLE else View.GONE }
        warnFor(s.baseUrl)
        label(box, "Leave the base URL empty to use the Remote AI default from the main screen (its key is only sent there). Setting a base URL here overrides it, key included.", 13f)
        edit(box, "Base URL (empty = Remote AI default), e.g. http://192.168.1.10:11434/v1", s.baseUrl, InputType.TYPE_TEXT_VARIATION_URI) { v -> warnFor(v); set { it.copy(baseUrl = v) } }
        edit(box, "API key (optional, only with your own base URL)", s.apiKey, InputType.TYPE_TEXT_VARIATION_PASSWORD) { v -> set { it.copy(apiKey = v) } }
        val model = edit(box, "Model (empty = Remote AI default model), e.g. llama3.2", s.model) { v -> set { it.copy(model = v) } }
        button(box, "Pick model from server…") {
            scope.launch {
                val ids = try { Runners.models(Provider.load(this@PipelineActivity).apply(get())) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { android.widget.Toast.makeText(this@PipelineActivity, "Couldn't list models: ${e.message ?: e.javaClass.simpleName}", android.widget.Toast.LENGTH_LONG).show(); return@launch }
                pickModel(ids) { model.setText(it) }
            }
        }
        spinner(box, listOf("/chat/completions", "/responses"), if (s.responsesApi) 1 else 0) { p -> set { it.copy(responsesApi = p == 1) } }
    }

    private fun outputEditor(box: LinearLayout, s: Step, set: ((Step) -> Step) -> Unit) {
        label(box, "Output format. Structured types return JSON in a fixed shape, so later steps and apps can rely on it. Gemini Nano uses ML Kit Structured Output; remote nodes send the same shape as structured output. Say in your prompt which fields or labels you want.", 14f)
        val types = OutputType.entries
        spinner(box, types.map { it.label }, types.indexOf(s.output)) { p -> set { it.copy(output = types[p]) } }
    }

    private fun promptEditor(box: LinearLayout, s: Step, set: ((Step) -> Step) -> Unit) {
        label(box, "Prompt. {text} is replaced with the input (appended if absent).", 14f)
        val field = edit(box, "Prompt", s.prompt, InputType.TYPE_TEXT_FLAG_MULTI_LINE) { v -> set { it.copy(prompt = v) } }
        val row = row(box)
        button(row, "Translation prompt") { field.setText(Templates.TRANSLATE) }
        button(row, "Summary prompt") { field.setText(Templates.SUMMARIZE) }
        button(row, "Image prompt") { field.setText(Templates.IMAGE) }
    }

    private companion object {
        const val PICK_IMAGE = 1
        const val SCAN_DOCUMENT = 2
        const val SAVE_OUTPUT = 3
        const val RECORD_AUDIO = 4
    }
}
