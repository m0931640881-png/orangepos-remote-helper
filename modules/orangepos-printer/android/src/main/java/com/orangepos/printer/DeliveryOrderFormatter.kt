package com.orangepos.printer

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A customization/choice entry accepted by the delivery receipt and label formatters. */
data class DeliveryCustomizationData(
  val group: String = "",
  val name: String = "",
  val label: String = "",
  val price: Double = 0.0,
) {
  companion object {
    fun fromJson(value: Any?): DeliveryCustomizationData? = when (value) {
      is String -> DeliveryCustomizationData(name = value)
      is JSONObject -> DeliveryCustomizationData(
        group = value.stringValue("group"),
        name = value.stringValue("name"),
        label = value.stringValue("label"),
        price = value.numberValue("price") ?: 0.0,
      )
      else -> null
    }
  }
}

/** Item shape used by delivery formatting; each option collection accepts strings or JSON objects. */
data class DeliveryItemData(
  val name: String,
  val quantity: Double = 0.0,
  val unitPrice: Double = 0.0,
  val printLabel: Boolean? = null,
  val isOrderExtra: Boolean? = null,
  val customizations: List<DeliveryCustomizationData> = emptyList(),
  val choices: List<DeliveryCustomizationData> = emptyList(),
  val options: List<DeliveryCustomizationData> = emptyList(),
  val modifiers: List<DeliveryCustomizationData> = emptyList(),
) {
  companion object {
    fun fromJson(json: JSONObject): DeliveryItemData = DeliveryItemData(
      name = json.stringValue("name"),
      quantity = json.numberValue("quantity") ?: 0.0,
      unitPrice = json.numberValue("unitPrice") ?: 0.0,
      printLabel = json.booleanValue("printLabel"),
      isOrderExtra = json.booleanValue("isOrderExtra"),
      customizations = json.customizationList("customizations"),
      choices = json.customizationList("choices"),
      options = json.customizationList("options"),
      modifiers = json.customizationList("modifiers"),
    )
  }
}

/** Delivery fields consumed by the formatter, intentionally independent of Android Context. */
data class DeliveryOrderData(
  val id: String = "",
  val source: String = "",
  val sourceLabel: String = "",
  val serviceMode: String = "delivery",
  val platformOrderId: String = "",
  /** Accepts an ISO-8601 String, epoch-millisecond Number, or null. */
  val createdAt: Any? = null,
  val reprintFlag: Boolean = false,
  val total: Double = 0.0,
  val amountAvailable: Boolean? = null,
  val note: String = "",
  val cutleryRequired: Boolean = false,
  val items: List<DeliveryItemData> = emptyList(),
) {
  companion object {
    /** Maps a React Native/Expo JSON order without introducing any platform API dependency. */
    fun fromJson(json: JSONObject): DeliveryOrderData = DeliveryOrderData(
      id = json.stringValue("id"),
      source = json.stringValue("source"),
      sourceLabel = json.stringValue("sourceLabel"),
      serviceMode = json.stringValue("serviceMode").ifBlank { "delivery" },
      platformOrderId = json.stringValue("platformOrderId"),
      createdAt = json.opt("createdAt").takeUnless { it == null || it === JSONObject.NULL },
      reprintFlag = json.booleanValue("reprintFlag") ?: false,
      total = json.numberValue("total") ?: 0.0,
      amountAvailable = json.booleanValue("amountAvailable"),
      note = json.stringValue("note"),
      cutleryRequired = json.booleanValue("cutleryRequired") ?: false,
      items = json.optJSONArray("items").toObjectList().map(DeliveryItemData::fromJson),
    )
  }
}

data class DeliveryReceiptSettings(
  val paperWidth: Int = 58,
  val receiptHeader: String = "",
  val receiptFooter: String = "",
)

data class DeliveryLabelSettings(
  val widthMm: Int = 40,
  val heightMm: Int = 30,
)

