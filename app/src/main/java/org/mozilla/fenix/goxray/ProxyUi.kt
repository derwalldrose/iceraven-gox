/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.R as appcompatR
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.R as materialR
import mozilla.components.ui.icons.R as iconsR

/**
 * Small view kit for the proxy pages: full-screen edge-to-edge pages with a top bar, Material 3
 * colours from the app theme, section cards, switch / choice / text rows. Views are built from
 * the caller's (activity) context so they get the app theme.
 */
internal class ProxyUi(val context: Context) {
    private val density = context.resources.displayMetrics.density
    fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpf(v: Int): Float = v * density

    private fun attr(id: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(id, value, true)) return fallback
        return if (value.resourceId != 0) {
            runCatching { context.getColorStateList(value.resourceId).defaultColor }.getOrDefault(fallback)
        } else {
            value.data
        }
    }

    val background = attr(android.R.attr.colorBackground, Color.WHITE)
    val isLight = ColorUtils.calculateLuminance(background) > 0.5
    val surface = attr(materialR.attr.colorSurface, background)
    val container = attr(materialR.attr.colorSurfaceContainer, if (isLight) 0xFFEFEDF1.toInt() else 0xFF211F26.toInt())
    val containerLow = attr(materialR.attr.colorSurfaceContainerLow, if (isLight) 0xFFF6F4F8.toInt() else 0xFF1C1B1F.toInt())
    val containerHigh = attr(materialR.attr.colorSurfaceContainerHigh, if (isLight) 0xFFE9E7EC.toInt() else 0xFF2B2930.toInt())
    val containerHighest = attr(materialR.attr.colorSurfaceContainerHighest, if (isLight) 0xFFE3E1E6.toInt() else 0xFF36343B.toInt())
    val onSurface = attr(materialR.attr.colorOnSurface, if (isLight) Color.BLACK else Color.WHITE)
    val onSurfaceVariant = attr(materialR.attr.colorOnSurfaceVariant, Color.GRAY)
    val primary = attr(appcompatR.attr.colorPrimary, 0xFF7542E5.toInt())
    val onPrimary = attr(materialR.attr.colorOnPrimary, Color.WHITE)
    val primaryContainer = attr(materialR.attr.colorPrimaryContainer, 0xFFE9DDFF.toInt())
    val onPrimaryContainer = attr(materialR.attr.colorOnPrimaryContainer, Color.BLACK)
    val outlineVariant = attr(materialR.attr.colorOutlineVariant, Color.LTGRAY)
    val error = attr(appcompatR.attr.colorError, 0xFFB3261E.toInt())
    val success = if (isLight) 0xFF1B7F3B.toInt() else 0xFF7FD69A.toInt()
    val warning = if (isLight) 0xFF9A6700.toInt() else 0xFFFFC66D.toInt()
    val lp: LinearLayout.LayoutParams get() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    fun rounded(color: Int, radius: Int, stroke: Int = 0, strokeWidth: Int = 0): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dpf(radius)
        setColor(color)
        if (strokeWidth > 0) setStroke(dp(strokeWidth), stroke)
    }

    /** [content] with a ripple clipped to [radius]. */
    fun ripple(content: Drawable?, radius: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(onSurface, 0x26)), content, rounded(Color.WHITE, radius))

    private fun borderlessRipple(): Drawable = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(onSurface, 0x26)), null, null)

    fun text(value: CharSequence, size: Float = 15f, color: Int = onSurface, bold: Boolean = false): TextView = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun note(value: CharSequence): TextView = text(value, 12.5f, onSurfaceVariant).apply {
        setPadding(dp(16), dp(6), dp(16), dp(6))
        setLineSpacing(0f, 1.15f)
    }

    fun iconButton(icon: Int, description: String, tint: Int = onSurface, onClick: (View) -> Unit): ImageView = ImageView(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(tint)
        contentDescription = description
        scaleType = ImageView.ScaleType.CENTER
        background = borderlessRipple()
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setOnClickListener(onClick)
    }

    fun textButton(label: String, filled: Boolean = false, onClick: (View) -> Unit): TextView = text(label, 14f, if (filled) onPrimary else primary, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(40)
        setPadding(dp(16), 0, dp(16), 0)
        background = ripple(if (filled) rounded(primary, 20) else null, 20)
        setOnClickListener(onClick)
    }

    /** A pill-shaped chip; [selected] uses the primary container colour. */
    fun chip(label: String, selected: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)? = null): TextView =
        text(label, 13.5f, if (selected) onPrimaryContainer else onSurface, bold = selected).apply {
            gravity = Gravity.CENTER
            minHeight = dp(34)
            setPadding(dp(14), 0, dp(14), 0)
            background = ripple(
                if (selected) rounded(primaryContainer, 10) else rounded(Color.TRANSPARENT, 10, outlineVariant, 1),
                10,
            )
            setOnClickListener { onClick() }
            onLongClick?.let { l -> setOnLongClickListener { l(); true } }
        }

    fun chipRow(): Pair<HorizontalScrollView, LinearLayout> {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        return scroll to row
    }

    fun addChip(row: LinearLayout, chip: View) {
        row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
    }

    /** A small coloured label, e.g. a latency. */
    fun pill(label: String, color: Int): TextView = text(label, 12f, color, bold = true).apply {
        setPadding(dp(8), dp(2), dp(8), dp(2))
        background = rounded(ColorUtils.setAlphaComponent(color, 0x22), 8)
    }

    /** Section title plus a rounded card; returns the card to add rows to. */
    fun section(parent: LinearLayout, title: String?): LinearLayout {
        val titleView = if (!title.isNullOrEmpty()) {
            text(title, 13.5f, primary, bold = true).apply { setPadding(dp(28), dp(18), dp(28), dp(8)) }.also { parent.addView(it, lp) }
        } else {
            null
        }
        val card = LinearLayout(context).apply {
            // The title, so callers can hide a whole section.
            tag = titleView
            orientation = LinearLayout.VERTICAL
            background = rounded(containerLow, 20)
            clipToOutline = true
            setPadding(0, dp(4), 0, dp(4))
        }
        parent.addView(card, lp.apply { setMargins(dp(16), if (title.isNullOrEmpty()) dp(12) else 0, dp(16), 0) })
        return card
    }

    /** A list row: title, optional summary, optional trailing view. */
    fun row(
        title: CharSequence,
        summary: CharSequence? = null,
        trailing: View? = null,
        onClick: ((View) -> Unit)? = null,
    ): Row {
        val titleView = text(title, 16f)
        val summaryView = text(summary ?: "", 13f, onSurfaceVariant).apply {
            visibility = if (summary.isNullOrEmpty()) View.GONE else View.VISIBLE
            setLineSpacing(0f, 1.1f)
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(summaryView)
        }
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(10), dp(if (trailing != null) 12 else 16), dp(10))
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            trailing?.let { addView(it) }
            if (onClick != null) {
                background = ripple(null, 0)
                setOnClickListener(onClick)
            }
        }
        return Row(view, titleView, summaryView)
    }

    class Row(val view: LinearLayout, val title: TextView, val summary: TextView) {
        fun summary(text: CharSequence?) {
            summary.text = text ?: ""
            summary.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    /** A row with a Material switch; tapping the row toggles it. */
    fun switchRow(card: LinearLayout, title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit = {}): MaterialSwitch {
        val switch = MaterialSwitch(context).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
        val r = row(title, summary, switch) { switch.toggle() }
        switch.contentDescription = title
        card.addView(r.view, lp)
        return switch
    }

    /** A row showing the chosen option; tapping opens a single-choice list. */
    fun choiceRow(card: LinearLayout, title: String, options: List<Pair<String, String>>, value: String, onChange: (String) -> Unit = {}): Choice {
        val all = if (options.any { it.first == value }) options else options + (value to value)
        val choice = Choice(all, value)
        val r = row(title, choice.label())
        r.view.background = ripple(null, 0)
        r.view.setOnClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setSingleChoiceItems(all.map { it.second }.toTypedArray(), all.indexOfFirst { it.first == choice.value }) { d, which ->
                    choice.value = all[which].first
                    r.summary(choice.label())
                    d.dismiss()
                    onChange(choice.value)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        choice.row = r
        card.addView(r.view, lp)
        return choice
    }

    class Choice(private val options: List<Pair<String, String>>, var value: String) {
        var row: Row? = null
        fun label(): String = options.firstOrNull { it.first == value }?.second ?: value
    }

    enum class Kind { TEXT, URI, NUMBER, MULTI, PASSWORD }

    /** A labelled text field with an inline error line, inside a card. */
    fun field(card: LinearLayout, label: String, value: String, hint: String = "", kind: Kind = Kind.TEXT, helper: String? = null): Field {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        box.addView(text(label, 12.5f, onSurfaceVariant, bold = true).apply { setPadding(dp(4), 0, 0, dp(6)) }, lp)
        val input = android.widget.EditText(context).apply {
            setText(value)
            this.hint = hint
            textSize = 15f
            setTextColor(onSurface)
            setHintTextColor(ColorUtils.setAlphaComponent(onSurfaceVariant, 0x99))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(containerHighest, 12, primary, 2))
                addState(intArrayOf(), rounded(containerHighest, 12))
            }
            inputType = when (kind) {
                Kind.NUMBER -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                Kind.MULTI -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                Kind.PASSWORD -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                Kind.URI -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                Kind.TEXT -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            if (kind == Kind.MULTI) {
                minLines = 2
                maxLines = 8
                gravity = Gravity.TOP or Gravity.START
            } else {
                isSingleLine = true
            }
        }
        box.addView(input, lp)
        val helperView = text(helper ?: "", 12f, onSurfaceVariant).apply {
            setPadding(dp(4), dp(4), 0, 0)
            visibility = if (helper.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        box.addView(helperView, lp)
        card.addView(box, lp)
        val f = Field(box, input, helperView, helper.orEmpty(), error, onSurfaceVariant)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = f.error(null)
        })
        return f
    }

    class Field(val view: View, val input: android.widget.EditText, private val helperView: TextView, private val helper: String, private val errorColor: Int, private val helperColor: Int) {
        val value: String get() = input.text.toString().trim()
        val raw: String get() = input.text.toString()
        var visible: Boolean
            get() = view.visibility == View.VISIBLE
            set(v) { view.visibility = if (v) View.VISIBLE else View.GONE }

        /** Shows [message] under the field in the error colour; null restores the helper text. */
        fun error(message: String?) {
            if (message == null) {
                helperView.text = helper
                helperView.setTextColor(helperColor)
                helperView.visibility = if (helper.isEmpty()) View.GONE else View.VISIBLE
            } else {
                helperView.text = message
                helperView.setTextColor(errorColor)
                helperView.visibility = View.VISIBLE
                input.requestFocus()
            }
        }
    }

    /** A thin divider inside a card. */
    fun divider(card: LinearLayout) {
        card.addView(View(context).apply { setBackgroundColor(ColorUtils.setAlphaComponent(outlineVariant, 0x80)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { setMargins(dp(16), 0, dp(16), 0) })
    }

    fun toast(message: String, long: Boolean = false) {
        Toast.makeText(context, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    fun confirm(message: String, positive: String, title: String? = null, onYes: () -> Unit) {
        MaterialAlertDialogBuilder(context)
            .apply { if (title != null) setTitle(title) }
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(positive) { _, _ -> onYes() }
            .show()
    }

    /** A popup menu at [anchor] with [items] (label to action); null labels are skipped. */
    fun menu(anchor: View, items: List<Pair<String, () -> Unit>?>) {
        val shown = items.filterNotNull()
        PopupMenu(context, anchor).apply {
            shown.forEachIndexed { i, (label, _) -> menu.add(0, i, i, label) }
            setOnMenuItemClickListener { item ->
                shown[item.itemId].second()
                true
            }
        }.show()
    }

    /** Play (triangle) or stop (rounded square) icon, drawn so no resource is needed. */
    class PlayStopDrawable(private val color: Int, var playing: Boolean) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        override fun draw(canvas: Canvas) {
            paint.color = color
            val b = bounds
            val s = minOf(b.width(), b.height()) * 0.36f
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            if (playing) {
                val r = s * 0.16f
                canvas.drawRoundRect(cx - s * 0.75f, cy - s * 0.75f, cx + s * 0.75f, cy + s * 0.75f, r, r, paint)
            } else {
                val path = Path().apply {
                    moveTo(cx - s * 0.6f, cy - s)
                    lineTo(cx + s, cy)
                    lineTo(cx - s * 0.6f, cy + s)
                    close()
                }
                canvas.drawPath(path, paint)
            }
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * A full-screen page in its own window: top bar with back, [title] and actions; [content] in a
     * scroll view (unless [scroll] is false, then [body] is used as is); optional [footer].
     * The page draws behind the system bars and pads itself by their insets and the keyboard.
     */
    inner class Page(title: String, scroll: Boolean = true) {
        val dialog = ComponentDialog(context, android.R.style.Theme_Material_NoActionBar)
        private val titleView = text(title, 22f).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        private val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(4), 0, dp(4), 0)
            addView(iconButton(iconsR.drawable.mozac_ic_back_24, "返回") { requestClose() })
            addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            addView(actions)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        val body: FrameLayout = FrameLayout(context)
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        private val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            addView(topBar, lp)
            addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(footer, lp)
        }

        /** Called on back / the back arrow; return false to stay on the page. */
        var onCloseRequest: () -> Boolean = { true }
        /** Called once after the page closed for any reason. */
        var onClosed: () -> Unit = {}

        init {
            if (scroll) {
                body.addView(ScrollView(context).apply {
                    isFillViewport = true
                    // Takes the first focus, so a page with fields does not open on the keyboard.
                    isFocusableInTouchMode = true
                    descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
                    addView(content)
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            var footerBase = -1
            ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                topBar.setPadding(dp(4), bars.top, dp(4), 0)
                topBar.minimumHeight = dp(64) + bars.top
                if (footer.visibility == View.VISIBLE) {
                    // The footer's background runs behind the navigation bar; the keyboard pushes it up.
                    if (footerBase < 0) footerBase = footer.paddingBottom
                    val keyboard = ime.bottom > bars.bottom
                    footer.setPadding(footer.paddingLeft, footer.paddingTop, footer.paddingRight, footerBase + if (keyboard) 0 else bars.bottom)
                    v.setPadding(bars.left, 0, bars.right, if (keyboard) ime.bottom else 0)
                } else {
                    v.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime.bottom))
                }
                insets
            }
            dialog.onBackPressedDispatcher.addCallback(dialog, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = requestClose()
            })
            dialog.setOnDismissListener { onClosed() }
        }

        fun title(text: String) { titleView.text = text }

        fun action(icon: Int, description: String, onClick: (View) -> Unit): ImageView =
            iconButton(icon, description, onClick = onClick).also { actions.addView(it) }

        fun textAction(label: String, onClick: (View) -> Unit): TextView =
            textButton(label, filled = true, onClick = onClick).also {
                actions.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            }

        fun requestClose() {
            if (onCloseRequest()) dialog.dismiss()
        }

        /** Closes without asking [onCloseRequest]. */
        fun close() = dialog.dismiss()

        /** Scrolls the content to the top, e.g. to show an error banner. */
        fun scrollToTop() {
            (body.getChildAt(0) as? ScrollView)?.smoothScrollTo(0, 0)
        }

        fun show() {
            dialog.setContentView(root)
            dialog.window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundDrawable(ColorDrawable(surface))
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                // Below Android 11 the keyboard is only reported as an inset with adjustResize.
                @Suppress("DEPRECATION")
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
                WindowCompat.enableEdgeToEdge(this)
                WindowCompat.getInsetsController(this, decorView).apply {
                    isAppearanceLightStatusBars = isLight
                    isAppearanceLightNavigationBars = isLight
                }
            }
            dialog.show()
        }
    }

    /** A red banner for form errors, hidden until [show]n. */
    fun banner(parent: LinearLayout): TextView = text("", 14f, error).apply {
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = rounded(ColorUtils.setAlphaComponent(this@ProxyUi.error, 0x1F), 16)
        visibility = View.GONE
        parent.addView(this, lp.apply { setMargins(dp(16), dp(8), dp(16), 0) })
    }
}

/** Shows [message] in a banner made by [ProxyUi.banner], or hides it for null. */
internal fun TextView.showBanner(message: String?) {
    text = message.orEmpty()
    visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
}
