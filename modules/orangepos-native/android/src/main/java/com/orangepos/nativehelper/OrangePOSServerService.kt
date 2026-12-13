package com.orangepos.nativehelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OrangePOSServerService : Service() {
  companion object {
    const val ACTION_START = "com.orangepos.nativehelper.START_SERVER"
    const val ACTION_STOP = "com.orangepos.nativehelper.STOP_SERVER"
    private const val CHANNEL_ID = "orangepos_remote_helper_server"
    private const val NOTIFICATION_ID = 8080
    fun start(context: Context) {
      val config = LocalStore(context.applicationContext).engineerConfig()
      if (config.length() == 0) return
      if (!config.optBoolean("singleDeviceEnabled", true) && !config.optBoolean("dualDeviceEnabled", true)) return
      val intent = Intent(context, OrangePOSServerService::class.java).setAction(ACTION_START)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
    }
    fun stop(context: Context) { context.stopService(Intent(context, OrangePOSServerService::class.java)) }
  }

  private var server: LocalHttpServer? = null
  private var tunnelProcess: Process? = null
  private var tunnelToken: String = ""
  private val tunnelLock = Any()
  private val scheduler = Executors.newScheduledThreadPool(3)

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
    startForeground(NOTIFICATION_ID, notification())
    server = LocalHttpServer(applicationContext).also { it.start() }
    // These loops use only the user-granted SAF tree. No dynamic filesystem paths are built.
    scheduler.scheduleWithFixedDelay({ runCatching { SafSync.importMenuIfPresent(applicationContext) }.onFailure { Log.w("OrangePOSSvc", "menu sync", it) } }, 0, 3, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({ runCatching { SafSync.processReadyFiles(applicationContext) }.onFailure { Log.w("OrangePOSSvc", "ready sync", it) } }, 0, 2, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({ ensureCloudflareTunnel() }, 0, 20, TimeUnit.SECONDS)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
    if (server == null) server = LocalHttpServer(applicationContext).also { it.start() }
    ensureCloudflareTunnel()
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    server?.stop(); server = null
    stopCloudflareTunnel()
    scheduler.shutdownNow()
    super.onDestroy()
  }

  private fun ensureCloudflareTunnel() = synchronized(tunnelLock) {
    val config = LocalStore(applicationContext).engineerConfig()
    val token = config.optString("cloudflareTunnelToken", config.optString("cloudflareToken")).trim()
    if (!config.optBoolean("singleDeviceEnabled", true) || token.isBlank()) {
      stopCloudflareTunnelLocked()
      return@synchronized
    }
    if (tunnelProcess?.let { it.isAlive && tunnelToken == token } == true) return@synchronized

    stopCloudflareTunnelLocked()
    val executable = File(applicationInfo.nativeLibraryDir, "libcloudflared.so")
    if (!executable.isFile) {
      Log.e("OrangePOSSvc", "Bundled cloudflared is missing from ${applicationInfo.nativeLibraryDir}")
      return@synchronized
    }
    try {
      val process = ProcessBuilder(executable.absolutePath, "tunnel", "run", "--token", token)
        .redirectErrorStream(true)
        .start()
      tunnelProcess = process
      tunnelToken = token
      // Drain output without logging it so secrets or customer data cannot enter logcat.
      Thread({ runCatching { process.inputStream.bufferedReader().use { stream -> while (stream.readLine() != null) Unit } } }, "OrangePOS-cloudflared-output")
        .apply { isDaemon = true; start() }
      Log.i("OrangePOSSvc", "Cloudflare Tunnel process started")
    } catch (e: Exception) {
      tunnelProcess = null
      tunnelToken = ""
      Log.e("OrangePOSSvc", "Could not start bundled cloudflared: ${e.message ?: e.javaClass.simpleName}")
    }
  }

  private fun stopCloudflareTunnel() = synchronized(tunnelLock) { stopCloudflareTunnelLocked() }

  private fun stopCloudflareTunnelLocked() {
    val process = tunnelProcess
    tunnelProcess = null
    tunnelToken = ""
    if (process != null) {
      runCatching { process.destroy() }
      runCatching { if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly() }
    }
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java)
      manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "OrangePOS 遠端接單", NotificationManager.IMPORTANCE_LOW).apply { description = "維持本機接單服務與已設定的 Tunnel 運行" })
    }
  }

  @Suppress("DEPRECATION")
  private fun notification(): Notification {
    val launch = packageManager.getLaunchIntentForPackage(packageName)
    val pending = launch?.let { PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
    return builder.setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_sync)
      .setContentTitle("橘點遠端接單助手運行中")
      .setContentText("本機接單服務已啟動 · HTTP 8080")
      .setOngoing(true).setCategory(Notification.CATEGORY_SERVICE).setContentIntent(pending).build()
  }
}

class OrangePOSBootReceiver : android.content.BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    if (intent?.action == Intent.ACTION_BOOT_COMPLETED || intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
      OrangePOSServerService.start(context.applicationContext)
    }
  }
}
