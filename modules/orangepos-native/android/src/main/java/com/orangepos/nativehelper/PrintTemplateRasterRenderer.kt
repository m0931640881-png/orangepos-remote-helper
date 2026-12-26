package com.orangepos.nativehelper

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.max

/** Android Canvas based monochrome receipt/label renderer. Returns ESC/POS GS v 0 bytes. */
internal object PrintTemplateRasterRenderer {
  private data class PrintLine(
    val text: String = "",
    val middleText: String = "",
    val rightText: String = "",
    val align: String = "left",
    val size: Float = 22f,
    val bold: Boolean = true,
    val ruleRatio: Float = 0f,
    val keepTokens: Boolean = false,
    val section: String = "",
    val itemIndex: Int? = null,
  )

  private const val ITEM_LINE_GAP_PX = 24
  private const val ITEM_GAP_PX = 24

  private val aliasGroups = mapOf(
    "store" to setOf("store", "storename", "shopname", "brand", "門市", "店名"),
    "order" to setOf("order", "orderno", "ordernumber", "ticket", "ticketnumber", "單號", "叫號"),
    "time" to setOf("time", "createdat", "ordertime", "下單時間", "時間"),
    "pickup" to setOf("pickup", "pickuptime", "取餐時間"),
    "phone" to setOf("phone", "telephone", "聯絡電話", "電話"),
    "customer" to setOf("customer", "customername", "pickupname", "姓氏", "姓名", "取餐姓名"),
    "table" to setOf("table", "tablenumber", "桌號", "桌号"),
    "invoice" to setOf("invoice", "invoicenumber", "發票號碼"),
    "carrier" to setOf("carrier", "載具"),
    "taxid" to setOf("taxid", "統編", "統一編號"),
    "donation" to setOf("donation", "donationcode", "愛心碼"),
    "items" to setOf("items", "item", "品項", "商品", "商品明細"),
    "customizations" to setOf("customizations", "customization", "modifiers", "modifier", "客製化", "客製選項", "加料"),
    "stats" to setOf("stats", "totals", "summary", "統計", "金額統計"),
    "note" to setOf("note", "orderNote", "整單備註", "備註"),
    "footer" to setOf("footer", "footerFreeText", "底部文字", "自由文字"),
    "printer" to setOf("printer", "printerName", "station", "機台名稱", "出單機名稱"),
    "divider" to setOf("divider", "itemDivider", "分隔線"),
  )

