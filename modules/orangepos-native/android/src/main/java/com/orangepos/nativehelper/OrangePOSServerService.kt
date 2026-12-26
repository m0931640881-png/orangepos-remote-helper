package com.orangepos.nativehelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OrangePOSServerService : Service() {
  companion object {
    const val ACTION_START = "com.orangepos.nativehelper.START_SERVER"
    const val ACTION_STOP = "com.orangepos.nativehelper.STOP_SERVER"
    const val ACTION_REPORT_TUNNEL = "com.orangepos.nativehelper.REPORT_TUNNEL"
    const val ACTION_RECONNECT_TUNNEL = "com.orangepos.nativehelper.RECONNECT_TUNNEL"
    private const val CHANNEL_ID = "orangepos_remote_helper_server"
    private const val NOTIFICATION_ID = 8080
    private const val DEFAULT_WORKER_URL = "https://orangepos.orangepos-tw.workers.dev"

    @Volatile var latestTunnelUrl: String = ""
      private set
    @Volatile var tunnelReportStatus: String = "waiting_url"
      private set
    @Volatile var tunnelReportAt: String = ""
      private set
    @Volatile var tunnelReportMessage: String = "尚未取得 Tunnel 公開網址"
      private set
    @Volatile var tunnelLogTail: String = ""
      private set
    private val audioLock = Any()
    private val audioHandler = Handler(Looper.getMainLooper())
    private val audioGeneration = AtomicInteger(0)
    private val activeTts = mutableSetOf<TextToSpeech>()
    private val activeTones = mutableSetOf<ToneGenerator>()
    private val pendingAudioCallbacks = mutableSetOf<Runnable>()

    fun start(context: Context) {
      if (!LocalStore(context.applicationContext).shouldRunBackgroundService()) return
      val intent = Intent(context, OrangePOSServerService::class.java).setAction(ACTION_START)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
    }

    fun requestTunnelStatusReport(context: Context) {
      if (!LocalStore(context.applicationContext).shouldRunBackgroundService()) return
      val intent = Intent(context, OrangePOSServerService::class.java).setAction(ACTION_REPORT_TUNNEL)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
    }

    fun requestTunnelReconnect(context: Context) {
      if (!LocalStore(context.applicationContext).shouldRunBackgroundService()) return
      val intent = Intent(context, OrangePOSServerService::class.java).setAction(ACTION_RECONNECT_TUNNEL)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
    }

    fun notifyNewLocalOrder(context: Context) {
      val config = LocalStore(context.applicationContext).engineerConfig()
      val selected = config.optString("orderSound", "voice1")
      playConfiguredAlert(context, if (selected == "voice2" || selected == "male_low") "來單囉，有新的線上訂單" else "您有新的掃碼訂單，請注意查看", selected)
    }

    fun announceDeliveryOrder(context: Context, platform: String, amount: Double) {
      val config = LocalStore(context.applicationContext).engineerConfig()
      val threshold = config.optDouble("deliveryBigOrderThreshold", 1000.0).coerceAtLeast(0.0)
      val platformName = if (platform == "uber") "Uber Eats" else "foodpanda"
      val phrase = if (amount >= threshold) "注意！有高金額外送大單，請優先確認備料" else "您有新的 $platformName 訂單"
      playConfiguredAlert(context, phrase, config.optString("orderSound", "voice1"))
    }

    fun announceDeliveryTest(context: Context) {
      val config = LocalStore(context.applicationContext).engineerConfig()
      playConfiguredAlert(context, "這是一筆橘點外送測試訂單，測試金額八百元", config.optString("orderSound", "voice1"))
    }

    fun announceUnprintedDeliveryOrder(context: Context) {
      val config = LocalStore(context.applicationContext).engineerConfig()
      playConfiguredAlert(context, "注意，有新的外送訂單尚未列印，請點開查看", config.optString("orderSound", "voice1"))
    }

    fun previewOrderAlert(context: Context, sound: String) {
      val selected = sound.takeIf { it in setOf("voice1", "voice2", "female", "male_low", "high_clear", "doorbell", "triple", "chime", "silent") } ?: "voice1"
      val phrase = if (selected == "voice2" || selected == "male_low") "來單囉，有新的線上訂單" else "您有新的掃碼訂單，請注意查看"
      playConfiguredAlert(context, phrase, selected)
    }

    fun stopVoicePlayback() {
      audioGeneration.incrementAndGet()
      synchronized(audioLock) {
        pendingAudioCallbacks.forEach { audioHandler.removeCallbacks(it) }
        pendingAudioCallbacks.clear()
        activeTts.toList().forEach { engine -> runCatching { engine.stop(); engine.shutdown() } }
        activeTts.clear()
        activeTones.toList().forEach { tone -> runCatching { tone.stopTone(); tone.release() } }
        activeTones.clear()
      }
    }

    private fun voiceEnabled(context: Context): Boolean {
      val config = LocalStore(context.applicationContext).engineerConfig()
      return config.optBoolean("voiceEnabled", config.optBoolean("orderSoundEnabled", true)) && config.optString("orderSound", "voice1") != "silent"
    }

    private fun postAudioAction(generation: Int, delayMs: Long, action: () -> Unit) {
      lateinit var callback: Runnable
      callback = Runnable {
        synchronized(audioLock) { pendingAudioCallbacks.remove(callback) }
        if (audioGeneration.get() == generation) action()
      }
      synchronized(audioLock) {
        if (audioGeneration.get() != generation) return
        pendingAudioCallbacks.add(callback)
      }
      audioHandler.postDelayed(callback, delayMs)
    }

    private fun disposeTts(engine: TextToSpeech) {
      synchronized(audioLock) { activeTts.remove(engine) }
      runCatching { engine.stop(); engine.shutdown() }
    }

    private fun playConfiguredAlert(context: Context, phrase: String, requestedSound: String) {
      val config = LocalStore(context.applicationContext).engineerConfig()
      val enabled = config.optBoolean("voiceEnabled", config.optBoolean("orderSoundEnabled", true))
      val sound = requestedSound.takeIf { it in setOf("voice1", "voice2", "female", "male_low", "high_clear", "doorbell", "triple", "chime", "silent") } ?: "voice1"
      if (!enabled || sound == "silent") { stopVoicePlayback(); return }
      stopVoicePlayback()
      val generation = audioGeneration.get()
      if (sound == "doorbell" || sound == "triple" || sound == "chime") {
        playAlarmTones(if (sound == "triple") "triple" else "doorbell", generation)
        return
      }
      val (pitch, rate) = when (sound) {
        "male_low", "voice2" -> 0.78f to 0.94f
        "high_clear" -> 1.30f to 1.08f
        else -> 1.12f to 1.0f
      }
      runCatching {
        lateinit var engine: TextToSpeech
        engine = TextToSpeech(context.applicationContext) { status ->
          if (audioGeneration.get() != generation || !voiceEnabled(context)) {
            disposeTts(engine)
          } else {
            var spoken = false
            try {
              if (status == TextToSpeech.SUCCESS) {
                engine.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                  .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                val locale = java.util.Locale.TRADITIONAL_CHINESE
                if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
                  engine.language = locale
                  engine.setPitch(pitch)
                  engine.setSpeechRate(rate)
                  spoken = engine.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "orangepos-order-alert") == TextToSpeech.SUCCESS
                }
              }
            } catch (error: Exception) { Log.w("OrangePOSSvc", "TTS profile unavailable", error) }
            if (spoken) postAudioAction(generation, 7000L) { disposeTts(engine) }
            else {
              disposeTts(engine)
              playAlarmTones("doorbell", generation)
            }
          }
        }
        synchronized(audioLock) {
          if (audioGeneration.get() == generation) activeTts.add(engine)
          else runCatching { engine.stop(); engine.shutdown() }
        }
      }.onFailure {
        Log.w("OrangePOSSvc", "Could not start order TTS", it)
        if (audioGeneration.get() == generation) playAlarmTones("doorbell", generation)
      }
    }

    private fun playAlarmTones(pattern: String, generation: Int) {
      runCatching {
        val tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
        synchronized(audioLock) {
          if (audioGeneration.get() != generation) { tone.release(); return }
          activeTones.add(tone)
        }
        val tones = if (pattern == "triple") listOf(1, 1, 1) else listOf(1, 6)
        tones.forEachIndexed { index, digit -> postAudioAction(generation, index * if (pattern == "triple") 330L else 430L) {
          runCatching { tone.startTone(if (digit == 6) ToneGenerator.TONE_DTMF_6 else ToneGenerator.TONE_DTMF_1, 220) }
        } }
        postAudioAction(generation, 1500L) {
          runCatching { tone.stopTone(); tone.release() }
          synchronized(audioLock) { activeTones.remove(tone) }
        }
      }.onFailure { Log.w("OrangePOSSvc", "Could not play alarm tone", it) }
    }

    fun stop(context: Context) {
      if (!LocalStore(context.applicationContext).shouldRunBackgroundService()) {
        context.stopService(Intent(context, OrangePOSServerService::class.java))
      }
    }

    fun reconcileNetworkService(context: Context) {
      val app = context.applicationContext
      val store = LocalStore(app)
      if (store.shouldRunBackgroundService()) start(app) else stop(app)
    }
  }

  private var server: LocalHttpServer? = null
  private var tunnelProcess: Process? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var deliveryWifiLock: WifiManager.WifiLock? = null
  private val tunnelLock = Any()
  private val tunnelOutputLock = Any()
  private val tunnelOutputLines = ArrayDeque<String>()
  private val scheduler = Executors.newScheduledThreadPool(4)
  private val watchdogScheduler = Executors.newSingleThreadScheduledExecutor()
  private val tunnelPingFailures = AtomicInteger(0)
  private val watchdogRestartInProgress = AtomicBoolean(false)
  private val tunnelReportInProgress = AtomicBoolean(false)

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
    startForeground(NOTIFICATION_ID, notification())
    runCatching {
      val manager = getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OrangePOS::ServerService").apply {
        setReferenceCounted(false)
        acquire()
      }
    }.onFailure { Log.w("OrangePOSSvc", "Could not acquire service wake lock", it) }
    refreshDeliveryWifiLock()
    val localStore = LocalStore(applicationContext)
    if (localStore.shouldRunNetworkServer()) ensureHttpServer()
    // Wi-Fi host polling is one-way into the local cache; when disabled, retain the SAF folder path.
    scheduler.scheduleWithFixedDelay({ runCatching { refreshDeliveryWifiLock() }.onFailure { Log.w("OrangePOSSvc", "Delivery Wi-Fi lock reconciliation failed", it) } }, 0, 10, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({
      if (LocalStore(applicationContext).dualModeEnabled()) runCatching {
        if (LanPosSync.enabled(applicationContext)) {
          if (LanPosSync.rememberedHost(applicationContext).isBlank()) LanPosSync.startScan(applicationContext)
          else LanPosSync.syncMenu(applicationContext)
        } else if (SafSync.hasAccess(applicationContext)) SafSync.importMenuIfPresent(applicationContext)
      }.onFailure { Log.w("OrangePOSSvc", "menu sync", it) }
    }, 0, 3, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({ if (LocalStore(applicationContext).dualModeEnabled() && SafSync.hasAccess(applicationContext)) runCatching { SafSync.processReadyFiles(applicationContext) }.onFailure { Log.w("OrangePOSSvc", "ready sync", it) } }, 0, 2, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({ if (LocalStore(applicationContext).dualModeEnabled() && SafSync.hasAccess(applicationContext)) runCatching { SafSync.writeHelperStatus(applicationContext) }.onFailure { Log.w("OrangePOSSvc", "status heartbeat", it) } }, 0, 10, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({ runCatching { DailyEmailService.sendIfDue(applicationContext) }.onFailure { Log.w("OrangePOSSvc", "daily SMTP report failed", it) } }, 5, 60, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({ if (LocalStore(applicationContext).shouldRunNetworkServer()) runCatching { ensureCloudflareTunnel() }.onFailure { Log.w("OrangePOSSvc", "tunnel check failed", it) } }, 0, 20, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({ runCatching { CloudPendingOrderSync.poll(applicationContext) }
      .onFailure { Log.w("OrangePOSSvc", "25-second cloud pending poll failed", it) } }, 0, 25, TimeUnit.SECONDS)
    scheduler.scheduleWithFixedDelay({
      if (LocalStore(applicationContext).shouldRunNetworkServer()) runCatching { StorefrontPageCache.syncIfDue(applicationContext) }
        .onFailure { Log.w("OrangePOSSvc", "daily storefront cache refresh failed", it) }
    }, 0, 1, TimeUnit.HOURS)
    scheduler.scheduleWithFixedDelay({
      if (LocalStore(applicationContext).shouldRunNetworkServer()) {
        runCatching { ensureHttpServer() }.onFailure { Log.w("OrangePOSSvc", "HTTP health check failed", it) }
        runCatching { ensureCloudflareTunnel() }.onFailure { Log.w("OrangePOSSvc", "Tunnel health check failed", it) }
      } else {
        server?.stop(); server = null; stopCloudflareTunnel()
      }
    }, 5, 60, TimeUnit.SECONDS)
    // The fixed Worker is read once per hour. A POST is made only when its redirect target differs.
    scheduler.scheduleWithFixedDelay({
      if (LocalStore(applicationContext).shouldRunNetworkServer()) {
        runCatching { pollWorkerRedirectStatus() }.onFailure { setReportState("error", "Worker 唯讀檢查失敗", it.javaClass.simpleName) }
      }
    }, 1, 1, TimeUnit.HOURS)
    watchdogScheduler.scheduleAtFixedRate({
      runCatching { selfPingTunnel() }.onFailure { Log.w("OrangePOSSvc", "Tunnel self-ping failed", it) }
    }, 30, 30, TimeUnit.SECONDS)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val localStore = LocalStore(applicationContext)
    if (intent?.action == ACTION_STOP) {
      if (!localStore.shouldRunBackgroundService()) { stopSelf(); return START_NOT_STICKY }
      return START_STICKY
    }
    if (!localStore.shouldRunBackgroundService()) { stopSelf(); return START_NOT_STICKY }
    refreshDeliveryWifiLock()
    if (localStore.shouldRunNetworkServer() && server == null) ensureHttpServer()
    else if (!localStore.shouldRunNetworkServer()) {
      scheduler.execute {
        server?.stop()
        server = null
        stopCloudflareTunnel()
      }
    }
    if (intent?.action == ACTION_REPORT_TUNNEL) {
      runCatching { scheduler.execute { runCatching { reportTunnelStatus() }.onFailure { setReportState("error", "背景上報失敗", it.message ?: "network_error") } } }
    }
    if (intent?.action == ACTION_RECONNECT_TUNNEL) {
      runCatching { scheduler.execute { runCatching { restartCloudflareTunnel() }.onFailure { setReportState("error", "Tunnel 重新連線失敗", it.message ?: "reconnect_error") } } }
    }
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  @Synchronized
  private fun refreshDeliveryWifiLock() {
    val enabled = runCatching {
      val store = LocalStore(applicationContext)
      store.deliveryPlatformEnabled("uber") || store.deliveryPlatformEnabled("foodpanda")
    }.getOrDefault(false)
    if (enabled) {
      if (deliveryWifiLock?.isHeld == true) return
      runCatching { deliveryWifiLock?.takeIf { it.isHeld }?.release() }
      deliveryWifiLock = runCatching {
        val manager = getSystemService(Context.WIFI_SERVICE) as WifiManager
        manager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OrangePOS::DeliveryWifiLock").apply {
          setReferenceCounted(false)
          acquire()
        }
      }.onFailure { Log.w("OrangePOSSvc", "Could not acquire delivery Wi-Fi high-performance lock", it) }.getOrNull()
    } else {
      runCatching { deliveryWifiLock?.takeIf { it.isHeld }?.release() }
        .onFailure { Log.w("OrangePOSSvc", "Could not release delivery Wi-Fi lock", it) }
      deliveryWifiLock = null
    }
  }

  private fun ensureHttpServer() {
    if (!LocalStore(applicationContext).shouldRunNetworkServer()) { server?.stop(); server = null; return }
    val current = server
    if (current?.isRunning() == true) return
    current?.stop()
    val replacement = LocalHttpServer(applicationContext)
    server = replacement
    replacement.start()
  }

  override fun onDestroy() {
    server?.stop(); server = null
    stopCloudflareTunnel()
    OrangePOSServerService.stopVoicePlayback()
    scheduler.shutdownNow()
    watchdogScheduler.shutdownNow()
    runCatching { deliveryWifiLock?.takeIf { it.isHeld }?.release() }
      .onFailure { Log.w("OrangePOSSvc", "Could not release delivery Wi-Fi lock", it) }
    deliveryWifiLock = null
    runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
      .onFailure { Log.w("OrangePOSSvc", "Could not release service wake lock", it) }
    wakeLock = null
    super.onDestroy()
  }

  private fun ensureCloudflareTunnel() = synchronized(tunnelLock) { ensureCloudflareTunnelLocked() }

  private fun configuredFixedTunnelUrl(config: JSONObject): String {
    val storeId = config.optString("storeId").trim()
    if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return ""
    val custom = normalizeTunnelUrl(config.optString("publicUrl"))
    return custom.takeIf { value ->
      value.startsWith("https://") && runCatching {
        val host = URI(value).host?.lowercase() ?: return@runCatching false
        host != "trycloudflare.com" && !host.endsWith(".trycloudflare.com")
      }.getOrDefault(false)
    } ?: "https://tunnel-$storeId.orangepos-tw.com"
  }

  private fun ensureCloudflareTunnelLocked() {
    val store = LocalStore(applicationContext)
    if (!store.shouldRunNetworkServer()) { stopCloudflareTunnelLocked(); return }
    if (tunnelProcess?.isAlive == true) return
    val config = store.engineerConfig()
    val token = config.optString("cloudflareTunnelToken", config.optString("cloudflareToken")).trim()
    val fixedTunnel = token.isNotBlank()
    val fixedUrl = if (fixedTunnel) configuredFixedTunnelUrl(config) else ""
    if (fixedTunnel && fixedUrl.isBlank()) {
      latestTunnelUrl = ""
      setReportState("error", "固定 Tunnel 網址或分店代號格式無效", "invalid_fixed_tunnel_url")
      return
    }
    if (tunnelProcess == null) latestTunnelUrl = fixedUrl
    val previous = tunnelProcess
    if (previous != null) {
      val exitCode = runCatching { previous.exitValue() }.getOrNull()
      if (exitCode != null) appendTunnelOutput("cloudflared 已結束，exit code=$exitCode")
      tunnelProcess = null
      latestTunnelUrl = fixedUrl
    }

    val executable = File(applicationInfo.nativeLibraryDir, "libcloudflared.so")
    if (!executable.isFile) {
      setReportState("error", "nativeLibraryDir 找不到 APK 內建 cloudflared", "cloudflared_missing")
      appendTunnelOutput("找不到執行檔：${executable.absolutePath}")
      Log.e("OrangePOSSvc", "Bundled cloudflared is missing from nativeLibraryDir")
      return
    }
    if (!executable.canExecute()) {
      setReportState("error", "cloudflared 沒有原生可執行權限", "cloudflared_not_executable")
      appendTunnelOutput("執行權限檢查失敗：nativeLibraryDir/libcloudflared.so")
      return
    }

    try {
      latestTunnelUrl = fixedUrl
      setReportState("waiting_url", if (fixedTunnel) "具名固定 Tunnel 啟動中：$fixedUrl" else "Quick Tunnel 啟動中，等待 trycloudflare.com 網址", "starting")
      val resolverConfig = File(filesDir, "resolv.conf")
      runCatching {
        resolverConfig.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        appendTunnelOutput("已建立 App 私有 DNS 設定檔：filesDir/resolv.conf")
      }.onFailure { error ->
        appendTunnelOutput("寫入 App 私有 resolv.conf 失敗：${error.javaClass.simpleName}")
      }
      val tokenFile = File(filesDir, "cloudflared-tunnel-token")
      val command = mutableListOf(executable.absolutePath, "tunnel")
      if (fixedTunnel) {
        tokenFile.writeText(token, Charsets.UTF_8)
        tokenFile.setReadable(false, false); tokenFile.setWritable(false, false)
        tokenFile.setReadable(true, true); tokenFile.setWritable(true, true)
        command += listOf("--no-autoupdate", "--protocol", "http2", "--edge-ip-version", "4", "run", "--token-file", tokenFile.absolutePath)
      } else {
        tokenFile.delete()
        command += listOf("--url", "http://127.0.0.1:8080", "--no-autoupdate", "--protocol", "http2", "--edge-ip-version", "4")
      }
      val builder = ProcessBuilder(command).redirectErrorStream(true)
      // The Android cgo resolver talks to netd and uses the active Wi-Fi/cellular DNS.
      // The bundled Android build has cgo enabled; forcing Go's pure resolver would
      // fall back to localhost:53 when Android has no /etc/resolv.conf.
      builder.environment()["GODEBUG"] = "netdns=cgo"
      val process = builder.start()
      tunnelProcess = process
      val sawApiTrycloudflare = AtomicBoolean(false)
      Thread({
        runCatching {
          process.inputStream.bufferedReader().use { stream ->
            while (true) {
              val line = stream.readLine() ?: break
              if (tunnelProcess !== process) continue
              appendTunnelOutput(line)
              if (fixedTunnel) continue
              val matches = Regex("https://([a-z0-9-]+)\\.trycloudflare\\.com", RegexOption.IGNORE_CASE).findAll(line)
              val candidates = matches.toList()
              if (candidates.any { it.groupValues[1].equals("api", ignoreCase = true) }) {
                sawApiTrycloudflare.set(true)
              }
              val detected = candidates.firstOrNull { !it.groupValues[1].equals("api", ignoreCase = true) }
                ?.value?.trimEnd('.', ',', ';', ')') ?: continue
              val url = normalizeTunnelUrl(detected)
              if (url.isNotBlank() && url != latestTunnelUrl) {
                latestTunnelUrl = url
                tunnelPingFailures.set(0)
                watchdogRestartInProgress.set(false)
                tunnelReportStatus = "pending"
                tunnelReportMessage = "已取得 Quick Tunnel 網址，正在同步總部 Worker"
                runCatching { scheduler.execute { runCatching { reportTunnelStatus() }.onFailure { setReportState("error", "網址變更後上報失敗", it.message ?: "network_error") } } }
              }
            }
          }
        }.onFailure { error ->
          if (tunnelProcess === process) {
            appendTunnelOutput("讀取 cloudflared 輸出失敗：${error.javaClass.simpleName}")
            setReportState("error", "讀取 Tunnel 輸出失敗", error.javaClass.simpleName)
          }
        }
        if (tunnelProcess === process) {
          val exitCode = runCatching { process.exitValue() }.getOrNull()
          if (exitCode != null) {
            appendTunnelOutput("cloudflared 已結束，exit code=$exitCode")
            if (latestTunnelUrl.isBlank() || exitCode != 0) {
              setReportState("error", "cloudflared 結束，未維持 Tunnel 連線（exit $exitCode）", "process_exit")
            }
          }
        }
      }, "OrangePOS-cloudflared-output").apply { isDaemon = true; start() }
      scheduler.schedule({
        if (!fixedTunnel && tunnelProcess === process && latestTunnelUrl.isBlank() && sawApiTrycloudflare.get()) {
          setReportState("error", "啟動 15 秒內只出現 api.trycloudflare.com，未取得本機專屬 Quick Tunnel 網址", "api_domain_only")
        }
      }, 15, TimeUnit.SECONDS)
      runCatching { scheduler.execute { runCatching { reportTunnelStatus() }.onFailure { setReportState("error", "Tunnel 啟動後上報失敗", it.message ?: "network_error") } } }
      Log.i("OrangePOSSvc", if (fixedTunnel) "Cloudflare named fixed Tunnel process started for $fixedUrl; token is read from app-private storage" else "Cloudflare Quick Tunnel process started with Android system DNS resolver; app DNS file=${resolverConfig.absolutePath}")
    } catch (e: Exception) {
      tunnelProcess = null
      appendTunnelOutput("無法執行 cloudflared：${e.javaClass.simpleName}${e.message?.take(160)?.let { " · $it" } ?: ""}")
      setReportState("error", "無法啟動 Cloudflare Tunnel", e.message ?: e.javaClass.simpleName)
      Log.e("OrangePOSSvc", "Could not start bundled cloudflared: ${e.javaClass.simpleName}")
    }
  }

  private fun restartCloudflareTunnel() {
    synchronized(tunnelLock) {
      tunnelPingFailures.set(0)
      stopCloudflareTunnelLocked()
      latestTunnelUrl = ""
      clearTunnelOutput()
      setReportState("waiting_url", "正在重新連線 Cloudflare Tunnel…", "reconnecting")
      ensureCloudflareTunnelLocked()
    }
  }

  private fun appendTunnelOutput(rawLine: String) {
    val token = runCatching {
      val config = LocalStore(applicationContext).engineerConfig()
      config.optString("cloudflareTunnelToken", config.optString("cloudflareToken")).trim()
    }.getOrDefault("")
    var safeLine = rawLine
      .replace(Regex("""(?i)(token|secret)=\S+""")) { match -> "${match.groupValues[1]}=[redacted]" }
      .take(480)
    if (token.isNotBlank()) safeLine = safeLine.replace(token, "[redacted]")
    synchronized(tunnelOutputLock) {
      tunnelOutputLines.addLast(safeLine)
      while (tunnelOutputLines.size > 3) tunnelOutputLines.removeFirst()
      tunnelLogTail = tunnelOutputLines.joinToString("\n")
    }
  }

  private fun clearTunnelOutput() = synchronized(tunnelOutputLock) {
    tunnelOutputLines.clear()
    tunnelLogTail = ""
  }

  private fun selfPingTunnel() {
    if (watchdogRestartInProgress.get()) return
    val tunnelUrl = latestTunnelUrl.trim().trimEnd('/')
    if (tunnelUrl.isBlank() || tunnelProcess?.isAlive != true) return

    var failure: String? = null
    var connection: HttpURLConnection? = null
    try {
      connection = (URL("$tunnelUrl/api/ping").openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 5000
        readTimeout = 5000
        useCaches = false
        setRequestProperty("Cache-Control", "no-store, no-cache")
        setRequestProperty("Accept", "application/json")
      }
      val status = connection.responseCode
      if (status !in 200..299) throw java.io.IOException("HTTP_$status")
      connection.inputStream.use { input -> while (input.read() != -1) Unit }
    } catch (error: Exception) {
      failure = "${error.javaClass.simpleName}${error.message?.take(80)?.let { ": $it" } ?: ""}"
    } finally {
      connection?.disconnect()
    }

    if (failure == null) {
      tunnelPingFailures.set(0)
      return
    }
    val failures = tunnelPingFailures.incrementAndGet()
    appendTunnelOutput("Tunnel 自我連通探測失敗 $failures/2：$failure")
    Log.w("OrangePOSSvc", "Tunnel self-ping failed $failures/2: $failure")
    if (failures >= 2 && watchdogRestartInProgress.compareAndSet(false, true)) {
      try {
        setReportState("waiting_url", "Tunnel 連續兩次自我探測失敗，正在快速重新連線", "self_ping_failed")
        restartCloudflareTunnel()
      } catch (error: Exception) {
        appendTunnelOutput("看門狗重啟 Tunnel 失敗：${error.javaClass.simpleName}")
        setReportState("error", "看門狗重啟 Tunnel 失敗", error.javaClass.simpleName)
      } finally {
        watchdogRestartInProgress.set(false)
      }
    }
  }

  private fun pollWorkerRedirectStatus() {
    val config = LocalStore(applicationContext).engineerConfig()
    val workerBase = normalizeBaseUrl(config.optString("redirectServerUrl").ifBlank { DEFAULT_WORKER_URL })
    val storeId = config.optString("storeId").trim().take(80)
    val localTunnelUrl = normalizeTunnelUrl(latestTunnelUrl)
    if (workerBase.isBlank()) { setReportState("error", "固定 Worker 網址格式無效，略過唯讀檢查", "invalid_worker_url"); return }
    if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { setReportState("error", "分店代號格式無效，略過唯讀檢查", "invalid_store_id"); return }
    if (localTunnelUrl.isBlank()) { setReportState("waiting_url", "尚未取得本機 Tunnel 網址，略過唯讀檢查", "tunnel_url_unavailable"); return }

    var connection: HttpURLConnection? = null
    var changedTarget = false
    try {
      val endpoint = URL("${workerBase.trimEnd('/')}/$storeId/hq-orangepos")
      connection = (endpoint.openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        instanceFollowRedirects = false
        connectTimeout = 10000
        readTimeout = 10000
        useCaches = false
        setRequestProperty("Cache-Control", "no-store, no-cache")
        setRequestProperty("Accept", "text/html")
      }
      val status = connection.responseCode
      val location = connection.getHeaderField("Location")
      if (status !in 300..399 || location.isNullOrBlank()) {
        setReportState("error", "Worker 唯讀檢查未回傳 Tunnel 轉址（HTTP $status）", "HTTP_$status")
        return
      }
      val absoluteLocation = runCatching { URL(endpoint, location).toString() }.getOrDefault(location)
      val workerTunnelUrl = normalizeTunnelUrl(absoluteLocation)
      if (workerTunnelUrl.isBlank()) {
        setReportState("error", "Worker 唯讀檢查回傳的轉址格式無效", "invalid_redirect")
        return
      }
      changedTarget = workerTunnelUrl != localTunnelUrl
      if (!changedTarget) setReportState("success", "每小時唯讀檢查完成；Worker 轉址未變更，未寫入", "redirect_unchanged")
    } catch (error: Exception) {
      setReportState("error", "固定 Worker 唯讀檢查連線失敗", error.javaClass.simpleName)
    } finally {
      connection?.disconnect()
    }
    if (changedTarget) {
      setReportState("pending", "偵測到 Tunnel 網址變更，正在同步一次", "redirect_changed")
      reportTunnelStatus(forceWrite = true)
    }
  }

  private fun reportTunnelStatus(forceWrite: Boolean = false) {
    val store = LocalStore(applicationContext)
    val config = store.engineerConfig()
    val workerBase = normalizeBaseUrl(config.optString("redirectServerUrl").ifBlank { DEFAULT_WORKER_URL })
    val storeId = config.optString("storeId").trim().take(80)
    val tunnelUrl = latestTunnelUrl
    if (workerBase.isBlank()) { setReportState("error", "固定 Worker 網址格式無效", "invalid_worker_url"); return }
    if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { setReportState("error", "分店代號格式無效", "invalid_store_id"); return }
    if (tunnelUrl.isBlank()) {
      setReportState("waiting_url", "尚未從 Quick Tunnel 輸出取得 trycloudflare.com 網址", "tunnel_url_unavailable")
      return
    }
    if (!tunnelReportInProgress.compareAndSet(false, true)) return

    var connection: HttpURLConnection? = null
    try {
      val registrationFingerprint = "$workerBase|$storeId|$tunnelUrl"
      val reportPrefs = getSharedPreferences("orangepos_worker_tunnel_report", Context.MODE_PRIVATE)
      if (!forceWrite && reportPrefs.getString("registered_fingerprint", "") == registrationFingerprint) {
        setReportState("success", "Tunnel 網址未變更，已略過重複寫入", "unchanged")
        return
      }
      val endpoint = URL("${workerBase.trimEnd('/')}/api/update-tunnel")
      connection = (endpoint.openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 10000
        readTimeout = 10000
        doOutput = true
        setRequestProperty("Content-Type", "application/json; charset=utf-8")
        setRequestProperty("Accept", "application/json")
        setRequestProperty("Cache-Control", "no-store")
      }
      val payload = JSONObject()
        .put("secret", listOf(56, 56, 57, 57, 54, 54, 56, 56).joinToString("") { it.toChar().toString() })
        .put("storeId", storeId)
        .put("tunnelUrl", tunnelUrl)
      connection.outputStream.use { output -> output.write(payload.toString().toByteArray(Charsets.UTF_8)) }
      val status = connection.responseCode
      if (status in 200..299) {
        val responseBody = connection.inputStream?.use { input ->
          val buffer = ByteArray(4096)
          val body = StringBuilder()
          var totalBytes = 0
          while (totalBytes < 64 * 1024) {
            val read = input.read(buffer, 0, minOf(buffer.size, 64 * 1024 - totalBytes))
            if (read <= 0) break
            body.append(String(buffer, 0, read, Charsets.UTF_8))
            totalBytes += read
          }
          body.toString()
        }.orEmpty()
        if (responseBody.isNotBlank()) {
          runCatching {
            val enabledModules = JSONObject(responseBody).optJSONObject("enabledModules") ?: return@runCatching
            val updatedConfig = store.engineerConfig()
            var hasBooleanModuleValue = false
            listOf(
              "staffOrder" to "staffOrderModuleEnabled",
              "quickInvoice" to "quickInvoiceModuleEnabled",
              "eInvoice" to "eInvoiceModuleEnabled",
            ).forEach { (remoteKey, localKey) ->
              val remoteValue = enabledModules.opt(remoteKey)
              if (remoteValue is Boolean) {
                updatedConfig.put(localKey, remoteValue)
                hasBooleanModuleValue = true
              }
            }
            if (hasBooleanModuleValue) store.saveEngineerConfig(updatedConfig)
          }.onFailure { error ->
            Log.w("OrangePOSServer", "Tunnel heartbeat module authorization sync failed", error)
          }
        }
        latestTunnelUrl = tunnelUrl
        reportPrefs.edit().putString("registered_fingerprint", registrationFingerprint).apply()
        setReportState("success", "已成功取得通道並上報總部：$tunnelUrl", "HTTP_$status")
      } else {
        connection.errorStream?.use { input -> while (input.read() != -1) Unit }
        setReportState("error", "固定 Worker 回應 HTTP $status", "HTTP_$status")
      }
    } catch (e: Exception) {
      setReportState("error", "固定 Worker 上報連線失敗", e.javaClass.simpleName)
    } finally {
      connection?.disconnect()
      tunnelReportInProgress.set(false)
    }
  }

  private fun setReportState(status: String, message: String, detail: String) {
    tunnelReportStatus = status
    tunnelReportMessage = message
    tunnelReportAt = Instant.now().toString()
    // Detail is restricted to a short error category/status and never includes request payloads.
    if (detail.isBlank()) tunnelReportMessage = message
  }

  private fun normalizeBaseUrl(value: String): String {
    val raw = value.trim().ifBlank { DEFAULT_WORKER_URL }
    return runCatching {
      val uri = URI(if (raw.contains("://")) raw else "https://$raw")
      val scheme = uri.scheme?.lowercase() ?: return ""
      val host = uri.host ?: return ""
      if (scheme !in setOf("http", "https") || uri.userInfo != null || uri.query != null || uri.fragment != null) return ""
      val path = uri.path.orEmpty().trimEnd('/')
      "$scheme://$host${if (uri.port >= 0) ":${uri.port}" else ""}$path"
    }.getOrDefault("")
  }

  private fun normalizeTunnelUrl(value: String): String {
    val raw = value.trim().ifBlank { return "" }
    return runCatching {
      val uri = URI(if (raw.contains("://")) raw else "https://$raw")
      val scheme = uri.scheme?.lowercase() ?: return ""
      val host = uri.host ?: return ""
      if (scheme !in setOf("http", "https") || uri.userInfo != null) return ""
      "$scheme://$host${if (uri.port >= 0) ":${uri.port}" else ""}"
    }.getOrDefault("")
  }

  private fun stopCloudflareTunnel() = synchronized(tunnelLock) { stopCloudflareTunnelLocked() }

  private fun stopCloudflareTunnelLocked() {
    val process = tunnelProcess
    tunnelProcess = null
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
  private fun notificationActionIntent(action: String, requestCode: Int): PendingIntent {
    val launch = packageManager.getLaunchIntentForPackage(packageName)
      ?: throw IllegalStateException("小助手主畫面啟動入口不存在")
    launch.action = Intent.ACTION_VIEW
    launch.data = android.net.Uri.parse("orangepos:///?notificationAction=$action&nonce=${System.currentTimeMillis()}")
    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    return PendingIntent.getActivity(this, requestCode, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  }

  private fun notificationQuickActionIntent(action: String, requestCode: Int): PendingIntent {
    val intent = Intent(this, QuickActionProxyActivity::class.java)
      .setAction(action)
      .putExtra(QuickActionProxyActivity.EXTRA_ACTION, action)
    return PendingIntent.getActivity(this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  }

  private fun notification(): Notification {
    val pending = notificationActionIntent("open", 8081)
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
    return builder.setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_sync)
      .setContentTitle("🟢 橘點小助手運作中（下拉點擊快捷操作）")
      .setContentText("展開通知即可測試外送單、補印最後一單或打開小助手")
      .setStyle(Notification.BigTextStyle().bigText("快捷操作：測試外送單｜補印最後一單｜打開小助手"))
      .addAction(android.app.Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_revert), "補印最後一單", notificationQuickActionIntent(NotificationReprintReceiver.ACTION_REPRINT_LAST, 8082)).build())
      .addAction(android.app.Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_info_details), "測試外送單", notificationQuickActionIntent(NotificationReprintReceiver.ACTION_TEST_DELIVERY, 8083)).build())
      .addAction(android.app.Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_view), "打開小助手", pending).build())
      .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PUBLIC).build()
  }
}

class OrangePOSBootReceiver : android.content.BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    if (intent?.action == Intent.ACTION_BOOT_COMPLETED || intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
      val store = LocalStore(context.applicationContext)
      val config = store.engineerConfig()
      if (!config.optBoolean("activated", false)) return
      val runNetwork = store.shouldRunNetworkServer()
      if (!store.shouldRunBackgroundService()) return
      val networkReady = !runNetwork || when {
        !store.dualModeEnabled() -> true
        else -> runCatching { SafSync.test(context) }.getOrNull()?.let { access ->
          access.optBoolean("ok") && access.optBoolean("canRead") && access.optBoolean("canWrite")
        } == true
      }
      if (networkReady) OrangePOSServerService.start(context.applicationContext)
    }
  }
}
