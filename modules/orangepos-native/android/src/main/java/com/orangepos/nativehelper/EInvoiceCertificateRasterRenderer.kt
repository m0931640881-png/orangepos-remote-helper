package com.orangepos.nativehelper

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

/** Renders only provider-returned invoice barcode/QR payloads; it never synthesizes legal invoice data. */
internal object EInvoiceCertificateRasterRenderer {
  fun render(invoiceJson: String, sellerName: String, paperWidthMm: Int): ByteArray {
    val invoice = JSONObject(invoiceJson)
    val invoiceNumber = invoice.optString("invoiceNumber").trim()
    val randomCode = invoice.optString("randomCode").trim()
    val barcode = invoice.optString("barcodeString").trim()
    val qrLeft = invoice.optString("leftQrString").trim()
    val qrRight = invoice.optString("rightQrString").trim()
    require(invoiceNumber.matches(Regex("[A-Z]{2}\\d{8}"))) { "服務商未提供有效發票號碼，停止產生證明聯。" }
    require(randomCode.matches(Regex("\\d{4}"))) { "服務商未提供有效四碼隨機碼，停止產生證明聯。" }
    require(barcode.matches(Regex("\\d{5}[A-Z]{2}\\d{12}"))) { "服務商未提供 19 碼 Code39 內容，停止產生證明聯。" }
    require(qrLeft.isNotBlank() && qrRight.startsWith("**")) { "服務商未提供完整左右 QR Code 內容，停止產生證明聯。" }
    require(paperWidthMm == 58 || paperWidthMm == 80) { "電子發票印表機紙寬僅支援 58 或 80 mm。" }
    val expectedBarcode = rocPeriod(invoice.optString("issuedAt")) + invoiceNumber + randomCode
    require(barcode == expectedBarcode) { "服務商條碼與發票日期、號碼或隨機碼不一致，停止列印。" }

    // Use common ESC/POS head widths (384/576 dots), not the nominal paper width in dots.
    val paperWidthDots = if (paperWidthMm == 58) 384 else 576
    val contentWidth = if (paperWidthMm == 58) 352 else 456
    val qrSize = if (paperWidthMm == 58) 156 else 188
    val contentLeft = (paperWidthDots - contentWidth).coerceAtLeast(0) / 2
    val margin = 8
    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt(); strokeWidth = 2f }
    val bold = textPaint(21f, true)
    val normal = textPaint(17f, false)
    val large = textPaint(27f, true)
    val dateTime = formatTaipeiDateTime(invoice.optString("issuedAt"))
    val displayInvoiceNumber = Regex("^([A-Z]{2})(\\d{8})$").replace(invoiceNumber, "$1-$2")
    val total = invoice.optDouble("totalAmount", 0.0).toLong()
    val sellerTaxId = invoice.optString("sellerTaxId")
    require(sellerTaxId.matches(Regex("\\d{8}"))) { "服務商發票記錄缺少有效賣方統一編號，停止列印。" }
    val buyerTaxId = invoice.optString("buyerIdentifier").takeIf { it.matches(Regex("\\d{8}")) && it != "00000000" }
    val seller = sellerName.trim().ifBlank { "營業人" }
    val period = rocPeriodLabel(invoice.optString("issuedAt"))
    val items = invoice.optJSONArray("items") ?: JSONArray()
    require(items.length() in 1..100) { "發票記錄未提供有效品項，停止列印。" }
    val itemPaint = textPaint(16f, false)
    val columnNameWidth = contentWidth - 130
    val itemRows = (0 until items.length()).map { index ->
      val item = items.optJSONObject(index) ?: JSONObject()
      val name = item.optString("Description", item.optString("ItemName")).trim().ifBlank { "商品" }
      val wrapped = wrapByWidth(name, columnNameWidth.toFloat(), itemPaint)
      val quantity = item.optDouble("Quantity", item.optDouble("ItemCount", 1.0)).let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }
      val amount = item.optDouble("Amount", item.optDouble("ItemAmount", 0.0)).toLong().toString()
      Triple(wrapped, quantity, amount)
    }
    val headerBottom = if (buyerTaxId != null) 268f else 243f
    val itemStartY = headerBottom + 24f
    val itemsBottom = itemRows.fold(0f) { totalHeight, row -> totalHeight + row.first.size * 20f + 4f } + itemStartY

    val qrCharset = if (qrTextEncoding(qrLeft) == "Big5") "Big5" else "UTF-8"
    val leftQrBitmap = makeQr(qrLeft, qrCharset, qrSize)
    val rightQrBitmap = makeQr(qrRight, qrCharset, qrSize)
    val barcodeBitmap = makeBarcode(barcode, contentWidth - 16)
    val qrLeftX = contentLeft + margin
    val qrRightX = contentLeft + contentWidth - margin - qrSize
    val qrTop = itemsBottom.toInt() + 22
    val qrBottom = qrTop + qrSize
    val barcodeTop = qrBottom + 20
    val barcodeHeight = 70
    val height = barcodeTop + barcodeHeight + 34
    val bitmap = Bitmap.createBitmap(paperWidthDots, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(0xFFFFFFFF.toInt())
    var y = 30f
    drawCentered(canvas, seller, y, bold, paperWidthDots); y += 32f
    drawCentered(canvas, "電子發票證明聯", y, large, paperWidthDots); y += 38f
    drawCentered(canvas, period, y, normal, paperWidthDots); y += 28f
    drawCentered(canvas, displayInvoiceNumber, y, large, paperWidthDots); y += 37f
    drawCentered(canvas, "開立時間：$dateTime", y, normal, paperWidthDots); y += 27f
    drawCentered(canvas, "隨機碼：$randomCode　總計：${total}元", y, normal, paperWidthDots); y += 26f
    drawCentered(canvas, "賣方統編：$sellerTaxId", y, normal, paperWidthDots); y += 25f
    if (buyerTaxId != null) { drawCentered(canvas, "買方統編：$buyerTaxId　格式 25", y, normal, paperWidthDots); y += 25f }
    canvas.drawLine(contentLeft.toFloat(), y, (contentLeft + contentWidth).toFloat(), y, line); y += 24f
    for ((wrapped, quantity, amount) in itemRows) {
      for ((lineIndex, text) in wrapped.withIndex()) {
        if (lineIndex == 0) {
          canvas.drawText(text, contentLeft.toFloat(), y, itemPaint)
          canvas.drawText(quantity, (contentLeft + contentWidth - 112).toFloat(), y, itemPaint)
          canvas.drawText(amount, (contentLeft + contentWidth - itemPaint.measureText(amount)).toFloat(), y, itemPaint)
        } else {
          canvas.drawText(text, contentLeft.toFloat(), y, itemPaint)
        }
        y += 20f
      }
      y += 4f
    }
    canvas.drawLine(contentLeft.toFloat(), y, (contentLeft + contentWidth).toFloat(), y, line); y += 22f
    canvas.drawBitmap(leftQrBitmap, null, Rect(qrLeftX, qrTop, qrLeftX + qrSize, qrBottom), null)
    canvas.drawBitmap(rightQrBitmap, null, Rect(qrRightX, qrTop, qrRightX + qrSize, qrBottom), null)
    canvas.drawBitmap(barcodeBitmap, null, Rect(contentLeft + 8, barcodeTop, contentLeft + contentWidth - 8, barcodeTop + barcodeHeight), null)
    val result = toGsV0(bitmap)
    bitmap.recycle(); leftQrBitmap.recycle(); rightQrBitmap.recycle(); barcodeBitmap.recycle()
    return result
  }

  private fun makeQr(value: String, charset: String, size: Int): Bitmap {
    var matrix: com.google.zxing.common.BitMatrix? = null
    for (version in 6..40) {
      val hints = mapOf<EncodeHintType, Any>(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
        EncodeHintType.MARGIN to 6,
        EncodeHintType.CHARACTER_SET to charset,
        EncodeHintType.QR_VERSION to version,
      )
      matrix = runCatching { MultiFormatWriter().encode(value, BarcodeFormat.QR_CODE, size, size, hints) }.getOrNull()
      if (matrix != null) break
    }
    val encoded = matrix ?: throw IllegalArgumentException("QR Code 資料無法以 V6 以上、Level L 編碼。")
    val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    for (y in 0 until size) for (x in 0 until size) {
      image.setPixel(x, y, if (encoded[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
    }
    return image
  }

  private fun makeBarcode(value: String, width: Int): Bitmap {
    val hints = mapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 10)
    val matrix = MultiFormatWriter().encode(value, BarcodeFormat.CODE_39, width, 70, hints)
    val image = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
      image.setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
    }
    return image
  }

  private fun qrTextEncoding(leftQr: String): String {
    val match = Regex(":\\*{10}:\\d+:\\d+:([012]):").find(leftQr)
    return when (match?.groupValues?.getOrNull(1)) { "0" -> "Big5"; "1" -> "UTF-8"; "2" -> "UTF-8"; else -> "UTF-8" }
  }

  private fun rocPeriod(issuedAt: String): String {
    val date = parseInvoiceDate(issuedAt)
    val rocYear = date.year - 1911
    val endMonth = if (date.monthValue % 2 == 0) date.monthValue else date.monthValue + 1
    return String.format(Locale.ROOT, "%03d%02d", rocYear, endMonth)
  }

  private fun rocPeriodLabel(issuedAt: String): String {
    val date = parseInvoiceDate(issuedAt)
    val start = if (date.monthValue % 2 == 0) date.monthValue - 1 else date.monthValue
    return String.format(Locale.ROOT, "%03d年%02d-%02d月", date.year - 1911, start, start + 1)
  }

  private fun parseInvoiceDate(value: String): java.time.LocalDate {
    val taipeiDate = runCatching { Instant.parse(value).atZone(ZoneId.of("Asia/Taipei")).toLocalDate() }.getOrNull()
    if (taipeiDate != null) return taipeiDate
    val normalized = value.trim().take(10)
    return runCatching { LocalDate.parse(normalized) }.getOrElse { throw IllegalArgumentException("服務商開票日期格式無效，停止列印。", it) }
  }

  private fun formatTaipeiDateTime(value: String): String {
    val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    val instant = runCatching { Instant.parse(value) }.getOrNull()
    if (instant != null) return formatter.format(instant.atZone(ZoneId.of("Asia/Taipei")))
    val normalized = value.trim().take(19).replace(' ', 'T')
    val local = runCatching { LocalDateTime.parse(normalized) }.getOrNull()
    return local?.format(formatter) ?: throw IllegalArgumentException("服務商開票時間格式無效，停止列印。")
  }

  private fun textPaint(size: Float, isBold: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
    color = 0xFF000000.toInt(); textSize = size; typeface = Typeface.create("sans-serif", if (isBold) Typeface.BOLD else Typeface.NORMAL)
  }

  private fun drawCentered(canvas: Canvas, value: String, baseline: Float, paint: Paint, width: Int) {
    canvas.drawText(value, max(0f, (width - paint.measureText(value)) / 2f), baseline, paint)
  }

  private fun wrapByWidth(value: String, width: Float, paint: Paint): List<String> {
    val result = mutableListOf<String>()
    var line = ""
    for (character in value) {
      if (line.isNotEmpty() && paint.measureText(line + character) > width) { result += line; line = "" }
      line += character
    }
    if (line.isNotEmpty() || result.isEmpty()) result += line
    return result
  }

  private fun toGsV0(bitmap: Bitmap): ByteArray {
    val bytesPerRow = (bitmap.width + 7) / 8
    val bandHeight = 64
    val output = ByteArrayOutputStream(bytesPerRow * bitmap.height + ((bitmap.height + bandHeight - 1) / bandHeight) * 8 + 3)
    val pixels = IntArray(bitmap.width * bandHeight)
    var top = 0
    while (top < bitmap.height) {
      val rows = minOf(bandHeight, bitmap.height - top)
      bitmap.getPixels(pixels, 0, bitmap.width, 0, top, bitmap.width, rows)
      val bytes = ByteArray(bytesPerRow * rows)
      for (row in 0 until rows) for (x in 0 until bitmap.width) {
        val color = pixels[row * bitmap.width + x]
        val luminance = ((color shr 16 and 0xFF) * 299 + (color shr 8 and 0xFF) * 587 + (color and 0xFF) * 114) / 1000
        if (luminance < 168) bytes[row * bytesPerRow + x / 8] = (bytes[row * bytesPerRow + x / 8].toInt() or (0x80 ushr (x % 8))).toByte()
      }
      output.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, (bytesPerRow and 0xFF).toByte(), (bytesPerRow shr 8).toByte(), (rows and 0xFF).toByte(), (rows shr 8).toByte()))
      output.write(bytes)
      top += rows
    }
    output.write(byteArrayOf(0x1B, 0x64, 0x06))
    return output.toByteArray()
  }
}
