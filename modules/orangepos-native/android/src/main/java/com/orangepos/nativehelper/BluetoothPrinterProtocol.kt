package com.orangepos.nativehelper

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Filters printer-status queries out of receipt data and produces immediate virtual-ready replies. */
internal class EscPosStatusFilter {
  private var pending = ByteArray(0)

  data class Result(val printData: ByteArray, val replies: List<ByteArray>)

  @Synchronized
  fun consume(input: ByteArray): Result {
    val data = pending + input
    val print = ByteArrayOutputStream(data.size)
    val replies = mutableListOf<ByteArray>()
    var i = 0
    while (i < data.size) {
      val b0 = data[i].toInt() and 0xff
      val remaining = data.size - i
      val possiblePrefix = when {
        b0 == 0x10 -> {
          if (remaining < 2) true else if ((data[i + 1].toInt() and 0xff) == 0x04 && remaining < 3) true else false
        }
        b0 == 0x1d -> remaining < 2 || ((data[i + 1].toInt() and 0xff) == 0x61 && remaining < 3)
        b0 == 0x1b -> remaining < 2 || ((data[i + 1].toInt() and 0xff) == 0x06 && remaining < 3)
        else -> false
      }
      if (possiblePrefix) break
      if (remaining >= 3) {
        val b1 = data[i + 1].toInt() and 0xff
        val b2 = data[i + 2].toInt() and 0xff
        when {
          b0 == 0x10 && b1 == 0x04 && b2 in 1..4 -> {
            replies += byteArrayOf(if (b2 == 1) 0x16.toByte() else 0x12.toByte())
            i += 3
            continue
          }
          b0 == 0x1d && b1 == 0x61 -> {
            replies += byteArrayOf(0x14, 0x00, 0x00, 0x0f)
            i += 3
            continue
          }
          b0 == 0x1b && b1 == 0x06 && b2 == 0x01 -> {
            // Star general-use status v1: 7 bytes (0F header, 02 version, 5 clear status bytes).
            replies += byteArrayOf(0x0f, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00)
            i += 3
            continue
          }
        }
      }
      print.write(data[i].toInt())
      i++
    }
    pending = data.copyOfRange(i, data.size)
    return Result(print.toByteArray(), replies)
  }

  @Synchronized
  fun drainPending(): ByteArray = pending.also { pending = ByteArray(0) }
}

internal data class DecodedBluetoothReceipt(
  val rawText: String,
  val orderNumber: String?,
  val amount: Double?,
  val items: List<JSONObject>,
  val notes: List<String>,
  val encodingCandidates: List<String>,
  val imageCount: Int,
  val ocrAvailable: Boolean,
) {
  fun toJson(deviceName: String): JSONObject = JSONObject()
    .put("deviceName", deviceName)
    .put("rawText", rawText.take(MAX_RECEIPT_TEXT_CHARS))
    .put("orderNumber", orderNumber ?: JSONObject.NULL)
    .put("amount", amount ?: JSONObject.NULL)
    .put("items", JSONArray(items))
    .put("notes", JSONArray(notes))
    .put("encodingCandidates", JSONArray(encodingCandidates))
    .put("imageCount", imageCount)
    .put("ocrAvailable", ocrAvailable)
    .put("receivedAt", System.currentTimeMillis())

  companion object { private const val MAX_RECEIPT_TEXT_CHARS = 24_000 }
}

/** Decodes common ESC/POS text and raster commands; field extraction remains conservative. */
internal object BluetoothReceiptDecoder {
  private const val MAX_RASTER_SIDE = 4096
  private const val MAX_RASTER_PIXELS = 8_000_000L
  private const val MAX_RECEIPT_TEXT_CHARS = 24_000

