package com.orangepos.printer

import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.hardware.usb.UsbDeviceConnection
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.concurrent.ConcurrentHashMap

class OrangePosPrinterModule : Module() {
  private val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val usbPermissionAction: String get() = "${appContext.reactContext?.packageName}.ORANGEPOS_USB_PERMISSION"
  private val maxPayload = 4 * 1024 * 1024
  private val big5 = Charset.forName("Big5")
  private val endpointLocks = ConcurrentHashMap<String, Mutex>()
  private val bluetoothPolicy = BluetoothReliabilityPolicy()
  private val bluetoothSockets = ConcurrentHashMap<String, BluetoothSocket>()
  private val pendingBluetoothSockets = ConcurrentHashMap<BluetoothSocket, Boolean>()
  private val bluetoothSessionLocks = ConcurrentHashMap<String, Any>()
  private val tcpSockets = ConcurrentHashMap<String, Socket>()
  private val usbConnections = ConcurrentHashMap<String, UsbDeviceConnection>()
  private val operationTimeoutMs = 10_000L
  private val watchdog = ScheduledThreadPoolExecutor(1) { runnable ->
    Thread(runnable, "OrangePosPrinterTimeout").apply { isDaemon = true }
  }

  override fun definition() = ModuleDefinition {
    Name("OrangePosPrinter")

    AsyncFunction("getPairedBluetoothDevices") { promise: Promise ->
      val context = appContext.reactContext ?: throw IllegalStateException("Android context unavailable")
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        val permissions = appContext.permissions
        if (permissions == null) { promise.reject("E_BT_PERMISSION", "無法請求藍牙權限；請至 Android 應用程式權限設定允許附近裝置。", null); return@AsyncFunction }
        permissions.askForPermissions({ result ->
          val granted = result[android.Manifest.permission.BLUETOOTH_CONNECT]?.status?.name == "GRANTED"
          if (granted) resolvePairedBluetooth(promise)
          else promise.reject("E_BT_PERMISSION_DENIED", "未允許 Bluetooth Connect 權限，無法讀取已配對清單。", null)
        }, android.Manifest.permission.BLUETOOTH_CONNECT)
        return@AsyncFunction
      }
      resolvePairedBluetooth(promise)
    }

    AsyncFunction("scanUsbDevices") { promise: Promise ->
      ioScope.launch {
        try {
          val context = appContext.reactContext ?: throw IllegalStateException("Android context unavailable")
          val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
          val devices = manager.deviceList.values.map { usb ->
            if (!manager.hasPermission(usb)) {
              try { awaitUsbPermission(context, manager, usb) } catch (_: Exception) { /* Keep listing denied or detached devices with hasPermission=false. */ }
            }
            mapOf("id" to usb.deviceName, "name" to usb.productName?.toString().orEmpty().ifBlank { "USB printer" }, "vendorId" to usb.vendorId, "productId" to usb.productId, "hasPermission" to manager.hasPermission(usb))
          }
          promise.resolve(mapOf("devices" to devices))
        } catch (e: Exception) { promise.reject("E_USB_SCAN", e.message ?: "USB 掃描失敗。", e) }
      }
    }

    AsyncFunction("requestUsbPermission") { deviceId: String, promise: Promise ->
      ioScope.launch {
        try {
          val context = appContext.reactContext ?: throw IllegalStateException("Android context unavailable")
          val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
          val device = manager.deviceList[deviceId] ?: throw IllegalStateException("USB 裝置已拔除，請重新掃描。")
          promise.resolve(awaitUsbPermission(context, manager, device))
        } catch (e: Exception) { promise.reject("E_USB_PERMISSION", e.message ?: "USB 權限請求失敗。", e) }
      }
    }

