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
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Bluetooth Classic SPP receiver for order data sent by compatible printer clients. */
class BluetoothPrinterBridgeService : Service() {
  @Volatile private var running = false
  @Volatile private var serverSocket: BluetoothServerSocket? = null
  @Volatile private var selectedIdentity = DEFAULT_IDENTITY
  private val generation = AtomicLong(0L)
  private val workers = Executors.newCachedThreadPool()
  private val scheduler = Executors.newSingleThreadScheduledExecutor()
  private var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    startForegroundCompat(buildNotification("正在啟動藍牙收據接收器"))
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
        restartListener(identity)
        return START_STICKY
      }
      else -> return START_NOT_STICKY
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    stopBridge()
    runCatching { recognizer?.close() }
    recognizer = null
    workers.shutdownNow()
    scheduler.shutdownNow()
    super.onDestroy()
  }

  private fun restartListener(identity: String) {
    val token = generation.incrementAndGet()
    running = true
    runCatching { serverSocket?.close() }
    serverSocket = null
    prefs(this).edit().putString(KEY_IDENTITY, identity).apply()
    updateState(this, "starting", identity, "")
    startForegroundCompat(buildNotification("正在等待平板以 SPP 連線"))
    Thread({ acceptLoop(token, identity) }, "OrangePOS-Bluetooth-SPP-Accept").start()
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
      if (adapter.name != identity && !adapter.setName(identity)) {
        updateState(this, "error", identity, "bluetooth_name_change_rejected")
        stopSelf()
        return
      }
      while (running && generation.get() == token) {
        var listener: BluetoothServerSocket? = null
        try {
          listener = adapter.listenUsingRfcommWithServiceRecord(identity, SPP_UUID)
          serverSocket = listener
          updateState(this, "listening", identity, "")
          startForegroundCompat(buildNotification("等待裝置連線・$identity"))
          while (running && generation.get() == token) {
            val socket = listener.accept()
            workers.execute { receiveConnection(socket, identity) }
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
      Log.i(TAG, "Received SPP print job (${raw.size} bytes, ${decoded.imageCount} raster images, order=${decoded.orderNumber ?: "unparsed"})")
    } catch (error: Exception) {
      updateState(this, "error", identity, error.message ?: "receipt_parse_failed")
      Log.e(TAG, "Could not decode SPP receipt", error)
    }
  }

  private fun stopBridge() {
    running = false
    generation.incrementAndGet()
    runCatching { serverSocket?.close() }
    serverSocket = null
    updateState(this, "stopped", selectedIdentity, "")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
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
    const val DEFAULT_IDENTITY = "TM-m10-ORANGE"
    val ALLOWED_IDENTITIES = setOf("TM-m10-ORANGE", "Star Micronics", "CK710-UWB-ORANGE")
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private const val TAG = "BluetoothPrinterBridge"
    private const val CHANNEL_ID = "orangepos_bluetooth_bridge"
    private const val NOTIFICATION_ID = 8421
    private const val REOPEN_DELAY_MS = 750L
    private const val JOB_IDLE_FLUSH_MS = 700L
    private const val MAX_JOB_BYTES = 2 * 1024 * 1024
    private const val PREFS_NAME = "orangepos_bluetooth_bridge"
    private const val KEY_STATE = "state"
    private const val KEY_IDENTITY = "identity"
    private const val KEY_ERROR = "error"
    private const val KEY_RECEIVED_COUNT = "received_count"
    private const val KEY_LAST_CONNECTION_AT = "last_connection_at"
    private const val KEY_LAST_JOB_AT = "last_job_at"
    private const val KEY_LATEST_JOB = "latest_job"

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

    fun start(context: Context, identity: String): Map<String, Any?> {
      if (identity !in ALLOWED_IDENTITIES) return mapOf("ok" to false, "error" to "unsupported_identity")
      val adapter = BluetoothAdapter.getDefaultAdapter() ?: return mapOf("ok" to false, "error" to "bluetooth_not_supported")
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        return mapOf("ok" to false, "error" to "bluetooth_connect_permission_missing")
      }
      if (!adapter.isEnabled) return mapOf("ok" to false, "error" to "bluetooth_disabled")
      return try {
        if (adapter.name != identity && !adapter.setName(identity)) return mapOf("ok" to false, "error" to "bluetooth_name_change_rejected")
        updateState(context, "starting", identity, "")
        val intent = Intent(context, BluetoothPrinterBridgeService::class.java).setAction(ACTION_START).putExtra(EXTRA_IDENTITY, identity)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        mapOf("ok" to true, "state" to "starting", "deviceName" to identity)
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
        "error" to (store.getString(KEY_ERROR, "") ?: ""),
        "receivedCount" to store.getLong(KEY_RECEIVED_COUNT, 0L).toDouble(),
        "lastConnectionAt" to store.getLong(KEY_LAST_CONNECTION_AT, 0L).toDouble(),
        "lastJobAt" to store.getLong(KEY_LAST_JOB_AT, 0L).toDouble(),
        "latestJob" to lastJob,
      )
    }
  }
}