/** Pure string formatter equivalent to the existing TypeScript delivery receipt/TSPL paths. */
object DeliveryOrderFormatter {
  /** Formats a delivery receipt as ESC/POS command text, including the existing feed terminator. */
  fun receiptText(order: DeliveryOrderData, printer: DeliveryReceiptSettings, storeName: String): String {
    val width = if (printer.paperWidth == 58) 32 else 48
    val printWidth = maxOf(1, width - 2)
    val platform = deliveryPlatform(order.source)
    val note = order.note
      .replace(Regex("取得協助|get\\s+help|help\\s+center", RegexOption.IGNORE_CASE), "")
      .replace(Regex("[\\s；;，,]+$"), "")
      .trim()
    val divider = "-".repeat(printWidth)
    val time = formatTaipeiTime(order.createdAt)
    val lines = mutableListOf(
      "\u001b@",
      "\u001dL\u0018\u0000",
      "\u001ba\u0001",
      "\u001b!\u0030",
    )
    lines += wrapReceiptLine(platform, printWidth / 2)
    lines += wrapReceiptLine("單號：${order.platformOrderId.ifEmpty { orderNumber(order.id) }}", printWidth / 2)
    lines += listOf("\u001b!\u0000", "\u001ba\u0000", "時間：$time")
    if (order.reprintFlag) lines += "【補印／歷史補單】"
    lines += divider
    lines += padColumns("商品名稱", jsRound(printWidth * 0.68 / 2.0) * 2) + "數量"
    lines += divider

    for (item in order.items) {
      val quantity = maxOf(0.0, item.quantity)
      val itemRows = deliveryReceiptRow(item.name, "x${jsNumber(quantity)}", printWidth)
      lines += "\u001d!\u0011\u001bE\u0001${itemRows.joinToString("\n")}\u001bE\u0000\u001d!\u0000"
      for (choice in customizationEntries(item)) {
        val optionName = choice.name.trim()
          .replace(Regex("^\\s*(?:客製化|客製選項)\\s*[:：]\\s*"), "")
          .trim()
        if (optionName.isNotEmpty()) {
          val optionText = "  $optionName"
          lines += "\u001d!\u0001${wrapReceiptLine(optionText, printWidth).joinToString("\n")}\u001d!\u0000"
        }
      }
    }

    val units = order.items.sumOf { maxOf(0.0, it.quantity) }
    val statLeft = "應收金額：${if (order.amountAvailable == false) "未顯示" else money(order.total)}"
    val statRight = "商品總數：${jsNumber(units)}"
    val statColumns = charColumns(statLeft) + charColumns(statRight)
    val statRows = if (statColumns <= printWidth) {
      listOf(statLeft + " ".repeat(printWidth - statColumns) + statRight)
    } else {
      wrapReceiptLine(statLeft, printWidth) + wrapReceiptLine(statRight, printWidth)
    }
    lines += divider
    lines += "\u001bE\u0001"
    lines += statRows
    lines += "\u001bE\u0000"
    lines += divider

    if (note.isNotEmpty()) {
      val noteText = "備註：$note"
      lines += "\u001d!\u0011\u001bE\u0001"
      lines += wrapReceiptLine(noteText, printWidth / 2)
      lines += "\u001bE\u0000\u001d!\u0000"
    }
    val cutleryText = if (order.cutleryRequired) "【要附餐具】" else "不用餐具"
    lines += "\u001d!\u0011\u001bE\u0001"
    lines += wrapReceiptLine(cutleryText, printWidth / 2)
    lines += "\u001bE\u0000\u001d!\u0000"
    val footer = printer.receiptFooter.trim()
    if (footer.isNotEmpty()) lines += wrapReceiptLine(footer, printWidth)
    lines += "\n\n\n"
    return lines.joinToString("\n") + "\n"
  }

