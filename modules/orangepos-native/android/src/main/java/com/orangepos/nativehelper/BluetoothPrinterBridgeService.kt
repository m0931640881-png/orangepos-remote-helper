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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Bluetooth Classic SPP receiver for order data sent by compatible printer clients. */
class BluetoothPrinterBridgeService : Service() {
  @Volatile private var running = false
  @Volatile private var serverSocket: BluetoothServerSocket? = null
  @Volatile private var tcpServerSocket: ServerSocket? = null
  @Volatile private var selectedIdentity = DEFAULT_IDENTITY
  @Volatile private var bluetoothEnabled = true
  @Volatile private var tcpEnabled = true
  @Volatile private var actualBluetoothName = ""
  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null
  private val activeConnections = Collections.synchronizedSet(mutableSetOf<java.io.Closeable>())
  private val generation = AtomicLong(0L)
  private val workers = Executors.newCachedThreadPool()
  private val scheduler = Executors.newSingleThreadScheduledExecutor()
  private val captureRecovery = Executors.newSingleThreadScheduledExecutor()
  @Volatile private var recoveryStarted = false
  private var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null

  override fun onCreate() {
    super.onCreate()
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
        val identity = intent?.getStringExtra(EXTRA_IDENTITY) ?: prefs(this).getString(KEY_IDENTITY, DEFAULT_IDENTITY) ?: DEFAULT_IDENTITY
        if (identity !in ALLOWED_IDENTITIES) {
          updateState(this, "error", identity, "unsupported_identity")
          stopSelf(startId)
          return START_NOT_STICKY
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
        return START_STICKY
      }
      else -> return START_NOT_STICKY
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    stopBridge()
    releaseServiceLocks()
    runCatching { recognizer?.close() }
    recognizer = null
    workers.shutdownNow()
    scheduler.shutdownNow()
    captureRecovery.shutdownNow()
    super.onDestroy()
  }

  private fun restartListener(identity: String, useBluetooth: Boolean, useTcp: Boolean) {
    val token = generation.incrementAndGet()
    running = true
    runCatching { serverSocket?.close() }
    serverSocket = null
    runCatching { tcpServerSocket?.close() }
    tcpServerSocket = null
    closeActiveConnections()
    prefs(this).edit().putString(KEY_IDENTITY, identity).putBoolean(KEY_BLUETOOTH_ENABLED, useBluetooth)
      .putBoolean(KEY_TCP_ENABLED, useTcp).apply()
    updateState(this, "starting", identity, "")
    startForegroundCompat(buildNotification(if (useBluetooth && useTcp) "等待藍牙 SPP 與 Wi-Fi TCP 9100 連線" else if (useTcp) "等待 Wi-Fi TCP 9100 連線" else "等待藍牙 SPP 連線"))
    if (useBluetooth) Thread({ acceptLoop(token, identity) }, "OrangePOS-Bluetooth-SPP-Accept").start()
    if (useTcp) Thread({ tcpAcceptLoop(token, identity) }, "OrangePOS-TCP-9100-Accept").start()
  }

