package com.orangepos.printer

import java.io.OutputStream

/** Flow control for raster GS v 0 payloads only; non-raster transport policy remains untouched. */
internal object RasterPayloadFlowControl {
  const val CHUNK_SIZE = 512
  const val INTER_CHUNK_DELAY_MS = 10L

  fun writeIfRaster(
    payload: ByteArray,
    output: OutputStream,
    checkDeadline: () -> Unit,
    pause: (Long) -> Unit,
  ): Boolean {
    if (!containsCompleteGsV0(payload)) return false

    var offset = 0
    while (offset < payload.size) {
      checkDeadline()
      val length = minOf(CHUNK_SIZE, payload.size - offset)
      output.write(payload, offset, length)
      output.flush()
      offset += length
      if (offset < payload.size) pause(INTER_CHUNK_DELAY_MS)
    }
    return true
  }

  private fun containsCompleteGsV0(payload: ByteArray): Boolean {
    if (payload.size < 8) return false
    for (offset in 0..payload.size - 8) {
      if ((payload[offset].toInt() and 0xFF) != 0x1D ||
        (payload[offset + 1].toInt() and 0xFF) != 0x76 ||
        (payload[offset + 2].toInt() and 0xFF) != 0x30 ||
        (payload[offset + 3].toInt() and 0xFF) != 0x00
      ) continue

      val rowBytes = (payload[offset + 4].toInt() and 0xFF) or ((payload[offset + 5].toInt() and 0xFF) shl 8)
      val rows = (payload[offset + 6].toInt() and 0xFF) or ((payload[offset + 7].toInt() and 0xFF) shl 8)
      if (rowBytes <= 0 || rows <= 0) continue
      val rasterDataLength = rowBytes.toLong() * rows.toLong()
      if (rasterDataLength <= payload.size - (offset + 8).toLong()) return true
    }
    return false
  }
}
