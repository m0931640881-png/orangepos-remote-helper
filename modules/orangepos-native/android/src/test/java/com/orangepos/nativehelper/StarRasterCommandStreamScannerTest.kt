package com.orangepos.nativehelper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StarRasterCommandStreamScannerTest {
  @Test
  fun allTen04QueriesReplyWithOnlyOneOnlineByteAndConsumeFullReadyQuery() {
    val result = consume(newScanner(), bytes(0x10, 0x04, 0x12, 0x02, 0x10, 0x04, 0x01))
    val replies = property(result, "replies") as List<ByteArray>

    assertEquals(2, replies.size)
    assertArrayEquals(bytes(0x12), replies[0])
    assertArrayEquals(bytes(0x12), replies[1])
    assertEquals(0, (property(result, "printData") as ByteArray).size)
    assertFalse(property(result, "awaitingContinuation") as Boolean)
  }

  @Test
  fun gsERequestsReturnTmM30VersionTextForEachFunctionCode() {
    val result = consume(
      newScanner(),
      bytes(
        0x1d, 0x28, 0x45, 0x02, 0x00, 0x06, 0x03,
        0x1d, 0x28, 0x45, 0x02, 0x00, 0x06, 0x0b,
      ),
    )
    val replies = property(result, "replies") as List<ByteArray>
    val versionText = "01.10 ESC/POS".toByteArray(Charsets.US_ASCII)

    assertEquals(2, replies.size)
    assertArrayEquals(bytes(0x37, 0x21, 0x03) + versionText + bytes(0x00), replies[0])
    assertArrayEquals(bytes(0x37, 0x21, 0x0b) + versionText + bytes(0x00), replies[1])
    assertEquals(0, (property(result, "printData") as ByteArray).size)
  }

  @Test
  fun legacyStatusFilterAlsoReturnsOnlyOneOnlineByte() {
    val result = EscPosStatusFilter().consume(bytes(0x10, 0x04, 0x12, 0x02))
    assertArrayEquals(bytes(0x12), result.replies.single())
    assertEquals(0, result.printData.size)
  }

  @Test
  fun tcpCk710StatusOverrideReturnsExactElevenByteReadyFrame() {
    val ready = bytes(0x23, 0x86, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    val scanner = newScanner(mapOf("10 14 06" to ready, "10 14 08" to ready))
    val result = consume(
      scanner,
      bytes(
        0x10, 0x14, 0x06, 0x04, 0x00, 0x01, 0x03, 0x14, 0x01, 0x06, 0x02, 0x08,
        0x10, 0x14, 0x08, 0x01, 0x03, 0x14, 0x01, 0x06, 0x02, 0x08,
      ),
    )
    val replies = property(result, "replies") as List<ByteArray>

    assertEquals(2, replies.size)
    assertEquals(11, replies[0].size)
    assertArrayEquals(ready, replies[0])
    assertArrayEquals(ready, replies[1])
    assertEquals(0, (property(result, "printData") as ByteArray).size)
    assertFalse(property(result, "awaitingContinuation") as Boolean)
  }

  @Test
  fun tcpSingleZeroByteReturnsExactElevenByteReadyFrameWithoutPrintData() {
    val ready = bytes(0x23, 0x86, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    val result = consume(newScanner(mapOf("00" to ready)), bytes(0x00))
    val replies = property(result, "replies") as List<ByteArray>

    assertEquals(1, replies.size)
    assertArrayEquals(ready, replies.single())
    assertEquals(0, (property(result, "printData") as ByteArray).size)
    assertEquals("control", property(result, "packetKind"))
  }

  @Test
  fun tcpSingleZeroByteProbeIsHandledBeforePendingPartialCommandPrefix() {
    val ready = bytes(0x23, 0x86, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    val scanner = newScanner(mapOf("00" to ready))
    val prefix = consume(scanner, bytes(0x1d))
    assertEquals("partial", property(prefix, "packetKind"))

    val result = consume(scanner, bytes(0x00))
    assertArrayEquals(ready, (property(result, "replies") as List<ByteArray>).single())
    assertEquals(0, (property(result, "printData") as ByteArray).size)
    assertEquals("control", property(result, "packetKind"))
    assertTrue(property(result, "awaitingContinuation") as Boolean)

    val continued = consume(scanner, bytes(0x56, 0x00))
    assertArrayEquals(bytes(0x1d, 0x56, 0x00), property(continued, "printData") as ByteArray)
  }

  @Test
  fun zeroByteInsideRasterPayloadIsPreservedInsteadOfTreatedAsTcpHandshake() {
    val scanner = newScanner(mapOf("00" to bytes(0x23, 0x86, 0, 0, 0, 0, 0, 0, 0, 0, 0)))
    val header = consume(scanner, bytes(0x1d, 0x76, 0x30, 0x00, 0x01, 0x00, 0x01, 0x00))
    assertTrue(property(header, "awaitingContinuation") as Boolean)

    val payload = consume(scanner, bytes(0x00))
    assertTrue((property(payload, "replies") as List<*>).isEmpty())
    assertArrayEquals(bytes(0x00), property(payload, "printData") as ByteArray)
  }

  @Test
  fun recognizedOcrTextWithoutPlatformMarkerUsesPrintOnlyFallback() {
    val decoded = DecodedBluetoothReceipt(
      rawText = "recognized receipt content",
      platform = null,
      orderNumber = null,
      amount = null,
      items = emptyList(),
      notes = emptyList(),
      customerName = null,
      captureFingerprint = "",
      autoCaptureEligible = false,
      captureEligibilityReason = "platform_marker_missing_or_ambiguous",
      encodingCandidates = emptyList(),
      imageCount = 1,
      ocrAvailable = true,
    )

    assertTrue(shouldDispatchVirtualPrinterFallback(decoded))
    assertFalse(shouldDispatchVirtualPrinterFallback(decoded.copy(rawText = " ")))
  }

  @Test
  fun starRasterPayloadSplitAcrossReadsBecomesGsV0WithoutParsingPixelsAsCommands() {
    val scanner = newScanner()
    val rasterPrefix = bytes(0x1b, 0x2a, 0x72, 0x41, 0x62, 0x06, 0x00, 0x10, 0x04)
    val first = consume(scanner, rasterPrefix)

    assertTrue(property(first, "awaitingContinuation") as Boolean)
    assertEquals(0, (property(first, "printData") as ByteArray).size)
    assertTrue((property(first, "replies") as List<*>).isEmpty())

    // Embedded 10 04 01 and 1D 56 00 are raster pixels, not status/cut commands.
    val payloadTailAndModeExit = bytes(0x01, 0x1d, 0x56, 0x00, 0x1b, 0x2a, 0x72, 0x42)
    val second = consume(scanner, payloadTailAndModeExit)
    val expected = bytes(0x1d, 0x76, 0x30, 0x00, 0x48, 0x00, 0x02, 0x00) +
      bytes(0x10, 0x04, 0x01, 0x1d, 0x56, 0x00) + ByteArray(138)

    assertArrayEquals(expected, property(second, "printData") as ByteArray)
    assertTrue((property(second, "replies") as List<*>).isEmpty())
    assertFalse(property(second, "awaitingContinuation") as Boolean)
  }

  private fun newScanner(overrides: Map<String, ByteArray> = emptyMap()): Any {
    val type = Class.forName("com.orangepos.nativehelper.PrinterCommandStreamScanner")
    val constructor = type.getDeclaredConstructor(Map::class.java)
    constructor.isAccessible = true
    return constructor.newInstance(overrides)
  }

  private fun consume(scanner: Any, bytes: ByteArray): Any {
    val method = scanner.javaClass.getDeclaredMethod("consume", ByteArray::class.java)
    method.isAccessible = true
    return method.invoke(scanner, bytes)
  }

  private fun property(instance: Any, name: String): Any? {
    val field = instance.javaClass.getDeclaredField(name)
    field.isAccessible = true
    return field.get(instance)
  }

  private fun bytes(vararg values: Int) = ByteArray(values.size) { index -> values[index].toByte() }
}