  private fun acceptLoop(token: Long, identity: String) {
    val adapter = BluetoothAdapter.getDefaultAdapter()
    if (adapter == null) {
      updateState(this, "error", identity, "bluetooth_not_supported")
      stopSelf()
      return
    }
    try {
      requireConnectPermission()
      if (!adapter.isEnabled) {
        updateState(this, "error", identity, "bluetooth_disabled")
        stopSelf()
        return
      }
      if (adapter.name != identity) runCatching { adapter.setName(identity) }
      actualBluetoothName = runCatching { adapter.name ?: "" }.getOrDefault("")
      while (running && generation.get() == token) {
        var listener: BluetoothServerSocket? = null
        try {
          listener = adapter.listenUsingRfcommWithServiceRecord(identity, SPP_UUID)
          serverSocket = listener
          updateState(this, "listening", identity, if (actualBluetoothName != identity) "bluetooth_name_change_rejected" else "")
          startForegroundCompat(buildNotification("等待裝置連線・$identity"))
          while (running && generation.get() == token) {
            val socket = listener.accept()
            dispatchConnection(socket) { receiveConnection(socket, identity) }
          }
        } catch (error: SecurityException) {
          updateState(this, "error", identity, "bluetooth_permission_revoked")
          Log.e(TAG, "Bluetooth permission revoked while accepting SPP", error)
          return
        } catch (error: IOException) {
          if (running && generation.get() == token) {
            updateState(this, "reconnecting", identity, error.message ?: "accept_failed")
            Log.w(TAG, "SPP accept interrupted; reopening server socket", error)
          }
        } finally {
          if (serverSocket === listener) serverSocket = null
          runCatching { listener?.close() }
        }
        if (running && generation.get() == token) Thread.sleep(REOPEN_DELAY_MS)
      }
    } catch (error: SecurityException) {
      updateState(this, "error", identity, "bluetooth_permission_missing")
      Log.e(TAG, "Missing Bluetooth permissions", error)
    } catch (error: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (error: Exception) {
      updateState(this, "error", identity, error.message ?: "listener_failed")
      Log.e(TAG, "Unable to start SPP listener", error)
    }
  }

  private fun tcpAcceptLoop(token: Long, identity: String) {
    while (running && generation.get() == token) {
      var listener: ServerSocket? = null
      try {
        listener = ServerSocket(TCP_PORT)
        listener.reuseAddress = true
        tcpServerSocket = listener
        updateState(this, "listening", identity, "")
        while (running && generation.get() == token) {
          val socket = listener.accept()
          dispatchConnection(socket) { receiveTcpConnection(socket, identity) }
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
        if (tcpServerSocket === listener) tcpServerSocket = null
        runCatching { listener?.close() }
      }
      if (running && generation.get() == token) try { Thread.sleep(REOPEN_DELAY_MS) }
      catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
    }
  }

  private fun receiveTcpConnection(socket: java.net.Socket, identity: String) {
    val buffer = ByteArray(8192)
    val jobBuffer = ByteArrayOutputStream()
    val bufferLock = Any()
    val statusFilter = EscPosStatusFilter()
    var flushFuture: ScheduledFuture<*>? = null
    try {
      socket.use { connected ->
        val input = connected.getInputStream()
        val output = connected.getOutputStream()
        while (running && !connected.isClosed) {
          val count = input.read(buffer)
          if (count < 0) break
          if (count == 0) continue
          val filtered = statusFilter.consume(buffer.copyOf(count))
          filtered.replies.forEach { reply -> output.write(reply); output.flush() }
          if (filtered.printData.isNotEmpty()) synchronized(bufferLock) {
            if (jobBuffer.size() + filtered.printData.size > MAX_JOB_BYTES) {
              jobBuffer.reset(); flushFuture?.cancel(false); updateState(this, "error", identity, "receipt_exceeded_2mb")
            } else {
              jobBuffer.write(filtered.printData)
              flushFuture?.cancel(false)
              flushFuture = scheduler.schedule({ flushJob(jobBuffer, bufferLock, identity) }, JOB_IDLE_FLUSH_MS, TimeUnit.MILLISECONDS)
              if (BluetoothReceiptDecoder.hasCutCommand(filtered.printData)) {
                flushFuture?.cancel(false)
                flushFuture = scheduler.schedule({ flushJob(jobBuffer, bufferLock, identity) }, 120, TimeUnit.MILLISECONDS)
              }
            }
          }
          prefs(this).edit().putLong(KEY_LAST_CONNECTION_AT, System.currentTimeMillis()).apply()
        }
      }
    } catch (error: IOException) {
      Log.i(TAG, "TCP peer disconnected; listener remains available", error)
    } finally {
      flushFuture?.cancel(false)
      val pending = statusFilter.drainPending()
      synchronized(bufferLock) { if (pending.isNotEmpty()) jobBuffer.write(pending) }
      flushJob(jobBuffer, bufferLock, identity)
    }
  }

  private fun dispatchConnection(connection: java.io.Closeable, receive: () -> Unit) {
    activeConnections.add(connection)
    try {
      workers.execute {
        try { receive() }
        finally { activeConnections.remove(connection); runCatching { connection.close() } }
      }
    } catch (error: Exception) {
      activeConnections.remove(connection)
      runCatching { connection.close() }
      Log.w(TAG, "Could not dispatch accepted printer connection", error)
    }
  }

  private fun receiveConnection(socket: BluetoothSocket, identity: String) {
    val buffer = ByteArray(8192)
    val jobBuffer = ByteArrayOutputStream()
    val bufferLock = Any()
    val statusFilter = EscPosStatusFilter()
    var flushFuture: ScheduledFuture<*>? = null
    try {
      socket.use { connected ->
        val input = connected.inputStream
        val output = connected.outputStream
        while (running && connected.isConnected) {
          val count = input.read(buffer)
          if (count < 0) break
          if (count == 0) continue
          val filtered = statusFilter.consume(buffer.copyOf(count))
          filtered.replies.forEach { reply ->
            output.write(reply)
            output.flush()
          }
          if (filtered.printData.isNotEmpty()) {
            synchronized(bufferLock) {
              if (jobBuffer.size() + filtered.printData.size > MAX_JOB_BYTES) {
                jobBuffer.reset()
                flushFuture?.cancel(false)
                updateState(this, "error", identity, "receipt_exceeded_2mb")
              } else {
                jobBuffer.write(filtered.printData)
                flushFuture?.cancel(false)
                flushFuture = scheduler.schedule({ flushJob(jobBuffer, bufferLock, identity) }, JOB_IDLE_FLUSH_MS, TimeUnit.MILLISECONDS)
                if (BluetoothReceiptDecoder.hasCutCommand(filtered.printData)) {
                  flushFuture?.cancel(false)
                  flushFuture = scheduler.schedule({ flushJob(jobBuffer, bufferLock, identity) }, 120, TimeUnit.MILLISECONDS)
                }
              }
            }
          }
          prefs(this).edit().putLong(KEY_LAST_CONNECTION_AT, System.currentTimeMillis()).apply()
        }
      }
    } catch (error: IOException) {
      Log.i(TAG, "SPP peer disconnected; listener remains available", error)
    } catch (error: SecurityException) {
      Log.e(TAG, "SPP connection lost after permission change", error)
    } finally {
      flushFuture?.cancel(false)
      val pending = statusFilter.drainPending()
      synchronized(bufferLock) { if (pending.isNotEmpty()) jobBuffer.write(pending) }
      flushJob(jobBuffer, bufferLock, identity)
    }
  }

  private fun flushJob(buffer: ByteArrayOutputStream, lock: Any, identity: String) {
    val raw = synchronized(lock) {
      if (buffer.size() == 0) return
      buffer.toByteArray().also { buffer.reset() }
    }
    try {
      val decoded = BluetoothReceiptDecoder.decode(raw, recognizer)
      val json = decoded.toJson(identity)
      val store = prefs(this)
      store.edit()
        .putString(KEY_LATEST_JOB, json.toString())
        .putLong(KEY_RECEIVED_COUNT, store.getLong(KEY_RECEIVED_COUNT, 0L) + 1L)
        .putLong(KEY_LAST_JOB_AT, System.currentTimeMillis())
        .putString(KEY_ERROR, "")
        .apply()
      updateState(this, "listening", identity, "")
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
          val dispatched = NotificationReprintReceiver.dispatchCapture(this, savedOrder)
          Log.i(TAG, "Virtual receipt capture persisted as ${savedOrder.optString("id")}; print task dispatch accepted=$dispatched")
        } else {
          Log.i(TAG, "Virtual receipt kept for review only or ignored as duplicate (platform=${decoded.platform}, reason=${decoded.captureEligibilityReason})")
        }
      }
      Log.i(TAG, "Received SPP print job (${raw.size} bytes, ${decoded.imageCount} raster images, order=${decoded.orderNumber ?: "unparsed"})")
    } catch (error: Exception) {
      updateState(this, "error", identity, error.message ?: "receipt_parse_failed")
      Log.e(TAG, "Could not decode SPP receipt", error)
    }
  }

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

