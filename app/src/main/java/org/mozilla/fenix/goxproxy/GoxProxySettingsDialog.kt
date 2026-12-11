/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxproxy

import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.fenix.R
import org.mozilla.fenix.ext.components

/** Settings dialog for the proxy address and the direct-site list. */
object GoxProxySettingsDialog {
    private const val PADDING_DP = 20

    /** Summary line for the settings entry: the proxy host, or "Off". */
    fun summary(context: Context): String {
        val prefix = GoxProxy.prefix(context.components.settings)
        return prefix?.let { ProxyRouting.hostOf(it) } ?: context.getString(R.string.gox_proxy_settings_off)
    }

    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val pad = (PADDING_DP * context.resources.displayMetrics.density).toInt()

        val prefixField =
            EditText(context).apply {
                hint = context.getString(R.string.gox_proxy_prefix_hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                isSingleLine = true
                setText(settings.goxProxyPrefix)
            }
        val sitesField =
            EditText(context).apply {
                hint = context.getString(R.string.gox_proxy_direct_hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_VARIATION_URI
                minLines = 2
                setText(ProxyRouting.parseSites(settings.goxDirectSites).joinToString(", "))
            }
        val note =
            TextView(context).apply {
                text = context.getString(R.string.gox_proxy_settings_note)
                setPadding(0, pad / 2, 0, 0)
            }
        val layout =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                addView(prefixField, lp)
                addView(sitesField, lp)
                addView(note, lp)
            }

        val dialog =
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.gox_proxy_settings_title)
                .setView(layout)
                .setNegativeButton(android.R.string.cancel) { d: DialogInterface, _ -> d.cancel() }
                .setNeutralButton(R.string.gox_proxy_settings_reset, null)
                .setPositiveButton(R.string.gox_doh_save, null)
                .create()

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                sitesField.setText(ProxyRouting.parseSites(ProxyRouting.DEFAULT_DIRECT_SITES).joinToString(", "))
            }
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val rawPrefix = prefixField.text.toString().trim()
                val prefix = ProxyRouting.normalizePrefix(rawPrefix)
                if (rawPrefix.isNotEmpty() && prefix == null) {
                    prefixField.error = context.getString(R.string.gox_proxy_settings_invalid)
                    return@setOnClickListener
                }
                settings.goxProxyPrefix = prefix.orEmpty()
                settings.goxDirectSites = ProxyRouting.parseSites(sitesField.text.toString()).joinToString(",")
                dialog.dismiss()
                onSaved()
            }
        }
        dialog.show()
    }
}