  /** Formats one item label using the same TSPL geometry and CRLF command framing as JS. */
  fun labelText(
    order: DeliveryOrderData,
    item: DeliveryItemData,
    sequence: Int,
    total: Int,
    label: DeliveryLabelSettings,
    storeName: String,
  ): String {
    fun safe(value: String, maxLength: Int = 36): String = value
      .replace(Regex("""[\u0000-\u001f\u007f"\\]"""), " ")
      .replace(Regex("\\s+"), " ")
      .take(maxLength)

    val width = label.widthMm
    val platformBase = when {
      order.source == "uber" -> "Uber Eats"
      order.source == "foodpanda" -> "foodpanda"
      order.serviceMode == "instore_dinein" -> "內用"
      else -> "外帶"
    }
    val platform = if (order.reprintFlag) "補印 $platformBase" else platformBase
    val externalOrderNumber = order.platformOrderId.ifEmpty { orderNumber(order.id) }
    val shortNumber = externalOrderNumber.takeLast(4)
    val options = safe(customizationEntries(item).joinToString("/") { it.name }, 160)
    val rule = "--------------------------------"
    val x = 20
    val boldX = x + 1
    val rightX = (if (width == 40) 158 else 238) + 42
    val qtyX = (if (width == 40) 228 else 308) + 12
    val productY = 56
    val customY = productY + 54
    val labelHeightDots = jsRound(label.heightMm * 8.0)
    val footerY = labelHeightDots - 38
    val dividerY = footerY - 32
    val product = safe(item.name)
    val productText = "TEXT $x,$productY,\"TST24.BF2\",0,1,2,\"$product\"\r\n" +
      "TEXT $boldX,$productY,\"TST24.BF2\",0,1,2,\"$product\"\r\n"
    val optionWidth = maxOf(8, (width * 8 - x - 20) / 12)
    val maxOptionLines = maxOf(0, minOf(2, (dividerY - customY - 24) / 24 + 1))
    val customLines = if (options.isNotEmpty()) wrapReceiptLine(options, optionWidth).take(maxOptionLines) else emptyList()
    val customLine = customLines.mapIndexed { index, line ->
      val y = customY + index * 24
      val text = safe(line, 160)
      "TEXT $x,$y,\"TST24.BF2\",0,1,1,\"$text\"\r\n" +
        "TEXT $boldX,$y,\"TST24.BF2\",0,1,1,\"$text\"\r\n"
    }.joinToString("")
    val labelStore = safe(storeName.ifEmpty { "橘點門市" })
    return "SIZE ${width} mm,${label.heightMm} mm\r\n" +
      "GAP 2 mm,0 mm\r\nDIRECTION 1\r\nDENSITY 10\r\nSPEED 4\r\nCLS\r\n" +
      "TEXT $x,8,\"TST24.BF2\",0,1,1,\"${safe(platform)}\"\r\n" +
      "TEXT $rightX,8,\"TST24.BF2\",0,1,1,\"單號:${safe(shortNumber)}\"\r\n" +
      "TEXT $x,34,\"TST24.BF2\",0,1,1,\"$rule\"\r\n" +
      productText + customLine +
      "TEXT $x,$dividerY,\"TST24.BF2\",0,1,1,\"$rule\"\r\n" +
      "TEXT $x,$footerY,\"TST24.BF2\",0,1,1,\"$labelStore\"\r\n" +
      "TEXT $qtyX,$footerY,\"TST24.BF2\",0,1,1,\"($sequence/$total)\"\r\n" +
      "PRINT 1,1\r\n"
  }

  /** Mirrors printOrderLabels' eligibility and quantity semantics for dispatch orchestration. */
  fun eligibleLabelItems(order: DeliveryOrderData): List<DeliveryItemData> =
    order.items.filter { it.printLabel != false && it.isOrderExtra != true }

  /** Total physical labels produced by eligible items, clamping negative quantities to zero. */
  fun labelCount(order: DeliveryOrderData): Int = eligibleLabelItems(order)
    .sumOf { maxOf(0.0, it.quantity).toInt() }

  private data class Option(val group: String, val name: String)

  private fun customizationEntries(item: DeliveryItemData): List<Option> {
    val result = mutableListOf<Option>()
    val seen = mutableSetOf<String>()
    val sources = listOf(item.customizations, item.choices, item.options, item.modifiers)
    for (source in sources) for (entry in source) {
      val name = (entry.name.ifEmpty { entry.label }).trim()
      if (name.isEmpty()) continue
      val group = entry.group.trim()
      val key = "${group.lowercase(Locale.ROOT)}\u001f${name.lowercase(Locale.ROOT)}"
      if (seen.add(key)) result += Option(group, name)
    }
    return result
  }