  fun render(
    kind: String,
    templateJson: String,
    documentJson: String,
    paperWidthMm: Int = 80,
    labelWidthMm: Int = 40,
    labelHeightMm: Int = 30,
  ): ByteArray {
    val template = JSONObject(templateJson)
    val data = JSONObject(documentJson)
    require(template.optBoolean("enabled", true)) { "版模已停用。" }
    val normalizedKind = kind.trim().lowercase()
    require(normalizedKind in setOf("receipt", "hold", "kitchen", "callnumber", "label")) { "不支援的版模類型。" }

    val width = when (normalizedKind) {
      "label" -> (labelWidthMm.coerceIn(35, 50) * 8).coerceIn(280, 400)
      else -> if (paperWidthMm == 58) 384 else 576
    }
    val fixedHeight = if (normalizedKind == "label") (labelHeightMm.coerceIn(20, 50) * 8).coerceIn(160, 400) else 0
    val lines = buildLines(normalizedKind, template, data)
    val compactSelfOrder = normalizedKind == "receipt" && data.optBoolean("compactSelfOrder", false)
    val margin = max(10f, width * 0.035f)
    val contentWidth = width - margin * 2
    val expanded = mutableListOf<PrintLine>()
    for (line in lines) {
      if (line.ruleRatio > 0f) {
        expanded += line.copy(text = "", rightText = "", size = max(8f, line.size))
      } else if (line.middleText.isNotEmpty()) {
        val middleWidth = textPaint(line.size, line.bold).measureText(line.middleText)
        val rightWidth = textPaint(line.size, line.bold).measureText(line.rightText)
        val leftLines = wrapText(line.text, minOf(contentWidth * 0.60f, contentWidth - middleWidth - rightWidth - 24f), line.size, line.bold, false)
        leftLines.forEachIndexed { index, value -> expanded += line.copy(text = value, middleText = if (index == 0) line.middleText else "", rightText = if (index == 0) line.rightText else "") }
      } else if (line.rightText.isNotEmpty()) {
        val rightWidth = textPaint(line.size, line.bold).measureText(line.rightText)
        val leftLines = wrapText(line.text, contentWidth - rightWidth - 12f, line.size, line.bold, false)
        leftLines.forEachIndexed { index, value -> expanded += line.copy(text = value, rightText = if (index == 0) line.rightText else "") }
      } else {
        wrapText(line.text, contentWidth, line.size, line.bold, line.keepTokens).forEach { expanded += line.copy(text = it) }
      }
    }

    val naturalHeight = margin.toInt() * 2 + expanded.indices.sumOf { index ->
      max(lineHeight(expanded[index].size), (expanded[index].size * 1.25f).toInt()) + itemSpacingAfter(expanded, index, compactSelfOrder)
    } + 16
    val height = if (fixedHeight > 0) fixedHeight else naturalHeight.coerceIn(96, 16_000)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(0xFFFFFFFF.toInt())
    var y = margin
    for (index in expanded.indices) {
      val line = expanded[index]
      if (y >= height - 4) break
      if (line.ruleRatio > 0f) {
        val ruleWidth = (contentWidth * line.ruleRatio.coerceIn(0.1f, 1f)).toInt()
        val startX = when (line.align) {
          "center" -> (width - ruleWidth) / 2f
          "right" -> width - margin - ruleWidth
          else -> margin
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = 0xFF000000.toInt(); strokeWidth = max(2f, width / 288f); pathEffect = android.graphics.DashPathEffect(floatArrayOf(5f, 4f), 0f)
        }
        val base = y + max(6f, line.size / 2f)
        canvas.drawLine(startX, base, startX + ruleWidth, base, paint)
        y += max(16, lineHeight(line.size)).toFloat() + itemSpacingAfter(expanded, index, compactSelfOrder)
        continue
      }
      val paint = textPaint(line.size, line.bold)
      val baseline = y + line.size
      val left = when (line.align) {
        "center" -> (width - paint.measureText(line.text)) / 2f
        "right" -> width - margin - paint.measureText(line.text)
        else -> margin
      }
      if (line.text.isNotEmpty()) canvas.drawText(line.text, left.coerceAtLeast(0f), baseline, paint)
      if (line.middleText.isNotEmpty()) {
        val middlePaint = textPaint(line.size, line.bold)
        val middleCenter = margin + contentWidth * 0.70f
        canvas.drawText(line.middleText, (middleCenter - middlePaint.measureText(line.middleText) / 2f).coerceAtLeast(0f), baseline, middlePaint)
      }
      if (line.rightText.isNotEmpty()) {
        val rightPaint = textPaint(line.size, line.bold)
        canvas.drawText(line.rightText, (width - margin - rightPaint.measureText(line.rightText)).coerceAtLeast(0f), baseline, rightPaint)
      }
      y += max(lineHeight(line.size), (line.size * 1.25f).toInt()).toFloat() + itemSpacingAfter(expanded, index, compactSelfOrder)
    }

    val gsBytes = toGsV0(bitmap, normalizedKind != "label")
    bitmap.recycle()
    require(gsBytes.size <= 4 * 1024 * 1024) { "版模點陣資料超過 4 MiB 上限。" }
    return gsBytes
  }