  fun decode(raw: ByteArray, recognizer: TextRecognizer?): DecodedBluetoothReceipt {
    val decoded = decodeEscPos(raw)
    val candidates = decodeTextCandidates(decoded.textBytes)
    val ocrAvailable = recognizer != null
    val ocrText = if (recognizer == null) "" else decoded.bitmaps.mapNotNull { bitmap ->
      try {
        Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 8, TimeUnit.SECONDS).text
      } catch (_: Exception) {
        null
      } finally {
        runCatching { bitmap.recycle() }
      }
    }.joinToString("\n")
    val text = sequenceOf(candidates.firstOrNull().orEmpty(), ocrText)
      .filter { it.isNotBlank() }.joinToString("\n").take(MAX_RECEIPT_TEXT_CHARS)
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
    return DecodedBluetoothReceipt(
      rawText = text,
      orderNumber = extractOrderNumber(lines),
      amount = extractAmount(lines),
      items = extractItems(lines),
      notes = extractNotes(lines),
      encodingCandidates = candidates.drop(1).distinct().take(2),
      imageCount = decoded.imageCount,
      ocrAvailable = ocrAvailable,
    )
  }

  fun hasCutCommand(data: ByteArray): Boolean {
    var i = 0
    while (i < data.size) {
      val b = data[i].toInt() and 0xff
      if (b == 0x0c) return true
      if (b == 0x1d && i + 2 < data.size && (data[i + 1].toInt() and 0xff) == 0x56) return true
      if (b == 0x1b && i + 1 < data.size && (data[i + 1].toInt() and 0xff) in setOf(0x69, 0x6d)) return true
      i++
    }
    return false
  }

  private data class EscPosDecoded(val textBytes: ByteArray, val bitmaps: List<Bitmap>, val imageCount: Int)

  private fun decodeEscPos(raw: ByteArray): EscPosDecoded {
    val text = ByteArrayOutputStream(raw.size)
    val images = mutableListOf<Bitmap>()
    var i = 0
    while (i < raw.size) {
      val b = raw[i].toInt() and 0xff
      if (b == 0x1d && i + 7 < raw.size && (raw[i + 1].toInt() and 0xff) == 0x76 && (raw[i + 2].toInt() and 0xff) == 0x30) {
        val widthBytes = u8(raw[i + 4]) + (u8(raw[i + 5]) shl 8)
        val height = u8(raw[i + 6]) + (u8(raw[i + 7]) shl 8)
        val size = widthBytes.toLong() * height
        val end = i.toLong() + 8L + size
        if (widthBytes in 1..(MAX_RASTER_SIDE / 8) && height in 1..MAX_RASTER_SIDE && size <= MAX_RASTER_PIXELS / 8 && end <= raw.size) {
          decodeGsV0(raw, i + 8, widthBytes, height)?.let(images::add)
          i = end.toInt()
          continue
        }
      }
      if (b == 0x1b && i + 4 < raw.size && (raw[i + 1].toInt() and 0xff) == 0x2a) {
        val mode = u8(raw[i + 2])
        val width = u8(raw[i + 3]) + (u8(raw[i + 4]) shl 8)
        val bandHeight = if (mode == 0 || mode == 1) 8 else if (mode == 32 || mode == 33) 24 else 0
        val bytesPerColumn = bandHeight / 8
        val size = width.toLong() * bytesPerColumn
        val end = i.toLong() + 5L + size
        if (bandHeight > 0 && width in 1..MAX_RASTER_SIDE && size <= MAX_RASTER_PIXELS / 8 && end <= raw.size) {
          decodeEscStar(raw, i + 5, width, bandHeight)?.let(images::add)
          i = end.toInt()
          continue
        }
      }
      if (b == 0x1b && i + 1 < raw.size) {
        val command = raw[i + 1].toInt() and 0xff
        val skip = when (command) {
          0x40, 0x69, 0x6d -> 2
          0x21, 0x45, 0x47, 0x4d, 0x2d, 0x33, 0x32, 0x74, 0x20 -> 3
          else -> 2
        }
        i = (i + skip).coerceAtMost(raw.size)
        continue
      }
      if (b == 0x1d && i + 1 < raw.size) {
        val command = raw[i + 1].toInt() and 0xff
        val skip = when (command) {
          0x56 -> if (i + 2 < raw.size && (raw[i + 2].toInt() and 0xff) in setOf(0x65, 0x66)) 4 else 3
          0x21, 0x42, 0x48, 0x68, 0x77, 0x61 -> 3
          else -> 2
        }
        i = (i + skip).coerceAtMost(raw.size)
        continue
      }
      if (b == 0x0a || b == 0x0d || b == 0x09 || b >= 0x20) text.write(b)
      else if (b == 0x0c) text.write(0x0a)
      i++
    }
    return EscPosDecoded(text.toByteArray(), images, images.size)
  }

  private fun decodeGsV0(raw: ByteArray, offset: Int, widthBytes: Int, height: Int): Bitmap? {
    val width = widthBytes * 8
    if (width > MAX_RASTER_SIDE || width.toLong() * height > MAX_RASTER_PIXELS) return null
    val pixels = IntArray(width * height) { 0xffffffff.toInt() }
    for (y in 0 until height) for (x in 0 until width) {
      val value = raw[offset + y * widthBytes + x / 8].toInt() and 0xff
      if ((value and (0x80 ushr (x % 8))) != 0) pixels[y * width + x] = 0xff000000.toInt()
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
  }

  private fun decodeEscStar(raw: ByteArray, offset: Int, width: Int, height: Int): Bitmap? {
    if (width.toLong() * height > MAX_RASTER_PIXELS) return null
    val bytesPerColumn = height / 8
    val pixels = IntArray(width * height) { 0xffffffff.toInt() }
    for (x in 0 until width) for (y in 0 until height) {
      val value = raw[offset + x * bytesPerColumn + y / 8].toInt() and 0xff
      if ((value and (0x80 ushr (y % 8))) != 0) pixels[y * width + x] = 0xff000000.toInt()
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
  }

  private fun decodeTextCandidates(bytes: ByteArray): List<String> {
    val names = listOf("UTF-8", "Big5", "GBK")
    val decoded = names.mapNotNull { name ->
      try {
        val charset = Charset.forName(name)
        val text = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        name to text.filter { it == '\n' || it == '\r' || it == '\t' || !it.isISOControl() }
      } catch (_: Exception) { null }
    }
    if (decoded.isEmpty()) return listOf(String(bytes, Charsets.UTF_8).filterNot(Char::isISOControl))
    return decoded.sortedByDescending { (_, text) ->
      val cjk = text.count { it.code in 0x3400..0x9fff }
      val replacement = text.count { it == '\uFFFD' }
      val printable = text.count { !it.isISOControl() }
      cjk * 4 + printable - replacement * 20
    }.map { it.second }
  }

  private fun extractOrderNumber(lines: List<String>): String? {
    val pattern = Regex("(?:訂單(?:編號|號碼)?|單號|order\\s*(?:no\\.?|id|number)?|ticket)\\s*[:：#-]?\\s*#?([A-Z0-9][A-Z0-9-]{2,19})", RegexOption.IGNORE_CASE)
    return lines.firstNotNullOfOrNull { pattern.find(it)?.groupValues?.getOrNull(1)?.trim() }
  }

  private fun extractAmount(lines: List<String>): Double? {
    val pattern = Regex("(?:應收|合計|總計|總額|實收|應付|amount|total)\\s*[:：]?\\s*(?:NT\\s*\\$|TWD\\s*|\\$)?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)", RegexOption.IGNORE_CASE)
    return lines.asReversed().firstNotNullOfOrNull { line -> pattern.find(line)?.groupValues?.getOrNull(1)?.replace(",", "")?.toDoubleOrNull() }
  }

  private fun extractItems(lines: List<String>): List<JSONObject> {
    val patterns = listOf(
      Regex("^\\s*(\\d{1,3})\\s*[xX×＊*]\\s*(.+?)(?:\\s+(?:NT\\s*\\$|\\$)?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?))?\\s*$"),
      Regex("^\\s*(.+?)\\s*[xX×＊*]\\s*(\\d{1,3})(?:\\s+(?:NT\\s*\\$|\\$)?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?))?\\s*$"),
    )
    val result = mutableListOf<JSONObject>()
    for (line in lines) {
      val match = patterns[0].matchEntire(line)
      if (match != null) {
        val name = match.groupValues[2].trim()
        if (name.isNotBlank()) result += JSONObject().put("name", name).put("quantity", match.groupValues[1].toInt()).put("lineText", line)
          .also { json -> match.groupValues.getOrNull(3)?.replace(",", "")?.toDoubleOrNull()?.let { json.put("displayedAmount", it) } }
        continue
      }
      val reverse = patterns[1].matchEntire(line) ?: continue
      val name = reverse.groupValues[1].trim()
      if (name.isNotBlank()) result += JSONObject().put("name", name).put("quantity", reverse.groupValues[2].toInt()).put("lineText", line)
        .also { json -> reverse.groupValues.getOrNull(3)?.replace(",", "")?.toDoubleOrNull()?.let { json.put("displayedAmount", it) } }
    }
    return result
  }

  private fun extractNotes(lines: List<String>): List<String> {
    val markers = Regex("備註|客製化|甜度|冰塊|加料|餐具|不要|少冰|微冰|無糖|半糖|note|modifier|custom", RegexOption.IGNORE_CASE)
    return lines.filter { markers.containsMatchIn(it) }.distinct().take(40)
  }

  private fun u8(value: Byte) = value.toInt() and 0xff
}
