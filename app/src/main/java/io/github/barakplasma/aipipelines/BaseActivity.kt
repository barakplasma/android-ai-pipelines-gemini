package io.github.barakplasma.aipipelines

import android.app.Activity
import android.os.Bundle
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.WindowInsets
import android.widget.*
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.coroutines.resume

/** Shared Material 3 UI helpers, pipeline storage, network checks and the mobile-data download policy. */
abstract class BaseActivity : Activity() {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    protected val prefs by lazy { getSharedPreferences("pipelines", MODE_PRIVATE) }
    // Theme colors (follow wallpaper + light/dark). Lazy: read only after DynamicColors has themed this activity.
    private fun themeColor(attr: Int) = MaterialColors.getColor(this, attr, 0)
    protected val accent by lazy { themeColor(com.google.android.material.R.attr.colorPrimary) }
    protected val warn by lazy { themeColor(com.google.android.material.R.attr.colorTertiary) }
    protected val danger by lazy { themeColor(com.google.android.material.R.attr.colorError) }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this) // before any view is created
        super.onCreate(savedInstanceState)
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    // --- storage ---
    protected fun loadPipelines(): MutableList<Pipeline> {
        val stored = prefs.getString("pipelines", null)
        val pipelines = PipelinesJson.decode(stored).toMutableList()
        if (stored.isNullOrBlank()) savePipelines(pipelines)
        return pipelines
    }
    protected fun savePipelines(p: List<Pipeline>) = prefs.edit().putString("pipelines", PipelinesJson.encode(p)).apply()

    // --- network + mobile data policy ("ask" | "allow" | "never") ---
    protected var mobileDataPolicy: String
        get() = prefs.getString("mobileData", "ask") ?: "ask"
        set(v) { prefs.edit().putString("mobileData", v).apply() }

    /** (online, metered). Metered = mobile data or a hotspot the system treats as costly. */
    protected fun network(): Pair<Boolean, Boolean> {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false to false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) to cm.isActiveNetworkMetered
    }

    /** Asks (unless remembered) whether downloading on mobile data is OK. "Remember" stores allow/never. */
    protected suspend fun allowMobileData(what: String): Boolean = when (mobileDataPolicy) {
        "allow" -> true
        "never" -> false
        else -> suspendCancellableCoroutine { c ->
            val remember = MaterialCheckBox(this).apply { text = "Remember my choice"; setPadding(dp(8), dp(8), dp(8), dp(8)) }
            val d = MaterialAlertDialogBuilder(this).setTitle("Download on mobile data?").setMessage("$what\n\nYou're on mobile data.")
                .setView(remember)
                .setPositiveButton("Download now") { _, _ -> if (remember.isChecked) mobileDataPolicy = "allow"; c.resume(true) }
                .setNegativeButton("Not now") { _, _ -> if (remember.isChecked) mobileDataPolicy = "never"; c.resume(false) }
                .setOnCancelListener { c.resume(false) }.show()
            c.invokeOnCancellation { d.dismiss() }
        }
    }

    /** Downloads models for [steps] that need one. Returns a status line for the UI. */
    protected suspend fun prepare(steps: List<Step>, progress: (String) -> Unit): String {
        val readiness = steps.filter { it.enabled }.distinct().map { it to Runners.readiness(this, it) }
        val needed = readiness.filter { it.second.state == Ready.DOWNLOAD }
        val unavailable = readiness.filter { it.second.state == Ready.UNAVAILABLE }
        val unavailableMessage = unavailable.joinToString("\n") { "${it.first.kind.label}: ${it.second.message}" }
        if (needed.isEmpty()) return unavailableMessage.ifEmpty { "✓ Enabled steps have their models (or need none)." }
        val list = needed.joinToString("\n") { "• ${it.first.kind.label}: ${it.second.message}" }
        val (online, metered) = network()
        if (!online) return "⬇ Models needed, but there's no internet:\n$list"
        if (metered && !allowMobileData("These steps need models before they can run:\n\n$list"))
            return "⬇ Models not downloaded (mobile data not allowed). Try again on Wi-Fi:\n$list"
        val failed = unavailableMessage.takeIf { it.isNotEmpty() }?.let { mutableListOf(it) } ?: mutableListOf()
        for ((n, pair) in needed.withIndex()) {
            progress("Downloading ${n + 1}/${needed.size}: ${pair.first.kind.label}… keep the app open.")
            try { Runners.prepare(this, pair.first) { percent -> if (percent != null) progress("Downloading ${pair.first.kind.label} · $percent%") } } catch (e: CancellationException) { throw e } catch (e: Exception) { failed += "${pair.first.kind.label}: ${e.message ?: e.javaClass.simpleName}" }
        }
        return if (failed.isEmpty()) "✓ Models downloaded." else "Some downloads failed:\n" + failed.joinToString("\n")
    }

    // --- view helpers ---
    protected fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    protected fun languageLabel(code: String) = "${Locale.forLanguageTag(code).displayLanguage} ($code)"
    protected fun screen(): LinearLayout {
        val scroll = ScrollView(this).apply { isFillViewport = true; setBackgroundColor(themeColor(com.google.android.material.R.attr.colorSurface)) }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(root); setContentView(scroll)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(dp(16) + bars.left, dp(16) + bars.top, dp(16) + bars.right, dp(16) + bars.bottom); insets
        }
        return root
    }
    /** A Material card; returns its inner vertical layout, so callers add children to it. Click listeners go on the card (ripple + state). */
    protected fun card(parent: LinearLayout, click: (() -> Unit)? = null): LinearLayout {
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12)) }
        MaterialCardView(this).apply {
            addView(inner)
            click?.let { setOnClickListener { _ -> it() } }
            parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        return inner
    }
    protected fun column(parent: LinearLayout) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; parent.addView(this) }
    protected fun row(parent: LinearLayout) = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; parent.addView(this) }
    /** [size] picks the Material type style (28 headline, 22 title, 16+ body large, 14 body, smaller = small). */
    protected fun label(parent: LinearLayout, value: String, size: Float = 16f) = MaterialTextView(this).apply {
        text = value; setPadding(0, dp(6), 0, dp(6))
        isAccessibilityHeading = size >= 20
        setTextAppearance(when {
            size >= 26 -> com.google.android.material.R.style.TextAppearance_Material3_HeadlineMedium
            size >= 20 -> com.google.android.material.R.style.TextAppearance_Material3_TitleLarge
            size >= 16 -> com.google.android.material.R.style.TextAppearance_Material3_BodyLarge
            size >= 14 -> com.google.android.material.R.style.TextAppearance_Material3_BodyMedium
            else -> com.google.android.material.R.style.TextAppearance_Material3_BodySmall
        })
        parent.addView(this)
    }
    /** Outlined by default; [filled] for the one primary action on a screen. */
    protected fun button(parent: LinearLayout, value: String, filled: Boolean = false, action: () -> Unit) =
        MaterialButton(this, null, if (filled) com.google.android.material.R.attr.materialButtonStyle else com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = value; isAllCaps = false; minHeight = dp(48); parent.addView(this); setOnClickListener { action() }
        }
    /** Outlined text field with a floating label; password fields get a show/hide toggle. Returns the inner edit text. */
    protected fun edit(parent: LinearLayout, hint: String, value: String, variation: Int = 0, onChange: (String) -> Unit): TextInputEditText {
        val layout = TextInputLayout(this).apply { this.hint = hint }
        val field = TextInputEditText(layout.context).apply { // layout.context carries the text-field theme overlay
            setText(value); inputType = InputType.TYPE_CLASS_TEXT or variation
            if (variation == InputType.TYPE_TEXT_FLAG_MULTI_LINE) minLines = 3
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(e: Editable?) = onChange(e.toString())
            })
        }
        layout.addView(field)
        if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD) layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        parent.addView(layout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) })
        return field
    }
    /** Material exposed dropdown. Unlike the old Spinner it only calls [onPick] when the user picks; set the initial value with [select]. */
    protected fun spinner(parent: LinearLayout, labels: List<String>, selected: Int, onPick: (Int) -> Unit): MaterialAutoCompleteTextView {
        val layout = TextInputLayout(this, null, com.google.android.material.R.attr.textInputOutlinedExposedDropdownMenuStyle)
        val field = MaterialAutoCompleteTextView(layout.context).apply {
            inputType = InputType.TYPE_NULL; tag = labels
            setSimpleItems(labels.toTypedArray())
            select(selected)
            setOnItemClickListener { _, _, pos, _ -> onPick(pos) }
        }
        layout.addView(field)
        parent.addView(layout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) })
        return field
    }
    protected fun AutoCompleteTextView.select(index: Int) = setText((tag as List<*>).getOrNull(index) as String? ?: "", false) // false: don't filter the list to this item
}
