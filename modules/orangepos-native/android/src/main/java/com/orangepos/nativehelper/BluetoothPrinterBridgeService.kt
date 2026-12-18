package com.orangepos.nativehelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.AudioAttributes
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.net.wifi.WifiManager
import android.util.Log
import android.speech.tts.TextToSpeech
import org.json.JSONArray
import org.json.JSONObject
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Collections
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private data class VirtualNetworkIdentity(val ip: ByteArray, val subnetMask: ByteArray, val gateway: ByteArray, val mac: ByteArray)

/** Scans one continuous printer stream for both SPP and TCP, retaining partial commands across reads. */
private class PrinterCommandStreamScanner(private val statusReplyOverrides: Map<String, ByteArray> = emptyMap()) {
  data class Result(
    val printData: ByteArray,
    val replies: List<ByteArray>,
    val awaitingContinuation: Boolean,
    val packetKind: String,
    val replyExpected: Boolean,
  )

  private var pending = ByteArray(0)
  private var opaquePayloadRemaining = 0L
  private var discardOptionalFormFeed = false
  private var starRasterMode = false
  private val channelOpenAck = byteArrayOf(0x16, 0x01, 0x05, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x10)

  @Synchronized
  fun consume(input: ByteArray): Result {
    // TCP's isolated 00 ready probe must not be absorbed by a stale partial command prefix.
    // Keep raster bytes opaque; only the TCP profile supplies this override.
    val singleZeroReply = statusReplyOverrides["00"]
    if (input.size == 1 && input[0] == 0.toByte() && singleZeroReply != null && opaquePayloadRemaining == 0L) {
      return Result(ByteArray(0), listOf(singleZeroReply), pending.isNotEmpty(), "control", true)
    }

    val data = pending + input
    val printData = ByteArrayOutputStream(data.size)
    val replies = mutableListOf<ByteArray>()
    var index = 0
    var sawControl = false

    while (index < data.size) {
      val remaining = data.size - index
      val first = u8(data[index])
      val second = if (remaining >= 2) u8(data[index + 1]) else -1

      // ESC J 00 may be followed by an optional 0C in a later transport read.
      if (discardOptionalFormFeed) {
        discardOptionalFormFeed = false
        if (first == 0x0c) {
          sawControl = true
          index++
          continue
        }
      }

      // Raster data is opaque: command-like bytes inside image payloads must not be parsed.
      if (opaquePayloadRemaining > 0) {
        printData.write(data[index].toInt())
        index++
        opaquePayloadRemaining--
        continue
      }

      if (remaining == 1 && (first == 0x10 || first == 0x16 || first == 0x1d || first == 0x1b)) break

      if (first == 0x16 && second == 0x01) {
        if (remaining < 8) break
        replies += channelOpenAck
        sawControl = true
        index += 8
        continue
      }

      if (first == 0x10 && second == 0x04) {
        if (remaining < 3) break
        val selector = u8(data[index + 2])
        val commandLength = if (selector == 0x12) 4 else 3
        if (remaining < commandLength) break
        replies += byteArrayOf(0x12)
        sawControl = true
        index += commandLength
        continue
      }

      if (first == 0x1b && second == 0x4a) {
        if (remaining < 3) break
        val parameter = u8(data[index + 2])
        var commandLength = 3
        if (parameter == 0x00) {
          if (remaining >= 4 && u8(data[index + 3]) == 0x0c) commandLength = 4
          else if (remaining == 3) discardOptionalFormFeed = true
        }
        replies += ESC_J_READY_REPLY
        sawControl = true
        index += commandLength
        continue
      }

      if (first == 0x10 && second == 0x14) {
        if (remaining < 3) break
        val commandLength = when (u8(data[index + 2])) {
          0x06 -> 12
          0x08 -> 10
          else -> 0
        }
        if (commandLength > 0) {
          if (remaining < commandLength) break
          val probeKey = if (u8(data[index + 2]) == 0x06) "10 14 06" else "10 14 08"
          replies += statusReplyOverrides[probeKey] ?: if (u8(data[index + 2]) == 0x06) {
            byteArrayOf(0x37, 0x24, 0x00)
          } else {
            byteArrayOf(0x37, 0x25, 0x00)
          }
          sawControl = true
          index += commandLength
          continue
        }
      }

      if (first == 0x1d && second == 0x28) {
        if (remaining < 3) break
        val command = u8(data[index + 2])
        if (command == 0x45) {
          if (remaining < 7) {
            if (matchesPrefix(data, index, GS_E_PREFIX)) break
          } else if (matchesPrefix(data, index, GS_E_PREFIX)) {
            val function = data[index + 6]
            replies += byteArrayOf(0x37, 0x21, function) + "01.10 ESC/POS".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
            sawControl = true
            index += 7
            continue
          }
        }
        if (command == 0x4c) {
          if (remaining < 5) break
          val parameterLength = u8(data[index + 3]) + (u8(data[index + 4]) shl 8)
          val totalLength = 5L + parameterLength
          if (remaining.toLong() < totalLength) break
          val normalizedRaster = normalizeGsLRaster(data, index, parameterLength)
          if (normalizedRaster != null) printData.write(normalizedRaster) else sawControl = true
          index += totalLength.toInt()
          continue
        }
      }

      // Star Line Mode raster setup is stateful; strip setup commands and preserve
      // vertical spacing while normalizing each binary transfer to the existing GS v 0 OCR path.
      if (first == 0x1b && second == 0x2a && remaining >= 3 && u8(data[index + 2]) == 0x72) {
        if (remaining < 4) break
        val command = u8(data[index + 3])
        val argumentStart = when (command) {
          0x6d -> {
            if (remaining < 5) break
            index + 5
          }
          0x45, 0x46, 0x50, 0x51, 0x54, 0x4b, 0x59, 0x4e, 0x56, 0x65 -> index + 4
          else -> -1
        }
        if (argumentStart >= 0) {
          val terminator = findNullTerminator(data, argumentStart, STAR_RASTER_MAX_COMMAND_ARGUMENT_BYTES)
          if (terminator < 0) {
            if (data.size - argumentStart > STAR_RASTER_MAX_COMMAND_ARGUMENT_BYTES) {
              starRasterMode = false
              pending = ByteArray(0)
              index = data.size
              break
            }
            break
          }
          if (command == 0x59 && starRasterMode) {
            val verticalDots = String(data, argumentStart, terminator - argumentStart, Charsets.US_ASCII).toIntOrNull()
            if (verticalDots == null || verticalDots !in 0..STAR_RASTER_MAX_ROWS) starRasterMode = false
            else if (verticalDots > 0) printData.write(normalizeStarBlankRows(verticalDots))
          }
          sawControl = true
          index = terminator + 1
          continue
        }
        when (command) {
          0x41 -> starRasterMode = true // ESC * r A: enter raster mode
          0x42, 0x52 -> starRasterMode = false // ESC * r B: quit; R: initialize
        }
        sawControl = true
        index += 4
        continue
      }

      // Star b/k blocks have a little-endian 16-bit byte count. Do not scan inside
      // their payload: arbitrary image bytes may equal status or ESC/POS commands.
      if (starRasterMode && (first == 0x62 || first == 0x6b)) {
        if (remaining < 3) break
        val payloadLength = u8(data[index + 1]) + (u8(data[index + 2]) shl 8)
        if (payloadLength == 0) {
          sawControl = true
          index += 3
          continue
        }
        val commandLength = 3L + payloadLength
        if (remaining.toLong() < commandLength) break
        val normalized = normalizeStarRasterBlock(
          data,
          index + 3,
          payloadLength,
          autoLineFeed = first == 0x62,
        )
        if (normalized != null) printData.write(normalized) else starRasterMode = false
        sawControl = true
        index += commandLength.toInt()
        continue
      }

      if (first == 0x1d && second == 0x76) {
        if (remaining < 3) break
        if (u8(data[index + 2]) == 0x30) {
          if (remaining < 8) break
          val widthBytes = u8(data[index + 4]) + (u8(data[index + 5]) shl 8)
          val height = u8(data[index + 6]) + (u8(data[index + 7]) shl 8)
          printData.write(data, index, 8)
          index += 8
          opaquePayloadRemaining = widthBytes.toLong() * height
          continue
        }
      }

      if (first == 0x1b && second == 0x2a) {
        if (remaining < 3) break
        val mode = u8(data[index + 2])
        if (mode == 0 || mode == 1 || mode == 32 || mode == 33) {
          if (remaining < 5) break
          val width = u8(data[index + 3]) + (u8(data[index + 4]) shl 8)
          printData.write(data, index, 5)
          index += 5
          opaquePayloadRemaining = width.toLong() * (if (mode == 0 || mode == 1) 1 else 3)
          continue
        }
      }

      if (first == 0x1d && second == 0x49) {
        if (remaining < 3) break
        replies += printerIdReply(u8(data[index + 2]))
        sawControl = true
        index += 3
        continue
      }

      if (first == 0x1b && second == 0x1d) {
        if (remaining < 4) break
        if (u8(data[index + 2]) == 0x61) {
          val function = u8(data[index + 3])
          val capturedReply = if (function == 0x01) statusReplyOverrides["1B 1D 61 01"] else null
          replies += capturedReply ?: statusReplyOverrides["1B 1D 61 *"] ?: STAR_READY_STATUS
          sawControl = true
          index += 4
          continue
        }
      }

      if (first == 0x1d && second == 0x61) {
        if (remaining < 3) break
        replies += HEARTBEAT_STATUS
        sawControl = true
        index += 3
        continue
      }

      if (first == 0x1b && second == 0x3d) {
        if (remaining < 3) break
        sawControl = true
        index += 3
        continue
      }

      if (first == 0x1b && second == 0x06) {
        if (remaining < 3) break
        if (u8(data[index + 2]) == 0x01) replies += statusReplyOverrides["1B 06 01"] ?: STAR_READY_STATUS
        sawControl = true
        index += 3
        continue
      }

      if (first == 0x1b && second == 0x1e) {
        if (remaining < 3) break
        if (u8(data[index + 2]) == 0x61) replies += STAR_READY_STATUS
        sawControl = true
        index += 3
        continue
      }

      if (first == 0x1b && second == 0x76) {
        replies += byteArrayOf(0x00)
        sawControl = true
        index += 2
        continue
      }

      if (first == 0x1b && second == 0x0c && remaining >= 3 &&
        (u8(data[index + 2]) == 0x00 || u8(data[index + 2]) == 0x04)) {
        sawControl = true
        index += 3
        continue
      }

      if (first == 0x1b && second == 0x40) {
        sawControl = true
        index += 2
        continue
      }

      // Unknown framed channel bytes (including 16 02/16 03) are preserved verbatim.
      printData.write(data[index].toInt())
      index++
    }

    pending = data.copyOfRange(index, data.size)
    val output = printData.toByteArray()
    val packetKind = when {
      output.isNotEmpty() && sawControl -> "mixed"
      output.isNotEmpty() -> "candidate_data"
      sawControl -> "control"
      pending.isNotEmpty() -> "partial"
      else -> "empty"
    }
    return Result(output, replies, pending.isNotEmpty() || opaquePayloadRemaining > 0, packetKind, replies.isNotEmpty())
  }

  @Synchronized
  fun drainPending(): ByteArray {
    val trailingRasterBytes = if (opaquePayloadRemaining > 0) pending else ByteArray(0)
    opaquePayloadRemaining = (opaquePayloadRemaining - trailingRasterBytes.size).coerceAtLeast(0L)
    pending = ByteArray(0)
    return trailingRasterBytes
  }

  private fun matchesPrefix(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
    val count = minOf(data.size - offset, prefix.size)
    for (index in 0 until count) if (data[offset + index] != prefix[index]) return false
    return true
  }

