package com.orangepos.printer

import android.Manifest
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Sends already-formatted bytes directly from Android native code, independently of the Expo JS bridge.
 * The endpoint Mutex is shared with OrangePosPrinterModule.send/sendQueued and printBatch.
 */
object NativePrinterTransport {
  private const val OPERATION_TIMEOUT_MS = 10_000L
  private const val MAX_PAYLOAD_BYTES = 4 * 1024 * 1024
  private const val SPP_UUID_TEXT = "00001101-0000-1000-8000-00805F9B34FB"
  private val sppUuid: UUID = UUID.fromString(SPP_UUID_TEXT)
  private val bluetoothPolicy = BluetoothReliabilityPolicy()
  private val tcpSockets = ConcurrentHashMap<String, Socket>()
  private val bluetoothSockets = ConcurrentHashMap<String, BluetoothSocket>()
  private val usbConnections = ConcurrentHashMap<String, UsbDeviceConnection>()
  private val watchdog = ScheduledThreadPoolExecutor(1) { runnable ->
    Thread(runnable, "OrangePosNativePrinterTimeout").apply { isDaemon = true }
  }

  /**
   * Send an ordered sequence to one printer. `deadline` is an absolute elapsed-realtime deadline
   * in milliseconds; each invocation is additionally capped at 10 seconds from entry.
   *
   * Targets use the module schema: network `{connection:"network", host, port?}`, Bluetooth
   * `{connection:"bluetooth-spp", address}`, and USB `{connection:"usb", deviceId}`.
   */
  @JvmStatic
  @JvmOverloads
  suspend fun sendSequence(
    context: Context,
    target: Map<String, Any>,
    payloads: List<ByteArray>,
    deadline: Long = SystemClock.elapsedRealtime() + OPERATION_TIMEOUT_MS,
  ): List<Int> {
    require(payloads.isNotEmpty()) { "列印資料序列不可為空。" }
    require(payloads.all { it.isNotEmpty() && it.size <= MAX_PAYLOAD_BYTES }) {
      "每筆列印資料不可為空且不得超過 4 MiB。"
    }

    val key = PrinterEndpointLocks.keyForTarget(target)
    val startedAt = SystemClock.elapsedRealtime()
    val operationDeadline = minOf(deadline, startedAt + OPERATION_TIMEOUT_MS)
    val waitMs = operationDeadline - startedAt
    if (waitMs <= 0) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")

    val enteredEndpoint = AtomicBoolean(false)
    try {
      return withTimeout(waitMs) {
        PrinterEndpointLocks.lockForKey(key).withLock {
          enteredEndpoint.set(true)
          val remaining = remainingMs(operationDeadline)
          val timeout = watchdog.schedule(
            { closeActiveEndpoint(key) },
            remaining.toLong(),
            TimeUnit.MILLISECONDS,
          )
          try {
            val written = withContext(Dispatchers.IO) {
              sendSequenceToPrinter(context.applicationContext, target, payloads, operationDeadline, key)
            }
            remainingMs(operationDeadline)
            written
          } finally {
            timeout.cancel(false)
            closeActiveEndpoint(key)
          }
        }
      }
    } catch (_: TimeoutCancellationException) {
      if (enteredEndpoint.get()) closeActiveEndpoint(key)
      throw SocketTimeoutException("列印等待或傳輸逾時（10 秒）；連線已中斷並釋放。")
    }
  }

  private suspend fun sendSequenceToPrinter(
    context: Context,
    target: Map<String, Any>,
    payloads: List<ByteArray>,
    deadline: Long,
    key: String,
  ): List<Int> = when (target["connection"] as? String) {
    "network" -> sendNetworkSequence(target, payloads, deadline, key)
    "bluetooth-spp" -> sendBluetoothSequence(context, target, payloads, deadline, key)
    "usb" -> sendUsbSequence(context, target, payloads, deadline, key)
    else -> throw IllegalArgumentException("不支援的傳輸方式：${target["connection"]}")
  }