    AsyncFunction("scanNetworkPrinters") { promise: Promise ->
      ioScope.launch {
        val executor = Executors.newFixedThreadPool(32)
        try {
          val local = Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: throw IllegalStateException("未連上可掃描的門市 Wi-Fi 區網。")
          val octets = local.split(".")
          if (octets.size != 4) throw IllegalStateException("無法判讀本機 IPv4 網段。")
          val prefix = octets.take(3).joinToString(".")
          val futures = (1..254).map { host -> executor.submit(Callable {
            val address = "$prefix.$host"
            runCatching { Socket().use { socket -> socket.connect(InetSocketAddress(address, 9100), 180); address } }.getOrNull()
          }) }
          val found = futures.mapNotNull { future -> runCatching { future.get(3, TimeUnit.SECONDS) }.getOrNull() }
            .distinct().map { address -> mapOf("id" to address, "name" to "TCP/IP 印表機 $address", "address" to address) }
          promise.resolve(mapOf("devices" to found, "port" to 9100, "subnet" to "$prefix.0/24"))
        } catch (e: Exception) {
          promise.reject("E_NETWORK_SCAN", e.message ?: "區網掃描失敗。", e)
        } finally { executor.shutdownNow() }
      }
    }

    AsyncFunction("send") { target: Map<String, Any>, payloadBase64: String, promise: Promise ->
      if (payloadBase64.length > ((maxPayload + 2) / 3) * 4 + 8) { promise.reject("E_PAYLOAD_TOO_LARGE", "列印資料超過 4 MiB 上限。", null); return@AsyncFunction }
      val deadline = SystemClock.elapsedRealtime() + operationTimeoutMs
      val bytes = try { Base64.decode(payloadBase64, Base64.DEFAULT) } catch (e: Exception) { promise.reject("E_PAYLOAD_INVALID", "列印資料不是有效 Base64。", e); return@AsyncFunction }
      if (bytes.isEmpty() || bytes.size > maxPayload) { promise.reject("E_PAYLOAD_TOO_LARGE", "列印資料不可為空且不得超過 4 MiB。", null); return@AsyncFunction }
      ioScope.launch {
        try {
          val written = sendQueued(target, bytes, deadline)
          promise.resolve(mapOf("bytesWritten" to written, "message" to "資料已寫入傳輸通道；不代表印表機已實際出紙。"))
        } catch (e: Exception) { promise.reject("E_PRINT_TRANSPORT", e.message ?: "列印傳輸失敗。", e) }
      }
    }

    AsyncFunction("printBatch") { jobs: List<Map<String, Any>>, promise: Promise ->
      if (jobs.size > 100) { promise.reject("E_BATCH_TOO_LARGE", "單次最多派送 100 台出單機。", null); return@AsyncFunction }
      ioScope.launch {
        val deadline = SystemClock.elapsedRealtime() + operationTimeoutMs
        try {
          val results = withTimeout(operationTimeoutMs) { coroutineScope {
            val channel = Channel<Map<String, Any>>(capacity = jobs.size.coerceAtLeast(1))
            val endpointGroups = jobs.withIndex().groupBy { indexedJob ->
              try {
                val profile = indexedJob.value["profile"] as? Map<String, Any> ?: throw IllegalArgumentException("列印任務缺少出單機設定。")
                printerTargetKey(profileToTarget(profile))
              } catch (_: Exception) {
                "invalid-job-${indexedJob.index}"
              }
            }
            val networkSkewIndexes = endpointGroups.keys.filter { it.startsWith("network:") }.withIndex().associate { it.value to it.index }
            endpointGroups.forEach { (endpointKey, endpointJobs) ->
              launch(Dispatchers.IO) {
                networkSkewIndexes[endpointKey]?.let { index -> if (index > 0) delay(80L * index) }
                val ready = mutableListOf<Triple<Int, Map<String, Any>, ByteArray>>()
                for ((index, job) in endpointJobs) {
                  try {
                    val profile = job["profile"] as? Map<String, Any> ?: throw IllegalArgumentException("列印任務缺少出單機設定。")
                    val mode = profile["mode"] as? String
                    val fontMode = profile["fontMode"] as? String ?: "traditional-big5"
                    val payloadBase64 = job["payloadBase64"] as? String
                    val formattedPayload = job["payload"] as? String
                    val bytes = if (payloadBase64 != null) decodePrinterPayload(payloadBase64) else {
                      val legacyPayload = formattedPayload ?: throw IllegalArgumentException("列印任務缺少 formatter 產生的 payload bytes。")
                      when {
                        mode == "tspl" || fontMode == "traditional-big5" -> legacyPayload.toByteArray(big5)
                        fontMode == "simplified-gbk" -> legacyPayload.toByteArray(Charset.forName("GBK"))
                        else -> throw IllegalArgumentException("不支援的字體模式：$fontMode")
                      }
                    }
                    if (bytes.isEmpty() || bytes.size > maxPayload) throw IllegalArgumentException("列印資料不可為空且不得超過 4 MiB。")
                    ready.add(Triple(index, job, bytes))
                  } catch (e: Exception) {
                    channel.send(mapOf("index" to index, "id" to (job["id"] as? String ?: "unknown-$index"), "success" to false, "error" to e.toString()))
                  }
                }
                if (ready.isNotEmpty()) {
                  try {
                    val firstProfile = ready.first().second["profile"] as Map<String, Any>
                    val target = profileToTarget(firstProfile)
                    val sizes = if (ready.size == 1) listOf(sendQueued(target, ready.first().third, deadline))
                      else sendQueuedSequence(target, ready.map { it.third }, deadline)
                    ready.forEachIndexed { position, (index, job, _) ->
                      channel.send(mapOf("index" to index, "id" to (job["id"] as? String ?: "unknown-$index"), "success" to true, "bytesWritten" to sizes[position]))
                    }
                  } catch (e: Exception) {
                    ready.forEach { (index, job, _) -> channel.send(mapOf("index" to index, "id" to (job["id"] as? String ?: "unknown-$index"), "success" to false, "error" to e.toString())) }
                  }
                }
              }
            }
            (jobs.indices).map { channel.receive() }.sortedBy { (it["index"] as Number).toInt() }
          } }
          promise.resolve(results)
        } catch (e: Exception) {
          promise.reject("E_PRINT_BATCH", e.toString(), e)
        }
      }
    }