  private fun stopBridge() {
    running = false
    generation.incrementAndGet()
    runCatching { serverSocket?.close() }
    serverSocket = null
    runCatching { tcpServerSocket?.close() }
    tcpServerSocket = null
    closeActiveConnections()
    updateState(this, "stopped", selectedIdentity, "")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
  }

  private fun closeActiveConnections() {
    synchronized(activeConnections) {
      activeConnections.forEach { connection -> runCatching { connection.close() } }
      activeConnections.clear()
    }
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
    val ALLOWED_IDENTITIES = setOf("TM-m30-ORANGE", "Star Micronics", "CK710-UWB-ORANGE")
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private const val TAG = "BluetoothPrinterBridge"
    private const val CHANNEL_ID = "orangepos_bluetooth_bridge"
    private const val NOTIFICATION_ID = 8421
    private const val REOPEN_DELAY_MS = 750L
    private const val JOB_IDLE_FLUSH_MS = 700L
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
    private const val KEY_BLUETOOTH_ENABLED = "bluetooth_enabled"
    private const val KEY_TCP_ENABLED = "tcp_enabled"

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
      if (useBluetooth && adapter == null) return mapOf("ok" to false, "error" to "bluetooth_not_supported")
      if (useBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        return mapOf("ok" to false, "error" to "bluetooth_connect_permission_missing")
      }
      if (useBluetooth && adapter?.isEnabled != true) return mapOf("ok" to false, "error" to "bluetooth_disabled")
      return try {
        if (useBluetooth && adapter?.name != identity) runCatching { adapter?.setName(identity) }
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
      updateState(context, "stopped", identity, "")
      true
    } catch (_: Exception) { false }

    fun status(context: Context): Map<String, Any?> {
      val store = prefs(context)
      val latest = store.getString(KEY_LATEST_JOB, "")
      val lastJob = try { if (latest.isNullOrBlank()) null else jsonToNative(JSONObject(latest)) } catch (_: Exception) { null }
      return mapOf(
        "state" to (store.getString(KEY_STATE, "stopped") ?: "stopped"),
        "deviceName" to (store.getString(KEY_IDENTITY, DEFAULT_IDENTITY) ?: DEFAULT_IDENTITY),
        "actualBluetoothName" to runCatching { BluetoothAdapter.getDefaultAdapter()?.name ?: "" }.getOrDefault(""),
        "bluetoothEnabled" to store.getBoolean(KEY_BLUETOOTH_ENABLED, true),
        "tcpEnabled" to store.getBoolean(KEY_TCP_ENABLED, false),
        "tcpPort" to if (store.getBoolean(KEY_TCP_ENABLED, false)) TCP_PORT else 0,
        "localIp" to localIpv4(),
        "error" to (store.getString(KEY_ERROR, "") ?: ""),
        "receivedCount" to store.getLong(KEY_RECEIVED_COUNT, 0L).toDouble(),
        "lastConnectionAt" to store.getLong(KEY_LAST_CONNECTION_AT, 0L).toDouble(),
        "lastJobAt" to store.getLong(KEY_LAST_JOB_AT, 0L).toDouble(),
        "latestJob" to lastJob,
      )
    }

    private fun localIpv4(): String = runCatching {
      Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence().filter { it.isUp && !it.isLoopback }
        .flatMap { Collections.list(it.inetAddresses).asSequence() }.filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }?.hostAddress ?: ""
    }.getOrDefault("")
  }
}