  private fun findNullTerminator(data: ByteArray, start: Int, maximumBytes: Int): Int {
    val end = minOf(data.size, start + maximumBytes + 1)
    for (index in start until end) if (u8(data[index]) == 0) return index
    return -1
  }

  /** Converts Star raster bytes to the GS v 0 format already consumed by the OCR decoder. */
  private fun normalizeStarRasterBlock(data: ByteArray, offset: Int, byteCount: Int, autoLineFeed: Boolean): ByteArray? {
    val widthBytes = STAR_TSP143_RASTER_WIDTH_BYTES
    val rasterRows = (byteCount + widthBytes - 1) / widthBytes
    val height = rasterRows + if (autoLineFeed) 1 else 0
    val rasterPayloadBytes = widthBytes.toLong() * height
    if (height !in 1..STAR_RASTER_MAX_ROWS || rasterPayloadBytes > STAR_RASTER_MAX_PAYLOAD_BYTES || offset < 0 || offset + byteCount > data.size) return null
    val output = ByteArray(8 + rasterPayloadBytes.toInt())
    output[0] = 0x1d
    output[1] = 0x76
    output[2] = 0x30
    output[3] = 0x00
    output[4] = (widthBytes and 0xff).toByte()
    output[5] = (widthBytes ushr 8).toByte()
    output[6] = (height and 0xff).toByte()
    output[7] = (height ushr 8).toByte()
    data.copyInto(output, destinationOffset = 8, startIndex = offset, endIndex = offset + byteCount)
    return output
  }

  /** Encodes Star vertical movement as white rows so the OCR image keeps the received spacing. */
  private fun normalizeStarBlankRows(rows: Int): ByteArray {
    val widthBytes = STAR_TSP143_RASTER_WIDTH_BYTES
    val output = ByteArray(8 + widthBytes * rows)
    output[0] = 0x1d
    output[1] = 0x76
    output[2] = 0x30
    output[3] = 0x00
    output[4] = (widthBytes and 0xff).toByte()
    output[5] = (widthBytes ushr 8).toByte()
    output[6] = (rows and 0xff).toByte()
    output[7] = (rows ushr 8).toByte()
    return output
  }

  /** Converts Epson GS ( L Fn 112 row-packed raster payloads to the existing GS v 0 OCR input. */
  private fun normalizeGsLRaster(data: ByteArray, offset: Int, parameterLength: Int): ByteArray? {
    // Format: m=48, fn=112, format=48, bx, by, 49, xL, xH, yL, yH, then row data.
    if (parameterLength < GS_L_RASTER_HEADER_BYTES) return null
    if (u8(data[offset + 5]) != 0x30 || u8(data[offset + 6]) != 0x70 ||
      u8(data[offset + 7]) != 0x30 || u8(data[offset + 10]) != 0x31) return null
    val scaleX = u8(data[offset + 8])
    val scaleY = u8(data[offset + 9])
    if (scaleX !in 1..2 || scaleY !in 1..2) return null
    val width = u8(data[offset + 11]) + (u8(data[offset + 12]) shl 8)
    val height = u8(data[offset + 13]) + (u8(data[offset + 14]) shl 8)
    if (width !in 1..MAX_GS_L_RASTER_SIDE || height !in 1..MAX_GS_L_RASTER_SIDE ||
      width.toLong() * height > MAX_GS_L_RASTER_PIXELS) return null
    val widthBytes = (width + 7) / 8
    val payloadBytes = widthBytes.toLong() * height
    if (payloadBytes != (parameterLength - GS_L_RASTER_HEADER_BYTES).toLong()) return null
    val header = byteArrayOf(
      0x1d, 0x76, 0x30, 0x00,
      (widthBytes and 0xff).toByte(), (widthBytes ushr 8).toByte(),
      (height and 0xff).toByte(), (height ushr 8).toByte(),
    )
    val payloadStart = offset + 5 + GS_L_RASTER_HEADER_BYTES
    return header + data.copyOfRange(payloadStart, payloadStart + payloadBytes.toInt())
  }

  private fun u8(value: Byte) = value.toInt() and 0xff

  private fun printerIdReply(identifier: Int): ByteArray = when (identifier) {
    0x01, 0x31 -> byteArrayOf(0x20)
    0x02, 0x32 -> byteArrayOf(0x02)
    0x41, 0x65 -> byteArrayOf(0x5f) + "01.00 ESC/POS".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
    0x42, 0x66 -> byteArrayOf(0x5f) + "EPSON".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
    0x44, 0x68 -> byteArrayOf(0x5f) + "TM-m30-ORANGE".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
    0x45, 0x69 -> byteArrayOf(0x5f) + "20".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
    else -> PRINTER_MODEL_REPLY
  }

  private companion object {
    const val STAR_RASTER_MAX_COMMAND_ARGUMENT_BYTES = 255
    const val STAR_TSP143_RASTER_WIDTH_BYTES = 72
    const val STAR_RASTER_MAX_ROWS = 4096
    const val STAR_RASTER_MAX_PAYLOAD_BYTES = 2 * 1024 * 1024
    const val GS_L_RASTER_HEADER_BYTES = 10
    const val MAX_GS_L_RASTER_SIDE = 4096
    const val MAX_GS_L_RASTER_PIXELS = 8_000_000L
    val GS_E_PREFIX = byteArrayOf(0x1d, 0x28, 0x45, 0x02, 0x00, 0x06)
    val PRINTER_MODEL_REPLY = byteArrayOf(0x5f) + "TM-m30".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
    val HEARTBEAT_STATUS = byteArrayOf(0x14, 0x00, 0x00, 0x0f)
    val ESC_J_READY_REPLY = byteArrayOf(0x14, 0x00, 0x00, 0x0f, 0x12)
    val STAR_READY_STATUS = byteArrayOf(0x23, 0x86.toByte(), 0, 0, 0, 0, 0, 0, 0)
  }
}

internal fun shouldDispatchVirtualPrinterFallback(decoded: DecodedBluetoothReceipt): Boolean {
  val platformMarkerMissingOrAmbiguous = decoded.captureEligibilityReason == "platform_marker_missing_or_ambiguous"
  return decoded.rawText.isNotBlank() && (!decoded.autoCaptureEligible || platformMarkerMissingOrAmbiguous)
}

/** Bluetooth Classic SPP receiver for order data sent by compatible printer clients. */
class BluetoothPrinterBridgeService : Service() {
  @Volatile private var running = false
  @Volatile private var secureServerSocket: BluetoothServerSocket? = null
  @Volatile private var insecureServerSocket: BluetoothServerSocket? = null
  @Volatile private var tcpServerSocket: ServerSocket? = null
  @Volatile private var epsonEnpcSocket: DatagramSocket? = null
  @Volatile private var starSdpSocket: DatagramSocket? = null
  @Volatile private var selectedIdentity = DEFAULT_IDENTITY
  @Volatile private var bluetoothEnabled = true
  @Volatile private var tcpEnabled = true
  @Volatile private var actualBluetoothName = ""
  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null
  private val activeConnections = Collections.synchronizedSet(mutableSetOf<java.io.Closeable>())
  private val mdnsListeners = Collections.synchronizedSet(mutableSetOf<NsdManager.RegistrationListener>())
  private val generation = AtomicLong(0L)
  private val workers = Executors.newCachedThreadPool()
  private val scheduler = Executors.newSingleThreadScheduledExecutor()
  private val heartbeatScheduler = Executors.newScheduledThreadPool(4)
  private val captureRecovery = Executors.newSingleThreadScheduledExecutor()
  private val missedPrintVoiceScheduler = Executors.newSingleThreadScheduledExecutor()
  private val activeSppConnections = Collections.synchronizedSet(mutableSetOf<java.io.Closeable>())
  private val activeTcpConnections = Collections.synchronizedSet(mutableSetOf<java.io.Closeable>())
  private val sppReadinessLock = Any()
  private val packetCaptureLock = Any()
  private val diagnosticLock = Any()
  @Volatile private var recoveryStarted = false
  @Volatile private var missedPrintVoiceWatcherStarted = false
  private var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null

