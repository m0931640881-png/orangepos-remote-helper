package com.orangepos.nativehelper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.View.MeasureSpec
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Rasterizes the short-lived InvoiceHtml URL returned by ECPay InvoicePrint; no invoice fields are synthesized. */
internal object EcpayInvoiceHtmlRasterRenderer {
  suspend fun render(context: Context, invoiceHtmlUrl: String, paperWidthMm: Int): ByteArray {
    val uri = Uri.parse(invoiceHtmlUrl)
    require(isOfficialInvoiceUrl(invoiceHtmlUrl)) {
      "ECPay 未回傳受信任的官方 HTTPS InvoiceHtml 網址。"
    }
    require(paperWidthMm == 58 || paperWidthMm == 80) { "電子發票印表機紙寬設定無效。" }
    val widthPx = paperWidthMm * 8
    return withContext(Dispatchers.Main) {
      suspendCancellableCoroutine { continuation ->
        val webView = WebView(context.applicationContext)
        val handler = Handler(Looper.getMainLooper())
        var completed = false
        fun finish(result: Result<ByteArray>) {
          if (completed) return
          completed = true
          handler.removeCallbacksAndMessages(webView)
          runCatching { webView.stopLoading(); webView.destroy() }
          if (continuation.isActive) result.fold(continuation::resume, continuation::resumeWithException)
        }
        val timeout = Runnable { finish(Result.failure(IllegalStateException("ECPay InvoiceHtml 載入逾時，未送出列印。"))) }
        handler.postAtTime(timeout, webView, android.os.SystemClock.uptimeMillis() + 25_000L)
        continuation.invokeOnCancellation { handler.post { runCatching { webView.stopLoading(); webView.destroy() } } }
        try {
          webView.settings.javaScriptEnabled = true
          webView.settings.domStorageEnabled = false
          webView.settings.allowFileAccess = false
          webView.settings.allowContentAccess = false
          webView.settings.useWideViewPort = false
          webView.settings.loadWithOverviewMode = false
          webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
          webView.webViewClient = object : WebViewClient() {
            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
              if (isOfficialInvoiceUrl(url)) return false
              finish(Result.failure(SecurityException("ECPay InvoiceHtml 重新導向至非官方網域，已停止載入。")))
              return true
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
              handler.cancel()
              finish(Result.failure(SecurityException("ECPay InvoiceHtml TLS 憑證驗證失敗，未送出列印。")))
            }

            override fun onPageFinished(view: WebView, url: String?) {
              view.evaluateJavascript(
                "(function(){var e=document.documentElement,b=document.body;return Math.max(e?e.scrollHeight:0,b?b.scrollHeight:0);})()",
              ) { rawHeight ->
                handler.postDelayed({
                  if (!continuation.isActive || completed) return@postDelayed
                  try {
                    val cssHeight = rawHeight?.trim('"')?.toDoubleOrNull()?.toInt() ?: 0
                    val contentHeight = maxOf(cssHeight, view.contentHeight)
                    require(contentHeight in 1..20_000) { "ECPay InvoiceHtml 無有效可列印內容或頁面過長。" }
                    view.measure(MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    val heightPx = maxOf(contentHeight, view.measuredHeight).coerceAtMost(20_000)
                    view.layout(0, 0, widthPx, heightPx)
                    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(0xFFFFFFFF.toInt())
                    view.draw(canvas)
                    val bytes = toGsV0(bitmap)
                    bitmap.recycle()
                    finish(Result.success(bytes))
                  } catch (error: Exception) {
                    finish(Result.failure(error))
                  }
                }, 650L)
              }
            }
          }
          webView.loadUrl(uri.toString())
        } catch (error: Exception) {
          finish(Result.failure(error))
        }
      }
    }
  }

  private fun isOfficialInvoiceUrl(value: String): Boolean = runCatching {
    val uri = Uri.parse(value)
    val host = uri.host?.lowercase().orEmpty()
    uri.scheme.equals("https", true) &&
      (host == "ecpay.com.tw" || host.endsWith(".ecpay.com.tw")) &&
      (uri.port == -1 || uri.port == 443)
  }.getOrDefault(false)

  private fun toGsV0(bitmap: Bitmap): ByteArray {
    val bytesPerRow = (bitmap.width + 7) / 8
    val bandHeight = 64
    val output = ByteArrayOutputStream(bytesPerRow * bitmap.height + ((bitmap.height + bandHeight - 1) / bandHeight) * 8 + 3)
    val pixels = IntArray(bitmap.width * bandHeight)
    var top = 0
    while (top < bitmap.height) {
      val rows = minOf(bandHeight, bitmap.height - top)
      bitmap.getPixels(pixels, 0, bitmap.width, 0, top, bitmap.width, rows)
      val data = ByteArray(bytesPerRow * rows)
      for (row in 0 until rows) for (x in 0 until bitmap.width) {
        val color = pixels[row * bitmap.width + x]
        val luminance = ((color shr 16 and 0xFF) * 299 + (color shr 8 and 0xFF) * 587 + (color and 0xFF) * 114) / 1000
        if (luminance < 168) data[row * bytesPerRow + x / 8] = (data[row * bytesPerRow + x / 8].toInt() or (0x80 ushr (x % 8))).toByte()
      }
      output.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, (bytesPerRow and 0xFF).toByte(), (bytesPerRow shr 8).toByte(), (rows and 0xFF).toByte(), (rows shr 8).toByte()))
      output.write(data)
      top += rows
    }
    output.write(byteArrayOf(0x1B, 0x64, 0x06))
    return output.toByteArray()
  }
}