  private fun deliveryPlatform(source: String): String = when (source) {
    "uber" -> "Uber Eats"
    "foodpanda" -> "foodpanda"
    else -> ""
  }

  private fun orderNumber(id: String): String = id.takeLast(3).uppercase(Locale.ROOT)

  private fun deliveryReceiptRow(name: String, quantity: String, width: Int): List<String> {
    val rowWidth = width / 2
    val quantityWidth = charColumns(quantity)
    val targetColumn = jsRound(width * 0.68 / 2.0)
    val quantityColumn = minOf(targetColumn, maxOf(1, rowWidth - quantityWidth))
    return wrapReceiptLine(name, quantityColumn).mapIndexed { index, line ->
      if (index == 0) padColumns(line, quantityColumn) + quantity else line
    }
  }

  private fun wrapReceiptLine(value: String, width: Int): List<String> {
    val lines = mutableListOf<String>()
    var current = StringBuilder()
    var columns = 0
    value.codePoints().toArray().forEach { codePoint ->
      val next = if (codePoint > 255) 2 else 1
      if (columns + next > width && current.isNotEmpty()) {
        lines += current.toString()
        current = StringBuilder()
        columns = 0
      }
      current.appendCodePoint(codePoint)
      columns += next
    }
    if (current.isNotEmpty() || lines.isEmpty()) lines += current.toString()
    return lines
  }

  private fun charColumns(value: String): Int = value.codePoints().toArray().sumOf { if (it > 255) 2 else 1 }

  private fun padColumns(value: String, width: Int): String {
    var out = StringBuilder()
    var used = 0
    for (codePoint in value.codePoints().toArray()) {
      val size = if (codePoint > 255) 2 else 1
      if (used + size > width) break
      out.appendCodePoint(codePoint)
      used += size
    }
    return out.toString() + " ".repeat(maxOf(0, width - used))
  }

  private fun money(value: Double): String {
    val safeValue = if (value.isFinite()) value else 0.0
    val rounded = BigDecimal.valueOf(safeValue).setScale(0, RoundingMode.HALF_UP).toBigInteger().toString()
    val negative = rounded.startsWith("-")
    val digits = if (negative) rounded.drop(1) else rounded
    val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
    return (if (negative) "-$" else "$") + grouped
  }

  private fun jsNumber(value: Double): String {
    if (!value.isFinite()) return "0"
    if (value == 0.0) return "0"
    val text = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    return text
  }

  private fun formatTaipeiTime(value: Any?): String {
    val zone = ZoneId.of("Asia/Taipei")
    val instant = when (value) {
      is Number -> Instant.ofEpochMilli(value.toLong())
      is String -> runCatching { Instant.parse(value) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(value).atZone(zone).toInstant() }.getOrNull()
        ?: Instant.now()
      else -> Instant.now()
    }
    return DateTimeFormatter.ofPattern("MM/dd\u2009HH:mm", Locale.forLanguageTag("zh-TW"))
      .withZone(zone).format(instant)
  }

  private fun jsRound(value: Double): Int = kotlin.math.floor(value + 0.5).toInt()
}

private fun JSONObject.stringValue(name: String): String {
  val value = opt(name)
  return when (value) {
    null, JSONObject.NULL -> ""
    is String -> value
    else -> value.toString()
  }
}

private fun JSONObject.numberValue(name: String): Double? = when (val value = opt(name)) {
  is Number -> value.toDouble()
  is String -> value.toDoubleOrNull()
  else -> null
}

private fun JSONObject.booleanValue(name: String): Boolean? = when (val value = opt(name)) {
  is Boolean -> value
  is Number -> value.toInt() != 0
  is String -> value.toBooleanStrictOrNull()
  else -> null
}

private fun JSONObject.customizationList(name: String): List<DeliveryCustomizationData> =
  optJSONArray(name).toObjectList().mapNotNull(DeliveryCustomizationData::fromJson)

private fun JSONArray?.toObjectList(): List<JSONObject> {
  if (this == null) return emptyList()
  return (0 until length()).mapNotNull { index ->
    when (val item = opt(index)) {
      is JSONObject -> item
      is String -> JSONObject().put("name", item)
      else -> null
    }
  }
}