  private fun sendNetworkSequence(
    target: Map<String, Any>,
    payloads: List<ByteArray>,
    deadline: Long,
    key: String,
  ): List<Int> {
    val host = target["host"] as? String ?: throw IllegalArgumentException("缺少印表機 IP。")
    if (!isPrivateIpv4(host)) throw IllegalArgumentException("僅允許私有區網 IPv4 位址。")
    val normalizedHost = host.split(".").joinToString(".") { it.toInt().toString() }
    val port = (target["port"] as? Number)?.toInt() ?: 9100
    if (port !in 1..65535) throw IllegalArgumentException("TCP Port 必須介於 1–65535。")

    val socket = retryConnectionOnce(deadline) { connectDeadline ->
      val candidate = Socket()
      try {
        tcpSockets[key] = candidate
        candidate.connect(InetSocketAddress(normalizedHost, port), remainingMs(connectDeadline))
        remainingMs(connectDeadline)
        candidate
      } catch (error: Exception) {
        tcpSockets.remove(key, candidate)
        try { candidate.close() } catch (_: Exception) { }
        throw error
      }
    }

    try {
      val output = socket.getOutputStream()
      payloads.forEachIndexed { index, bytes ->
        remainingMs(deadline)
        output.write(bytes)
        output.flush()
        Thread.sleep(80L)
        remainingMs(deadline)
        if (index < payloads.lastIndex) {
          Thread.sleep(350L)
          remainingMs(deadline)
        }
      }
      return payloads.map { it.size }
    } finally {
      tcpSockets.remove(key, socket)
      try { socket.close() } catch (_: Exception) { }
    }
  }

  @Suppress("MissingPermission", "DEPRECATION")
  private fun sendBluetoothSequence(
    context: Context,
    target: Map<String, Any>,
    payloads: List<ByteArray>,
    deadline: Long,
    key: String,
  ): List<Int> {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
      (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
    ) {
      throw SecurityException("缺少 Bluetooth Connect／Scan 權限，請允許附近裝置權限後重試。")
    }

    val address = target["address"] as? String ?: throw IllegalArgumentException("請先選擇已配對藍牙設備。")
    val adapter = BluetoothAdapter.getDefaultAdapter()
      ?: throw IllegalStateException("此 Android 裝置沒有 Bluetooth Adapter。")
    val device = adapter.getRemoteDevice(address)
    val socket = retryConnectionOnce(deadline) { connectDeadline ->
      connectBluetoothWithFallback(adapter, device, connectDeadline, key)
    }
    bluetoothSockets[key] = socket

    try {
      payloads.forEachIndexed { index, bytes ->
        writeBluetoothChunks(socket, bytes, deadline)
        socket.outputStream.flush()
        Thread.sleep(80L)
        remainingMs(deadline)
        if (index < payloads.lastIndex) {
          Thread.sleep(350L)
          remainingMs(deadline)
        }
      }
      return payloads.map { it.size }
    } catch (error: Exception) {
      throw IOException("Bluetooth SPP 批次傳輸失敗；傳輸開始後不會自動重送。", error)
    } finally {
      bluetoothSockets.remove(key, socket)
      try { socket.close() } catch (_: Exception) { }
    }
  }

