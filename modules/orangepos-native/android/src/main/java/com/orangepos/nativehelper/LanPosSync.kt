package com.orangepos.nativehelper

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CompletionService
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** LAN sync client for the independent POS host contract. It never writes imported menus back. */
internal object LanPosSync {
  private const val TAG = "OrangePOSLanSync"
  private const val PREFS = "orangepos_remote_helper"
  private const val HOST_KEY = "lan_pos_host_ip"
  private const val STATUS_KEY = "lan_pos_status"
  private const val LAST_SYNC_KEY = "lan_pos_last_sync_at"
  private const val FAILURES_KEY = "lan_pos_failures"
  private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
  private const val MAX_REQUEST_BYTES = 96 * 1024
  private const val ORDER_API_KEY = "88996688"
  private const val ORDER_PATH = "/api/lan/incoming-order"
  private val scanning = AtomicBoolean(false)
  private val scanExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "OrangePOS-LAN-Host-Scan").apply { isDaemon = true } }
  private val orderIoExecutor = Executors.newFixedThreadPool(6) { task -> Thread(task, "OrangePOS-Order-Dispatch").apply { isDaemon = true } }
  private val orderQueueExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "OrangePOS-Order-Queue").apply { isDaemon = true } }
  private val menuSyncing = AtomicBoolean(false)

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  fun enabled(context: Context): Boolean = LocalStore(context.applicationContext).engineerConfig().optBoolean("lanPosEnabled", false)
  fun hostPort(context: Context): Int = LocalStore(context.applicationContext).engineerConfig().optInt("lanPosHostPort", 8899).coerceIn(1, 65535)
  fun rememberedHost(context: Context): String = prefs(context).getString(HOST_KEY, "")?.takeIf(::isPrivateIpv4).orEmpty()
  fun setHost(context: Context, host: String): Boolean {
    val value = host.trim()
    if (value.isNotEmpty() && !isPrivateIpv4(value)) return false
    prefs(context).edit().putString(HOST_KEY, value).putInt(FAILURES_KEY, 0)
      .putString(STATUS_KEY, if (value.isBlank()) "not_configured" else "saved").apply()
    return true
  }

  fun status(context: Context): Map<String, Any?> {
    val p = prefs(context)
    return mapOf(
      "enabled" to enabled(context),
      "hostIp" to rememberedHost(context),
      "hostPort" to hostPort(context),
      "safAccess" to SafSync.hasAccess(context),
      "wifiOrderEnabled" to LocalStore(context.applicationContext).engineerConfig().optBoolean("dualWifiOrderEnabled", true),
      "status" to (p.getString(STATUS_KEY, "not_configured") ?: "not_configured"),
      "lastSyncAt" to (p.getString(LAST_SYNC_KEY, "") ?: ""),
      "scanning" to scanning.get(),
    )
  }

  fun startScan(context: Context): Boolean {
    if (!scanning.compareAndSet(false, true)) return false
    prefs(context).edit().putString(STATUS_KEY, "searching").apply()
    val app = context.applicationContext
    scanExecutor.execute {
      try {
        val network = currentWifiSubnet(app)
        if (network == null) {
          prefs(app).edit().putString(STATUS_KEY, "wifi_unavailable").apply()
          return@execute
        }
        val ips = network.hosts.filter { it != network.localIp }
        val executor = Executors.newFixedThreadPool(96)
        try {
          val completion: CompletionService<Pair<String, JSONObject?>> = ExecutorCompletionService(executor)
          val port = hostPort(app)
          ips.forEach { ip -> completion.submit(Callable { ip to readMenu(ip, port, 350, 350) }) }
          val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2400)
          var remaining = ips.size
          while (remaining > 0 && System.nanoTime() < deadline) {
            val future = completion.poll(80, TimeUnit.MILLISECONDS) ?: continue
            remaining--
            val result = runCatching { future.get() }.getOrNull() ?: continue
            val (ip, menu) = result
            if (menu != null) {
              if (setHost(app, ip)) {
                val applied = applyMenu(app, menu)
                prefs(app).edit().putString(STATUS_KEY, if (applied) "connected" else "stale_ignored")
                  .putString(LAST_SYNC_KEY, java.time.Instant.now().toString()).apply()
              }
              return@execute
            }
          }
          prefs(app).edit().putString(STATUS_KEY, "not_found").apply()
        } finally {
          executor.shutdownNow()
        }
      } catch (error: Exception) {
        Log.w(TAG, "LAN host scan failed", error)
        prefs(app).edit().putString(STATUS_KEY, "scan_error").apply()
      } finally {
        scanning.set(false)
      }
    }
    return true
  }

  /** A single saved-host probe; two consecutive failures trigger one bounded subnet scan. */
  fun syncMenu(context: Context): Boolean {
    if (!enabled(context) || !LocalStore(context.applicationContext).dualModeEnabled() || !menuSyncing.compareAndSet(false, true)) return false
    val app = context.applicationContext
    try {
      val host = rememberedHost(app)
      if (host.isBlank()) {
        startScan(app)
        return false
      }
      val menu = readMenu(host, hostPort(app), 650, 750)
      if (menu == null) {
        val count = prefs(app).getInt(FAILURES_KEY, 0) + 1
        prefs(app).edit().putInt(FAILURES_KEY, count).putString(STATUS_KEY, "connection_failed").apply()
        if (count >= 2) {
          prefs(app).edit().putInt(FAILURES_KEY, 0).apply()
          startScan(app)
        }
        return false
      }
      val applied = applyMenu(app, menu)
      prefs(app).edit().putInt(FAILURES_KEY, 0).putString(STATUS_KEY, if (applied) "connected" else "stale_ignored")
        .putString(LAST_SYNC_KEY, java.time.Instant.now().toString()).apply()
      return applied
    } catch (error: Exception) {
      Log.w(TAG, "LAN menu refresh failed", error)
      return false
    } finally {
      menuSyncing.set(false)
    }
  }

  fun sendOrder(context: Context, order: JSONObject): Boolean {
    return dispatchIncomingOrder(context, order)
  }

  /** Dispatch only through the independently enabled Wi-Fi HTTP and/or SAF order channels. */
  fun dispatchIncomingOrder(context: Context, order: JSONObject): Boolean {
    val app = context.applicationContext
    if (!LocalStore(app).dualModeEnabled()) return false
    val canonical = SafSync.canonicalOrderPayload(app, order) ?: return false
    if (order.optString("source") == "wifi_local") canonical.put("source", "wifi_local")
    return dispatchCanonicalOrder(app, canonical)
  }

  /** Accessibility events call this variant so bounded LAN timeouts never block the service thread. */
  fun enqueueIncomingOrder(context: Context, order: JSONObject) {
    val app = context.applicationContext
    val copy = runCatching { JSONObject(order.toString()) }.getOrNull() ?: return
    orderQueueExecutor.execute {
      if (!dispatchIncomingOrder(app, copy)) {
        Log.e(TAG, "Queued unified order ${copy.optString("id")} failed on all enabled order channels")
      }
    }
  }

  private fun dispatchCanonicalOrder(context: Context, canonical: JSONObject): Boolean {
    val app = context.applicationContext
    val config = LocalStore(app).engineerConfig()
    val safEnabled = config.optBoolean("dualSafOrderEnabled", true)
    val wifiEnabled = config.optBoolean("dualWifiOrderEnabled", true)
    if (!safEnabled && !wifiEnabled) {
      Log.i(TAG, "Unified order ${canonical.optString("id")} dispatch skipped: both order channels are disabled")
      return false
    }
    val targets = if (wifiEnabled) linkedSetOf("127.0.0.1").apply {
      rememberedHost(app).takeIf { it.isNotBlank() }?.let(::add)
    } else linkedSetOf()
    val completion: CompletionService<Pair<String, Boolean>> = ExecutorCompletionService(orderIoExecutor)
    var remaining = 0
    if (safEnabled) {
      remaining++
      completion.submit(Callable { "SAF" to SafSync.writeIncomingOrder(app, canonical) })
    }
    targets.forEach { host ->
      remaining++
      completion.submit(Callable {
        host to postJson(app, host, ORDER_PATH, canonical, includeOrderAuth = true, allowLoopback = host == "127.0.0.1", connectMs = 600, readMs = 1000)
      })
    }
    var folderWritten = false
    var httpAccepted = false
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2200)
    while (remaining > 0) {
      val waitNanos = deadline - System.nanoTime()
      if (waitNanos <= 0) break
      val completed = completion.poll(waitNanos, TimeUnit.NANOSECONDS) ?: break
      remaining--
      val (channel, ok) = runCatching { completed.get() }.getOrElse { channelFailure ->
        Log.w(TAG, "Unified order dispatch worker failed", channelFailure)
        "unknown" to false
      }
      if (channel == "SAF") folderWritten = ok else httpAccepted = httpAccepted || ok
    }
    if (httpAccepted) {
      prefs(app).edit().putString(STATUS_KEY, "connected").putString(LAST_SYNC_KEY, java.time.Instant.now().toString()).apply()
    }
    if (!httpAccepted && rememberedHost(app).isBlank()) startScan(app)
    Log.i(TAG, "Unified order ${canonical.optString("id")} dispatch: HTTP=$httpAccepted, SAF=$folderWritten, pending=$remaining")
    return httpAccepted || folderWritten
  }

  fun sendMenu(context: Context, menu: JSONObject): Boolean {
    if (!enabled(context)) return false
    val host = rememberedHost(context)
    if (host.isBlank()) { startScan(context); return false }
    val canonical = SafSync.canonicalMenu(menu, "hq", LocalStore(context).menu()) ?: return false
    if (canonical.toString().toByteArray(StandardCharsets.UTF_8).size > MAX_REQUEST_BYTES) return false
    val accepted = postJson(context.applicationContext, host, "/api/lan/incoming-menu", canonical, includeOrderAuth = true)
    if (accepted) LocalStore(context.applicationContext).recordMenuSyncState(
      "pending_host_confirmation", "LAN", syncedAtMs = System.currentTimeMillis(),
    )
    return accepted
  }

  private fun applyMenu(context: Context, source: JSONObject): Boolean {
    val canonical = SafSync.canonicalMenu(source, "pos", LocalStore(context).menu()) ?: return false
    // Import is deliberately one-way; saving the canonical menu does not create an HQ event.
    val now = System.currentTimeMillis()
    val store = LocalStore(context)
    val saved = store.saveMenuVersioned(canonical, "pos_lan", if (canonical.optLong("updatedAt") < store.menuUpdatedAt()) "stale_ignored" else "synced", "LAN", syncedAtMs = now)
    if (!saved) {
      store.recordMenuSyncState("stale_ignored", "LAN", "較舊 LAN 菜單版本已略過。")
    }
    return saved
  }

  private fun readMenu(host: String, port: Int, connectMs: Int, readMs: Int): JSONObject? {
    if (!isPrivateIpv4(host)) return null
    val connection = (URL("http://$host:$port/api/lan/menu-sync").openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      connectTimeout = connectMs
      readTimeout = readMs
      useCaches = false
      setRequestProperty("Accept", "application/json")
      setRequestProperty("Cache-Control", "no-store")
    }
    return try {
      if (connection.responseCode !in 200..299) return null
      val bytes = connection.inputStream.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          total += count
          if (total > MAX_RESPONSE_BYTES) return null
          out.write(buffer, 0, count)
        }
        out.toByteArray()
      }
      val result = JSONObject(String(bytes, StandardCharsets.UTF_8))
      SafSync.canonicalMenu(result, "pos", null)?.let { result }
    } catch (_: Exception) { null }
    finally { connection.disconnect() }
  }

  private fun postJson(
    context: Context,
    host: String,
    path: String,
    body: JSONObject,
    port: Int = hostPort(context),
    includeOrderAuth: Boolean = false,
    allowLoopback: Boolean = false,
    connectMs: Int = 1200,
    readMs: Int = 1800,
  ): Boolean {
    if (!isPrivateIpv4(host) && !(allowLoopback && host == "127.0.0.1")) return false
    val connection = (URL("http://$host:$port$path").openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      connectTimeout = connectMs
      readTimeout = readMs
      doOutput = true
      useCaches = false
      setRequestProperty("Content-Type", "application/json; charset=utf-8")
      setRequestProperty("Accept", "application/json")
      if (includeOrderAuth) {
        setRequestProperty("x-api-key", ORDER_API_KEY)
        setRequestProperty("Authorization", "Bearer $ORDER_API_KEY")
      }
    }
    return try {
      val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
      if (bytes.size > MAX_REQUEST_BYTES) return false
      connection.outputStream.use { it.write(bytes) }
      val ok = connection.responseCode in 200..299
      if (ok) prefs(context).edit().putInt(FAILURES_KEY, 0).apply() else notePostFailure(context)
      ok
    } catch (error: Exception) {
      Log.w(TAG, "LAN POST $path failed", error)
      notePostFailure(context)
      false
    } finally { connection.disconnect() }
  }

  private fun notePostFailure(context: Context) {
    val p = prefs(context)
    val failures = p.getInt(FAILURES_KEY, 0) + 1
    p.edit().putInt(FAILURES_KEY, if (failures >= 2) 0 else failures).putString(STATUS_KEY, "connection_failed").apply()
    if (failures >= 2) startScan(context)
  }

  private data class WifiSubnet(val localIp: String, val hosts: List<String>)
  @Suppress("DEPRECATION")
  private fun currentWifiSubnet(context: Context): WifiSubnet? {
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
    val dhcp = wifi.dhcpInfo ?: return null
    val ip = dhcp.ipAddress
    val mask = dhcp.netmask
    if (ip == 0 || mask == 0) return null
    val local = ipv4(ip)
    val octets = local.split('.').map { it.toInt() }
    val hosts = (1..254).map { "${octets[0]}.${octets[1]}.${octets[2]}.$it" }.filter { it != local && isPrivateIpv4(it) }
    return WifiSubnet(local, hosts)
  }

  private fun ipv4(rawLittleEndian: Int): String = listOf(rawLittleEndian and 0xff, rawLittleEndian ushr 8 and 0xff, rawLittleEndian ushr 16 and 0xff, rawLittleEndian ushr 24 and 0xff).joinToString(".")

  private fun isPrivateIpv4(value: String): Boolean {
    val bytes = value.split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull() ?: return false } ?: return false
    if (bytes.any { it !in 0..255 }) return false
    return bytes[0] == 10 || (bytes[0] == 172 && bytes[1] in 16..31) || (bytes[0] == 192 && bytes[1] == 168)
  }
}
