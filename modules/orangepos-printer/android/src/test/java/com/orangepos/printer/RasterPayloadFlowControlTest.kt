package com.orangepos.printer

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RasterPayloadFlowControlTest {
  @Test
  fun rasterIsWrittenIn512ByteChunksWithFlushAnd10msPauses() {
    val payload = ByteArray(1700)
    payload[0] = 0x1D.toByte()
    payload[1] = 0x76.toByte()
    payload[2] = 0x30
    payload[3] = 0x00
    payload[4] = 0x01
    payload[5] = 0x00
    payload[6] = 0x9C.toByte() // 1692 rows, plus the 8-byte GS v 0 header.
    payload[7] = 0x06

    val forwarded = ByteArrayOutputStream()
    val chunkSizes = mutableListOf<Int>()
    val pauses = mutableListOf<Long>()
    val output = object : OutputStream() {
      override fun write(value: Int) { forwarded.write(value) }
      override fun write(buffer: ByteArray, offset: Int, length: Int) {
        chunkSizes += length
        forwarded.write(buffer, offset, length)
      }
    }

    assertTrue(RasterPayloadFlowControl.writeIfRaster(payload, output, {}, { pauses += it }))
    assertEquals(listOf(512, 512, 512, 164), chunkSizes)
    assertEquals(listOf(10L, 10L, 10L), pauses)
    assertEquals(payload.toList(), forwarded.toByteArray().toList())
  }

  @Test
  fun nonRasterPayloadIsLeftForTheExistingTransportPath() {
    val output = ByteArrayOutputStream()
    var deadlineChecks = 0
    var pauses = 0
    val payload = "ordinary ESC/POS text".toByteArray()

    assertFalse(RasterPayloadFlowControl.writeIfRaster(payload, output, { deadlineChecks++ }, { pauses++ }))
    assertEquals(0, output.size())
    assertEquals(0, deadlineChecks)
    assertEquals(0, pauses)
  }

  @Test
  fun incompleteGsV0CommandIsNotClassifiedAsRaster() {
    val payload = byteArrayOf(0x1D, 0x76, 0x30, 0x00, 0x01, 0x00, 0x02, 0x00, 0x00)
    assertFalse(RasterPayloadFlowControl.writeIfRaster(payload, ByteArrayOutputStream(), {}, {}))
  }
}