  @Suppress("MissingPermission", "DEPRECATION")
  private fun connectBluetoothWithFallback(
    adapter: BluetoothAdapter,
    device: BluetoothDevice,
    deadline: Long,
    key: String,
  ): BluetoothSocket {
    adapter.cancelDiscovery()
    var connected: BluetoothSocket? = null
    var candidate: BluetoothSocket? = null
    bluetoothPolicy.connectWithFallback(
      connect = { strategy ->
        candidate = when (strategy) {
          BluetoothReliabilityPolicy.ConnectStrategy.SECURE -> device.createRfcommSocketToServiceRecord(sppUuid)
          BluetoothReliabilityPolicy.ConnectStrategy.INSECURE -> device.createInsecureRfcommSocketToServiceRecord(sppUuid)
          BluetoothReliabilityPolicy.ConnectStrategy.REFLECTION -> BluetoothDevice::class.java
            .getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            .invoke(device, 1) as BluetoothSocket
        }
        val current = candidate!!
        connectBluetoothCandidate(current, deadline, key)
        connected = current
      },
      onAttemptFailure = { _, _ ->
        candidate?.let { failed ->
          bluetoothSockets.remove(key, failed)
          try { failed.close() } catch (_: Exception) { }
        }
        candidate = null
      },
      pause = { milliseconds ->
        remainingMs(deadline)
        Thread.sleep(minOf(milliseconds, remainingMs(deadline).toLong()))
      },
    )
    return connected ?: throw IOException("Bluetooth SPP 連線策略未回傳有效 socket。")
  }

  @Suppress("MissingPermission")
  private fun connectBluetoothCandidate(candidate: BluetoothSocket, deadline: Long, key: String) {
    val remaining = remainingMs(deadline).toLong()
    bluetoothSockets[key] = candidate
    val timedOut = AtomicBoolean(false)
    val timeout = watchdog.schedule({
      timedOut.set(true)
      try { candidate.close() } catch (_: Exception) { }
    }, remaining, TimeUnit.MILLISECONDS)
    try {
      candidate.connect()
      if (timedOut.get()) throw SocketTimeoutException("BluetoothSocket.connect 逾時（連線期限已到）。")
      remainingMs(deadline)
    } catch (error: Exception) {
      bluetoothSockets.remove(key, candidate)
      try { candidate.close() } catch (_: Exception) { }
      throw error
    } finally {
      timeout.cancel(false)
    }
  }

  private fun writeBluetoothChunks(socket: BluetoothSocket, bytes: ByteArray, deadline: Long) {
    bluetoothPolicy.writeInChunks(
      payload = bytes,
      write = { payload, offset, count ->
        remainingMs(deadline)
        socket.outputStream.write(payload, offset, count)
      },
      flush = { socket.outputStream.flush() },
      pause = { milliseconds ->
        remainingMs(deadline)
        Thread.sleep(minOf(milliseconds, remainingMs(deadline).toLong()))
      },
    )
  }

  private suspend fun sendUsbSequence(
    context: Context,
    target: Map<String, Any>,
    payloads: List<ByteArray>,
    deadline: Long,
    key: String,
  ): List<Int> {
    val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    val deviceName = target["deviceId"] as? String ?: throw IllegalArgumentException("請先選擇 USB 設備。")
    val device = manager.deviceList[deviceName] ?: throw IllegalStateException("USB 設備已拔除。")
    if (!manager.hasPermission(device) && !awaitUsbPermission(context, manager, device)) {
      throw SecurityException("使用者未授權 USB 裝置；已顯示系統權限提示，請允許後重試。")
    }

    val (connection, intf, endpoint) = retryConnectionOnce(deadline) { connectDeadline ->
      for (interfaceIndex in 0 until device.interfaceCount) {
        val candidateInterface = device.getInterface(interfaceIndex)
        val out = (0 until candidateInterface.endpointCount)
          .map { candidateInterface.getEndpoint(it) }
          .firstOrNull {
            it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
          } ?: continue
        remainingMs(connectDeadline)
        val candidateConnection = manager.openDevice(device) ?: throw IOException("無法開啟 USB 設備。")
        usbConnections[key] = candidateConnection
        var claimed = false
        try {
          claimed = candidateConnection.claimInterface(candidateInterface, true)
          if (!claimed) throw IOException("無法取得 USB Bulk OUT 介面。")
          remainingMs(connectDeadline)
          return@retryConnectionOnce Triple(candidateConnection, candidateInterface, out)
        } catch (error: Exception) {
          if (claimed) try { candidateConnection.releaseInterface(candidateInterface) } catch (_: Exception) { }
          usbConnections.remove(key, candidateConnection)
          candidateConnection.close()
          throw error
        }
      }
      throw IOException("USB 裝置沒有可用的 Bulk OUT 端點。")
    }

    try {
      payloads.forEachIndexed { index, bytes ->
        var offset = 0
        while (offset < bytes.size) {
          val chunk = bytes.copyOfRange(offset, minOf(offset + 1024, bytes.size))
          val sent = connection.bulkTransfer(endpoint, chunk, chunk.size, remainingMs(deadline))
          if (sent <= 0) {
            throw IOException("USB Bulk OUT 傳輸失敗（$sent）；資料已開始傳送，不會自動重送。")
          }
          offset += sent
        }
        Thread.sleep(80L)
        remainingMs(deadline)
        if (index < payloads.lastIndex) {
          Thread.sleep(350L)
          remainingMs(deadline)
        }
      }
      return payloads.map { it.size }
    } finally {
      usbConnections.remove(key, connection)
      try { connection.releaseInterface(intf) } catch (_: Exception) { }
      connection.close()
    }
  }

