/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.tokenization

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** PetalOS Settings colours and spacing, shared by the phone and watch handoff screens. */
class WalletAppearance(private val context: Context) {
    private val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val canvas = color(if (dark) 0xFF0A0B10 else 0xFFF6F6FA)
    val surface = color(if (dark) 0xFF191B23 else 0xFFFCFCFF)
    val ink = color(if (dark) 0xFFF5F5F8 else 0xFF171921)
    val secondary = color(if (dark) 0xFFB9BAC4 else 0xFF646A79)
    val accent = color(if (dark) 0xFFB9A5FF else 0xFF6844D6)
    val onAccent = color(if (dark) 0xFF211442 else 0xFFFFFFFF)
    val selected = color(if (dark) 0xFF3B3156 else 0xFFECE7FF)
    val rim = color(if (dark) 0xFF444854 else 0xFFE5E5ED)

    private fun color(value: Long) = value.toInt()
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun shape(fill: Int, radius: Int = 22, border: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (border != null) setStroke(dp(1), border)
    }

    fun panel(padding: Int = 20): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
        background = shape(surface)
    }

    fun text(value: CharSequence, size: Float = 16f, muted: Boolean = false, bold: Boolean = false): TextView = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(if (muted) secondary else ink)
        setLinkTextColor(accent)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    fun button(label: CharSequence, primary: Boolean): Button = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(secondary, if (primary) onAccent else accent)
        ))
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(if (primary) selected else surface, 18))
            addState(intArrayOf(), shape(if (primary) accent else selected, 18))
        }
        minHeight = dp(52)
        gravity = Gravity.CENTER
    }

    fun field(input: EditText) {
        input.setTextColor(ink)
        input.setHintTextColor(secondary)
        input.background = shape(surface, 14, rim)
        input.setPadding(dp(16), dp(12), dp(16), dp(12))
        input.minHeight = dp(52)
        input.textSize = 16f
    }

    fun space(height: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }
}