    OnDestroy {
      pendingBluetoothSockets.keys.forEach { try { it.close() } catch (_: Exception) {} }
      pendingBluetoothSockets.clear()
      bluetoothSockets.values.forEach { try { it.close() } catch (_: Exception) {} }
      bluetoothSockets.clear()
      tcpSockets.values.forEach { try { it.close() } catch (_: Exception) {} }
      tcpSockets.clear()
      usbConnections.values.forEach { try { it.close() } catch (_: Exception) {} }
      usbConnections.clear()
      watchdog.shutdownNow()
      ioScope.cancel()
    }
  }

  private fun profileToTarget(profile: Map<String, Any>): Map<String, Any> {
    val target = mutableMapOf<String, Any>()
    val connection = profile["connection"] as? String ?: throw IllegalArgumentException("缺少傳輸方式。")
    target["connection"] = connection
    (profile["mode"] as? String)?.let { target["mode"] = it }
    when (connection) {
      "network" -> {
        (profile["host"] as? String)?.let { target["host"] = it } ?: throw IllegalArgumentException("缺少印表機 IP。")
        (profile["port"] as? Number)?.let { target["port"] = it.toInt() }
      }
      "bluetooth-spp" -> (profile["bluetoothAddress"] as? String)?.let { target["address"] = it } ?: throw IllegalArgumentException("請先選擇已配對藍牙設備。")
      "usb" -> (profile["usbDeviceId"] as? String)?.let { target["deviceId"] = it } ?: throw IllegalArgumentException("請先選擇 USB 設備。")
      else -> throw IllegalArgumentException("不支援的傳輸方式：$connection")
    }
    return target
  }

  private suspend fun sendToPrinter(target: Map<String, Any>, bytes: ByteArray, deadline: Long): Int = when (target["connection"] as? String) {
    "network" -> sendTcp(target, bytes, deadline)
    "bluetooth-spp" -> sendBluetooth(target, bytes, deadline)
    "usb" -> sendUsb(target, bytes, deadline)
    else -> throw IllegalArgumentException("不支援的傳輸方式：${target["connection"]}")
  }

  private fun decodePrinterPayload(payloadBase64: String): ByteArray {
    if (payloadBase64.length > ((maxPayload + 2) / 3) * 4 + 8)
      throw IllegalArgumentException("列印資料超過 4 MiB 上限。")
    val bytes = try {
      Base64.decode(payloadBase64, Base64.DEFAULT)
    } catch (error: IllegalArgumentException) {
      throw IllegalArgumentException("列印資料不是有效 Base64。", error)
    }
    if (bytes.isEmpty() || bytes.size > maxPayload)
      throw IllegalArgumentException("列印資料不可為空且不得超過 4 MiB。")
    return bytes
  }

  private fun printerTargetKey(target: Map<String, Any>): String = when (target["connection"] as? String) {
    "network" -> {
      val host = target["host"] as? String ?: throw IllegalArgumentException("缺少印表機 IP。")
      val normalizedHost = host.trim().split(".").joinToString(".") { it.toIntOrNull()?.toString() ?: it.lowercase() }
      "network:$normalizedHost:${(target["port"] as? Number)?.toInt() ?: 9100}"
    }
    "bluetooth-spp" -> {
      val address = target["address"] as? String ?: throw IllegalArgumentException("請先選擇已配對藍牙設備。")
      "bluetooth:${address.trim().replace('-', ':').uppercase()}"
    }
    "usb" -> {
      val deviceId = target["deviceId"] as? String ?: throw IllegalArgumentException("請先選擇 USB 設備。")
      "usb:${deviceId.trim()}"
    }
    else -> throw IllegalArgumentException("不支援的傳輸方式：${target["connection"]}")
  }

  private suspend fun sendQueued(target: Map<String, Any>, bytes: ByteArray): Int {
    val key = printerTargetKey(target)
    val lock = endpointLocks.computeIfAbsent(key) { Mutex() }
    return sendQueued(target, bytes, SystemClock.elapsedRealtime() + operationTimeoutMs, key, lock)
  }

  private suspend fun sendQueuedSequence(target: Map<String, Any>, payloads: List<ByteArray>, deadline: Long): List<Int> {
    val key = printerTargetKey(target)
    val lock = endpointLocks.computeIfAbsent(key) { Mutex() }
    val remaining = deadline - SystemClock.elapsedRealtime()
    if (remaining <= 0) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
    try {
      return withTimeout(remaining) {
        lock.withLock {
          val left = deadline - SystemClock.elapsedRealtime()
          if (left <= 0) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
          val timedOut = AtomicBoolean(false)
          val timeout = watchdog.schedule({ timedOut.set(true); closeActiveEndpoint(key) }, left, TimeUnit.MILLISECONDS)
          try {
            val written = sendSequenceToPrinter(target, payloads, deadline)
            if (timedOut.get() || SystemClock.elapsedRealtime() >= deadline) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
            written
          } finally { timeout.cancel(false) }
        }
      }
    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
      closeActiveEndpoint(key)
      throw SocketTimeoutException("同端點批次列印逾時（10 秒）；連線已中斷並釋放。")
    }
  }

  private suspend fun sendSequenceToPrinter(target: Map<String, Any>, payloads: List<ByteArray>, deadline: Long): List<Int> = when (target["connection"] as? String) {
    "network" -> sendTcpSequence(target, payloads, deadline)
    "bluetooth-spp" -> sendBluetoothSequence(target, payloads, deadline)
    "usb" -> sendUsbSequence(target, payloads, deadline)
    else -> throw IllegalArgumentException("不支援的傳輸方式：${target["connection"]}")
  }

  private fun sendTcpSequence(target: Map<String, Any>, payloads: List<ByteArray>, deadline: Long): List<Int> {
    val host = target["host"] as? String ?: throw IllegalArgumentException("缺少印表機 IP。")
    if (!isPrivateAddress(host)) throw IllegalArgumentException("僅允許私有區網 IPv4 位址。")
    val port = (target["port"] as? Number)?.toInt() ?: 9100
    if (port !in 1..65535) throw IllegalArgumentException("TCP Port 必須介於 1–65535。")
    val key = printerTargetKey(target)
    val socket = retryConnectionOnce(deadline) { connectDeadline ->
      val candidate = Socket()
      try { tcpSockets[key] = candidate; candidate.connect(InetSocketAddress(host, port), remainingMs(connectDeadline)); remainingMs(connectDeadline); candidate }
      catch (error: Exception) { tcpSockets.remove(key, candidate); try { candidate.close() } catch (_: Exception) {}; throw error }
    }
    try {
      val output = socket.getOutputStream()
      payloads.forEachIndexed { index, bytes ->
        remainingMs(deadline); output.write(bytes); output.flush(); Thread.sleep(80); remainingMs(deadline)
        if (index < payloads.lastIndex) { Thread.sleep(350); remainingMs(deadline) }
      }
      return payloads.map { it.size }
    } finally { tcpSockets.remove(key, socket); try { socket.close() } catch (_: Exception) {} }
  }

  @Suppress("MissingPermission")
  private fun sendBluetoothSequence(target: Map<String, Any>, payloads: List<ByteArray>, deadline: Long): List<Int> {
    val context = appContext.reactContext ?: throw IllegalStateException("Android context unavailable")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED || context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) != android.content.pm.PackageManager.PERMISSION_GRANTED)) throw SecurityException("缺少 Bluetooth Connect／Scan 權限，請重新掃描已配對裝置並允許附近裝置權限。")
    val address = target["address"] as? String ?: throw IllegalArgumentException("請先選擇已配對藍牙設備。")
    val adapter = BluetoothAdapter.getDefaultAdapter() ?: throw IllegalStateException("此 Android 裝置沒有 Bluetooth Adapter。")
    val key = address.trim().replace('-', ':').uppercase()
    synchronized(bluetoothSessionLocks.computeIfAbsent(key) { Any() }) {
      val device = adapter.getRemoteDevice(address)
      val socket = retryConnectionOnce(deadline) { connectDeadline -> connectBluetoothWithFallback(adapter, device, connectDeadline) }
      bluetoothSockets[key] = socket
      try {
        payloads.forEachIndexed { index, bytes ->
          writeBluetoothChunks(socket, bytes, deadline); socket.outputStream.flush(); Thread.sleep(80); remainingMs(deadline)
          if (index < payloads.lastIndex) { Thread.sleep(350); remainingMs(deadline) }
        }
        return payloads.map { it.size }
      } catch (error: Exception) {
        throw IOException("Bluetooth SPP 批次傳輸失敗；傳輸開始後不會自動重送。", error)
      } finally { bluetoothSockets.remove(key, socket); try { socket.close() } catch (_: Exception) {} }
    }
  }

  private suspend fun sendUsbSequence(target: Map<String, Any>, payloads: List<ByteArray>, deadline: Long): List<Int> {
    val context = appContext.reactContext ?: throw IllegalStateException("Android context unavailable")
    val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    val id = target["deviceId"] as? String ?: throw IllegalArgumentException("請先選擇 USB 設備。")
    val device = manager.deviceList[id] ?: throw IllegalStateException("USB 設備已拔除。")
    if (!manager.hasPermission(device) && !awaitUsbPermission(context, manager, device)) throw SecurityException("使用者未授權 USB 裝置。")
    val key = printerTargetKey(target)
    val (connection, intf, out) = retryConnectionOnce(deadline) { connectDeadline ->
      for (i in 0 until device.interfaceCount) {
        val candidateInterface = device.getInterface(i)
        val endpoint = (0 until candidateInterface.endpointCount).map { candidateInterface.getEndpoint(it) }.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK } ?: continue
        remainingMs(connectDeadline)
        val candidateConnection = manager.openDevice(device) ?: throw IOException("無法開啟 USB 設備。")
        usbConnections[key] = candidateConnection
        var claimed = false
        try {
          claimed = candidateConnection.claimInterface(candidateInterface, true)
          if (claimed) return@retryConnectionOnce Triple(candidateConnection, candidateInterface, endpoint)
          throw IOException("無法取得 USB Bulk OUT 介面。")
        } catch (error: Exception) {
          if (claimed) try { candidateConnection.releaseInterface(candidateInterface) } catch (_: Exception) {}
          usbConnections.remove(key, candidateConnection); candidateConnection.close(); throw error
        }
      }
      throw IOException("USB 裝置沒有可用的 Bulk OUT 端點。")
    }
    try {
      payloads.forEachIndexed { index, bytes ->
        var offset = 0
        while (offset < bytes.size) {
          val chunk = bytes.copyOfRange(offset, minOf(offset + 1024, bytes.size))
          val sent = connection.bulkTransfer(out, chunk, chunk.size, remainingMs(deadline))
          if (sent <= 0) throw IOException("USB Bulk OUT 傳輸失敗（$sent）；資料已開始傳送，不會自動重送。")
          offset += sent
        }
        Thread.sleep(80); remainingMs(deadline)
        if (index < payloads.lastIndex) { Thread.sleep(350); remainingMs(deadline) }
      }
      return payloads.map { it.size }
    } finally { usbConnections.remove(key, connection); try { connection.releaseInterface(intf) } catch (_: Exception) {}; connection.close() }
  }

  private suspend fun sendQueued(target: Map<String, Any>, bytes: ByteArray, deadline: Long, key: String = printerTargetKey(target), lock: Mutex = endpointLocks.computeIfAbsent(key) { Mutex() }): Int {
    val remaining = deadline - SystemClock.elapsedRealtime()
    if (remaining <= 0) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
    try {
      return withTimeout(remaining) {
        lock.withLock {
          val left = deadline - SystemClock.elapsedRealtime()
          if (left <= 0) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
          val timedOut = AtomicBoolean(false)
          val timeout = watchdog.schedule({ timedOut.set(true); closeActiveEndpoint(key) }, left, TimeUnit.MILLISECONDS)
          try {
            val written = sendToPrinter(target, bytes, deadline)
            if (timedOut.get() || SystemClock.elapsedRealtime() >= deadline) throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
            written
          } finally { timeout.cancel(false) }
        }
      }
    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
      closeActiveEndpoint(key)
      throw SocketTimeoutException("列印等待或傳輸逾時（10 秒）；連線已中斷並釋放。")
    }
  }

  private fun closeActiveEndpoint(key: String) {
    tcpSockets.remove(key)?.let { try { it.close() } catch (_: Exception) {} }
    usbConnections.remove(key)?.let { try { it.close() } catch (_: Exception) {} }
    bluetoothSockets.remove(key)?.let { try { it.close() } catch (_: Exception) {} }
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
        if (SystemClock.elapsedRealtime() >= deadline)
          throw SocketTimeoutException("列印全程逾時（10 秒）；傳輸已中止。")
      }
    }
    throw IOException("連線準備失敗；送印前已自動重試一次。", lastError)
  }

  private fun connectBluetoothCandidate(candidate: BluetoothSocket, deadline: Long) {
    val remaining = remainingMs(deadline).toLong()
    pendingBluetoothSockets[candidate] = true
    val timedOut = AtomicBoolean(false)
    val timeout = try {
      watchdog.schedule({ timedOut.set(true); try { candidate.close() } catch (_: Exception) {} }, remaining, TimeUnit.MILLISECONDS)
    } catch (error: Exception) {
      pendingBluetoothSockets.remove(candidate)
      try { candidate.close() } catch (_: Exception) {}
      throw error
    }
    try {
      candidate.connect()
      if (timedOut.get()) throw SocketTimeoutException("BluetoothSocket.connect 逾時（連線期限已到）。")
      remainingMs(deadline)
    } catch (error: Exception) {
      pendingBluetoothSockets.remove(candidate)
      try { candidate.close() } catch (_: Exception) {}
      throw error
    } finally { timeout.cancel(false) }
  }

  private fun ensureBeforeDeadline(deadline: Long) { remainingMs(deadline) }

  @Suppress("DEPRECATION", "MissingPermission")
  private fun resolvePairedBluetooth(promise: Promise) {
    ioScope.launch {
      try {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: throw IllegalStateException("此 Android 裝置沒有 Bluetooth Adapter。")
        val devices = adapter.bondedDevices.map { mapOf("id" to it.address, "address" to it.address, "name" to (it.name ?: "Bluetooth device")) }
        promise.resolve(mapOf("devices" to devices, "bluetoothEnabled" to adapter.isEnabled))
      } catch (e: SecurityException) { promise.reject("E_BT_PERMISSION", "藍牙權限不足；請允許附近裝置後重試。", e) }
    }
  }

  private fun sendTcp(target: Map<String, Any>, bytes: ByteArray, deadline: Long): Int {
    val host = target["host"] as? String ?: throw IllegalArgumentException("缺少印表機 IP。")
    if (!isPrivateAddress(host)) throw IllegalArgumentException("僅允許私有區網 IPv4 位址。")
    val port = (target["port"] as? Number)?.toInt() ?: 9100
    if (port !in 1..65535) throw IllegalArgumentException("TCP Port 必須介於 1–65535。")
    val key = printerTargetKey(target)
    val socket = retryConnectionOnce(deadline) { connectDeadline ->
      val candidate = Socket()
      try {
        tcpSockets[key] = candidate
        candidate.connect(InetSocketAddress(host, port), remainingMs(connectDeadline))
        remainingMs(connectDeadline)
        candidate
      } catch (error: Exception) {
        tcpSockets.remove(key, candidate)
        try { candidate.close() } catch (_: Exception) {}
        throw error
      }
    }
    try {
      remainingMs(deadline)
      val output = socket.getOutputStream()
      output.write(bytes)
      output.flush()
      Thread.sleep(80)
      remainingMs(deadline)
      return bytes.size
    } finally { tcpSockets.remove(key, socket); try { socket.close() } catch (_: Exception) {} }
  }

  @Suppress("MissingPermission")
  private fun sendBluetooth(target: Map<String, Any>, bytes: ByteArray, deadline: Long): Int {
    val context = appContext.reactContext ?: throw IllegalStateException("Android context unavailable")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED || context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) != android.content.pm.PackageManager.PERMISSION_GRANTED)) throw SecurityException("缺少 Bluetooth Connect／Scan 權限，請重新掃描已配對裝置並允許附近裝置權限。")
    val address = target["address"] as? String ?: throw IllegalArgumentException("請先選擇已配對藍牙設備。")
    val adapter = BluetoothAdapter.getDefaultAdapter() ?: throw IllegalStateException("此 Android 裝置沒有 Bluetooth Adapter。")
    val device = adapter.getRemoteDevice(address)
    val key = address.trim().replace('-', ':').uppercase()
    val lock = bluetoothSessionLocks.computeIfAbsent(key) { Any() }
    synchronized(lock) {
      val socket = bluetoothSockets[key]?.takeIf { it.isConnected } ?: run {
        bluetoothSockets.remove(key)?.let { try { it.close() } catch (_: Exception) {} }
        retryConnectionOnce(deadline) { connectDeadline ->
          connectBluetoothWithFallback(adapter, device, connectDeadline)
        }.also {
          bluetoothSockets[key] = it
          pendingBluetoothSockets.remove(it)
        }
      }
      try {
        writeBluetoothChunks(socket, bytes, deadline)
        socket.outputStream.flush()
        Thread.sleep(80)
        remainingMs(deadline)
        return bytes.size
      } catch (e: Exception) {
        throw IOException("Bluetooth SPP 傳輸失敗；此筆工作不會自動重送，避免部分寫入後整筆重送造成重複列印。", e)
      } finally {
        bluetoothSockets.remove(key, socket)
        try { socket.close() } catch (_: Exception) {}
      }
    }
  }

  @Suppress("MissingPermission", "DEPRECATION")
  private fun connectBluetoothWithFallback(adapter: BluetoothAdapter, device: BluetoothDevice, deadline: Long): BluetoothSocket {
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
        connectBluetoothCandidate(candidate!!, deadline)
        connected = candidate
      },
      onAttemptFailure = { _, _ ->
        try { candidate?.close() } catch (_: Exception) {}
        candidate = null
      },
      pause = { milliseconds -> ensureBeforeDeadline(deadline); Thread.sleep(minOf(milliseconds, remainingMs(deadline).toLong())) },
    )
    return connected ?: throw IOException("Bluetooth SPP 連線策略未回傳有效 socket。")
  }

  private fun writeBluetoothChunks(socket: BluetoothSocket, bytes: ByteArray, deadline: Long) {
    bluetoothPolicy.writeInChunks(
      payload = bytes,
      write = { payload, offset, count -> ensureBeforeDeadline(deadline); socket.outputStream.write(payload, offset, count) },
      flush = { socket.outputStream.flush() },
      pause = { milliseconds -> ensureBeforeDeadline(deadline); Thread.sleep(minOf(milliseconds, remainingMs(deadline).toLong())) },
    )
  }

  private suspend fun sendUsb(target: Map<String, Any>, bytes: ByteArray, deadline: Long): Int {
    val context = appContext.reactContext ?: throw IllegalStateException("Android context unavailable")
    val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    val id = target["deviceId"] as? String ?: throw IllegalArgumentException("請先選擇 USB 設備。")
    val device = manager.deviceList[id] ?: throw IllegalStateException("USB 設備已拔除。")
    if (!manager.hasPermission(device) && !awaitUsbPermission(context, manager, device)) throw SecurityException("使用者未授權 USB 裝置；已顯示系統權限提示，請允許後重試。")
    val key = printerTargetKey(target)
    val (connection, intf, out) = retryConnectionOnce(deadline) { connectDeadline ->
      for (i in 0 until device.interfaceCount) {
        val candidateInterface = device.getInterface(i)
        val endpoint = (0 until candidateInterface.endpointCount).map { candidateInterface.getEndpoint(it) }
          .firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
          ?: continue
        remainingMs(connectDeadline)
        val candidateConnection = manager.openDevice(device) ?: throw IOException("無法開啟 USB 設備。")
        usbConnections[key] = candidateConnection
        var claimed = false
        try {
          claimed = candidateConnection.claimInterface(candidateInterface, true)
          if (!claimed) throw IOException("無法取得 USB Bulk OUT 介面。")
          remainingMs(connectDeadline)
          return@retryConnectionOnce Triple(candidateConnection, candidateInterface, endpoint)
        } catch (error: Exception) {
          if (claimed) try { candidateConnection.releaseInterface(candidateInterface) } catch (_: Exception) {}
          usbConnections.remove(key, candidateConnection)
          candidateConnection.close()
          throw error
        }
      }
      throw IOException("USB 裝置沒有可用的 Bulk OUT 端點。")
    }
    try {
      var offset = 0
      while (offset < bytes.size) {
        val count = minOf(1024, bytes.size - offset)
        val chunk = bytes.copyOfRange(offset, count + offset)
        val sent = connection.bulkTransfer(out, chunk, chunk.size, remainingMs(deadline))
        if (sent <= 0) throw IOException("USB Bulk OUT 傳輸失敗（$sent）；資料已開始傳送，不會自動重送。")
        offset += sent
      }
      Thread.sleep(80)
      remainingMs(deadline)
      return bytes.size
    } finally {
      usbConnections.remove(key, connection)
      try { connection.releaseInterface(intf) } catch (_: Exception) {}
      connection.close()
    }
  }

  private suspend fun awaitUsbPermission(context: Context, manager: UsbManager, device: UsbDevice): Boolean {
    if (manager.hasPermission(device)) return true
    return suspendCancellableCoroutine { continuation ->
      val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, result: Intent) {
          try { context.unregisterReceiver(this) } catch (_: Exception) {}
          if (continuation.isActive) continuation.resume(result.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
        }
      }
      try {
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, IntentFilter(usbPermissionAction), Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(receiver, IntentFilter(usbPermissionAction))
        continuation.invokeOnCancellation { try { context.unregisterReceiver(receiver) } catch (_: Exception) {} }
        val intent = Intent(usbPermissionAction).setPackage(context.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val permissionIntent = PendingIntent.getBroadcast(context, device.deviceId, intent, flags)
        manager.requestPermission(device, permissionIntent)
      } catch (error: Exception) {
        try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        if (continuation.isActive) continuation.resumeWith(Result.failure(error))
      }
    }
  }

  private fun isPrivateAddress(host: String): Boolean {
    val p = host.split(".")
    if (p.size != 4 || p.any { (it.toIntOrNull() ?: -1) !in 0..255 }) return false
    val n = p.map { it.toInt() }
    return n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168)
  }
}