  private suspend fun awaitUsbPermission(context: Context, manager: UsbManager, device: UsbDevice): Boolean {
    if (manager.hasPermission(device)) return true
    val permissionAction = "${context.packageName}.ORANGEPOS_USB_PERMISSION"
    return suspendCancellableCoroutine { continuation ->
      val receiver = object : BroadcastReceiver() {
        override fun onReceive(receivedContext: Context, intent: Intent) {
          try { receivedContext.unregisterReceiver(this) } catch (_: Exception) { }
          if (continuation.isActive) {
            continuation.resume(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
          }
        }
      }
      try {
        if (Build.VERSION.SDK_INT >= 33) {
          context.registerReceiver(receiver, IntentFilter(permissionAction), Context.RECEIVER_NOT_EXPORTED)
        } else {
          @Suppress("DEPRECATION")
          context.registerReceiver(receiver, IntentFilter(permissionAction))
        }
        continuation.invokeOnCancellation { try { context.unregisterReceiver(receiver) } catch (_: Exception) { } }
        val intent = Intent(permissionAction).setPackage(context.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
          if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        manager.requestPermission(device, PendingIntent.getBroadcast(context, device.deviceId, intent, flags))
      } catch (error: Exception) {
        try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
        if (continuation.isActive) continuation.resumeWith(Result.failure(error))
      }
    }
  }

  private fun closeActiveEndpoint(key: String) {
    tcpSockets.remove(key)?.let { try { it.close() } catch (_: Exception) { } }
    bluetoothSockets.remove(key)?.let { try { it.close() } catch (_: Exception) { } }
    usbConnections.remove(key)?.let { try { it.close() } catch (_: Exception) { } }
  }

  private fun remainingMs(deadline: Long): Int {
    val remaining = deadline - SystemClock.elapsedRealtime()
    if (remaining <= 0) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
    return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
  }

  private fun <T> retryConnectionOnce(deadline: Long, connect: (Long) -> T): T {
    var lastError: Exception? = null
    repeat(2) { attempt ->
      val remaining = deadline - SystemClock.elapsedRealtime()
      if (remaining <= 0) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
      val attemptDeadline = SystemClock.elapsedRealtime() + remaining / (2 - attempt)
      try {
        return connect(attemptDeadline)
      } catch (error: Exception) {
        lastError = error
        if (SystemClock.elapsedRealtime() >= deadline) {
          throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
        }
      }
    }
    throw IOException("連線準備失敗；送印前已自動重試一次。", lastError)
  }

  private fun isPrivateIpv4(host: String): Boolean {
    val octets = host.split(".")
    if (octets.size != 4 || octets.any { !it.matches(Regex("[0-9]{1,3}")) || (it.toIntOrNull() ?: -1) !in 0..255 }) return false
    val address = octets.map { it.toInt() }
    return address[0] == 10 ||
      (address[0] == 172 && address[1] in 16..31) ||
      (address[0] == 192 && address[1] == 168)
  }
}
