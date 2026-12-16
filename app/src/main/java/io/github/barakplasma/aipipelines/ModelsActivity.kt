package io.github.barakplasma.aipipelines

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Every downloadable ML Kit model, on its own screen: download everything, or choose which ones. */
class ModelsActivity : BaseActivity() {
    private val items = Models.catalog(Runners.translationLanguages, Runners.entityModelIds, Runners::entityTag)
    private val states = HashMap<String, ModelState>()
    private val selected = LinkedHashSet<String>()
    private val boxes = HashMap<String, CheckBox>()
    private val nanoNote by lazy { label(nanoHolder, "", 13f).apply { visibility = View.GONE } }
    private lateinit var nanoHolder: android.widget.LinearLayout
    private lateinit var status: TextView
    private lateinit var downloadSelected: Button
    private lateinit var stop: Button
    private lateinit var progress: com.google.android.material.progressindicator.LinearProgressIndicator
    private var job: Job? = null
    private var statusCheck: Job? = null
    private lateinit var speechHeading: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // downloads run while this screen is open
        val root = screen()
        label(root, "ML Kit models", 28f)
        label(root, "Download everything the app can run on-device, or pick only what you want. Pipelines also fetch what they need on their own. Keep this screen open while downloading.", 14f)
        status = label(root, "Checking what's on this phone…", 14f)
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        progress = com.google.android.material.progressindicator.LinearProgressIndicator(this).apply {
            visibility = View.GONE
            root.addView(this, android.widget.LinearLayout.LayoutParams(-1, -2))
        }
        button(root, "Download everything not yet downloaded", filled = true) { startDownload(Models.pending(items, states)) }
        downloadSelected = button(root, "Download selected (0)") { startDownload(items.filter { it.id in selected }) }
        val pick = row(root)
        button(pick, "Select all missing") { select(true) }
        button(pick, "Select none") { select(false) }
        stop = button(root, "Stop downloading") { job?.cancel() }.apply { visibility = View.GONE; setTextColor(danger) }

