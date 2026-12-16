package io.github.barakplasma.aipipelines

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import kotlinx.coroutines.CancellationException
import android.widget.PopupMenu
import android.widget.ScrollView
import java.net.URI
import android.widget.LinearLayout
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Pipeline list, settings, and the share target: shared text goes to a picked pipeline. */
class MainActivity : BaseActivity() {
    private var list: LinearLayout? = null
    private val policies = listOf("ask", "allow", "never")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (handleShare(intent)) return
        build()
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handleShare(intent) }
    override fun onResume() { // names/steps and the remembered mobile-data choice may have changed in PipelineActivity
        super.onResume()
        renderList()
    }

    private fun handleShare(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_SEND) return false
        val stream = intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        val image = stream?.takeIf { intent.type?.startsWith("image/") == true }
        val audio = stream?.takeIf { intent.type?.startsWith("audio/") == true }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (image == null && audio == null && text == null) return false
        val pipelines = loadPipelines().filter { pipeline ->
            audio == null || pipeline.steps.firstOrNull { it.enabled }?.kind == Kind.TRANSCRIBE
        }
        if (audio != null && pipelines.isEmpty()) {
            if (list == null) build()
            MaterialAlertDialogBuilder(this).setMessage("Create a pipeline with Speech Recognition as its first enabled step, then share the audio again.")
                .setPositiveButton("OK", null).show()
            return true
        }
        when (pipelines.size) {
            0 -> { if (list == null) build() }
            1 -> { open(pipelines[0], text, image, audio); if (list == null) finish() }
            else -> MaterialAlertDialogBuilder(this).setTitle("Run which pipeline?")
                .setItems(pipelines.map { "${it.name}\n${it.summary()}" }.toTypedArray()) { _, i -> open(pipelines[i], text, image, audio); if (list == null) finish() }
                .setOnCancelListener { if (list == null) finish() }.show()
        }
        return true
    }

    private fun open(p: Pipeline, text: String? = null, image: android.net.Uri? = null, audio: android.net.Uri? = null) =
        startActivity(Intent(this, PipelineActivity::class.java).putExtra("id", p.id).putExtra("text", text ?: (image ?: audio)?.let { "" }).apply {
            putExtra("image", image)
            putExtra("audio", audio)
            (image ?: audio)?.let {
                clipData = android.content.ClipData.newRawUri("Input media", it)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        })

    private fun build() {
        val root = screen()
        label(root, "AI Pipelines", 28f)
        button(root, "+ New pipeline", filled = true) {
            val all = loadPipelines()
            val p = Pipeline(java.util.UUID.randomUUID().toString(), "Pipeline ${all.size + 1}", StepsJson.defaults)
            savePipelines(all + p); open(p)
        }
        button(root, "Build with AI", action = ::showBuilder)
        val tools = row(root)
        button(tools, "Models") { startActivity(Intent(this, ModelsActivity::class.java)) }
        button(tools, "Settings", action = ::showSettings)
        label(root, "Pipelines", 22f)
        list = column(root)
        renderList()
    }

    private fun showBuilder() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(12))
        }
        val request = edit(box, "Describe your pipeline", "", InputType.TYPE_TEXT_FLAG_MULTI_LINE) { }
        var remote = false
        spinner(box, listOf("Gemini Nano (on-device)", "Configured Remote AI"), 0) { remote = it == 1 }
        val progress = com.google.android.material.progressindicator.LinearProgressIndicator(this).apply {
            isIndeterminate = true
            visibility = View.GONE
            box.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        val status = label(box, "", 14f)
        var draft: Pipeline? = null
        val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Build with AI")
            .setView(ScrollView(this).apply { addView(box) }).setNegativeButton("Close", null)
            .setPositiveButton("Save pipeline", null).create()
        lateinit var generate: MaterialButton
        generate = button(box, "Generate draft", filled = true) {
            val description = request.text.toString().trim()
            if (description.isEmpty()) {
                status.text = "Describe what the pipeline should do."
                return@button
            }
            draft = null
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled = false
            work.launch {
                generate.isEnabled = false
                progress.visibility = View.VISIBLE
                status.text = "Preparing the model…"
                try {
                    val step = Step(if (remote) Kind.OPENAI else Kind.PROMPT, prompt = "{text}")
                    val readiness = Runners.readiness(this@MainActivity, step)
                    val (online, metered) = network()
                    when (Gate.of(readiness.state, online, metered)) {
                        Gate.FAIL -> error(readiness.message)
                        Gate.NO_INTERNET -> error("Connect to the internet to download the model.")
                        Gate.ASK_MOBILE_DATA -> check(allowMobileData(readiness.message)) { "Model download cancelled." }
                        Gate.RUN -> Unit
                    }
                    val skill = assets.open("SKILL.md").bufferedReader().use { it.readText() }
                    val prompt = "$skill\n\nThis request is inside the app. Return one compact JSON export. Do not include credentials or endpoint URLs.\n\nRequest:\n$description"
                    status.text = "Generating draft…"
                    val response = Runners.run(this@MainActivity, step, prompt) { partial -> status.text = partial }
                    val pipeline = PipelineDraft.read(response)
                    draft = pipeline
                    status.text = "${pipeline.name}\n${pipeline.summary()}"
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status.text = e.message ?: "Couldn't generate a pipeline."
                } finally {
                    progress.visibility = View.GONE
                    generate.isEnabled = true
                }
            }
        }
        dialog.setOnDismissListener { work.cancel() }
        dialog.show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = false
            setOnClickListener {
                val pipeline = draft ?: return@setOnClickListener
                savePipelines(loadPipelines() + pipeline)
                renderList()
                dialog.dismiss()
                open(pipeline)
            }
        }
    }

    private fun showSettings() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(12))
        }
        val settingsScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        remoteSection(content, settingsScope)
        label(content, "Backup", 22f)
        button(content, "Export all pipelines and settings…") { exportDialog(loadPipelines(), withSettings = true) }
        button(content, "Import from file…") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT)
        }
        label(content, "Mobile data for model downloads", 22f)
        val policy = spinner(content, listOf("Ask each time", "Always allow", "Never (Wi-Fi only)"),
            policies.indexOf(mobileDataPolicy).coerceAtLeast(0)) { mobileDataPolicy = policies[it] }
        val status = label(content, "", 14f).apply { accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val download = button(content, "Download models for all pipelines") { }
        download.setOnClickListener {
            download.isEnabled = false
            settingsScope.launch {
                try {
                    status.text = prepare(loadPipelines().flatMap { it.steps }) { status.text = it }
                    policy.select(policies.indexOf(mobileDataPolicy).coerceAtLeast(0))
                } finally {
                    download.isEnabled = true
                }
            }
        }
        MaterialAlertDialogBuilder(this).setTitle("Settings")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Done", null)
            .setOnDismissListener { settingsScope.cancel() }
            .show()
    }

    /** Global default for OpenAI-compatible steps: sign in with OpenRouter, or point at any server (Ollama, k3s...). Steps override per step. */
    private fun remoteSection(root: LinearLayout, settingsScope: CoroutineScope) {
        label(root, "Remote AI (default for all remote steps)", 22f)
        label(root, "Set once here; remote steps with an empty base URL use it. A step can still override it.", 14f)
        var p = Provider.load(this)
        val status = label(root, "", 14f)
        val url = edit(root, "Base URL, e.g. ${OpenRouterAuth.BASE_URL}", p.baseUrl, InputType.TYPE_TEXT_VARIATION_URI) { v -> p = p.copy(baseUrl = v); p.save(this) }
        val key = edit(root, "API key (filled in by sign-in, or paste one)", p.apiKey, InputType.TYPE_TEXT_VARIATION_PASSWORD) { v -> p = p.copy(apiKey = v); p.save(this) }
        edit(root, "Default model, e.g. openai/gpt-4o-mini", p.model) { v -> p = p.copy(model = v); p.save(this) }
        fun refresh() { status.text = if (p.apiKey.isBlank()) "Not signed in." else "✓ Key saved for ${runCatching { URI(p.baseUrl.trim()).host }.getOrNull() ?: "no URL"}." }
        refresh()
        button(root, "Sign in with OpenRouter", filled = true) {
            status.text = "Waiting for the browser sign-in…"
            settingsScope.launch {
                try { val k = OpenRouterAuth.signIn(this@MainActivity); url.setText(OpenRouterAuth.BASE_URL); key.setText(k) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { status.text = "Sign-in failed: ${e.message ?: e.javaClass.simpleName}"; return@launch }
                refresh()
            }
        }
        button(root, "Sign out (clear key)") { key.setText(""); refresh() }
    }

    private fun renderList() {
        val list = list ?: return
        list.removeAllViews()
        val pipelines = loadPipelines()
        if (pipelines.isEmpty()) label(list, "Create a pipeline to run the same steps on text or images.", 14f)
        for (p in pipelines) {
            val content = row(card(list, click = { open(p) })).apply { gravity = Gravity.CENTER_VERTICAL }
            val summary = column(content).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            label(summary, p.name, 17f).setTextColor(accent)
            label(summary, p.summary(), 13f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
            content.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = "More"
                isAllCaps = false
                minHeight = dp(48)
                contentDescription = "More actions for ${p.name}"
                setOnClickListener { anchor ->
                    PopupMenu(this@MainActivity, anchor).apply {
                        menu.add(0, 1, 0, "Duplicate")
                        menu.add(0, 2, 1, "Export this pipeline…")
                        setOnMenuItemClickListener { item ->
                            if (item.itemId == 1) {
                                savePipelines(loadPipelines() + p.copy(id = java.util.UUID.randomUUID().toString(), name = "${p.name} copy"))
                                renderList()
                            } else {
                                exportDialog(listOf(p), withSettings = false)
                            }
                            true
                        }
                        show()
                    }
                }
            })
        }
    }

    private var pendingExport = ""

    private fun exportDialog(pipelines: List<Pipeline>, withSettings: Boolean) {
        val keys = MaterialCheckBox(this).apply { text = "Include API keys (anyone with the file can use them)"; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        MaterialAlertDialogBuilder(this).setTitle("Export").setView(keys).setNegativeButton("Cancel", null)
            .setPositiveButton("Choose file…") { _, _ ->
                pendingExport = Backup.export(pipelines, if (withSettings) Provider.load(this) else null, if (withSettings) mobileDataPolicy else null, keys.isChecked)
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json").putExtra(Intent.EXTRA_TITLE, "ai-pipelines.json"), EXPORT)
            }.show()
    }

    @Deprecated("Activity result API needs AndroidX; this app is plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data?.takeIf { resultCode == RESULT_OK } ?: run { pendingExport = ""; return }
        try {
            if (requestCode == EXPORT) {
                contentResolver.openOutputStream(uri)!!.use { it.write(pendingExport.toByteArray()) }
                android.widget.Toast.makeText(this, "Exported", android.widget.Toast.LENGTH_SHORT).show()
            } else if (requestCode == IMPORT) confirmImport(Backup.read(readSmallFile(uri)))
        } catch (e: Exception) { // bad JSON, wrong file, unreadable uri
            android.widget.Toast.makeText(this, "Failed: ${e.message ?: e.javaClass.simpleName}", android.widget.Toast.LENGTH_LONG).show()
        } finally { pendingExport = "" } // may hold keys
    }

    private fun readSmallFile(uri: android.net.Uri): String {
        val bytes = contentResolver.openInputStream(uri)!!.use { it.readNBytes(MAX_IMPORT + 1) }
        require(bytes.size <= MAX_IMPORT) { "File is too big to be an export" }
        return String(bytes)
    }

    private fun confirmImport(i: Backup.Imported) {
        val msg = "Add ${i.pipelines.size} pipeline(s) (existing ones are kept)." +
            (i.remote?.let { "\n\nReplace Remote AI with ${runCatching { java.net.URI(it.baseUrl.trim()).host }.getOrNull() ?: "no URL"}, ${if (it.apiKey.isBlank()) "without a key (sign in again)" else "with the key from the file"}." } ?: "") +
            (i.mobileData?.takeIf { it in policies }?.let { "\n\nSet mobile data to \"$it\"." } ?: "")
        MaterialAlertDialogBuilder(this).setTitle("Import").setMessage(msg).setNegativeButton("Cancel", null).setPositiveButton("Import") { _, _ ->
            savePipelines(loadPipelines() + i.pipelines)
            i.remote?.save(this) // replaced as a unit: the old key never follows an imported base URL
            i.mobileData?.takeIf { it in policies }?.let { mobileDataPolicy = it }
            recreate()
        }.show()
    }

    private companion object { const val EXPORT = 1; const val IMPORT = 2; const val MAX_IMPORT = 2_000_000 }
}
