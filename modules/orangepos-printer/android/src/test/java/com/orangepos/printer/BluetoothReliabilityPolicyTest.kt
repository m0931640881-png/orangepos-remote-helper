package com.orangepos.printer

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothReliabilityPolicyTest {
  private val policy = BluetoothReliabilityPolicy()

  @Test
  fun `secure connection succeeds without fallback`() {
    val attempts = mutableListOf<BluetoothReliabilityPolicy.ConnectStrategy>()
    val pauses = mutableListOf<Long>()

    policy.connectWithFallback(
      connect = { strategy ->
        attempts += strategy
        if (strategy != BluetoothReliabilityPolicy.ConnectStrategy.SECURE) error("fallback should not run")
      },
      pause = pauses::add,
    )

    assertEquals(listOf(BluetoothReliabilityPolicy.ConnectStrategy.SECURE), attempts)
    assertTrue(pauses.isEmpty())
  }

  @Test
  fun `insecure connection success stops before reflection`() {
    val attempts = mutableListOf<BluetoothReliabilityPolicy.ConnectStrategy>()
    val pauses = mutableListOf<Long>()

    policy.connectWithFallback(
      connect = { strategy ->
        attempts += strategy
        if (strategy != BluetoothReliabilityPolicy.ConnectStrategy.INSECURE) throw IOException("secure rejected")
      },
      pause = pauses::add,
    )

    assertEquals(
      listOf(BluetoothReliabilityPolicy.ConnectStrategy.SECURE, BluetoothReliabilityPolicy.ConnectStrategy.INSECURE),
      attempts,
    )
    assertTrue(pauses.isEmpty())
  }

  @Test
  fun `connection falls back secure then insecure then reflection in order`() {
    val attempts = mutableListOf<BluetoothReliabilityPolicy.ConnectStrategy>()
    val pauses = mutableListOf<Long>()

    policy.connectWithFallback(
      connect = { strategy ->
        attempts += strategy
        if (strategy != BluetoothReliabilityPolicy.ConnectStrategy.REFLECTION) throw IOException("not available")
      },
      pause = pauses::add,
    )

    assertEquals(BluetoothReliabilityPolicy.STRATEGIES, attempts)
    assertTrue(pauses.isEmpty())
  }

  @Test
  fun `each failed connection candidate is closed and successful candidate is retained`() {
    data class FakeSocket(var closed: Boolean = false)
    val candidates = mutableListOf<FakeSocket>()

    policy.connectWithFallback(
      connect = { strategy ->
        candidates += FakeSocket()
        if (strategy != BluetoothReliabilityPolicy.ConnectStrategy.REFLECTION) throw IOException("connect failed")
      },
      onAttemptFailure = { _, _ -> candidates.last().closed = true },
      pause = {},
    )

    assertEquals(3, candidates.size)
    assertTrue(candidates[0].closed)
    assertTrue(candidates[1].closed)
    assertTrue(!candidates[2].closed)
  }

  @Test
  fun `all strategies retry for three rounds with 800ms between rounds then fail`() {
    val attempts = mutableListOf<BluetoothReliabilityPolicy.ConnectStrategy>()
    val pauses = mutableListOf<Long>()
    var closedCandidates = 0

    val failure = assertThrows(IOException::class.java) {
      policy.connectWithFallback(
        connect = { strategy ->
          attempts += strategy
          throw IOException("connection refused")
        },
        onAttemptFailure = { _, _ -> closedCandidates += 1 },
        pause = pauses::add,
      )
    }

    assertEquals(9, attempts.size)
    assertEquals((0 until 3).flatMap { BluetoothReliabilityPolicy.STRATEGIES }, attempts)
    assertEquals(listOf(800L, 800L), pauses)
    assertEquals(9, closedCandidates)
    assertTrue(failure.message!!.contains("3 輪"))
    assertTrue(failure.cause is IOException)
  }

  @Test
  fun `payload is sent as 256 byte packets with flush and 20ms pacing including final packet`() {
    val payload = ByteArray(600) { (it % 251).toByte() }
    val output = ByteArrayOutputStream()
    val packetSizes = mutableListOf<Int>()
    var flushCount = 0
    val pauses = mutableListOf<Long>()

    policy.writeInChunks(
      payload = payload,
      write = { bytes, offset, count ->
        packetSizes += count
        output.write(bytes, offset, count)
      },
      flush = { flushCount += 1 },
      pause = pauses::add,
    )

    assertEquals(listOf(256, 256, 88), packetSizes)
    assertArrayEquals(payload, output.toByteArray())
    assertEquals(3, flushCount)
    assertEquals(listOf(20L, 20L, 20L), pauses)
  }

  @Test
  fun `partial packet write error propagates without retry`() {
    var writeCalls = 0
    val pauses = mutableListOf<Long>()
    val failure = assertThrows(IOException::class.java) {
      policy.writeInChunks(
        payload = ByteArray(300),
        write = { _, _, _ -> writeCalls += 1; throw IOException("simulated partial write") },
        flush = {},
        pause = pauses::add,
      )
    }

    assertEquals(1, writeCalls)
    assertTrue(pauses.isEmpty())
    assertEquals("simulated partial write", failure.message)
  }

  @Test
  fun `heartbeat sends exact non-printing status query after each 30 second interval`() = runBlocking {
    var sends = 0
    val waits = mutableListOf<Long>()
    val queries = mutableListOf<ByteArray>()

    policy.runHeartbeats(
      shouldContinue = { sends < 2 },
      wait = { interval -> waits += interval },
      sendQuery = { query -> sends += 1; queries += query },
    )

    assertEquals(listOf(30_000L, 30_000L), waits)
    assertEquals(2, queries.size)
    queries.forEach { assertArrayEquals(byteArrayOf(0x10, 0x04, 0x01), it) }
    assertEquals(3, BluetoothReliabilityPolicy.STATUS_QUERY.size)
  }

  @Test
  fun `heartbeat exits without sending query when session stops during wait`() = runBlocking {
    var active = true
    var sends = 0
    val waits = mutableListOf<Long>()

    policy.runHeartbeats(
      shouldContinue = { active },
      wait = { interval -> waits += interval; active = false },
      sendQuery = { sends += 1 },
    )

    assertEquals(listOf(30_000L), waits)
    assertEquals(0, sends)
  }
}