  private fun buildLines(kind: String, template: JSONObject, data: JSONObject): List<PrintLine> {
    val lines = mutableListOf<PrintLine>()
    val dividerRatio = 1.0f
    val blockEntries = mutableListOf<Pair<String, JSONObject>>()
    when (val rawBlocks = template.opt("blocks")) {
      is JSONArray -> for (index in 0 until rawBlocks.length()) rawBlocks.optJSONObject(index)?.let { block ->
        val id = block.optString("id").ifBlank { block.optString("key") }.ifBlank { block.optString("type") }.ifBlank { block.optString("name") }
        blockEntries += id to block
      }
      is JSONObject -> {
        val keys = rawBlocks.keys().asSequence().toList().sortedWith(compareBy<String> { rawBlocks.optJSONObject(it)?.optInt("order", Int.MAX_VALUE) ?: Int.MAX_VALUE }.thenBy { it })
        keys.forEach { key -> rawBlocks.optJSONObject(key)?.let { blockEntries += key to it } }
      }
    }
    fun clean(value: String) = value.trim().lowercase().replace("_", "").replace("-", "").replace(" ", "")
    fun canonicalSection(rawId: String): String? {
      val normalized = clean(rawId)
      return aliasGroups.entries.firstOrNull { (_, aliases) -> aliases.any { clean(it) == normalized } }?.key
    }
    fun config(id: String): JSONObject? {
      for ((rawId, block) in blockEntries) {
        val normalized = clean(rawId)
        if (aliases(id).any { alias -> normalized == clean(alias) }) return block
      }
      return null
    }
    val itemDivider = template.optBoolean("itemDivider", template.optJSONObject("layout")?.optBoolean("itemDivider", config("divider")?.optBoolean("enabled", false) ?: false) ?: (config("divider")?.optBoolean("enabled", false) ?: false))
    fun enabled(id: String): Boolean = config(id)?.optBoolean("enabled", true) ?: true
    fun fontSize(id: String, fallback: Float): Float {
      val raw = config(id)?.opt("fontSize") ?: return fallback
      val value = when (raw) {
        is Number -> raw.toFloat().let { if (it <= 3f) when (it.toInt()) { 1 -> 18f; 2 -> 24f; else -> 32f } else it }
        else -> when (raw.toString().lowercase()) { "small", "sm", "小" -> 18f; "medium", "middle", "中字" -> 24f; "large", "big", "大" -> 32f; else -> fallback }
      }
      return value.coerceIn(14f, 64f)
    }
    fun align(id: String, fallback: String): String = when (config(id)?.optString("align")?.lowercase()) {
      "center", "centre", "置中" -> "center"
      "right", "end", "靠右" -> "right"
      "left", "start", "靠左" -> "left"
      else -> fallback
    }
    fun put(id: String, value: String?, fallbackSize: Float = 22f, fallbackAlign: String = "left", prefix: String = "", bold: Boolean = true, keepTokens: Boolean = false) {
      val text = value?.trim().orEmpty()
      val block = config(id)
      if (!enabled(id)) return
      if (text.isEmpty() && (block?.optBoolean("hideIfEmpty", true) ?: true)) return
      val label = block?.optString("label")?.takeIf { it.isNotBlank() } ?: prefix
      lines += PrintLine(text = label + text, align = align(id, fallbackAlign), size = fontSize(id, fallbackSize), bold = bold, keepTokens = keepTokens, section = id)
    }
    fun rule(ratio: Float = 1f) { lines += PrintLine(ruleRatio = ratio.coerceIn(0.1f, 1f), size = 16f, section = "divider") }
    fun objArray(value: Any?): JSONArray = when (value) { is JSONArray -> value; is String -> runCatching { JSONArray(value) }.getOrDefault(JSONArray()); else -> JSONArray() }
    fun choices(item: JSONObject): List<String> {
      val out = mutableListOf<String>()
      val keys = listOf("customizations", "choices", "options", "modifiers")
      keys.forEach { key ->
        val array = objArray(item.opt(key))
        for (i in 0 until array.length()) {
          val entry = array.opt(i)
          val text = when (entry) {
            is String -> entry.trim()
            is JSONObject -> listOf(entry.optString("name"), entry.optString("label")).firstOrNull { it.isNotBlank() }.orEmpty().trim()
            else -> ""
          }
          if (text.isNotBlank() && text !in out) out += text
        }
      }
      return out
    }
    fun addItems(showPrice: Boolean) {
      val requiredKitchen = kind == "kitchen" && data.optBoolean("fourLayerKitchen", false)
      if (!enabled("items") && !requiredKitchen) return
      val items = objArray(data.opt("items"))
      val itemsConfig = config("items")
      val nameSize = (fontSize("items", 28f) + 4f).coerceAtMost(64f)
      if (showPrice && items.length() > 0) {
        rule(1f)
        lines += PrintLine(text = "商品名稱", middleText = "數量", rightText = "金額", size = 16f, bold = false, section = "items")
        rule(1f)
      }
      for (i in 0 until items.length()) {
        val item = items.optJSONObject(i) ?: continue
        val name = item.optString("name").trim()
        val quantity = item.optDouble("quantity", 0.0).let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }
        if (name.isEmpty() && (itemsConfig?.optBoolean("hideIfEmpty", true) ?: true)) continue
        val amount = if (showPrice && item.has("unitPrice")) {
          val price = item.optDouble("unitPrice", 0.0) * item.optDouble("quantity", 0.0)
          if (price == 0.0 && itemsConfig?.optBoolean("hideIfEmpty", false) == true) "" else String.format(java.util.Locale.US, "%.0f", price)
        } else ""
        val itemPrefix = item.optString("prefix")
        lines += if (showPrice) PrintLine(text = "$itemPrefix$name", middleText = quantity, rightText = amount, align = "left", size = nameSize, bold = true, section = "items", itemIndex = i)
          else if (data.optBoolean("plainQuantity", false)) PrintLine(text = "$itemPrefix$name", rightText = quantity, align = "left", size = nameSize, bold = true, section = "items", itemIndex = i)
          else PrintLine(text = "$itemPrefix$name x$quantity", align = "left", size = nameSize, bold = true, section = "items", itemIndex = i)
        val tokens = choices(item)
        if (tokens.isNotEmpty() && (enabled("customizations") || requiredKitchen)) {
          val customSize = (fontSize("customizations", fontSize("items", 22f)) + 4f).coerceAtMost(32f)
          lines += PrintLine(text = "  " + tokens.joinToString("、"), size = customSize, bold = true, keepTokens = template.optString("modifierWrapMode", "whole_token") == "whole_token", section = "items", itemIndex = i)
        }
        if (itemDivider && i < items.length() - 1 && (kind == "kitchen" || kind == "hold")) rule(dividerRatio)
      }
    }

