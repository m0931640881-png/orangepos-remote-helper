package com.orangepos.printer

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test

class DeliveryOrderFormatterTest {
  private val order = DeliveryOrderData(
    id = "store-order-aa91c7",
    source = "uber",
    sourceLabel = "Uber Eats 外送",
    serviceMode = "delivery",
    platformOrderId = "TW-外送-482719",
    createdAt = "2026-12-19T10:08:00+08:00",
    reprintFlag = true,
    total = 385.0,
    amountAvailable = false,
    note = "少冰；請放門口，get help center",
    cutleryRequired = true,
    items = listOf(
      DeliveryItemData(
        name = "珍珠奶茶（大杯）",
        quantity = 2.0,
        unitPrice = 85.0,
        printLabel = true,
        isOrderExtra = false,
        customizations = listOf(
          DeliveryCustomizationData(group = "甜度", name = "客製化：半糖", price = 0.0),
          DeliveryCustomizationData(group = "加料", name = "珍珠", price = 10.0),
        ),
        choices = listOf(
          DeliveryCustomizationData(group = "冰量", label = "少冰"),
          DeliveryCustomizationData(name = "去冰"),
        ),
        options = listOf(DeliveryCustomizationData(name = "珍珠")),
        modifiers = listOf(DeliveryCustomizationData(name = "加椰果")),
      ),
      DeliveryItemData(
        name = "外送費",
        quantity = 1.0,
        unitPrice = 45.0,
        printLabel = false,
        isOrderExtra = true,
      ),
    ),
  )

  private val storeName = "橘點台北門市"
  private val receiptFooter = "感謝您的訂購\n請確認品項"
  private val big5 = Charset.forName("Big5")

  @Test
  fun `58mm delivery receipt matches complete JS output and Big5 bytes`() {
    assertParity(
      "receipt58",
      DeliveryOrderFormatter.receiptText(
        order,
        DeliveryReceiptSettings(paperWidth = 58, receiptHeader = "門市標頭", receiptFooter = receiptFooter),
        storeName,
      ),
    )
  }

  @Test
  fun `visible delivery amount matches complete JS output and Big5 bytes`() {
    assertParity(
      "receipt58Available",
      DeliveryOrderFormatter.receiptText(
        order.copy(amountAvailable = true),
        DeliveryReceiptSettings(paperWidth = 58, receiptHeader = "門市標頭", receiptFooter = receiptFooter),
        storeName,
      ),
    )
  }

  @Test
  fun `80mm delivery receipt matches complete JS output and Big5 bytes`() {
    assertParity(
      "receipt80",
      DeliveryOrderFormatter.receiptText(
        order,
        DeliveryReceiptSettings(paperWidth = 80, receiptHeader = "門市標頭", receiptFooter = receiptFooter),
        storeName,
      ),
    )
  }

  @Test
  fun `40 by 30 TSPL label matches complete JS output and Big5 bytes`() {
    assertParity(
      "label40",
      DeliveryOrderFormatter.labelText(order, order.items[0], 1, 2, DeliveryLabelSettings(40, 30), storeName),
    )
  }

  @Test
  fun `50 by 40 TSPL label matches complete JS output and Big5 bytes`() {
    assertParity(
      "label50",
      DeliveryOrderFormatter.labelText(order, order.items[0], 1, 2, DeliveryLabelSettings(50, 40), storeName),
    )
  }

  @Test
  fun `label eligibility and count follow JS delivery label dispatch rules`() {
    assertEquals(listOf(order.items[0]), DeliveryOrderFormatter.eligibleLabelItems(order))
    assertEquals(2, DeliveryOrderFormatter.labelCount(order))
  }

  private fun assertParity(name: String, actual: String) {
    val expected = goldens()[name] ?: error("No JS golden output for $name")
    assertEquals("Complete formatter string differs from JS golden: $name", expected.utf8, actual)
    assertEquals("Big5 encoded bytes differ from JVM-generated JS golden: $name", expected.big5Hex, actual.toByteArray(big5).toHex())
  }

  private fun goldens(): Map<String, Golden> {
    val input = javaClass.classLoader!!.getResourceAsStream("com/orangepos/printer/delivery-order-goldens.tsv")
      ?: error("Missing delivery-order-goldens.tsv")
    return input.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
      lines.filter { it.isNotBlank() }.associate { line ->
        val fields = line.split('\t')
        require(fields.size == 3) { "Malformed golden line: ${fields.firstOrNull()}" }
        fields[0] to Golden(
          utf8 = String(Base64.getDecoder().decode(fields[1]), StandardCharsets.UTF_8),
          big5Hex = fields[2],
        )
      }
    }
  }

  private data class Golden(val utf8: String, val big5Hex: String)

  private fun ByteArray.toHex(): String = joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
