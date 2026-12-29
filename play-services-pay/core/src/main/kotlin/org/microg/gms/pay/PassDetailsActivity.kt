/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.pay

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.WriterException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.pay.core.R
import org.microg.gms.tapandpay.backend.PassesRepository
import org.microg.gms.tapandpay.tokenization.WalletAppearance

class PassDetailsActivity : Activity() {
    private val screenScope = CoroutineScope(Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        title = getString(R.string.wallet_pass_details)
        val appearance = WalletAppearance(this)
        window.statusBarColor = appearance.canvas
        window.navigationBarColor = appearance.canvas
        val scroll = ScrollView(this).apply { setBackgroundColor(appearance.canvas) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(appearance.dp(24), appearance.dp(28), appearance.dp(24), appearance.dp(24))
        }
        scroll.addView(content)
        setContentView(scroll)
        content.addView(appearance.text("WALLET · PASS", 13f, muted = true, bold = true))
        content.addView(appearance.space(12))
        content.addView(appearance.text(getString(R.string.wallet_pass_details), 30f, bold = true))
        content.addView(appearance.space(10))
        content.addView(appearance.text("Show the code at the entrance or checkout.", 16f, muted = true))
        content.addView(appearance.space(24))
        val status = appearance.panel().apply {
            addView(appearance.text(getString(R.string.wallet_pass_loading), 16f, muted = true))
        }
        content.addView(status)
        val passId = intent.getStringExtra("VALUABLE_ID")
        val groupId = intent.getStringExtra("GROUP_ID")
        screenScope.launch {
            val cards = try {
                withContext(Dispatchers.IO) {
                    PassesRepository.details(this@PassDetailsActivity, passId, groupId).map { it to barcode(it) }
                }
            } catch (e: Exception) {
                Log.w("GmsPay", "Pass details unavailable", e)
                emptyList()
            }
            content.removeView(status)
            if (cards.isEmpty()) {
                content.addView(appearance.panel().apply {
                    addView(appearance.text(getString(R.string.wallet_pass_missing), 16f))
                })
                return@launch
            }
            for ((detail, bitmap) in cards) {
                val panel = appearance.panel()
                detail.title?.let {
                    panel.addView(appearance.text(it, 22f, bold = true))
                    panel.addView(appearance.space(8))
                }
                detail.subtitle?.let {
                    panel.addView(appearance.text(it, 15f, muted = true))
                    panel.addView(appearance.space(16))
                }
                if (bitmap != null) {
                    panel.addView(ImageView(this@PassDetailsActivity).apply {
                        setImageBitmap(bitmap)
                        adjustViewBounds = true
                        setPadding(appearance.dp(16), appearance.dp(16), appearance.dp(16), appearance.dp(16))
                        setBackgroundColor(Color.WHITE)
                        contentDescription = getString(R.string.wallet_pass_barcode)
                    }, LinearLayout.LayoutParams(-1, -2))
                    panel.addView(appearance.space(16))
                }
                val text = detail.alternateText?.takeIf { it.isNotBlank() }
                    ?: detail.value?.takeIf { detail.format == 19 }
                    ?: if (bitmap == null) getString(R.string.wallet_pass_code_unavailable) else null
                if (text != null) panel.addView(appearance.text(text, 16f, bold = true).apply {
                    textAlignment = android.view.View.TEXT_ALIGNMENT_CENTER
                })
                content.addView(panel)
                content.addView(appearance.space(12))
            }
            Log.d("GmsPay", "Pass detail rendered: staticBarcode=" + cards.any { it.second != null })
        }
    }

    override fun onDestroy() {
        screenScope.cancel()
        super.onDestroy()
    }

    private fun barcode(detail: PassesRepository.Detail): Bitmap? {
        val value = detail.value?.takeIf { it.isNotBlank() && it.length <= 4096 } ?: return null
        val format = when (detail.format) {
            2 -> BarcodeFormat.AZTEC
            3 -> BarcodeFormat.CODE_39
            5 -> BarcodeFormat.CODE_128
            6 -> BarcodeFormat.CODABAR
            7 -> BarcodeFormat.DATA_MATRIX
            8 -> BarcodeFormat.EAN_8
            9 -> BarcodeFormat.EAN_13
            10 -> BarcodeFormat.ITF
            11 -> BarcodeFormat.PDF_417
            14 -> BarcodeFormat.QR_CODE
            15 -> BarcodeFormat.UPC_A
            16 -> BarcodeFormat.UPC_E
            20 -> BarcodeFormat.CODE_93
            else -> return null
        }
        val height = when (format) {
            BarcodeFormat.AZTEC, BarcodeFormat.DATA_MATRIX, BarcodeFormat.QR_CODE -> 640
            else -> 220
        }
        val matrix = try {
            MultiFormatWriter().encode(value, format, 640, height)
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: WriterException) {
            return null
        }
        if (matrix.width > 2048 || matrix.height > 2048) return null
        val colors = IntArray(matrix.width * matrix.height) { i ->
            if (matrix.get(i % matrix.width, i / matrix.width)) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(colors, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    }
}
