package com.orangepos.printer

import java.io.IOException

/** Deterministic transport policy shared by the Android module and JVM unit tests. */
internal class BluetoothReliabilityPolicy {
  enum class ConnectStrategy { SECURE, INSECURE, REFLECTION }

  companion object {
    const val MAX_CONNECT_ROUNDS = 3
    const val RETRY_DELAY_MS = 800L
    const val PACKET_SIZE_BYTES = 256
    const val INTER_PACKET_DELAY_MS = 20L
    const val HEARTBEAT_INTERVAL_MS = 30_000L
    val STATUS_QUERY = byteArrayOf(0x10, 0x04, 0x01)
    val STRATEGIES = listOf(ConnectStrategy.SECURE, ConnectStrategy.INSECURE, ConnectStrategy.REFLECTION)
  }

  fun connectWithFallback(
    connect: (ConnectStrategy) -> Unit,
    onAttemptFailure: (ConnectStrategy, Exception) -> Unit = { _, _ -> },
    pause: (Long) -> Unit,
  ) {
    var lastError: Exception? = null
    repeat(MAX_CONNECT_ROUNDS) { round ->
      for (strategy in STRATEGIES) {
        try {
          connect(strategy)
          return
        } catch (error: Exception) {
          lastError = error
          try {
            onAttemptFailure(strategy, error)
          } catch (cleanupError: Exception) {
            error.addSuppressed(cleanupError)
          }
        }
      }
      if (round < MAX_CONNECT_ROUNDS - 1) pause(RETRY_DELAY_MS)
    }
    throw IOException("Bluetooth SPP 安全、非安全及反射通道已依序嘗試 $MAX_CONNECT_ROUNDS 輪仍無法連線。", lastError)
  }

  fun writeInChunks(
    payload: ByteArray,
    write: (ByteArray, Int, Int) -> Unit,
    flush: () -> Unit,
    pause: (Long) -> Unit,
  ) {
    var offset = 0
    while (offset < payload.size) {
      val count = minOf(PACKET_SIZE_BYTES, payload.size - offset)
      write(payload, offset, count)
      flush()
      offset += count
      pause(INTER_PACKET_DELAY_MS)
    }
  }

  suspend fun runHeartbeats(
    shouldContinue: () -> Boolean,
    wait: suspend (Long) -> Unit,
    sendQuery: (ByteArray) -> Unit,
  ) {
    while (shouldContinue()) {
      wait(HEARTBEAT_INTERVAL_MS)
      if (!shouldContinue()) break
      sendQuery(STATUS_QUERY.copyOf())
    }
  }
}