    when (kind) {
      "receipt" -> {
        put("store", data.optString("storeName"), 34f, "center")
        if (kind == "receipt" && data.optBoolean("compactSelfOrder", false)) {
          data.optString("sellerName").trim().takeIf { it.isNotBlank() && it != data.optString("storeName").trim() }?.let { lines += PrintLine(text = "營業人：$it", size = 18f, section = "seller") }
          data.optString("sellerTaxId").trim().takeIf { it.matches(Regex("\\d{8}")) }?.let { lines += PrintLine(text = "營業人統編：$it", size = 18f, section = "seller") }
          data.optString("sellerAddress").trim().takeIf { it.isNotBlank() }?.let { lines += PrintLine(text = "營業地址：$it", size = 18f, section = "seller") }
          data.optString("sellerTelephone").trim().takeIf { it.isNotBlank() }?.let { lines += PrintLine(text = "營業電話：$it", size = 18f, section = "seller") }
        }
        put("order", data.optString("orderNumber").ifBlank { data.optString("id") }, 36f, "center", "單號：")
        rule()
        put("time", data.optString("createdAt"), 20f, prefix = "下單時間：")
        put("pickup", data.optString("pickupTime"), 20f, prefix = "取餐時間：")
        put("phone", data.optString("phone"), 20f, prefix = "電話：")
        put("customer", data.optString("customerName").ifBlank { data.optString("pickupName") }, 20f, prefix = "姓名：")
        put("invoice", data.optString("invoiceNumber"), 20f, prefix = "發票號碼：")
        put("randomCode", data.optString("randomCode"), 20f, prefix = "隨機碼：")
        put("carrier", data.optString("carrier"), 20f, prefix = "載具：")
        put("taxid", data.optString("taxId"), 20f, prefix = "統編：")
        put("donation", data.optString("donationCode"), 20f, prefix = "愛心碼：")
        put("paperForm", data.optString("paperForm"), 20f, prefix = "發票形式：")
        if (!data.optBoolean("compactSelfOrder", false)) rule()
        addItems(true)
        rule()
        if (enabled("stats")) {
          val total = data.optDouble("total", 0.0)
          val units = objArray(data.opt("items")).let { array -> (0 until array.length()).sumOf { array.optJSONObject(it)?.optDouble("quantity", 0.0) ?: 0.0 } }
          val countText = if (template.optBoolean("totalQuantity", true)) "總數：${units.toInt()}" else ""
          lines += PrintLine(text = "應收：${String.format(java.util.Locale.US, "%.0f", total)}", rightText = countText, size = fontSize("stats", 24f), bold = true, section = "stats")
        }
        if (data.optBoolean("compactSelfOrder", false) && data.optString("paymentStatus") == "paid") {
          lines += PrintLine(text = "實收：${String.format(java.util.Locale.US, "%.0f", data.optDouble("paidAmount", 0.0))}", size = 21f, bold = true, section = "stats")
          lines += PrintLine(text = "找零：${String.format(java.util.Locale.US, "%.0f", data.optDouble("changeAmount", 0.0))}", size = 21f, bold = true, section = "stats")
        }
        put("note", cleanOrderNote(data.optString("note")), 28f, prefix = "備註：")
        put("footer", data.optString("footerFreeText"), 20f, "center")
      }
      "kitchen", "hold" -> {
        if (kind == "kitchen" && data.optBoolean("fourLayerKitchen", false)) {
          lines += PrintLine(text = "【${data.optString("printerName").ifBlank { "廚房" }}】", align = "center", size = fontSize("printer", 30f), bold = true, section = "printer")
          lines += PrintLine(text = data.optString("serviceLabel"), align = "center", size = fontSize("order", 28f), bold = true, section = "order")
          lines += PrintLine(text = "下單時間：${data.optString("createdAt")}", size = fontSize("time", 18f), bold = true, section = "time")
          if (data.optString("pickupTime").isNotBlank()) lines += PrintLine(text = "取餐時間：${data.optString("pickupTime")}", size = fontSize("pickup", 18f), bold = true, section = "pickup")
          rule(1f)
          lines += PrintLine(text = "商品名稱", rightText = "數量", size = 16f, bold = false, section = "items")
          rule(1f)
          addItems(false)
          if (data.optBoolean("includeTotalQuantity", false)) {
            val quantity = objArray(data.opt("items")).let { array -> (0 until array.length()).sumOf { array.optJSONObject(it)?.optDouble("quantity", 0.0) ?: 0.0 } }
            lines += PrintLine(text = "總數量：${quantity.toInt()}", size = fontSize("stats", 24f), bold = true, section = "stats")
          }
          val note = cleanOrderNote(data.optString("note"))
          if (note.isNotBlank()) lines += PrintLine(text = "備註：$note", size = fontSize("note", 24f), bold = true, section = "note")
          put("footer", data.optString("footerFreeText"), 18f, "center")
        } else {
          put("printer", data.optString("printerName"), 30f, "center", "【")
          if (lines.isNotEmpty() && lines.last().text.startsWith("【")) lines[lines.lastIndex] = lines.last().copy(text = lines.last().text + "】")
          put("order", data.optString("orderNumber").ifBlank { data.optString("id") }, 28f, "center", "單號：")
          put("time", data.optString("createdAt"), 18f, prefix = "下單時間：")
          put("pickup", data.optString("pickupTime"), 18f, prefix = "取餐時間：")
          put("table", data.optString("tableNumber"), 20f, prefix = "桌號：")
          rule()
          addItems(false)
          put("note", cleanOrderNote(data.optString("note")), 24f, prefix = "備註：")
          put("footer", data.optString("footerFreeText"), 18f, "center")
        }
      }
      "callnumber" -> {
        if (data.optBoolean("fourLayerCallNumber", false)) {
          lines += PrintLine(text = data.optString("storeName").ifBlank { "橘點門市" }, align = "center", size = fontSize("store", 32f), bold = true, section = "store")
          lines += PrintLine(text = data.optString("serviceLabel").ifBlank { data.optString("queueNumber") }, align = "center", size = fontSize("order", 46f), bold = true, section = "order")
          val total = data.optDouble("total", 0.0)
          val units = objArray(data.opt("items")).let { array -> (0 until array.length()).sumOf { array.optJSONObject(it)?.optDouble("quantity", 0.0) ?: 0.0 } }
          rule(1f)
          lines += PrintLine(text = "應收：${String.format(java.util.Locale.US, "%.0f", total)}", rightText = "總數：${units.toInt()}", size = fontSize("stats", 22f), bold = true, section = "stats")
          lines += PrintLine(text = "時間：${data.optString("createdAt")}", align = "center", size = fontSize("time", 20f), bold = true, section = "time")
        } else {
          put("store", data.optString("storeName"), 26f, "center")
          put("order", data.optString("queueNumber").ifBlank { data.optString("orderNumber").ifBlank { data.optString("id") } }, 54f, "center")
          put("customer", data.optString("pickupName").ifBlank { data.optString("customerName") }, 22f, "center")
          put("pickup", data.optString("pickupTime"), 20f, "center", "取餐時間：")
          rule()
          put("footer", data.optString("footerFreeText"), 20f, "center")
        }
      }
      "label" -> {
        put("store", data.optString("storeName"), 18f, "left")
        put("order", data.optString("orderNumber").ifBlank { data.optString("id") }, 18f, "right", "#")
        rule(1f)
        put("items", data.optString("productName").ifBlank { data.optString("name") }, 28f, "left")
        val options = data.optJSONArray("options") ?: JSONArray()
        for (i in 0 until options.length()) put("items", options.optString(i), 17f, "left", "  ")
        put("stats", data.optString("unitPrice"), 18f, "right")
        put("footer", data.optString("footerFreeText"), 18f, "left")
      }
    }
    if (blockEntries.isEmpty()) return lines
    val ranks = blockEntries.mapIndexedNotNull { index, (rawId, _) -> canonicalSection(rawId)?.let { it to index } }.toMap()
    if (ranks.isEmpty()) return lines
    val decorated = lines.mapIndexed { index, line ->
      val directRank = ranks[line.section]
      val rank = directRank?.toFloat() ?: if (line.section == "divider") {
        val nextRank = lines.drop(index + 1).firstNotNullOfOrNull { ranks[it.section] }
        val previousRank = lines.take(index).asReversed().firstNotNullOfOrNull { ranks[it.section] }
        when { nextRank != null -> nextRank - 0.25f; previousRank != null -> previousRank + 0.25f; else -> 10_000f + index }
      } else 10_000f + index
      Triple(rank, index, line)
    }
    return decorated.sortedWith(compareBy<Triple<Float, Int, PrintLine>> { it.first }.thenBy { it.second }).map { it.third }
  }

  private fun aliases(id: String): Set<String> {
    val aliases = aliasGroups[id].orEmpty()
    return aliases + setOf(id, id.replace("_", "").lowercase())
  }

  private fun textPaint(size: Float, bold: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
    color = 0xFF000000.toInt(); textSize = size; typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL); strokeWidth = if (bold) 0.35f else 0f; style = Paint.Style.FILL
  }

  private fun lineHeight(size: Float) = (size * 1.35f).toInt().coerceAtLeast(18)

  private fun itemSpacingAfter(lines: List<PrintLine>, index: Int, compactSelfOrder: Boolean = false): Int {
    val currentItem = lines[index].itemIndex ?: return 0
    if (compactSelfOrder) return 0
    for (nextIndex in index + 1 until lines.size) {
      val nextItem = lines[nextIndex].itemIndex ?: continue
      return if (nextItem == currentItem) ITEM_LINE_GAP_PX else ITEM_GAP_PX
    }
    return 0
  }

  private fun cleanOrderNote(value: String): String = value
    .replace(Regex("【(?:遠端預約|現場點餐|追加訂單)】"), " ")
    .replace(Regex("(^\\s*|[;；,，\\n|｜]\\s*)(?:取餐人|聯絡電話|電話|預計取餐|預約取餐(?:時間)?|桌號)\\s*[:：]\\s*[^;；,，\\n|｜]*", RegexOption.IGNORE_CASE), "$1")
    .replace(Regex("\\bWorker\\s*#\\s*[A-Za-z0-9_-]+\\b", RegexOption.IGNORE_CASE), " ")
    .replace(Regex("^\\s*(?:整單)?備註\\s*[:：]\\s*"), "")
    .replace(Regex("^[\\s,，;；|｜]+|[\\s,，;；|｜]+$"), "")
    .replace(Regex("\\s{2,}"), " ")
    .trim()

  private fun wrapText(text: String, maxWidth: Float, size: Float, bold: Boolean, keepTokens: Boolean): List<String> {
    if (text.isEmpty()) return listOf("")
    val paint = textPaint(size, bold)
    if (paint.measureText(text) <= maxWidth) return listOf(text)
    val result = mutableListOf<String>()
    val tokens = if (keepTokens) text.split("、").mapIndexed { index, value -> if (index == 0) value else "、$value" }
      else Regex("\\s+").split(text).filter { it.isNotEmpty() }
    var line = ""
    for (token in tokens) {
      val separator = if (keepTokens || line.isEmpty()) "" else " "
      val candidate = line + separator + token
      if (paint.measureText(candidate) <= maxWidth) { line = candidate; continue }
      if (line.isNotEmpty()) { result += line; line = "" }
      if (keepTokens) {
        // A modifier phrase is atomic: an overlong phrase moves intact to its own line.
        line = token
      } else if (paint.measureText(token) <= maxWidth) {
        line = token
      } else {
        val current = StringBuilder()
        var offset = 0
        while (offset < token.length) {
          val codePoint = Character.codePointAt(token, offset)
          val piece = String(Character.toChars(codePoint))
          if (current.isNotEmpty() && paint.measureText(current.toString() + piece) > maxWidth) { result += current.toString(); current.setLength(0) }
          current.append(piece)
          offset += Character.charCount(codePoint)
        }
        line = current.toString()
      }
    }
    if (line.isNotEmpty() || result.isEmpty()) result += line
    return result
  }

  private fun toGsV0(bitmap: Bitmap, feedBeforeCut: Boolean): ByteArray {
    val width = bitmap.width
    val height = bitmap.height
    val bytesPerRow = (width + 7) / 8
    val bandHeight = 64
    val bandCount = (height + bandHeight - 1) / bandHeight
    val output = ByteArrayOutputStream(bytesPerRow * height + bandCount * 8 + if (feedBeforeCut) 3 else 0)
    val pixels = IntArray(width * bandHeight)
    val widthBytes = bytesPerRow
    var startY = 0
    while (startY < height) {
      val rows = minOf(bandHeight, height - startY)
      bitmap.getPixels(pixels, 0, width, 0, startY, width, rows)
      val packed = ByteArray(bytesPerRow * rows)
      for (y in 0 until rows) {
        val pixelRowOffset = y * width
        val packedRowOffset = y * bytesPerRow
        for (x in 0 until width) {
          val color = pixels[pixelRowOffset + x]
          val luminance = ((color shr 16 and 0xFF) * 299 + (color shr 8 and 0xFF) * 587 + (color and 0xFF) * 114) / 1000
          if (luminance < 168) packed[packedRowOffset + x / 8] = (packed[packedRowOffset + x / 8].toInt() or (0x80 ushr (x % 8))).toByte()
        }
      }
      output.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, (widthBytes and 0xFF).toByte(), ((widthBytes shr 8) and 0xFF).toByte(), (rows and 0xFF).toByte(), ((rows shr 8) and 0xFF).toByte()))
      output.write(packed)
      startY += rows
    }
    if (feedBeforeCut) output.write(byteArrayOf(0x1B, 0x64, 0x05))
    return output.toByteArray()
  }
}