        button(root, "Speech Recognition models") {
            speechHeading.requestRectangleOnScreen(android.graphics.Rect(0, 0, speechHeading.width, dp(220)), true)
        }
        for (group in ModelGroup.entries) {
            val heading = label(root, group.title, 22f)
            if (group == ModelGroup.SPEECH) speechHeading = heading
            label(root, group.blurb, 13f)
            val controls = row(root)
            button(controls, "All missing") { select(true, group) }
            button(controls, "None") { select(false, group) }
            if (group == ModelGroup.SPEECH) button(root, "Download selected speech models") {
                val speech = items.filter { it.group == ModelGroup.SPEECH && it.id in selected }
                status.requestRectangleOnScreen(android.graphics.Rect(0, 0, status.width, dp(90)), true)
                startDownload(speech)
            }
            if (group == ModelGroup.NANO) { nanoHolder = column(root); nanoNote }
            val list = card(root)
            for (item in items.filter { it.group == group }) {
                boxes[item.id] = MaterialCheckBox(this).apply {
                    text = item.label; isEnabled = false
                    setOnCheckedChangeListener { _, on -> if (on) selected.add(item.id) else selected.remove(item.id); updateButtons() }
                    list.addView(this)
                }
            }
        }
        label(root, "Language ID and Smart Reply are built into the app and need no download.", 13f)
        refreshStates()
    }

    private fun refreshStates(extra: String? = null) {
        statusCheck?.cancel()
        statusCheck = scope.launch {
            val translated = runCatching { Runners.downloadedTranslation() }.getOrDefault(emptySet())
            val entities = runCatching { Runners.downloadedEntities() }.getOrDefault(emptySet())
            var nanoMessage: String? = null
            val ordered = items.sortedBy { it.group.ordinal }
            for ((index, item) in ordered.withIndex()) {
                if (item.group == ModelGroup.SPEECH && ordered.getOrNull(index - 1)?.group != ModelGroup.SPEECH) render(extra)
                states[item.id] = when (item.group) {
                    ModelGroup.TRANSLATE -> if (item.id.removePrefix("translate:") in translated) ModelState.DOWNLOADED else ModelState.MISSING
                    ModelGroup.ENTITIES -> if (item.id.removePrefix("entity:") in entities) ModelState.DOWNLOADED else ModelState.MISSING
                    ModelGroup.SPEECH, ModelGroup.NANO, ModelGroup.VISION -> {
                        val r = Runners.readiness(this@ModelsActivity, item.step!!)
                        if (r.state == Ready.UNAVAILABLE && item.group == ModelGroup.NANO) nanoMessage = r.message
                        when (r.state) { Ready.READY -> ModelState.DOWNLOADED; Ready.DOWNLOAD -> ModelState.MISSING; Ready.UNAVAILABLE -> ModelState.UNSUPPORTED }
                    }
                }
                if (item.group == ModelGroup.SPEECH) render(extra)
            }
            nanoNote.apply { text = nanoMessage.orEmpty(); visibility = if (nanoMessage == null) View.GONE else View.VISIBLE; setTextColor(warn) }
            render(extra)
        }
    }

    private fun render(extra: String? = null) {
        for (item in items) {
            val state = states[item.id]
            val box = boxes.getValue(item.id)
            box.text = item.label + "  ·  " + when (state) {
                ModelState.DOWNLOADED -> "✓ on this phone"
                ModelState.UNSUPPORTED -> "not supported on this phone"
                ModelState.MISSING -> item.approxMb?.let { "$it MB" } ?: "available to download"
                null -> "checking…"
            }
            box.isEnabled = state == ModelState.MISSING
            if (state != ModelState.MISSING && box.isChecked) box.isChecked = false // also drops it from [selected]
        }
        val pending = Models.pending(items, states)
        val have = states.values.count { it == ModelState.DOWNLOADED }
        status.text = (extra?.plus("\n") ?: "") + "On this phone: $have of ${items.size}. Still available to download: ${pending.size} " +
            "(about ${Models.sizeText(Models.totalMb(pending), pending.any { it.approxMb == null })})."
        updateButtons()
    }

    /** Checks (or unchecks) every still-missing item, in one [group] or in all groups when null. */
    private fun select(on: Boolean, group: ModelGroup? = null) {
        for (item in items) {
            if (group != null && item.group != group) continue
            val box = boxes.getValue(item.id)
            if (box.isEnabled) box.isChecked = on
        }
    }

    private fun updateButtons() { downloadSelected.text = "Download selected (${selected.size})" }

    private suspend fun confirm(message: String): Boolean = suspendCancellableCoroutine { c ->
        val d = MaterialAlertDialogBuilder(this).setTitle("Download models?").setMessage(message)
            .setPositiveButton("Download") { _, _ -> c.resume(true) }.setNegativeButton("Cancel") { _, _ -> c.resume(false) }
            .setOnCancelListener { c.resume(false) }.show()
        c.invokeOnCancellation { d.dismiss() }
    }

    private fun startDownload(todo: List<ModelItem>) {
        if (todo.isEmpty()) { status.text = "Nothing to download."; return }
        if (job?.isActive == true) return
        job = scope.launch {
            val summary = "${todo.size} models, about ${Models.sizeText(Models.totalMb(todo), todo.any { it.approxMb == null })}"
            val (online, metered) = network()
            if (!online) { status.text = "No internet connection, so nothing can download."; return@launch }
            if (!confirm("This downloads $summary.")) return@launch
            if (metered && !allowMobileData("This downloads $summary.")) { status.text = "Not downloaded: mobile data isn't allowed. Connect to Wi-Fi or change the mobile data policy in Settings."; return@launch }
            statusCheck?.cancel()
            stop.visibility = View.VISIBLE
            val failed = mutableListOf<String>()
            try {
                for ((n, item) in todo.withIndex()) {
                    val message = "Downloading ${n + 1}/${todo.size}: ${item.label}"
                    status.text = "$message… keep this screen open."
                    progress.visibility = View.GONE
                    progress.isIndeterminate = true
                    progress.visibility = View.VISIBLE
                    try {
                        when (item.group) {
                            ModelGroup.TRANSLATE -> Runners.downloadTranslation(item.id.removePrefix("translate:"))
                            ModelGroup.ENTITIES -> Runners.downloadEntity(item.id.removePrefix("entity:"))
                            ModelGroup.SPEECH, ModelGroup.NANO, ModelGroup.VISION ->
                                Runners.prepare(this@ModelsActivity, item.step!!) { percent ->
                                    if (percent != null) {
                                        status.text = "$message · $percent%"
                                        progress.setProgressCompat(percent, true)
                                    }
                                }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { failed += "${item.label}: ${e.message ?: e.javaClass.simpleName}" }
                }
            } catch (e: CancellationException) {
                refreshStates("Download stopped.")
                throw e
            } finally {
                stop.visibility = View.GONE
                progress.visibility = View.GONE
            }
            val summaryText = if (failed.isEmpty()) "Done." else
                "${todo.size - failed.size} of ${todo.size} downloaded. Failed:\n" + failed.joinToString("\n")
            status.text = summaryText
            refreshStates(summaryText)
        }
    }
}