  override fun onCreate() {
    super.onCreate()
    liveService = this
    createNotificationChannel()
    startForegroundCompat(buildNotification("正在啟動藍牙收據接收器"))
    acquireServiceLocks()
    recognizer = runCatching {
      TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }.onFailure { Log.e(TAG, "Could not initialize bundled Chinese OCR", it) }.getOrNull()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopBridge()
        stopSelf(startId)
        return START_NOT_STICKY
      }
      ACTION_START, null -> {
        val requestedIdentity = intent?.getStringExtra(EXTRA_IDENTITY) ?: prefs(this).getString(KEY_IDENTITY, DEFAULT_IDENTITY) ?: DEFAULT_IDENTITY
        val identity = if (requestedIdentity in LEGACY_IDENTITIES) DEFAULT_IDENTITY else requestedIdentity
        if (identity !in ALLOWED_IDENTITIES) {
          updateState(this, "error", requestedIdentity, "unsupported_identity")
          stopSelf(startId)
          return START_NOT_STICKY
        }
        if (identity != requestedIdentity) {
          Log.i(TAG, "Migrating legacy virtual-printer identity $requestedIdentity to $identity")
          prefs(this).edit().putString(KEY_IDENTITY, identity).apply()
        }
        selectedIdentity = identity
        bluetoothEnabled = intent?.getBooleanExtra(EXTRA_BLUETOOTH_ENABLED, true) ?: prefs(this).getBoolean(KEY_BLUETOOTH_ENABLED, true)
        tcpEnabled = intent?.getBooleanExtra(EXTRA_TCP_ENABLED, true) ?: prefs(this).getBoolean(KEY_TCP_ENABLED, true)
        if (!bluetoothEnabled && !tcpEnabled) {
          updateState(this, "stopped", identity, "no_transport_enabled")
          stopSelf(startId)
          return START_NOT_STICKY
        }
        restartListener(identity, bluetoothEnabled, tcpEnabled)
        startCaptureRecovery()
        startMissedPrintVoiceWatcher()
        return START_STICKY
      }
      else -> return START_NOT_STICKY
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    stopBridge()
    if (liveService === this) liveService = null
    releaseServiceLocks()
    runCatching { recognizer?.close() }
    recognizer = null
    workers.shutdownNow()
    scheduler.shutdownNow()
    heartbeatScheduler.shutdownNow()
    captureRecovery.shutdownNow()
    missedPrintVoiceScheduler.shutdownNow()
    super.onDestroy()
  }

  private fun restartListener(identity: String, useBluetooth: Boolean, useTcp: Boolean) {
    val token = generation.incrementAndGet()
    running = true
    runCatching { secureServerSocket?.close() }
    runCatching { insecureServerSocket?.close() }
    secureServerSocket = null
    insecureServerSocket = null
    runCatching { tcpServerSocket?.close() }
    tcpServerSocket = null
    closeNetworkDiscovery()
    closeActiveConnections()
    resetSppListenerReadiness()
    setListenerReady(tcp = false)
    prefs(this).edit().putBoolean(KEY_STAR_SDP_LISTENING, false).apply()
    prefs(this).edit().putBoolean(KEY_BLUETOOTH_CLASS_SPOOF_ATTEMPTED, false)
      .putBoolean(KEY_BLUETOOTH_CLASS_SPOOFED, false).putString(KEY_BLUETOOTH_CLASS_ERROR, "").apply()
    prefs(this).edit().putString(KEY_IDENTITY, identity).putBoolean(KEY_BLUETOOTH_ENABLED, useBluetooth)
      .putBoolean(KEY_TCP_ENABLED, useTcp).apply()
    // A new listener session must not expose the previous session's receipt preview.
    prefs(this).edit().remove(KEY_LATEST_JOB).apply()
    updateState(this, "starting", identity, "")
    startForegroundCompat(buildNotification(if (useBluetooth && useTcp) "等待藍牙 SPP 與 Wi-Fi TCP 9100 連線" else if (useTcp) "等待 Wi-Fi TCP 9100 連線" else "等待藍牙 SPP 連線"))
    if (useBluetooth) {
      Thread({ acceptLoop(token, identity, secureChannel = true) }, "OrangePOS-Bluetooth-SPP-Secure-Accept").start()
      Thread({ acceptLoop(token, identity, secureChannel = false) }, "OrangePOS-Bluetooth-SPP-Insecure-Accept").start()
    }
    if (useTcp) Thread({ tcpAcceptLoop(token, identity) }, "OrangePOS-TCP-9100-Accept").start()
    if (useTcp) {
      Thread({ epsonEnpcLoop(token) }, "OrangePOS-Epson-ENPC-3289").start()
      registerMdnsService(token)
    }
    if (prefs(this).getBoolean(KEY_STAR_SDP_ENABLED, false)) {
      Thread({ starSdpLoop(token) }, "OrangePOS-Star-SDP-22222").start()
    }
  }

  private fun acceptLoop(token: Long, identity: String, secureChannel: Boolean) {
    val channelName = if (secureChannel) "secure" else "insecure"
    val adapter = BluetoothAdapter.getDefaultAdapter()
    if (adapter == null) {
      if (generation.get() == token) {
        setSppChannelReady(secureChannel, false)
        updateSppFailureState(identity, "bluetooth_not_supported")
      }
      return
    }
    try {
      requireConnectPermission()
      if (!adapter.isEnabled) {
        if (generation.get() == token) {
          setSppChannelReady(secureChannel, false)
          updateSppFailureState(identity, "bluetooth_disabled")
        }
        return
      }
      if (adapter.name != identity) runCatching { adapter.setName(identity) }
      actualBluetoothName = runCatching { adapter.name ?: "" }.getOrDefault("")
      if (secureChannel && generation.get() == token) applyPrinterBluetoothClass(adapter)
      while (running && generation.get() == token) {
        var listener: BluetoothServerSocket? = null
        try {
          listener = if (secureChannel) {
            adapter.listenUsingRfcommWithServiceRecord("SerialPort", SPP_UUID)
          } else {
            adapter.listenUsingInsecureRfcommWithServiceRecord("SerialPort", SPP_UUID)
          }
          if (!running || generation.get() != token) {
            runCatching { listener?.close() }
            return
          }
          if (secureChannel) secureServerSocket = listener else insecureServerSocket = listener
          setSppChannelReady(secureChannel, true)
          updateState(this, "listening", identity, if (actualBluetoothName != identity) "bluetooth_name_change_rejected" else "")
          startForegroundCompat(buildNotification("等待藍牙 SPP（${if (secureChannel) "Secure" else "Insecure"}）連線・$identity"))
          while (running && generation.get() == token) {
            val socket = listener.accept()
            dispatchConnection(socket, tcp = false) { receiveConnection(socket, identity) }
          }
        } catch (error: SecurityException) {
          if (generation.get() == token) {
            setSppChannelReady(secureChannel, false)
            updateSppFailureState(identity, "${channelName}_bluetooth_permission_revoked")
          }
          Log.e(TAG, "Bluetooth permission revoked while accepting $channelName SPP", error)
          return
        } catch (error: IOException) {
          if (running && generation.get() == token) {
            setSppChannelReady(secureChannel, false)
            updateSppFailureState(identity, error.message ?: "${channelName}_accept_failed", reconnecting = true)
            Log.w(TAG, "$channelName SPP accept interrupted; reopening server socket", error)
          }
        } finally {
          if (generation.get() == token) setSppChannelReady(secureChannel, false)
          if (secureChannel && secureServerSocket === listener) secureServerSocket = null
          if (!secureChannel && insecureServerSocket === listener) insecureServerSocket = null
          runCatching { listener?.close() }
        }
        if (running && generation.get() == token) Thread.sleep(REOPEN_DELAY_MS)
      }
    } catch (error: SecurityException) {
      if (generation.get() == token) {
        setSppChannelReady(secureChannel, false)
        updateSppFailureState(identity, "${channelName}_bluetooth_permission_missing")
      }
      Log.e(TAG, "Missing Bluetooth permissions for $channelName SPP", error)
    } catch (error: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (error: Exception) {
      if (generation.get() == token) {
        setSppChannelReady(secureChannel, false)
        updateSppFailureState(identity, error.message ?: "${channelName}_listener_failed")
      }
      Log.e(TAG, "Unable to start $channelName SPP listener", error)
    }
  }

  private fun tcpAcceptLoop(token: Long, identity: String) {
    while (running && generation.get() == token) {
      var listener: ServerSocket? = null
      try {
        listener = ServerSocket(TCP_PORT)
        listener.reuseAddress = true
        if (!running || generation.get() != token) {
          runCatching { listener?.close() }
          return
        }
        tcpServerSocket = listener
        setListenerReady(tcp = true)
        updateState(this, "listening", identity, "")
        while (running && generation.get() == token) {
          val socket = listener.accept()
          dispatchConnection(socket, tcp = true) { receiveTcpConnection(socket, identity) }
        }
      } catch (error: IOException) {
        if (running && generation.get() == token) {
          updateState(this, "reconnecting", identity, "tcp_accept_interrupted")
          Log.w(TAG, "TCP accept interrupted; reopening port $TCP_PORT", error)
        }
      } catch (error: Exception) {
        updateState(this, "error", identity, "tcp_listener_failed")
        Log.e(TAG, "Unable to start TCP receiver on port $TCP_PORT", error)
      } finally {
        if (generation.get() == token) setListenerReady(tcp = false)
        if (tcpServerSocket === listener) tcpServerSocket = null
        runCatching { listener?.close() }
      }
      if (running && generation.get() == token) try { Thread.sleep(REOPEN_DELAY_MS) }
      catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
    }
  }

  private fun epsonEnpcLoop(token: Long) {
    var socket: DatagramSocket? = null
    try {
      val listener = DatagramSocket(null).apply {
        reuseAddress = true
        broadcast = true
        bind(InetSocketAddress(EPSON_ENPC_PORT))
      }
      socket = listener
      epsonEnpcSocket = listener
      updateDiscoveryStatus(epsonListening = true, discoveryError = "")
      val buffer = ByteArray(MAX_DISCOVERY_DATAGRAM_BYTES)
      while (running && generation.get() == token && !listener.isClosed) {
        val request = DatagramPacket(buffer, buffer.size)
        listener.receive(request)
        val query = request.data.copyOfRange(request.offset, request.offset + request.length)
        val response = epsonEnpcResponse(query, networkIdentity(this)) ?: continue
        listener.send(DatagramPacket(response, response.size, request.address, request.port))
      }
    } catch (error: Exception) {
      if (running && generation.get() == token) {
        updateDiscoveryStatus(epsonListening = false, discoveryError = "epson_enpc:${error.message ?: error.javaClass.simpleName}")
        Log.e(TAG, "Epson ENPC listener failed on UDP $EPSON_ENPC_PORT", error)
      }
    } finally {
      if (epsonEnpcSocket === socket) epsonEnpcSocket = null
      runCatching { socket?.close() }
      if (generation.get() == token) updateDiscoveryStatus(epsonListening = false)
    }
  }

  private fun starSdpLoop(token: Long) {
    var socket: DatagramSocket? = null
    try {
      val listener = DatagramSocket(null).apply {
        reuseAddress = true
        broadcast = true
        bind(InetSocketAddress(STAR_SDP_PORT))
      }
      socket = listener
      starSdpSocket = listener
      updateDiscoveryStatus(starListening = true, discoveryError = "")
      val buffer = ByteArray(MAX_DISCOVERY_DATAGRAM_BYTES)
      while (running && generation.get() == token && !listener.isClosed) {
        val request = DatagramPacket(buffer, buffer.size)
        listener.receive(request)
        val query = request.data.copyOfRange(request.offset, request.offset + request.length)
        if (!isStarSdpQuery(query)) continue
        val cloneProfile = runCatching { JSONObject(LocalStore(this).engineerConfig().optJSONObject("ck710CloneProfile")?.toString() ?: "{}") }.getOrDefault(JSONObject())
        val template = decodeHex(cloneProfile.optString("udpResponseHex", ""))
        val response = starSdpResponse(networkIdentity(this), STAR_SHORT_MODEL, template)
        listener.send(DatagramPacket(response, response.size, request.address, request.port))
      }
    } catch (error: Exception) {
      if (running && generation.get() == token) {
        updateDiscoveryStatus(starListening = false, discoveryError = "star_sdp:${error.message ?: error.javaClass.simpleName}")
        Log.e(TAG, "Star SDP listener failed on UDP $STAR_SDP_PORT", error)
      }
    } finally {
      if (starSdpSocket === socket) starSdpSocket = null
      runCatching { socket?.close() }
      if (generation.get() == token) updateDiscoveryStatus(starListening = false)
    }
  }

  private fun registerMdnsService(token: Long) {
    updateDiscoveryStatus(mdnsRegistered = false, mdnsInstanceName = "", discoveryError = "")
    try {
      val manager = getSystemService(Context.NSD_SERVICE) as NsdManager
      val serviceInfo = NsdServiceInfo().apply {
        serviceName = "EPSON TM-m30"
        serviceType = MDNS_RAW_PRINT_TYPE
        port = TCP_PORT
      }
      val listener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(registered: NsdServiceInfo) {
          if (running && generation.get() == token) {
            updateDiscoveryStatus(mdnsRegistered = true, mdnsInstanceName = registered.serviceName, discoveryError = "")
          }
        }
        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
          mdnsListeners.remove(this)
          if (generation.get() == token) updateDiscoveryStatus(mdnsRegistered = false, discoveryError = "mdns_registration_failed:$errorCode")
          Log.e(TAG, "mDNS registration failed with code $errorCode")
        }
        override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) { mdnsListeners.remove(this) }
        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
          mdnsListeners.remove(this)
          Log.w(TAG, "mDNS unregistration failed with code $errorCode")
        }
      }
      mdnsListeners.add(listener)
      manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
    } catch (error: Exception) {
      updateDiscoveryStatus(mdnsRegistered = false, discoveryError = "mdns:${error.message ?: error.javaClass.simpleName}")
      Log.e(TAG, "Unable to register raw-print mDNS service", error)
    }
  }

  private fun closeNetworkDiscovery() {
    runCatching { epsonEnpcSocket?.close() }
    runCatching { starSdpSocket?.close() }
    epsonEnpcSocket = null
    starSdpSocket = null
    val listeners = synchronized(mdnsListeners) { mdnsListeners.toList().also { mdnsListeners.clear() } }
    val manager = runCatching { getSystemService(Context.NSD_SERVICE) as NsdManager }.getOrNull()
    if (manager != null) listeners.forEach { listener -> runCatching { manager.unregisterService(listener) } }
    updateDiscoveryStatus(epsonListening = false, starListening = false, mdnsRegistered = false, mdnsInstanceName = "")
  }

  private fun updateDiscoveryStatus(
    epsonListening: Boolean? = null,
    starListening: Boolean? = null,
    mdnsRegistered: Boolean? = null,
    mdnsInstanceName: String? = null,
    discoveryError: String? = null,
  ) {
    val editor = prefs(this).edit()
    epsonListening?.let { editor.putBoolean(KEY_EPSON_ENPC_LISTENING, it) }
    starListening?.let { editor.putBoolean(KEY_STAR_SDP_LISTENING, it) }
    mdnsRegistered?.let { editor.putBoolean(KEY_MDNS_REGISTERED, it) }
    mdnsInstanceName?.let { editor.putString(KEY_MDNS_INSTANCE_NAME, it) }
    discoveryError?.let { editor.putString(KEY_DISCOVERY_ERROR, it) }
    editor.apply()
  }

  private fun setListenerReady(tcp: Boolean) = prefs(this).edit().putBoolean(KEY_TCP_LISTENER_READY, tcp).apply()

  private fun resetSppListenerReadiness() {
    synchronized(sppReadinessLock) {
      prefs(this).edit().putBoolean(KEY_SPP_LISTENER_READY, false)
        .putBoolean(KEY_SECURE_SPP_LISTENER_READY, false)
        .putBoolean(KEY_INSECURE_SPP_LISTENER_READY, false).apply()
    }
  }

  private fun setSppChannelReady(secureChannel: Boolean, ready: Boolean) {
    synchronized(sppReadinessLock) {
      val store = prefs(this)
      val secureReady = if (secureChannel) ready else store.getBoolean(KEY_SECURE_SPP_LISTENER_READY, false)
      val insecureReady = if (secureChannel) store.getBoolean(KEY_INSECURE_SPP_LISTENER_READY, false) else ready
      store.edit().putBoolean(if (secureChannel) KEY_SECURE_SPP_LISTENER_READY else KEY_INSECURE_SPP_LISTENER_READY, ready)
        .putBoolean(KEY_SPP_LISTENER_READY, secureReady || insecureReady).apply()
    }
  }

  private fun updateSppFailureState(identity: String, error: String, reconnecting: Boolean = false) {
    val store = prefs(this)
    val anotherSppChannelReady = store.getBoolean(KEY_SECURE_SPP_LISTENER_READY, false) || store.getBoolean(KEY_INSECURE_SPP_LISTENER_READY, false)
    val tcpIsReady = tcpEnabled && store.getBoolean(KEY_TCP_LISTENER_READY, false)
    val state = when {
      anotherSppChannelReady || tcpIsReady -> "listening"
      reconnecting -> "reconnecting"
      else -> "error"
    }
    updateState(this, state, identity, error)
  }

  private fun applyPrinterBluetoothClass(adapter: BluetoothAdapter) {
    val expectedClass = 0x040680
    val errors = mutableListOf<String>()
    val setterSucceeded = runCatching {
      val bluetoothClassType = Class.forName("android.bluetooth.BluetoothClass")
      val constructor = bluetoothClassType.getDeclaredConstructor(Int::class.javaPrimitiveType!!).apply { isAccessible = true }
      val printerClass = constructor.newInstance(expectedClass)
      val setter = BluetoothAdapter::class.java.getDeclaredMethod("setBluetoothClass", bluetoothClassType).apply { isAccessible = true }
      val result = setter.invoke(adapter, printerClass)
      result !is Boolean || result
    }.getOrElse { error ->
      errors += "setBluetoothClass:${error.javaClass.simpleName}:${error.message.orEmpty()}"
      false
    }
    if (!setterSucceeded && errors.isEmpty()) errors += "setBluetoothClass_returned_false"

    runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val set = systemProperties.getDeclaredMethod("set", String::class.java, String::class.java).apply { isAccessible = true }
      set.invoke(null, "bluetooth.device.class_of_device", "0x040680")
    }.onFailure { error -> errors += "system_property:${error.javaClass.simpleName}:${error.message.orEmpty()}" }

    val observedClass = runCatching {
      val getter = BluetoothAdapter::class.java.getMethod("getBluetoothClass")
      val bluetoothClass = getter.invoke(adapter) ?: return@runCatching null
      val deviceClass = bluetoothClass.javaClass.getMethod("getDeviceClass").invoke(bluetoothClass) as? Int ?: return@runCatching null
      val hasRenderingService = bluetoothClass.javaClass.getMethod("hasService", Int::class.javaPrimitiveType!!)
        .invoke(bluetoothClass, 0x040000) as? Boolean ?: false
      if (hasRenderingService) deviceClass or 0x040000 else deviceClass
    }.onFailure { error -> errors += "readback:${error.javaClass.simpleName}:${error.message.orEmpty()}" }.getOrNull()
    val spoofed = observedClass == expectedClass
    if (!spoofed) errors += "readback_mismatch:${observedClass?.let { "0x${it.toString(16)}" } ?: "unavailable"}"
    prefs(this).edit().putBoolean(KEY_BLUETOOTH_CLASS_SPOOF_ATTEMPTED, true)
      .putBoolean(KEY_BLUETOOTH_CLASS_SPOOFED, spoofed)
      .putString(KEY_BLUETOOTH_CLASS_ERROR, if (spoofed) "" else errors.joinToString("; ").take(500)).apply()
    if (spoofed) Log.i(TAG, "Bluetooth class read back as 0x040680") else Log.w(TAG, "Bluetooth printer class could not be verified: ${errors.joinToString("; ")}")
  }

  private fun updateActiveClientCounts() {
    val sppCount = synchronized(activeSppConnections) { activeSppConnections.size }
    val tcpCount = synchronized(activeTcpConnections) { activeTcpConnections.size }
    prefs(this).edit().putInt(KEY_ACTIVE_SPP_CLIENTS, sppCount).putInt(KEY_ACTIVE_TCP_CLIENTS, tcpCount).apply()
  }

  private fun bufferPrintBytes(data: ByteArray, buffer: ByteArrayOutputStream, lock: Any, identity: String, transport: String, allowIdleFlush: Boolean = true): ScheduledFuture<*>? {
    if (data.isEmpty()) return null
    val completeJobs = mutableListOf<ByteArray>()
    var idleFlush: ScheduledFuture<*>? = null
    synchronized(lock) {
      if (buffer.size() + data.size > MAX_JOB_BYTES) {
        buffer.reset()
        updateState(this, "error", identity, "receipt_exceeded_2mb")
        return null
      }
      buffer.write(data)
      val (jobs, incomplete) = BluetoothReceiptDecoder.splitCompleteJobsAtCut(buffer.toByteArray())
      if (jobs.isNotEmpty()) {
        completeJobs.addAll(jobs)
        buffer.reset()
        buffer.write(incomplete)
      }
      if (allowIdleFlush && BluetoothReceiptDecoder.hasReceiptContent(buffer.toByteArray())) {
        idleFlush = scheduler.schedule({ flushJob(buffer, lock, identity, transport) }, JOB_IDLE_FLUSH_MS, TimeUnit.MILLISECONDS)
      }
    }
    completeJobs.forEach { raw -> scheduler.execute { processJob(raw, identity, transport) } }
    return idleFlush
  }

  private fun startClientHeartbeat(output: java.io.OutputStream, outputLock: Any, closeConnection: () -> Unit): ScheduledFuture<*> =
    heartbeatScheduler.scheduleAtFixedRate({
      try {
        synchronized(outputLock) {
          output.write(HEARTBEAT_STATUS)
          output.flush()
        }
      } catch (error: IOException) {
        Log.i(TAG, "Printer client closed while heartbeat was being sent", error)
        runCatching(closeConnection)
      } catch (error: Exception) {
        Log.w(TAG, "Could not send virtual-printer heartbeat", error)
        runCatching(closeConnection)
      }
    }, HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS)

  private fun writeScannerReplies(
    output: java.io.OutputStream,
    outputLock: Any,
    replies: List<ByteArray>,
  ): Pair<List<ByteArray>, Exception?> {
    val written = mutableListOf<ByteArray>()
    for (reply in replies) {
      try {
        synchronized(outputLock) { output.write(reply); output.flush() }
        written += reply
      } catch (error: Exception) {
        return written to error
      }
    }
    return written to null
  }

  /** Stores raw RX alongside parser classification and only TX replies whose write and flush succeeded. */
  private fun recordRawPacket(
    transport: String,
    data: ByteArray,
    scan: PrinterCommandStreamScanner.Result,
    txResult: Pair<List<ByteArray>, Exception?>,
  ) {
    if (data.isEmpty()) return
    val isPrintContent = scan.packetKind == "candidate_data" || scan.packetKind == "mixed"
    val capturedBytes = minOf(data.size, if (isPrintContent) MAX_LARGE_PACKET_PREVIEW_BYTES else MAX_CAPTURED_HEX_BYTES)
    val receivedAt = System.currentTimeMillis()
    val hex = formatHex(data, capturedBytes)
    val txReplyHex = txResult.first.joinToString(" | ") { reply -> formatHex(reply, reply.size) }
    val packet = JSONObject()
      .put("transport", transport)
      .put("byteCount", data.size)
      .put("hex", hex)
      .put("isPrintContent", isPrintContent)
      .put("packetKind", scan.packetKind)
      .put("replyExpected", scan.replyExpected)
      .put("previewByteCount", capturedBytes)
      .put("txReplyHex", txReplyHex)
      .put("txError", txResult.second?.let { "${it.javaClass.simpleName}:${it.message.orEmpty()}" } ?: "")
      .put("truncated", data.size > capturedBytes)
      .put("receivedAt", receivedAt.toDouble())
      .put("time", SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(java.util.Date(receivedAt)))
    synchronized(packetCaptureLock) {
      val store = prefs(this)
      val previous = runCatching { JSONArray(store.getString(KEY_RECENT_RAW_HEX_PACKETS, "[]") ?: "[]") }
        .getOrDefault(JSONArray())
      val entries = mutableListOf<JSONObject>()
      for (index in 0 until previous.length()) {
        val entry = previous.optJSONObject(index) ?: continue
        entries += JSONObject(entry.toString())
      }
      entries.add(0, packet)
      val recent = JSONArray()
      entries.sortedByDescending { it.optLong("receivedAt", 0L) }.take(MAX_RECENT_HEX_PACKETS).forEach { recent.put(it) }
      store.edit().putString(KEY_RECENT_RAW_HEX_PACKETS, recent.toString()).apply()
    }
  }

  private fun formatHex(data: ByteArray, count: Int): String = buildString(count * 3) {
    for (index in 0 until minOf(count, data.size)) {
      if (index > 0) append(' ')
      val value = data[index].toInt() and 0xff
      append(HEX_DIGITS[value ushr 4])
      append(HEX_DIGITS[value and 0x0f])
    }
  }

  private fun receiveTcpConnection(socket: java.net.Socket, identity: String) {
    val buffer = ByteArray(8192)
    val jobBuffer = ByteArrayOutputStream()
    val bufferLock = Any()
    val streamScanner = PrinterCommandStreamScanner(cloneStatusReplyOverrides(this, preferBluetooth = false))
    var flushFuture: ScheduledFuture<*>? = null
    var heartbeatFuture: ScheduledFuture<*>? = null
    try {
      socket.use { connected ->
        val input = connected.getInputStream()
        val output = connected.getOutputStream()
        val outputLock = Any()
        val initialStatus = writeScannerReplies(output, outputLock, listOf(CK710_TCP_READY_STATUS))
        initialStatus.second?.let { throw IOException("tcp_initial_ready_reply_failed:${it.message.orEmpty()}", it) }
        heartbeatFuture = startClientHeartbeat(output, outputLock) { connected.close() }
        while (running && !connected.isClosed) {
          val count = input.read(buffer)
          if (count < 0) break
          if (count == 0) continue
          val receivedBytes = buffer.copyOf(count)
          val filtered = streamScanner.consume(receivedBytes)
          val txResult = writeScannerReplies(output, outputLock, filtered.replies)
          runCatching { recordRawPacket("TCP 9100", receivedBytes, filtered, txResult) }
            .onFailure { Log.w(TAG, "Could not save TCP printer hex diagnostics", it) }
          txResult.second?.let { throw IOException("printer_reply_write_failed:${it.message.orEmpty()}", it) }
          if (filtered.awaitingContinuation) {
            flushFuture?.cancel(false)
            flushFuture = null
          }
          if (filtered.printData.isNotEmpty()) {
            flushFuture?.cancel(false)
            flushFuture = bufferPrintBytes(filtered.printData, jobBuffer, bufferLock, identity, "TCP 9100", allowIdleFlush = !filtered.awaitingContinuation)
          } else if (!filtered.awaitingContinuation) {
            flushFuture?.cancel(false)
            flushFuture = scheduleBufferedJobFlush(jobBuffer, bufferLock, identity, "TCP 9100")
          }
          prefs(this).edit().putLong(KEY_LAST_CONNECTION_AT, System.currentTimeMillis()).apply()
        }
      }
    } catch (error: IOException) {
      Log.i(TAG, "TCP peer disconnected; listener remains available", error)
    } finally {
      heartbeatFuture?.cancel(false)
      flushFuture?.cancel(false)
      val pending = streamScanner.drainPending()
      synchronized(bufferLock) { if (pending.isNotEmpty()) jobBuffer.write(pending) }
      flushJob(jobBuffer, bufferLock, identity, "TCP 9100")
    }
  }

  private fun dispatchConnection(connection: java.io.Closeable, tcp: Boolean, receive: () -> Unit) {
    activeConnections.add(connection)
    val transportConnections = if (tcp) activeTcpConnections else activeSppConnections
    transportConnections.add(connection)
    updateActiveClientCounts()
    try {
      workers.execute {
        try { receive() }
        finally {
          activeConnections.remove(connection)
          transportConnections.remove(connection)
          updateActiveClientCounts()
          runCatching { connection.close() }
        }
      }
    } catch (error: Exception) {
      activeConnections.remove(connection)
      transportConnections.remove(connection)
      updateActiveClientCounts()
      runCatching { connection.close() }
      Log.w(TAG, "Could not dispatch accepted printer connection", error)
    }
  }

  private fun receiveConnection(socket: BluetoothSocket, identity: String) {
    val buffer = ByteArray(8192)
    val jobBuffer = ByteArrayOutputStream()
    val bufferLock = Any()
    val streamScanner = PrinterCommandStreamScanner(cloneStatusReplyOverrides(this, preferBluetooth = true))
    var flushFuture: ScheduledFuture<*>? = null
    var heartbeatFuture: ScheduledFuture<*>? = null
    try {
      socket.use { connected ->
        val input = connected.inputStream
        val output = connected.outputStream
        val outputLock = Any()
        heartbeatFuture = startClientHeartbeat(output, outputLock) { connected.close() }
        while (running && connected.isConnected) {
          val count = input.read(buffer)
          if (count < 0) break
          if (count == 0) continue
          val receivedBytes = buffer.copyOf(count)
          val filtered = streamScanner.consume(receivedBytes)
          val txResult = writeScannerReplies(output, outputLock, filtered.replies)
          runCatching { recordRawPacket("Bluetooth SPP", receivedBytes, filtered, txResult) }
            .onFailure { Log.w(TAG, "Could not save Bluetooth hex diagnostics", it) }
          txResult.second?.let { throw IOException("printer_reply_write_failed:${it.message.orEmpty()}", it) }
          if (filtered.awaitingContinuation) {
            flushFuture?.cancel(false)
            flushFuture = null
          }
          if (filtered.printData.isNotEmpty()) {
            flushFuture?.cancel(false)
            flushFuture = bufferPrintBytes(filtered.printData, jobBuffer, bufferLock, identity, "Bluetooth SPP", allowIdleFlush = !filtered.awaitingContinuation)
          } else if (!filtered.awaitingContinuation) {
            flushFuture?.cancel(false)
            flushFuture = scheduleBufferedJobFlush(jobBuffer, bufferLock, identity, "Bluetooth SPP")
          }
          prefs(this).edit().putLong(KEY_LAST_CONNECTION_AT, System.currentTimeMillis()).apply()
        }
      }
    } catch (error: IOException) {
      Log.i(TAG, "SPP peer disconnected; listener remains available", error)
    } catch (error: SecurityException) {
      Log.e(TAG, "SPP connection lost after permission change", error)
    } finally {
      heartbeatFuture?.cancel(false)
      flushFuture?.cancel(false)
      val pending = streamScanner.drainPending()
      synchronized(bufferLock) { if (pending.isNotEmpty()) jobBuffer.write(pending) }
      flushJob(jobBuffer, bufferLock, identity, "Bluetooth SPP")
    }
  }

  private fun flushJob(buffer: ByteArrayOutputStream, lock: Any, identity: String, transport: String) {
    val raw = synchronized(lock) {
      if (buffer.size() == 0) return
      buffer.toByteArray().also { buffer.reset() }
    }
    processJob(raw, identity, transport)
  }

  private fun scheduleBufferedJobFlush(buffer: ByteArrayOutputStream, lock: Any, identity: String, transport: String): ScheduledFuture<*>? {
    val hasReceiptContent = synchronized(lock) { BluetoothReceiptDecoder.hasReceiptContent(buffer.toByteArray()) }
    if (!hasReceiptContent) return null
    return scheduler.schedule({ flushJob(buffer, lock, identity, transport) }, JOB_IDLE_FLUSH_MS, TimeUnit.MILLISECONDS)
  }

  private data class RasterPreviewStrip(val width: Int, val height: Int, val pixels: IntArray)

  private fun processJob(raw: ByteArray, identity: String, transport: String) {
    if (!BluetoothReceiptDecoder.hasReceiptContent(raw)) return
    val receivedAt = System.currentTimeMillis()
    val diagnosticId = UUID.randomUUID().toString()
    val bitmap = runCatching { createRasterPreviewBitmap(raw) }
      .onFailure { Log.w(TAG, "Could not restore raster preview", it) }.getOrNull()
    var bitmapPath = ""
    var bitmapUri = ""
    val bitmapWidth = bitmap?.width ?: 0
    val bitmapHeight = bitmap?.height ?: 0
    if (bitmap != null) {
      runCatching {
        val directory = File(cacheDir, "virtual_printer_diagnostics").apply { mkdirs() }
        val image = File(directory, "$diagnosticId.png")
        FileOutputStream(image).use { output ->
          if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("bitmap_png_encode_failed")
        }
        bitmapPath = image.absolutePath
        bitmapUri = "file://${image.absolutePath}"
      }.onFailure { Log.w(TAG, "Could not persist receipt bitmap preview", it) }
      bitmap.recycle()
    }
    val entry = JSONObject()
      .put("id", diagnosticId)
      .put("receivedAt", receivedAt.toDouble())
      .put("time", SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(java.util.Date(receivedAt)))
      .put("transport", transport)
      .put("receivedBytes", raw.size)
      .put("bitmapRestored", bitmapPath.isNotBlank())
      .put("bitmapWidth", bitmapWidth)
      .put("bitmapHeight", bitmapHeight)
      .put("imagePreviewUri", bitmapUri)
      .put("bitmapCachePath", bitmapPath)
      .put("platform", "")
      .put("orderNumber", "")
      .put("orderId", "")
      .put("summary", "")
      .put("status", "processing")
      .put("failureReason", "")
      .put("stage1", "$transport 接收資料（${raw.size} bytes）")
      .put("stage2", if (bitmapPath.isNotBlank()) "點陣圖還原成功（$bitmapWidth × $bitmapHeight）" else "未還原到收據 Bitmap（文字收據仍會交由 OCR 管線處理）")
      .put("stage3", "即將呼叫現有 OCR 管線")
      .put("stage4", "等待處理結果")
    saveVirtualDiagnostic(entry)

    try {
      val decoded = BluetoothReceiptDecoder.decode(raw, recognizer)
      entry.put("platform", decoded.platform ?: "")
        .put("orderNumber", decoded.orderNumber ?: "")
        .put("summary", decoded.items.joinToString("、") { item -> "${item.optString("name")} ×${item.optInt("quantity", 1)}" }.take(500))
        .put("stage3", if (recognizer != null) "已呼叫現有中文 OCR／解析管線" else "已呼叫既有解析流程；ML Kit OCR 未初始化")
      val json = decoded.toJson(identity)
      json.put("rawText", sanitizeReceiptPreview(decoded.rawText))
      json.put("diagnosticId", diagnosticId)
      json.put("imagePreviewUri", bitmapUri)
      val store = prefs(this)
      store.edit()
        .putString(KEY_LATEST_JOB, json.toString())
        .putLong(KEY_RECEIVED_COUNT, store.getLong(KEY_RECEIVED_COUNT, 0L) + 1L)
        .putLong(KEY_LAST_JOB_AT, System.currentTimeMillis())
        .putString(KEY_ERROR, "")
        .apply()
      if (decoded.platform == "uber") {
        synchronized(diagnosticLock) {
          val current = prefs(this).getLong(KEY_UBER_SENT_COUNT, 0L)
          prefs(this).edit().putLong(KEY_UBER_SENT_COUNT, current + 1L).apply()
        }
      }
      updateState(this, "listening", identity, "")
      if (decoded.items.isEmpty() && decoded.amount == null &&
        Regex("\\bTEST(?:\\s+PRINT)?\\b|測試", RegexOption.IGNORE_CASE).containsMatchIn(decoded.rawText)) {
        val dispatched = NotificationReprintReceiver.dispatchVirtualPrinterTest(this)
        entry.put("status", "test_print")
          .put("stage4", if (dispatched) "測試列印提示已交由單機列印流程（不計營業額）" else "測試列印提示派送失敗")
          .put("failureReason", if (dispatched) "" else "測試列印派送未接受")
        saveVirtualDiagnostic(entry)
        Log.i(TAG, "Virtual printer connection-test strip dispatch accepted=$dispatched; no order, sales, invoice, or labels created")
        return
      }
      if (shouldDispatchVirtualPrinterFallback(decoded)) {
        val itemTotal = decoded.items.sumOf { item ->
          item.optDouble("displayedAmount", Double.NaN).takeIf { it.isFinite() }
            ?: (item.optDouble("unitPrice", 0.0).coerceAtLeast(0.0) * item.optInt("quantity", 0).coerceAtLeast(0))
        }
        val printOnly = JSONObject()
          .put("id", "virtual-print-$diagnosticId")
          .put("platform", decoded.platform ?: "")
          .put("platformOrderId", decoded.orderNumber ?: "")
          .put("total", decoded.amount ?: itemTotal)
          .put("amountAvailable", decoded.amount != null)
          .put("items", JSONArray(decoded.items))
          .put("note", decoded.notes.joinToString("；").take(20_000))
          .put("rawText", sanitizeReceiptPreview(decoded.rawText))
          .put("sourceLabel", "虛擬印表機保底總單")
        val dispatched = NotificationReprintReceiver.dispatchVirtualPrinterFallback(this, printOnly)
        entry.put("status", if (dispatched) "print_only" else "failed")
          .put("stage4", if (dispatched) "已交由既有總單／TSPL 標籤列印管線（不建立平台營業訂單）" else "保底列印工作派送失敗")
          .put("failureReason", if (dispatched) "" else "虛擬列印保底工作派送失敗")
        saveVirtualDiagnostic(entry)
        Log.i(TAG, "Virtual printer print-only fallback accepted=$dispatched (platform=${decoded.platform ?: "unmarked"}, items=${decoded.items.size})")
        return
      }
      if (decoded.autoCaptureEligible && decoded.platform != null) {
        val amountAvailable = decoded.amount?.let { it.isFinite() && it >= 0.0 } == true
        val itemTotal = decoded.items.sumOf { item ->
          item.optDouble("displayedAmount", Double.NaN).takeIf { it.isFinite() }
            ?: (item.optDouble("unitPrice", 0.0).coerceAtLeast(0.0) * item.optInt("quantity", 0).coerceAtLeast(0))
        }
        val bookkeepingTotal = decoded.amount ?: itemTotal
        val capture = JSONObject()
          .put("autoCaptureEligible", true)
          .put("platform", decoded.platform)
          .put("platformOrderId", decoded.orderNumber ?: "")
          .put("customerName", decoded.customerName ?: "")
          .put("captureFingerprint", decoded.captureFingerprint)
          .put("total", bookkeepingTotal)
          .put("amountAvailable", amountAvailable)
          .put("totalEstimated", !amountAvailable)
          .put("items", JSONArray(decoded.items))
          .put("note", decoded.notes.joinToString("；").take(20_000))
        val savedOrder = LocalStore(this).recordDeliveryCapture(
          decoded.platform, decoded.orderNumber ?: "", capture, JSONArray(), false, decoded.captureFingerprint
        )
        if (savedOrder != null) {
          val orderId = savedOrder.optString("id")
          entry.put("orderId", orderId)
          val dispatched = NotificationReprintReceiver.dispatchCapture(this, savedOrder)
          entry.put("status", if (dispatched) "printing" else "failed")
            .put("stage4", if (dispatched) "已交由既有單機列印管線；等待列印結果回報" else "單機列印工作派送失敗")
            .put("failureReason", if (dispatched) "" else "NotificationReprintReceiver 未接受列印工作")
          Log.i(TAG, "Virtual receipt capture persisted as $orderId; print task dispatch accepted=$dispatched")
        } else {
          val reason = decoded.captureEligibilityReason.ifBlank { "未建立新訂單（可能是重複單或本機防重規則拒絕）" }
          entry.put("status", "failed").put("failureReason", reason)
            .put("stage4", "未建立／派送本機訂單：$reason")
          Log.i(TAG, "Virtual receipt kept for review only or ignored as duplicate (platform=${decoded.platform}, reason=${decoded.captureEligibilityReason})")
        }
      } else {
        val reason = decoded.captureEligibilityReason.ifBlank { "OCR 未解析出符合既有建單條件的外送訂單" }
        entry.put("status", "failed").put("failureReason", reason)
          .put("stage4", "跳過單機列印：$reason")
      }
      saveVirtualDiagnostic(entry)
      Log.i(TAG, "Received virtual print job (${raw.size} bytes, ${decoded.imageCount} raster images, order=${decoded.orderNumber ?: "unparsed"})")
    } catch (error: Exception) {
      val message = error.message ?: "receipt_parse_failed"
      entry.put("status", "failed")
        .put("stage3", "現有 OCR／解析管線錯誤：$message")
        .put("stage4", "未觸發單機列印")
        .put("failureReason", message)
      saveVirtualDiagnostic(entry)
      updateState(this, "error", identity, message)
      Log.e(TAG, "Could not decode virtual printer receipt", error)
    }
  }

  private fun saveVirtualDiagnostic(entry: JSONObject) {
    synchronized(diagnosticLock) {
      val store = prefs(this)
      val previous = runCatching { JSONArray(store.getString(KEY_VIRTUAL_DIAGNOSTICS, "[]") ?: "[]") }.getOrDefault(JSONArray())
      val entries = mutableListOf<JSONObject>()
      for (index in 0 until previous.length()) {
        val old = previous.optJSONObject(index) ?: continue
        if (old.optString("id") != entry.optString("id")) entries += JSONObject(old.toString())
      }
      entries.add(0, JSONObject(entry.toString()))
      val retained = JSONArray()
      entries.sortedByDescending { it.optLong("receivedAt", 0L) }.take(MAX_VIRTUAL_DIAGNOSTICS).forEach { retained.put(it) }
      val retainedIds = (0 until retained.length()).mapNotNull { retained.optJSONObject(it)?.optString("id") }.toSet()
      entries.filter { it.optString("id") !in retainedIds }.forEach { old ->
        old.optString("bitmapCachePath").takeIf { it.isNotBlank() }?.let { runCatching { File(it).delete() } }
      }
      store.edit().putString(KEY_VIRTUAL_DIAGNOSTICS, retained.toString()).apply()
    }
  }

  private fun createRasterPreviewBitmap(raw: ByteArray): Bitmap? {
    val strips = mutableListOf<RasterPreviewStrip>()
    fun u8(index: Int) = raw[index].toInt() and 0xff
    var index = 0
    var totalPixels = 0L
    while (index < raw.size) {
      val remain = raw.size - index
      if (remain >= 8 && u8(index) == 0x1d && u8(index + 1) == 0x76 && u8(index + 2) == 0x30) {
        val widthBytes = u8(index + 4) + (u8(index + 5) shl 8)
        val height = u8(index + 6) + (u8(index + 7) shl 8)
        val width = widthBytes * 8
        val payloadBytes = widthBytes.toLong() * height
        val payload = index + 8
        if (widthBytes < 1 || height < 1 || width.toLong() * height > 8_000_000L || totalPixels + width.toLong() * height > 8_000_000L || payloadBytes > raw.size - payload) { index++; continue }
        val pixels = IntArray(width * height) { Color.WHITE }
        for (y in 0 until height) for (x in 0 until width) {
          val value = u8(payload + y * widthBytes + x / 8)
          if ((value and (0x80 ushr (x % 8))) != 0) pixels[y * width + x] = Color.BLACK
        }
        strips += RasterPreviewStrip(width, height, pixels)
        totalPixels += width.toLong() * height
        index = payload + payloadBytes.toInt()
        continue
      }
      if (remain >= 5 && u8(index) == 0x1b && u8(index + 1) == 0x2a) {
        val mode = u8(index + 2)
        if (mode == 0 || mode == 1 || mode == 32 || mode == 33) {
          val width = u8(index + 3) + (u8(index + 4) shl 8)
          val rows = if (mode == 0 || mode == 1) 8 else 24
          val bytesPerColumn = rows / 8
          val payloadBytes = width.toLong() * bytesPerColumn
          val payload = index + 5
          if (width < 1 || width.toLong() * rows > 8_000_000L || totalPixels + width.toLong() * rows > 8_000_000L || payloadBytes > raw.size - payload) { index++; continue }
          val pixels = IntArray(width * rows) { Color.WHITE }
          for (x in 0 until width) for (y in 0 until rows) {
            val value = u8(payload + x * bytesPerColumn + y / 8)
            if ((value and (0x80 ushr (y % 8))) != 0) pixels[y * width + x] = Color.BLACK
          }
          strips += RasterPreviewStrip(width, rows, pixels)
          totalPixels += width.toLong() * rows
          index = payload + payloadBytes.toInt()
          continue
        }
      }
      index++
      if (strips.size > 100 || totalPixels > 8_000_000L) return null
    }
    if (strips.isEmpty()) return null
    val width = strips.maxOf { it.width }
    val height = strips.sumOf { it.height }
    if (width.toLong() * height > 8_000_000L) return null
    val bitmap = Bitmap.createBitmap(width + 48, height + 48, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.WHITE)
    var top = 24
    strips.forEach { strip ->
      val piece = Bitmap.createBitmap(strip.pixels, strip.width, strip.height, Bitmap.Config.ARGB_8888)
      canvas.drawBitmap(piece, 24f, top.toFloat(), null)
      piece.recycle()
      top += strip.height
    }
    return bitmap
  }

  private fun sanitizeReceiptPreview(text: String): String =
    text.replace("\u00ee", "").replace("\u00ef", "")
      .replace(Regex("(?i)(?<![A-Za-z0-9])EE(?![A-Za-z0-9])"), "")
      .replace(Regex("[\\t ]{2,}"), " ").trim()

  private fun startCaptureRecovery() {
    if (recoveryStarted) return
    recoveryStarted = true
    captureRecovery.scheduleWithFixedDelay({
      if (!running) return@scheduleWithFixedDelay
      runCatching {
        val localStore = LocalStore(this)
        val expired = localStore.expireStaleDeliveryPrintClaims()
        if (expired > 0) Log.w(TAG, "Marked $expired stale print dispatch(es) as unknown; no automatic resend will occur")
        val saved = localStore.orders()
        for (index in 0 until saved.length()) {
          val order = saved.optJSONObject(index) ?: continue
          if (order.optBoolean("nativePrintPending") && !order.optBoolean("printSubmitted") && !order.optBoolean("printDispatchFailed") && !order.optBoolean("printDispatchClaimed")) {
            NotificationReprintReceiver.dispatchCapture(this, JSONObject(order.toString()))
          }
        }
      }.onFailure { Log.w(TAG, "Unable to recover pending virtual-printer capture tasks", it) }
    }, 5L, 30L, TimeUnit.SECONDS)
  }

  private fun startMissedPrintVoiceWatcher() {
    if (missedPrintVoiceWatcherStarted) return
    missedPrintVoiceWatcherStarted = true
    missedPrintVoiceScheduler.scheduleWithFixedDelay({
      if (!running) return@scheduleWithFixedDelay
      runCatching {
        val config = LocalStore(this).engineerConfig()
        val eventId = config.optString(KEY_MISSED_PRINT_VOICE_EVENT_ID, "").trim()
        if (eventId.isBlank()) return@runCatching
        val store = prefs(this)
        val lastEventId = store.getString(KEY_LAST_MISSED_PRINT_VOICE_EVENT, null)
        if (lastEventId == null) {
          store.edit().putString(KEY_LAST_MISSED_PRINT_VOICE_EVENT, "__initialized__").apply()
          return@runCatching
        }
        if (eventId == lastEventId) return@runCatching
        store.edit().putString(KEY_LAST_MISSED_PRINT_VOICE_EVENT, eventId).apply()
        if (config.optBoolean(KEY_MISSED_PRINT_VOICE_ENABLED, true)) speakMissedPrintReminder()
      }.onFailure { Log.w(TAG, "Could not process missed-print voice reminder", it) }
    }, 1L, 1L, TimeUnit.SECONDS)
  }

  private fun speakMissedPrintReminder() {
    runCatching {
      lateinit var engine: TextToSpeech
      engine = TextToSpeech(applicationContext) { status ->
        try {
          if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "Missed-print Chinese TTS initialization failed")
          } else {
            engine.setAudioAttributes(AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_ALARM)
              .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
              .build())
            val locale = Locale.TRADITIONAL_CHINESE
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
              engine.language = locale
              engine.setSpeechRate(1.0f)
              val result = engine.speak(
                "注意，有訂單未成功列印，請檢查並手動補印",
                TextToSpeech.QUEUE_FLUSH,
                null,
                "orangepos-missed-print-reminder",
              )
              if (result != TextToSpeech.SUCCESS) Log.w(TAG, "Missed-print TTS was rejected")
            } else Log.w(TAG, "Traditional Chinese TTS voice is unavailable for missed-print reminder")
          }
        } catch (error: Exception) {
          Log.w(TAG, "Could not speak missed-print reminder", error)
        }
        Handler(Looper.getMainLooper()).postDelayed({ runCatching { engine.shutdown() } }, 8_000L)
      }
    }.onFailure { Log.w(TAG, "Could not initialize missed-print TTS", it) }
  }

  private fun stopBridge() {
    running = false
    generation.incrementAndGet()
    runCatching { secureServerSocket?.close() }
    runCatching { insecureServerSocket?.close() }
    secureServerSocket = null
    insecureServerSocket = null
    runCatching { tcpServerSocket?.close() }
    tcpServerSocket = null
    closeNetworkDiscovery()
    resetSppListenerReadiness()
    setListenerReady(tcp = false)
    closeActiveConnections()
    prefs(this).edit().remove(KEY_LATEST_JOB).apply()
    updateState(this, "stopped", selectedIdentity, "")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
  }

  private fun closeActiveConnections() {
    synchronized(activeConnections) {
      activeConnections.forEach { connection -> runCatching { connection.close() } }
      activeConnections.clear()
    }
    synchronized(activeSppConnections) { activeSppConnections.clear() }
    synchronized(activeTcpConnections) { activeTcpConnections.clear() }
    updateActiveClientCounts()
  }

  private fun acquireServiceLocks() {
    runCatching {
      val manager = getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OrangePOS::VirtualPrinterBridge").apply { setReferenceCounted(false); acquire() }
    }.onFailure { Log.w(TAG, "Could not acquire partial wake lock", it) }
    runCatching {
      val manager = getSystemService(Context.WIFI_SERVICE) as WifiManager
      wifiLock = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OrangePOS::VirtualPrinterTCP9100").apply { setReferenceCounted(false); acquire() }
    }.onFailure { Log.w(TAG, "Could not acquire Wi-Fi high-performance lock", it) }
  }

  private fun releaseServiceLocks() {
    runCatching { wakeLock?.takeIf { it.isHeld }?.release() }.onFailure { Log.w(TAG, "Could not release partial wake lock", it) }
    wakeLock = null
    runCatching { wifiLock?.takeIf { it.isHeld }?.release() }.onFailure { Log.w(TAG, "Could not release Wi-Fi lock", it) }
    wifiLock = null
  }

  private fun requireConnectPermission() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      throw SecurityException("bluetooth_connect_permission_missing")
    }
  }

  private fun startForegroundCompat(notification: Notification) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    } else startForeground(NOTIFICATION_ID, notification)
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "藍牙虛擬印表機", NotificationManager.IMPORTANCE_LOW))
  }

  private fun buildNotification(message: String): Notification {
    val openIntent = packageManager.getLaunchIntentForPackage(packageName)
    val pending = openIntent?.let {
      PendingIntent.getActivity(this, 0, it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
    return builder.setSmallIcon(applicationInfo.icon)
      .setContentTitle("OrangePOS 虛擬藍牙印表機")
      .setContentText(message)
      .setOngoing(true)
      .setContentIntent(pending)
      .build()
  }

  companion object {
    const val ACTION_START = "com.orangepos.nativehelper.action.BLUETOOTH_BRIDGE_START"
    const val ACTION_STOP = "com.orangepos.nativehelper.action.BLUETOOTH_BRIDGE_STOP"
    const val EXTRA_IDENTITY = "identity"
    const val EXTRA_BLUETOOTH_ENABLED = "bluetooth_enabled"
    const val EXTRA_TCP_ENABLED = "tcp_enabled"
    const val DEFAULT_IDENTITY = "TM-m30-ORANGE"
    private val LEGACY_IDENTITIES = setOf("Star Micronics", "CK710-UWB-ORANGE")
    val ALLOWED_IDENTITIES = setOf("TM-m30-ORANGE", "XP-N160II")
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private const val TAG = "BluetoothPrinterBridge"
    private const val CHANNEL_ID = "orangepos_bluetooth_bridge"
    private const val NOTIFICATION_ID = 8421
    private const val REOPEN_DELAY_MS = 750L
    private const val JOB_IDLE_FLUSH_MS = 700L
    private const val HEARTBEAT_INTERVAL_SECONDS = 10L
    private val HEARTBEAT_STATUS = byteArrayOf(0x14, 0x00, 0x00, 0x0f)
    private val CK710_TCP_READY_STATUS = byteArrayOf(0x23, 0x86.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    private const val MAX_CAPTURED_HEX_BYTES = 80
    private const val LARGE_PACKET_THRESHOLD_BYTES = 20
    private const val MAX_LARGE_PACKET_PREVIEW_BYTES = 64
    private const val MAX_RECENT_HEX_PACKETS = 100
    private const val MAX_VIRTUAL_DIAGNOSTICS = 50
    private const val HEX_DIGITS = "0123456789ABCDEF"
    private const val MAX_JOB_BYTES = 2 * 1024 * 1024
    private const val TCP_PORT = 9100
    private const val PREFS_NAME = "orangepos_bluetooth_bridge"
    private const val KEY_STATE = "state"
    private const val KEY_IDENTITY = "identity"
    private const val KEY_ERROR = "error"
    private const val KEY_RECEIVED_COUNT = "received_count"
    private const val KEY_LAST_CONNECTION_AT = "last_connection_at"
    private const val KEY_LAST_JOB_AT = "last_job_at"
    private const val KEY_LATEST_JOB = "latest_job"
    private const val KEY_RECENT_RAW_HEX_PACKETS = "recent_raw_hex_packets"
    private const val KEY_VIRTUAL_DIAGNOSTICS = "virtual_printer_diagnostics"
    private const val KEY_UBER_SENT_COUNT = "uber_sent_count"
    private const val KEY_LAST_MISSED_PRINT_VOICE_EVENT = "last_missed_print_voice_event"
    private const val KEY_MISSED_PRINT_VOICE_ENABLED = "missedPrintVoiceEnabled"
    private const val KEY_MISSED_PRINT_VOICE_EVENT_ID = "missedPrintVoiceEventId"
    private const val KEY_BLUETOOTH_ENABLED = "bluetooth_enabled"
    private const val KEY_TCP_ENABLED = "tcp_enabled"
    private const val KEY_SPP_LISTENER_READY = "spp_listener_ready"
    private const val KEY_SECURE_SPP_LISTENER_READY = "secure_spp_listener_ready"
    private const val KEY_INSECURE_SPP_LISTENER_READY = "insecure_spp_listener_ready"
    private const val KEY_TCP_LISTENER_READY = "tcp_listener_ready"
    private const val KEY_BLUETOOTH_CLASS_SPOOF_ATTEMPTED = "bluetooth_class_spoof_attempted"
    private const val KEY_BLUETOOTH_CLASS_SPOOFED = "bluetooth_class_spoofed"
    private const val KEY_BLUETOOTH_CLASS_ERROR = "bluetooth_class_error"
    private const val KEY_ACTIVE_SPP_CLIENTS = "active_spp_clients"
    private const val KEY_ACTIVE_TCP_CLIENTS = "active_tcp_clients"
    private const val KEY_EPSON_ENPC_LISTENING = "discovery_epson_enpc_listening"
    private const val KEY_STAR_SDP_LISTENING = "discovery_star_sdp_listening"
    private const val KEY_MDNS_REGISTERED = "discovery_mdns_registered"
    private const val KEY_MDNS_INSTANCE_NAME = "discovery_mdns_instance_name"
    private const val KEY_DISCOVERY_ERROR = "discovery_error"
    private const val KEY_STAR_SDP_ENABLED = "star_sdp_enabled"
    private const val EPSON_ENPC_PORT = 3289
    private const val STAR_SDP_PORT = 22222
    private const val MAX_DISCOVERY_DATAGRAM_BYTES = 2048
    private const val MDNS_RAW_PRINT_TYPE = "_pdl-datastream._tcp."
    private const val STAR_SHORT_MODEL = "TSP100LAN"
    @Volatile private var liveService: BluetoothPrinterBridgeService? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun jsonToNative(value: Any?): Any? = when (value) {
      null, JSONObject.NULL -> null
      is JSONObject -> mutableMapOf<String, Any?>().also { output ->
        val keys = value.keys()
        while (keys.hasNext()) { val key = keys.next(); output[key] = jsonToNative(value.opt(key)) }
      }
      is JSONArray -> (0 until value.length()).map { index -> jsonToNative(value.opt(index)) }
      else -> value
    }

    private fun updateState(context: Context, state: String, identity: String, error: String) {
      prefs(context).edit().putString(KEY_STATE, state).putString(KEY_IDENTITY, identity).putString(KEY_ERROR, error).apply()
    }

    fun start(context: Context, identity: String, useBluetooth: Boolean = true, useTcp: Boolean = true): Map<String, Any?> {
      if (identity !in ALLOWED_IDENTITIES) return mapOf("ok" to false, "error" to "unsupported_identity")
      if (!useBluetooth && !useTcp) return mapOf("ok" to false, "error" to "no_transport_enabled")
      val adapter = if (useBluetooth) BluetoothAdapter.getDefaultAdapter() else null
      if (useBluetooth && adapter == null && !useTcp) return mapOf("ok" to false, "error" to "bluetooth_not_supported")
      if (useBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED && !useTcp) {
        return mapOf("ok" to false, "error" to "bluetooth_connect_permission_missing")
      }
      if (useBluetooth && adapter?.isEnabled != true && !useTcp) return mapOf("ok" to false, "error" to "bluetooth_disabled")
      return try {
        if (useBluetooth && adapter?.name != identity) runCatching { adapter?.setName(identity) }
        prefs(context).edit().putBoolean(KEY_SPP_LISTENER_READY, false)
          .putBoolean(KEY_SECURE_SPP_LISTENER_READY, false).putBoolean(KEY_INSECURE_SPP_LISTENER_READY, false)
          .putBoolean(KEY_BLUETOOTH_CLASS_SPOOF_ATTEMPTED, false).putBoolean(KEY_BLUETOOTH_CLASS_SPOOFED, false)
          .putString(KEY_BLUETOOTH_CLASS_ERROR, "").putBoolean(KEY_TCP_LISTENER_READY, false)
          .putInt(KEY_ACTIVE_SPP_CLIENTS, 0).putInt(KEY_ACTIVE_TCP_CLIENTS, 0).putBoolean(KEY_STAR_SDP_LISTENING, false).apply()
        updateState(context, "starting", identity, "")
        val intent = Intent(context, BluetoothPrinterBridgeService::class.java).setAction(ACTION_START).putExtra(EXTRA_IDENTITY, identity)
          .putExtra(EXTRA_BLUETOOTH_ENABLED, useBluetooth).putExtra(EXTRA_TCP_ENABLED, useTcp)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        mapOf("ok" to true, "state" to "starting", "deviceName" to identity,
          "actualBluetoothName" to if (useBluetooth) runCatching { adapter?.name ?: "" }.getOrDefault("") else "",
          "bluetoothEnabled" to useBluetooth, "tcpEnabled" to useTcp, "tcpPort" to if (useTcp) TCP_PORT else 0)
      } catch (error: SecurityException) {
        mapOf("ok" to false, "error" to "bluetooth_permission_missing", "detail" to (error.message ?: ""))
      } catch (error: Exception) {
        mapOf("ok" to false, "error" to (error.message ?: "bridge_start_failed"))
      }
    }

    fun stop(context: Context): Boolean = try {
      context.stopService(Intent(context, BluetoothPrinterBridgeService::class.java))
      val identity = prefs(context).getString(KEY_IDENTITY, DEFAULT_IDENTITY) ?: DEFAULT_IDENTITY
      prefs(context).edit().putBoolean(KEY_SPP_LISTENER_READY, false)
        .putBoolean(KEY_SECURE_SPP_LISTENER_READY, false).putBoolean(KEY_INSECURE_SPP_LISTENER_READY, false)
        .putBoolean(KEY_TCP_LISTENER_READY, false)
        .putInt(KEY_ACTIVE_SPP_CLIENTS, 0).putInt(KEY_ACTIVE_TCP_CLIENTS, 0).putBoolean(KEY_STAR_SDP_LISTENING, false).apply()
      updateState(context, "stopped", identity, "")
      true
    } catch (_: Exception) { false }

    fun status(context: Context): Map<String, Any?> {
      val store = prefs(context)
      val latest = store.getString(KEY_LATEST_JOB, "")
      val lastJob = try { if (latest.isNullOrBlank()) null else jsonToNative(JSONObject(latest)) } catch (_: Exception) { null }
      val service = liveService?.takeIf { it.running && store.getString(KEY_STATE, "") != "stopped" }
      val sppClients = service?.let { synchronized(it.activeSppConnections) { it.activeSppConnections.size } } ?: 0
      val tcpClients = service?.let { synchronized(it.activeTcpConnections) { it.activeTcpConnections.size } } ?: 0
      val sppReady = service != null && store.getBoolean(KEY_SPP_LISTENER_READY, false)
      val secureSppReady = service != null && store.getBoolean(KEY_SECURE_SPP_LISTENER_READY, false)
      val insecureSppReady = service != null && store.getBoolean(KEY_INSECURE_SPP_LISTENER_READY, false)
      val tcpReady = service != null && store.getBoolean(KEY_TCP_LISTENER_READY, false)
      return mapOf(
        "state" to if (service == null) "stopped" else (store.getString(KEY_STATE, "stopped") ?: "stopped"),
        "deviceName" to (store.getString(KEY_IDENTITY, DEFAULT_IDENTITY) ?: DEFAULT_IDENTITY),
        "actualBluetoothName" to runCatching { BluetoothAdapter.getDefaultAdapter()?.name ?: "" }.getOrDefault(""),
        "bluetoothAdapterEnabled" to runCatching { BluetoothAdapter.getDefaultAdapter()?.isEnabled }.getOrNull(),
        "bluetoothEnabled" to store.getBoolean(KEY_BLUETOOTH_ENABLED, true),
        "tcpEnabled" to store.getBoolean(KEY_TCP_ENABLED, false),
        "sppListenerReady" to sppReady,
        "secureSppListenerReady" to secureSppReady,
        "insecureSppListenerReady" to insecureSppReady,
        "bluetoothClassSpoofAttempted" to store.getBoolean(KEY_BLUETOOTH_CLASS_SPOOF_ATTEMPTED, false),
        "bluetoothClassSpoofed" to store.getBoolean(KEY_BLUETOOTH_CLASS_SPOOFED, false),
        "bluetoothClassError" to (store.getString(KEY_BLUETOOTH_CLASS_ERROR, "") ?: ""),
        "tcpListenerReady" to tcpReady,
        "activeSppClients" to sppClients,
        "activeTcpClients" to tcpClients,
        "activeConnectionCount" to (sppClients + tcpClients),
        "tcpPort" to if (store.getBoolean(KEY_TCP_ENABLED, false)) TCP_PORT else 0,
        "epsonEnpcListening" to store.getBoolean(KEY_EPSON_ENPC_LISTENING, false),
        "starSdpListening" to store.getBoolean(KEY_STAR_SDP_LISTENING, false),
        "ck710CloneProfile" to runCatching { jsonToNative(LocalStore(context).engineerConfig().optJSONObject("ck710CloneProfile")) }.getOrNull(),
        "mdnsRegistered" to store.getBoolean(KEY_MDNS_REGISTERED, false),
        "mdnsInstanceName" to (store.getString(KEY_MDNS_INSTANCE_NAME, "") ?: ""),
        "networkDiscoveryStarted" to (store.getBoolean(KEY_EPSON_ENPC_LISTENING, false) && store.getBoolean(KEY_MDNS_REGISTERED, false)),
        "discoveryError" to (store.getString(KEY_DISCOVERY_ERROR, "") ?: ""),
        "localIp" to localIpv4(),
        "error" to (store.getString(KEY_ERROR, "") ?: ""),
        "receivedCount" to store.getLong(KEY_RECEIVED_COUNT, 0L).toDouble(),
        "lastConnectionAt" to store.getLong(KEY_LAST_CONNECTION_AT, 0L).toDouble(),
        "lastJobAt" to store.getLong(KEY_LAST_JOB_AT, 0L).toDouble(),
        "latestJob" to lastJob,
        "uberSentCount" to store.getLong(KEY_UBER_SENT_COUNT, 0L).toDouble(),
        "virtualPrinterDiagnostics" to runCatching {
          jsonToNative(JSONArray(store.getString(KEY_VIRTUAL_DIAGNOSTICS, "[]") ?: "[]")) ?: emptyList<Any?>()
        }.getOrDefault(emptyList<Any?>()),
        "recentRawHexPackets" to runCatching {
          jsonToNative(JSONArray(store.getString(KEY_RECENT_RAW_HEX_PACKETS, "[]") ?: "[]")) ?: emptyList<Any?>()
        }.getOrDefault(emptyList<Any?>()),
      )
    }

    private fun epsonEnpcResponse(query: ByteArray, network: VirtualNetworkIdentity): ByteArray? {
      if (query.size < 14 || !query.copyOfRange(0, 6).contentEquals("EPSONQ".toByteArray(Charsets.US_ASCII))) return null
      val function = query.copyOfRange(6, 10)
      val functionHex = function.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
      val responseFunction: ByteArray
      val body: ByteArray
      when (functionHex) {
        "00000000" -> {
          responseFunction = function
          val prefix = hexBytes("55422d45454145303833454e534e0000000000000000000000000000000000000001ffff15000200")
          body = prefix + network.mac + hexBytes("0000000100000001")
        }
        "03000000" -> {
          responseFunction = function
          body = ByteArray(133).also { bytes -> hexBytes("0005010201544d2d6d3330").copyInto(bytes) }
        }
        "00000010" -> {
          responseFunction = hexBytes("00000017")
          body = byteArrayOf(0x01) + network.mac + hexBytes("0004") + network.ip + network.subnetMask + network.gateway + hexBytes("807c")
        }
        "03000010" -> {
          responseFunction = function
          body = hexBytes("0e1400000fffffffff39414000")
        }
        "03000017" -> {
          responseFunction = function
          body = ByteArray(4)
        }
        else -> return null
      }
      val size = body.size
      return "EPSONq".toByteArray(Charsets.US_ASCII) + responseFunction + byteArrayOf(
        (size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()
      ) + body
    }

    private fun isStarSdpQuery(data: ByteArray): Boolean {
      if (data.size != 28) return false
      val magic = "STR_BCAST".toByteArray(Charsets.US_ASCII)
      if (!data.copyOfRange(0, magic.size).contentEquals(magic)) return false
      if (data.copyOfRange(9, 16).any { it.toInt() != 0 }) return false
      if (!data.copyOfRange(16, 24).contentEquals("RQ1.0.0\u0000".toByteArray(Charsets.US_ASCII))) return false
      return data[24] == 0.toByte() && data[25] == 28.toByte()
    }

    private fun starSdpResponse(network: VirtualNetworkIdentity, shortModel: String, capturedTemplate: ByteArray = byteArrayOf()): ByteArray {
      val response = if (capturedTemplate.size == 302 && capturedTemplate.copyOfRange(0, 9).contentEquals("STR_BCAST".toByteArray(Charsets.US_ASCII))) capturedTemplate.copyOf() else hexBytes(
        "5354525f424341535400000000000000" +
        "5253312e302e3100012e00220074008a" +
        "012c00525453503130304c414e000000" +
        "0000000056322e320000000056322e32" +
        "00000000200000000000000031000011" +
        "6213deef00000000c0a8008444484350" +
        "000000000000000000000000ffffff00" +
        "c0a80001001631000000000000000000" +
        "0000000030003100310000a253746172" +
        "00000000000000000000000000000000" +
        "00000000000000000000000053544152" +
        "00000000000000000000000000000000" +
        "00000000000000000000000054535031" +
        "34334949494c414e20285354525f542d" +
        "30303129000000000000000000000000" +
        "00000000000000000000000000000000" +
        "0000000000000000000000005052494e" +
        "54455200000000000000000000000000" +
        "0000000000000000000000000002"
      )
      response.fill(0, 0x24, 0x34)
      val shortBytes = shortModel.toByteArray(Charsets.US_ASCII).copyOf(minOf(shortModel.length, 16))
      shortBytes.copyInto(response, 0x24)
      network.mac.copyInto(response, 0x4e)
      network.ip.copyInto(response, 0x58)
      network.subnetMask.copyInto(response, 0x6c)
      network.gateway.copyInto(response, 0x70)
      val fullModel = "TSP143IIILAN (STR_T-002)".toByteArray(Charsets.US_ASCII).copyOf(64)
      response.fill(0, 0xcc, 0x10c)
      fullModel.copyInto(response, 0xcc)
      return response
    }

    private fun hexBytes(hex: String): ByteArray = hex.filter { !it.isWhitespace() }.chunked(2).filter { it.length == 2 }.map { it.toInt(16).toByte() }.toByteArray()

    private fun decodeHex(hex: String): ByteArray = runCatching { hexBytes(hex) }.getOrDefault(byteArrayOf())

    private fun cloneStatusReplyOverrides(context: Context, preferBluetooth: Boolean): Map<String, ByteArray> {
      if (!preferBluetooth) {
        val ready = CK710_TCP_READY_STATUS.copyOf()
        val tcpOverrides = linkedMapOf<String, ByteArray>()
        listOf("00", "10 14 06", "10 14 08", "1B 06 01", "1B 1D 61 01", "1B 1D 61 *").forEach { command ->
          tcpOverrides[command] = ready.copyOf()
        }
        return tcpOverrides
      }
      val profile = runCatching { LocalStore(context).engineerConfig().optJSONObject("ck710CloneProfile") }.getOrNull()
      val overrides = linkedMapOf<String, ByteArray>()
      val tcp = profile?.optJSONObject("tcp")
      val bluetooth = profile?.optJSONObject("bluetooth")
      fun firstReply(block: JSONObject?, command: String): ByteArray? {
        val replies = block?.optJSONArray("probes") ?: return null
        for (i in 0 until replies.length()) {
          val row = replies.optJSONObject(i) ?: continue
          if (row.optString("commandHex") == command) {
            val bytes = decodeHex(row.optString("responseHex", ""))
            if (bytes.isNotEmpty()) return bytes
          }
        }
        return null
      }
      (if (preferBluetooth) listOf(bluetooth, tcp) else listOf(tcp, bluetooth)).forEach { source ->
        firstReply(source, "10 14 06")?.let { if (!overrides.containsKey("10 14 06")) overrides["10 14 06"] = it }
        firstReply(source, "10 14 08")?.let { if (!overrides.containsKey("10 14 08")) overrides["10 14 08"] = it }
        firstReply(source, "10 04 12 02")?.let { if (!overrides.containsKey("10 04 12 02")) overrides["10 04 12 02"] = it }
      }
      return overrides
    }

    fun applyCloneProfile(context: Context, profile: JSONObject) {
      prefs(context).edit().putBoolean(KEY_STAR_SDP_ENABLED, profile.optJSONObject("udp")?.optBoolean("found", false) == true).apply()
      runCatching {
        val current = LocalStore(context).engineerConfig()
        current.put("ck710CloneProfile", JSONObject(profile.toString()))
        LocalStore(context).saveEngineerConfig(current)
      }.onFailure { Log.e(TAG, "Could not persist CK710 clone profile", it) }
    }

    private fun networkIdentity(context: Context): VirtualNetworkIdentity {
      val ipText = localIpv4()
      val ip = runCatching { InetAddress.getByName(ipText) as Inet4Address }.getOrElse { InetAddress.getByName("0.0.0.0") as Inet4Address }
      val interfaceAddress = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence()
          .flatMap { it.interfaceAddresses.asSequence() }
          .firstOrNull { it.address is Inet4Address && it.address.hostAddress == ip.hostAddress }
      }.getOrNull()
      val prefix = (interfaceAddress?.networkPrefixLength?.toInt() ?: 24).coerceIn(0, 32)
      val mask = ByteArray(4) { index ->
        val bits = (prefix - index * 8).coerceIn(0, 8)
        if (bits == 0) 0 else (0xff shl (8 - bits)).toByte()
      }
      val gateway = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val linkProperties = manager.activeNetwork?.let { manager.getLinkProperties(it) }
        (linkProperties?.routes?.firstOrNull { it.isDefaultRoute }?.gateway as? Inet4Address)?.address ?: ByteArray(4)
      }.getOrDefault(ByteArray(4))
      val hardwareMac = runCatching { NetworkInterface.getByInetAddress(ip)?.hardwareAddress?.takeIf { it.size == 6 } }.getOrNull()
      val mac = hardwareMac?.copyOf() ?: MessageDigest.getInstance("SHA-256").digest("${context.packageName}|${ip.hostAddress}".toByteArray(Charsets.UTF_8)).copyOf(6).also {
        it[0] = ((it[0].toInt() and 0xfe) or 0x02).toByte()
      }
      return VirtualNetworkIdentity(ip.address, mask, gateway, mac)
    }

    private fun localIpv4(): String = runCatching {
      Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence().filter { it.isUp && !it.isLoopback }
        .flatMap { Collections.list(it.inetAddresses).asSequence() }.filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }?.hostAddress ?: ""
    }.getOrDefault("")
  }
}
