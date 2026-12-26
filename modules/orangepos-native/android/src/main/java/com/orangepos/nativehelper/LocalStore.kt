package com.orangepos.nativehelper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.Locale

/** All operational state is kept in app-private SharedPreferences; there is no remote database. */
internal class LocalStore(private val context: Context) {
  companion object {
    private val processLock = Any()
    private const val MAX_DELIVERY_NOTE_CHARS = 20_000
    private const val DEFAULT_REDIRECT_SERVER_URL = "https://orangepos.orangepos-tw.workers.dev"
  }
  private val weekKeys = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
  private val prefs = context.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
  private val lock = processLock
  init {
    synchronized(lock) {
      prefs.edit().remove("reprint_bubble_enabled").remove("reprint_bubble_permission_pending").apply()
    }
  }
  private fun obj(key: String, fallback: JSONObject = JSONObject()): JSONObject = try { JSONObject(prefs.getString(key, fallback.toString()) ?: fallback.toString()) } catch (_: Exception) { JSONObject(fallback.toString()) }
  private fun arr(key: String): JSONArray = try { JSONArray(prefs.getString(key, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
  private fun putObj(key: String, value: JSONObject) { prefs.edit().putString(key, value.toString()).apply() }
  private fun putArr(key: String, value: JSONArray) { prefs.edit().putString(key, value.toString()).apply() }
  private fun normalizedRedirectServerUrl(value: String?): String {
    val raw = value?.trim().orEmpty()
    if (raw.isBlank()) return DEFAULT_REDIRECT_SERVER_URL
    val legacyHost = listOf("orangepos", "m0931640881", "workers", "dev").joinToString(".")
    val host = runCatching { java.net.URI(raw).host }.getOrNull()
    return if (host.equals(legacyHost, ignoreCase = true)) DEFAULT_REDIRECT_SERVER_URL else raw
  }
  private fun cleanText(value: String?, limit: Int = 50): String = (value ?: "")
    .replace(Regex("[\\u0000-\\u001f\\u007f]"), " ").replace(Regex("\\s+"), " ").trim().take(limit.coerceIn(0, 50))

  fun consumeOrderIpRateLimit(clientIp: String): JSONObject = synchronized(lock) {
    val now = System.currentTimeMillis()
    val identity = clientIp.trim().take(128).ifBlank { "ip-unavailable" }
    val key = identityHash("order-rate", identity)
    val all = obj("order_ip_rate_windows")
    val previous = all.optJSONArray(key) ?: JSONArray()
    val retained = JSONArray()
    for (index in 0 until previous.length()) {
      val timestamp = previous.optLong(index, 0L)
      if (timestamp > now - 60_000L && timestamp <= now) retained.put(timestamp)
    }
    if (retained.length() >= 3) {
      val retryAfter = maxOf(1L, (retained.optLong(0) + 60_000L - now + 999L) / 1000L).toInt()
      all.put(key, retained)
      putObj("order_ip_rate_windows", all)
      return@synchronized JSONObject().put("ok", false).put("retryAfterSeconds", retryAfter).put("limit", 3)
    }
    retained.put(now)
    all.put(key, retained)
    val keys = all.keys().asSequence().toList()
    keys.forEach { storedKey ->
      val times = all.optJSONArray(storedKey) ?: JSONArray()
      val fresh = JSONArray()
      for (index in 0 until times.length()) {
        val timestamp = times.optLong(index, 0L)
        if (timestamp > now - 60_000L && timestamp <= now) fresh.put(timestamp)
      }
      if (fresh.length() == 0) all.remove(storedKey) else all.put(storedKey, fresh)
    }
    putObj("order_ip_rate_windows", all)
    JSONObject().put("ok", true).put("remaining", 3 - retained.length()).put("limit", 3)
  }

  fun consumeWifiLocalIpRateLimit(clientIp: String): JSONObject = synchronized(lock) {
    val now = System.currentTimeMillis()
    val identity = clientIp.trim().take(128).ifBlank { "ip-unavailable" }
    val key = identityHash("wifi-local-order-rate", identity)
    val all = obj("wifi_local_order_ip_rate_windows")
    val previous = all.optJSONArray(key) ?: JSONArray()
    val retained = JSONArray()
    for (index in 0 until previous.length()) {
      val timestamp = previous.optLong(index, 0L)
      if (timestamp > now - 60_000L && timestamp <= now) retained.put(timestamp)
    }
    val limit = 20
    if (retained.length() >= limit) {
      val retryAfter = maxOf(1L, (retained.optLong(0) + 60_000L - now + 999L) / 1000L).toInt()
      all.put(key, retained)
      putObj("wifi_local_order_ip_rate_windows", all)
      return@synchronized JSONObject().put("ok", false).put("retryAfterSeconds", retryAfter).put("limit", limit)
    }
    retained.put(now)
    all.put(key, retained)
    putObj("wifi_local_order_ip_rate_windows", all)
    JSONObject().put("ok", true).put("remaining", limit - retained.length()).put("limit", limit)
  }

  fun settings(): JSONObject = synchronized(lock) {
    val source = obj("settings", JSONObject().put("storeName", "橘點 OrangePOS").put("acceptingOrders", true)
      .put("maxOrderAmount", 1500).put("maxOrderUnits", 15).put("maxOrderTotal", 1500).put("maxOrdersPerPhone", 15)
      .put("hqEnabled", true).put("temporaryClosed", false).put("weeklyOpenDays", JSONArray(weekKeys))
      .put("businessHours", JSONObject().put("open", "09:00").put("close", "21:00"))
      .put("blacklist", JSONArray()).put("timezone", "Asia/Taipei"))
    if (!source.has("storeName")) source.put("storeName", "橘點 OrangePOS")
    if (!source.has("acceptingOrders")) source.put("acceptingOrders", true)
    if (!source.has("maxOrderAmount")) source.put("maxOrderAmount", source.optInt("maxOrderTotal", 1500))
    if (!source.has("maxOrderUnits")) source.put("maxOrderUnits", source.optInt("maxOrdersPerPhone", 15))
    // Keep the first implementation's cap names compatible with the current web settings page.
    source.put("maxOrderTotal", source.optInt("maxOrderAmount", 1500))
    source.put("maxOrdersPerPhone", source.optInt("maxOrderUnits", 15))
    if (!source.has("hqEnabled")) source.put("hqEnabled", true)
    if (!source.has("temporaryClosed")) source.put("temporaryClosed", false)
    if (!source.has("weeklyOpenDays")) source.put("weeklyOpenDays", JSONArray(weekKeys))
    if (!source.has("businessHours")) source.put("businessHours", JSONObject().put("open", "09:00").put("close", "21:00"))
    if (!source.has("blacklist")) source.put("blacklist", JSONArray())
    source
  }

  fun menu(): JSONObject = synchronized(lock) {
    val config = settings()
    val saved = obj("menu", JSONObject().put("categories", JSONArray()))
    saved.put("storeName", config.optString("storeName", "橘點 OrangePOS"))
      .put("businessHours", config.optJSONObject("businessHours") ?: JSONObject())
      .put("maxOrderAmount", config.optInt("maxOrderAmount", 1500))
      .put("maxOrderUnits", config.optInt("maxOrderUnits", 15))
      .put("hqEnabled", config.optBoolean("hqEnabled", true))
      .put("acceptingOrders", scanEnabled(config))
    saved
  }
  fun saveMenu(menu: JSONObject) = synchronized(lock) { putObj("menu", menu) }
  fun printTemplates(): JSONObject = synchronized(lock) { obj("hq_print_templates") }
  fun savePrintTemplates(templates: JSONObject): Boolean = synchronized(lock) {
    prefs.edit().putString("hq_print_templates", templates.toString()).commit()
  }
  fun allocateDailyCallNumber(orderId: String): JSONObject = synchronized(lock) {
    val today = LocalDate.now(ZoneId.of("Asia/Taipei")).toString()
    val saved = obj("daily_call_number_state")
    val sameDay = saved.optString("date") == today
    val assigned = if (sameDay) saved.optJSONObject("assigned") ?: JSONObject() else JSONObject()
    val normalizedOrderId = orderId.trim().take(200)
    val existing = assigned.optString(normalizedOrderId).takeIf { it.isNotBlank() }
    if (existing != null) return@synchronized JSONObject().put("date", today).put("number", existing).put("reused", true)
    val next = if (sameDay) saved.optInt("next", 1).coerceAtLeast(1) else 1
    val number = String.format(Locale.US, "%03d", next)
    assigned.put(normalizedOrderId, number)
    val state = JSONObject().put("date", today).put("next", next + 1).put("assigned", assigned)
    val persisted = prefs.edit().putString("daily_call_number_state", state.toString()).commit()
    if (!persisted) throw IllegalStateException("每日叫號保存失敗。")
    JSONObject().put("date", today).put("number", number).put("reused", false)
  }
  fun resetDailyCallNumber(): JSONObject = synchronized(lock) {
    val today = LocalDate.now(ZoneId.of("Asia/Taipei")).toString()
    val state = JSONObject().put("date", today).put("next", 1).put("assigned", JSONObject())
    if (!prefs.edit().putString("daily_call_number_state", state.toString()).commit()) throw IllegalStateException("每日叫號歸零保存失敗。")
    JSONObject().put("date", today).put("next", "001")
  }
  fun menuSyncInfo(): JSONObject = synchronized(lock) { obj("menu_sync_metadata") }
  fun menuUpdatedAt(): Long = synchronized(lock) {
    prefs.getLong("menu_updated_at_ms", obj("menu").optLong("updatedAt", 0L))
  }
  fun saveMenuVersioned(
    menu: JSONObject,
    source: String,
    status: String,
    target: String,
    error: String? = null,
    syncedAtMs: Long? = null,
  ): Boolean = synchronized(lock) {
    val updatedAt = menu.optLong("updatedAt", 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
    val currentVersion = prefs.getLong("menu_updated_at_ms", obj("menu").optLong("updatedAt", 0L))
    if (updatedAt < currentVersion) return@synchronized false
    val hash = MessageDigest.getInstance("SHA-256").digest(menu.toString().toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it) }
    if (updatedAt == currentVersion && currentVersion > 0L) {
      val currentHash = prefs.getString("menu_content_sha256", null)
        ?: MessageDigest.getInstance("SHA-256").digest(obj("menu").toString().toByteArray(Charsets.UTF_8))
          .joinToString("") { "%02x".format(it) }
      if (currentHash != hash) return@synchronized false
    }
    val previous = obj("menu_sync_metadata")
    val effectiveSyncedAt = syncedAtMs ?: previous.optLong("syncedAtMs", 0L).takeIf { it > 0L }
    val metadata = JSONObject()
      .put("source", source)
      .put("sourceLabel", menuSourceLabel(source))
      .put("updatedAtMs", updatedAt)
      .put("updatedAt", taipeiDateTime(updatedAt))
      .put("status", status)
      .put("statusLabel", menuStatusLabel(status))
      .put("target", target)
      .put("contentHash", hash)
    if (effectiveSyncedAt != null) metadata.put("syncedAtMs", effectiveSyncedAt).put("syncedAt", taipeiDateTime(effectiveSyncedAt))
    if (!error.isNullOrBlank()) metadata.put("error", error.take(500))
    prefs.edit().putString("menu", menu.toString()).putLong("menu_updated_at_ms", updatedAt)
      .putString("menu_content_sha256", hash).putString("menu_sync_metadata", metadata.toString()).commit()
  }
  fun recordMenuSyncState(status: String, target: String, error: String? = null, syncedAtMs: Long? = null) = synchronized(lock) {
    val metadata = obj("menu_sync_metadata")
    if (!metadata.has("updatedAtMs")) {
      val updatedAt = menuUpdatedAt().takeIf { it > 0L } ?: System.currentTimeMillis()
      metadata.put("updatedAtMs", updatedAt).put("updatedAt", taipeiDateTime(updatedAt))
    }
    metadata.put("status", status).put("statusLabel", menuStatusLabel(status)).put("target", target)
    metadata.remove("error")
    if (!error.isNullOrBlank()) metadata.put("error", error.take(500))
    if (syncedAtMs != null) metadata.put("syncedAtMs", syncedAtMs).put("syncedAt", taipeiDateTime(syncedAtMs))
    putObj("menu_sync_metadata", metadata)
  }
  private fun taipeiDateTime(epochMs: Long): String = java.time.Instant.ofEpochMilli(epochMs)
    .atZone(java.time.ZoneId.of("Asia/Taipei"))
    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z", Locale.TAIWAN))
  private fun menuSourceLabel(source: String): String = when (source) {
    "helper_local" -> "小助手本機"
    "pos_lan" -> "POS 主機（Wi-Fi）"
    "pos_saf" -> "POS 主機（共同資料夾）"
    "hq_lan" -> "總部／分店（Wi-Fi）"
    "hq_saf" -> "總部／分店（共同資料夾）"
    "hq_cloud" -> "總部／分店（雲端）"
    else -> source
  }
  private fun menuStatusLabel(status: String): String = when (status) {
    "synced" -> "已同步"
    "pending_host_confirmation" -> "已送交主機，待確認套用"
    "local_only" -> "已儲存本機（未連線）"
    "sync_unavailable" -> "同步通道不可用"
    "stale_ignored" -> "已略過較舊版本"
    "error" -> "同步錯誤，來源檔保留"
    else -> status
  }
  fun saveSettings(settings: JSONObject) = synchronized(lock) { putObj("settings", settings) }
  fun orders(): JSONArray = synchronized(lock) { arr("orders") }
  fun deliverySnapshots(): JSONArray = synchronized(lock) {
    val cutoff = System.currentTimeMillis() - 180L * 24 * 60 * 60 * 1000
    val saved = arr("delivery_snapshots")
    JSONArray().also { result ->
      for (index in 0 until saved.length()) {
        val snapshot = saved.optJSONObject(index) ?: continue
        if (snapshot.optLong("capturedAtEpochMs", 0L) >= cutoff) result.put(JSONObject(snapshot.toString()))
      }
    }
  }
  fun deliverySnapshot(orderId: String): JSONObject? = synchronized(lock) {
    val target = orderId.trim().take(80)
    if (target.isBlank()) return@synchronized null
    val snapshots = deliverySnapshots()
    for (index in 0 until snapshots.length()) {
      val snapshot = snapshots.optJSONObject(index) ?: continue
      if (snapshot.optString("orderId") == target) return@synchronized JSONObject(snapshot.toString())
    }
    null
  }
  fun hasRetryableDeliveryCapture(platform: String, platformOrderId: String): Boolean = synchronized(lock) {
    if (platform !in setOf("uber", "foodpanda")) return@synchronized false
    val externalId = platformOrderId.trim().take(80)
    if (externalId.isBlank()) return@synchronized false
    val snapshots = deliverySnapshots()
    (0 until snapshots.length()).any { index ->
      val snapshot = snapshots.optJSONObject(index) ?: return@any false
      snapshot.optString("platform").equals(platform, true) &&
        snapshot.optString("platformOrderId").trim().equals(externalId, true) &&
        snapshot.optBoolean("printDispatchFailed", false) && !snapshot.optBoolean("printSubmitted", false)
    }
  }
  fun markDeliverySnapshotPrintSubmitted(orderId: String): Boolean = synchronized(lock) {
    val target = orderId.trim().take(80)
    if (target.isBlank()) return@synchronized false
    val allOrders = arr("orders")
    val order = (0 until allOrders.length()).mapNotNull { allOrders.optJSONObject(it) }
      .firstOrNull { it.optString("id") == target } ?: return@synchronized false
    if (order.optBoolean("reprintFlag") || order.optString("status") !in setOf("preparing", "ready")) return@synchronized false
    val snapshots = arr("delivery_snapshots")
    for (index in 0 until snapshots.length()) {
      val snapshot = snapshots.optJSONObject(index) ?: continue
      if (snapshot.optString("orderId") != target || snapshot.optBoolean("reprintFlag")) continue
      val printedAt = System.currentTimeMillis()
      val submittedAt = java.time.Instant.ofEpochMilli(printedAt).toString()
      snapshot.put("printSubmitted", true).put("printSubmittedAt", submittedAt).put("printed", true)
        .put("lastPrintedAt", submittedAt).put("lastPrintedAtEpochMs", printedAt)
        .put("nativePrintPending", false)
      order.put("printSubmitted", true).put("printSubmittedAt", submittedAt)
        .put("lastPrintedAt", submittedAt).put("lastPrintedAtEpochMs", printedAt).put("nativePrintPending", false).put("printed", true)
      if (!prefs.edit().putString("delivery_snapshots", snapshots.toString()).putString("orders", allOrders.toString())
          .putString("lastPrintedOrder", order.toString()).commit()) return@synchronized false
      return@synchronized true
    }
    false
  }
  fun markDeliverySnapshotPrintFailed(orderId: String): Boolean = synchronized(lock) {
    val target = orderId.trim().take(80)
    if (target.isBlank()) return@synchronized false
    val allOrders = arr("orders")
    val order = (0 until allOrders.length()).mapNotNull { allOrders.optJSONObject(it) }
      .firstOrNull { it.optString("id") == target } ?: return@synchronized false
    val snapshots = arr("delivery_snapshots")
    order.put("nativePrintPending", false).put("printDispatchFailed", true)
    var found = false
    for (index in 0 until snapshots.length()) {
      val snapshot = snapshots.optJSONObject(index) ?: continue
      if (snapshot.optString("orderId") != target || snapshot.optBoolean("reprintFlag")) continue
      snapshot.put("nativePrintPending", false).put("printDispatchFailed", true)
      found = true
    }
    if (!found) return@synchronized false
    prefs.edit().putString("delivery_snapshots", snapshots.toString()).putString("orders", allOrders.toString()).commit()
  }
  fun recordPrintedDeliveryOrder(captured: JSONObject): JSONObject? = synchronized(lock) {
    val platform = captured.optString("source")
    val externalId = captured.optString("platformOrderId").trim().take(80)
    val items = captured.optJSONArray("items") ?: return@synchronized null
    val rawNodes = captured.optJSONArray("rawAccessibilityNodes") ?: JSONArray()
    val total = captured.optDouble("total", 0.0)
    if (platform !in setOf("uber", "foodpanda") || externalId.isBlank() ||
      externalId.uppercase(Locale.ROOT).startsWith("TEST") || items.length() !in 1..100 || !total.isFinite() || total < 0.0) return@synchronized null
    var units = 0
    for (index in 0 until items.length()) {
      val item = items.optJSONObject(index) ?: return@synchronized null
      val quantity = item.optInt("quantity", 0)
      if (quantity !in 1..99 || item.optString("name").isBlank()) return@synchronized null
      units += quantity
    }
    val amountAvailable = captured.optBoolean("amountAvailable", total > 0.0 && !captured.optBoolean("totalEstimated", false))
    if (captured.optBoolean("historicalReprint") || captured.optBoolean("reprintFlag")) {
      return@synchronized recordHistoricalDeliveryReprint(captured, platform, externalId, items, rawNodes, total, amountAvailable)
    }

    val printedAt = System.currentTimeMillis()
    val printedAtIso = java.time.Instant.ofEpochMilli(printedAt).toString()
    val allOrders = arr("orders")
    val existingOrder = (0 until allOrders.length()).mapNotNull { allOrders.optJSONObject(it) }
      .firstOrNull { !it.optBoolean("reprintFlag") && it.optString("source") == platform && it.optString("platformOrderId") == externalId }
    val deliveryKey = identityHash("delivery", "$platform:$externalId")
    val snapshots = arr("delivery_snapshots")
    val cutoff = printedAt - 180L * 24 * 60 * 60 * 1000
    val retained = JSONArray()
    for (index in 0 until snapshots.length()) {
      val old = snapshots.optJSONObject(index) ?: continue
      if (old.optLong("capturedAtEpochMs", 0L) >= cutoff) retained.put(old)
    }
    val savedOrder: JSONObject
    if (existingOrder != null) {
      savedOrder = existingOrder.put("printSubmitted", true).put("printSubmittedAt", printedAtIso)
        .put("lastPrintedAt", printedAtIso).put("lastPrintedAtEpochMs", printedAt)
        .put("printed", true)
        .put("total", total).put("amount", total).put("amountAvailable", amountAvailable)
        .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable))
        .put("items", JSONArray(items.toString())).put("note", captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS))
        .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
      var matchedSnapshot = false
      for (index in 0 until retained.length()) {
        val snapshot = retained.optJSONObject(index) ?: continue
        if (snapshot.optString("orderId") != existingOrder.optString("id") || snapshot.optBoolean("reprintFlag")) continue
        snapshot.put("printSubmitted", true).put("printSubmittedAt", printedAtIso)
          .put("lastPrintedAt", printedAtIso).put("lastPrintedAtEpochMs", printedAt)
          .put("printed", true)
          .put("total", total).put("amountAvailable", amountAvailable)
          .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable))
          .put("items", JSONArray(items.toString())).put("note", captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS))
          .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
        if (rawNodes.length() > 0) snapshot.put("rawAccessibilityNodes", JSONArray(rawNodes.toString()))
        matchedSnapshot = true
      }
      if (!matchedSnapshot) retained.put(JSONObject()
        .put("snapshotId", deliveryKey).put("orderId", existingOrder.optString("id"))
        .put("platform", platform).put("platformOrderId", externalId).put("capturedAt", existingOrder.optString("createdAt", printedAtIso))
        .put("capturedAtEpochMs", runCatching { java.time.Instant.parse(existingOrder.optString("createdAt")).toEpochMilli() }.getOrDefault(printedAt))
        .put("total", total).put("amountAvailable", amountAvailable).put("items", JSONArray(items.toString())).put("note", captured.optString("note"))
        .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable)).put("printSubmitted", true)
        .put("printSubmittedAt", printedAtIso).put("lastPrintedAt", printedAtIso).put("lastPrintedAtEpochMs", printedAt)
        .put("printed", true)
        .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
        .put("reprintFlag", false).put("capturedText", captured.optString("capturedText"))
        .put("rawAccessibilityNodes", JSONArray(rawNodes.toString())))
    } else {
      val id = UUID.randomUUID().toString().replace("-", "").take(12)
      val platformLabel = if (platform == "uber") "Uber Eats 外送" else "foodpanda 外送"
      savedOrder = JSONObject(captured.toString())
        .put("id", id).put("orderId", id).put("orderType", "DELIVERY")
        .put("source", platform).put("sourceLabel", platformLabel).put("platformOrderId", externalId)
        .put("status", "preparing").put("autoAccept", true).put("phone", "外送平台顧客").put("phoneNumber", "外送平台顧客")
        .put("deviceId", "accessibility:$platform").put("pickupTime", "").put("serviceMode", "delivery")
        .put("tableNumber", "").put("carrierId", "").put("note", captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS))
        .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
        .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable)).put("amountAvailable", amountAvailable).put("items", JSONArray(items.toString()))
        .put("total", total).put("amount", total).put("units", units).put("reprintFlag", false).put("reprintTarget", "local")
        .put("createdAt", printedAtIso).put("capturedAt", printedAtIso).put("deliverySnapshotId", deliveryKey)
        .put("printSubmitted", true).put("printSubmittedAt", printedAtIso).put("printed", true)
        .put("lastPrintedAt", printedAtIso).put("lastPrintedAtEpochMs", printedAt)
      savedOrder.remove("rawAccessibilityNodes")
      savedOrder.remove("customerName")
      allOrders.put(savedOrder)
      retained.put(JSONObject()
        .put("snapshotId", deliveryKey).put("orderId", id).put("platform", platform).put("platformOrderId", externalId)
        .put("capturedAt", printedAtIso).put("capturedAtEpochMs", printedAt).put("total", total)
        .put("items", JSONArray(items.toString())).put("note", captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS))
        .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
        .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable)).put("amountAvailable", amountAvailable).put("printSubmitted", true)
        .put("printSubmittedAt", printedAtIso).put("lastPrintedAt", printedAtIso).put("lastPrintedAtEpochMs", printedAt)
        .put("printed", true)
        .put("reprintFlag", false).put("capturedText", "")
        .put("rawAccessibilityNodes", JSONArray()))
    }
    val dedupe = obj("delivery_dedupe").put(deliveryKey, printedAt)
    if (!prefs.edit().putString("orders", allOrders.toString()).putString("delivery_snapshots", retained.toString())
        .putString("delivery_dedupe", dedupe.toString()).putString("lastPrintedOrder", savedOrder.toString()).commit()) return@synchronized null
    JSONObject(savedOrder.toString())
  }

  private fun recordHistoricalDeliveryReprint(
    captured: JSONObject,
    platform: String,
    externalId: String,
    items: JSONArray,
    rawNodes: JSONArray,
    total: Double,
    amountAvailable: Boolean,
  ): JSONObject? {
    val printedAt = System.currentTimeMillis()
    val printedAtIso = java.time.Instant.ofEpochMilli(printedAt).toString()
    val id = captured.optString("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,80}")) }
      ?: UUID.randomUUID().toString().replace("-", "").take(12)
    val snapshotId = "delivery-reprint:${identityHash("delivery", "$platform:$externalId")}:$printedAt"
    val platformLabel = if (platform == "uber") "Uber Eats 外送【補印／歷史補單】" else "foodpanda 外送【補印／歷史補單】"
    val units = (0 until items.length()).sumOf { items.optJSONObject(it)?.optInt("quantity", 0) ?: 0 }
    val savedOrder = JSONObject(captured.toString())
      .put("id", id).put("orderId", id).put("orderType", "DELIVERY")
      .put("source", platform).put("sourceLabel", platformLabel).put("platformOrderId", externalId)
      .put("serviceMode", "delivery").put("status", "ready").put("autoAccept", true)
      .put("phone", "外送平台顧客").put("phoneNumber", "外送平台顧客").put("deviceId", "accessibility:$platform")
      .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
      .put("note", captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS)).put("amountAvailable", amountAvailable)
      .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable))
      .put("items", JSONArray(items.toString())).put("total", total).put("amount", total).put("units", units)
      .put("reprintFlag", true).put("historicalReprint", true).put("isHistoricalOrder", true)
      .put("reprintTarget", "local").put("createdAt", printedAtIso).put("capturedAt", printedAtIso)
      .put("deliverySnapshotId", snapshotId).put("printSubmitted", true).put("printSubmittedAt", printedAtIso)
      .put("lastPrintedAt", printedAtIso).put("lastPrintedAtEpochMs", printedAt).put("printed", true)
    savedOrder.remove("customerName")
    savedOrder.remove("rawAccessibilityNodes")
    val snapshot = JSONObject(captured.toString())
      .put("snapshotId", snapshotId).put("orderId", id).put("platform", platform).put("platformOrderId", externalId)
      .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
      .put("capturedAt", printedAtIso).put("capturedAtEpochMs", printedAt).put("total", total)
      .put("amountAvailable", amountAvailable).put("items", JSONArray(items.toString()))
      .put("note", captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS)).put("printSubmitted", true).put("printSubmittedAt", printedAtIso)
      .put("reprintFlag", true).put("historicalReprint", true).put("isHistoricalOrder", true)
      .put("capturedText", "").put("rawAccessibilityNodes", JSONArray()).put("printed", true)
      .put("lastPrintedAt", printedAtIso).put("lastPrintedAtEpochMs", printedAt)
    snapshot.remove("customerName")
    val cutoff = printedAt - 180L * 24 * 60 * 60 * 1000
    val retained = JSONArray()
    val previous = arr("delivery_snapshots")
    for (index in 0 until previous.length()) {
      val old = previous.optJSONObject(index) ?: continue
      if (old.optLong("capturedAtEpochMs", 0L) >= cutoff) retained.put(old)
    }
    retained.put(snapshot)
    val allOrders = arr("orders").put(savedOrder)
    if (!prefs.edit().putString("orders", allOrders.toString()).putString("delivery_snapshots", retained.toString())
        .putString("lastPrintedOrder", savedOrder.toString()).commit()) return null
    return JSONObject(savedOrder.toString())
  }

  fun claimLatestPrintedDeliverySnapshot(): JSONObject? = synchronized(lock) {
    val now = System.currentTimeMillis()
    if (prefs.getLong("notification_reprint_claim_until", 0L) > now) return@synchronized null
    val validOrders = mutableMapOf<String, JSONObject>()
    val allOrders = arr("orders")
    for (index in 0 until allOrders.length()) {
      val order = allOrders.optJSONObject(index) ?: continue
      val id = order.optString("id")
      if (id.isBlank() || order.optBoolean("reprintFlag")) continue
      if (order.optString("source") !in setOf("uber", "foodpanda")) continue
      if (order.optString("platformOrderId").uppercase(Locale.ROOT).startsWith("TEST")) continue
      validOrders[id] = order
    }
    val lastPrintedOrder = obj("lastPrintedOrder")
    val cachedTestId = lastPrintedOrder.optString("id")
    val hasCachedTest = cachedTestId.isNotBlank() && lastPrintedOrder.optBoolean("isTestOrder") &&
      lastPrintedOrder.optString("platformOrderId") == "TEST-001" && lastPrintedOrder.optString("source") in setOf("uber", "foodpanda")
    if (hasCachedTest) validOrders[cachedTestId] = lastPrintedOrder
    val hasCachedRealOrder = cachedTestId.isNotBlank() && !lastPrintedOrder.optBoolean("isTestOrder") &&
      lastPrintedOrder.optBoolean("printSubmitted") && lastPrintedOrder.optString("platformOrderId").isNotBlank() &&
      !lastPrintedOrder.optString("platformOrderId").uppercase(Locale.ROOT).startsWith("TEST") &&
      lastPrintedOrder.optString("source") in setOf("uber", "foodpanda")
    if (hasCachedRealOrder) validOrders[cachedTestId] = lastPrintedOrder
    val snapshots = deliverySnapshots()
    val candidate = (0 until snapshots.length()).mapNotNull { index ->
      val snapshot = snapshots.optJSONObject(index) ?: return@mapNotNull null
      val order = validOrders[snapshot.optString("orderId")]
      val isCachedTest = hasCachedTest && snapshot.optString("orderId") == cachedTestId && snapshot.optBoolean("isTestOrder") &&
        snapshot.optString("platformOrderId") == "TEST-001"
      if (order != null && snapshot.optBoolean("printSubmitted") && (!snapshot.optBoolean("reprintFlag") || isCachedTest || (hasCachedRealOrder && snapshot.optString("orderId") == cachedTestId)) &&
        snapshot.optString("platform") in setOf("uber", "foodpanda") &&
        (!snapshot.optString("platformOrderId").uppercase(Locale.ROOT).startsWith("TEST") || isCachedTest) &&
        snapshot.optJSONArray("items")?.length()?.let { it > 0 } == true) snapshot else null
    }.maxByOrNull { it.optLong("lastPrintedAtEpochMs", it.optLong("capturedAtEpochMs", 0L)) } ?: return@synchronized null
    val claimId = UUID.randomUUID().toString()
    if (!prefs.edit().putString("notification_reprint_claim_id", claimId)
        .putLong("notification_reprint_claim_until", now + 120_000L).commit()) return@synchronized null
    JSONObject(candidate.toString()).put("reprintClaimId", claimId)
  }
  fun releaseLatestPrintedDeliverySnapshotClaim(claimId: String) = synchronized(lock) {
    if (claimId.isNotBlank() && prefs.getString("notification_reprint_claim_id", "") == claimId) {
      prefs.edit().remove("notification_reprint_claim_id").remove("notification_reprint_claim_until").commit()
    }
  }
  fun recordPrintedTestOrder(order: JSONObject): Boolean = synchronized(lock) {
    val id = order.optString("id").trim().take(80)
    val platform = order.optString("source")
    val platformOrderId = order.optString("platformOrderId")
    val items = order.optJSONArray("items") ?: return@synchronized false
    val total = order.optDouble("total", Double.NaN)
    if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}")) || platform !in setOf("uber", "foodpanda") ||
      platformOrderId != "TEST-001" || items.length() != 8 || !total.isFinite() || total <= 0.0) return@synchronized false
    var itemTotal = 0.0
    for (index in 0 until items.length()) {
      val item = items.optJSONObject(index) ?: return@synchronized false
      val quantity = item.optInt("quantity", 0)
      val unitPrice = item.optDouble("unitPrice", Double.NaN)
      if (quantity !in 1..99 || !unitPrice.isFinite() || unitPrice <= 0.0) return@synchronized false
      itemTotal += quantity * unitPrice
    }
    if (kotlin.math.abs(itemTotal - total) > 0.009) return@synchronized false

    val now = System.currentTimeMillis()
    val capturedAt = java.time.Instant.ofEpochMilli(now).toString()
    val snapshotId = "test:$id"
    val savedOrder = JSONObject(order.toString())
      .put("id", id).put("status", "ready").put("reprintFlag", true).put("isTestOrder", true)
      .put("printSubmitted", true).put("printSubmittedAt", capturedAt).put("capturedAt", capturedAt).put("capturedAtEpochMs", now)
      .put("lastPrintedAt", capturedAt).put("lastPrintedAtEpochMs", now)
    val snapshot = JSONObject()
      .put("snapshotId", snapshotId).put("orderId", id).put("platform", platform).put("platformOrderId", platformOrderId)
      .put("capturedAt", capturedAt).put("capturedAtEpochMs", now).put("total", total)
      .put("items", JSONArray(items.toString())).put("printSubmitted", true).put("printSubmittedAt", capturedAt)
      .put("reprintFlag", true).put("isTestOrder", true).put("capturedText", "TEST-001 模擬測試單")
      .put("lastPrintedAt", capturedAt).put("lastPrintedAtEpochMs", now)
    val cutoff = now - 180L * 24 * 60 * 60 * 1000
    val retained = JSONArray()
    val previous = arr("delivery_snapshots")
    for (index in 0 until previous.length()) {
      val existing = previous.optJSONObject(index) ?: continue
      if (existing.optLong("capturedAtEpochMs", 0L) >= cutoff && existing.optString("snapshotId") != snapshotId) retained.put(existing)
    }
    retained.put(snapshot)
    prefs.edit().putString("lastPrintedOrder", savedOrder.toString())
      .putString("delivery_snapshots", retained.toString()).commit()
  }
  fun deliveryReport(platform: String, fromDate: String, toDate: String, search: String = ""): JSONObject = synchronized(lock) {
    if (!engineerConfig().optBoolean("reconciliationModuleEnabled", true)) return@synchronized JSONObject().put("ok", false).put("error", "reconciliation_module_disabled")
    if (platform !in setOf("all", "uber", "foodpanda")) return@synchronized JSONObject().put("ok", false).put("error", "invalid_platform")
    val from = runCatching { LocalDate.parse(fromDate) }.getOrNull() ?: return@synchronized JSONObject().put("ok", false).put("error", "invalid_from_date")
    val to = runCatching { LocalDate.parse(toDate) }.getOrNull() ?: return@synchronized JSONObject().put("ok", false).put("error", "invalid_to_date")
    if (to.isBefore(from) || java.time.temporal.ChronoUnit.DAYS.between(from, to) > 366) return@synchronized JSONObject().put("ok", false).put("error", "invalid_date_range")
    val settings = engineerConfig()
    val uberRate = settings.optDouble("uberCommissionRate", 32.0).coerceIn(0.0, 100.0)
    val pandaRate = settings.optDouble("foodpandaCommissionRate", 32.0).coerceIn(0.0, 100.0)
    val currentOrders = arr("orders")
    val orderById = mutableMapOf<String, JSONObject>()
    for (index in 0 until currentOrders.length()) currentOrders.optJSONObject(index)?.let { orderById[it.optString("id")] = it }
    val snapshots = deliverySnapshots()
    val rows = mutableListOf<JSONObject>()
    val needle = search.trim().take(80).lowercase(Locale.ROOT)
    for (index in 0 until snapshots.length()) {
      val snapshot = snapshots.optJSONObject(index) ?: continue
      if (snapshot.optBoolean("reprintFlag", false)) continue
      val source = snapshot.optString("platform")
      if (platform != "all" && source != platform) continue
      val instant = runCatching { java.time.Instant.parse(snapshot.optString("capturedAt")) }.getOrNull() ?: continue
      val date = instant.atZone(ZoneId.of("Asia/Taipei")).toLocalDate()
      if (date.isBefore(from) || date.isAfter(to)) continue
      val id = snapshot.optString("orderId")
      val platformId = snapshot.optString("platformOrderId")
      if (needle.isNotEmpty() && !id.lowercase(Locale.ROOT).contains(needle) && !platformId.lowercase(Locale.ROOT).contains(needle)) continue
      val live = orderById[id]
      val status = live?.optString("status", "preparing") ?: "snapshot_only"
      val voided = status in setOf("rejected", "cancelled", "canceled", "voided")
      val gross = snapshot.optDouble("total", 0.0)
      val rate = if (source == "uber") uberRate else pandaRate
      val commission = if (voided) 0.0 else gross * rate / 100.0
      rows += JSONObject().put("snapshotId", snapshot.optString("snapshotId"))
        .put("orderId", id).put("platformOrderId", platformId).put("platform", source)
        .put("capturedAt", snapshot.optString("capturedAt")).put("date", date.toString())
        .put("status", status).put("voided", voided).put("originalAmount", gross)
        .put("grossImpact", if (voided) -gross else gross).put("commissionRate", rate)
        .put("commissionAmount", commission).put("netAmount", (if (voided) -gross else gross) - commission)
        .put("totalEstimated", snapshot.optBoolean("totalEstimated", false))
        .put("items", JSONArray(snapshot.optJSONArray("items")?.toString() ?: "[]"))
    }
    rows.sortBy { it.optString("capturedAt") }
    var grossImpact = 0.0; var commissions = 0.0; var net = 0.0; var voidedCount = 0
    val byDay = sortedMapOf<String, JSONObject>()
    rows.forEach { row ->
      val gross = row.optDouble("grossImpact"); val commission = row.optDouble("commissionAmount"); val netAmount = row.optDouble("netAmount")
      grossImpact += gross; commissions += commission; net += netAmount
      val isVoided = row.optBoolean("voided")
      if (isVoided) voidedCount++
      val day = row.optString("date")
      val bucket = byDay.getOrPut(day) { JSONObject().put("date", day).put("grossAmount", 0.0).put("commissionAmount", 0.0).put("netAmount", 0.0).put("orderCount", 0).put("voidedCount", 0) }
      bucket.put("grossAmount", bucket.optDouble("grossAmount") + gross)
        .put("commissionAmount", bucket.optDouble("commissionAmount") + commission)
        .put("netAmount", bucket.optDouble("netAmount") + netAmount).put("orderCount", bucket.optInt("orderCount") + 1)
      if (isVoided) bucket.put("voidedCount", bucket.optInt("voidedCount") + 1)
    }
    fun csvCell(value: String): String {
      val safe = if (value.startsWith("=") || value.startsWith("+") || value.startsWith("-") || value.startsWith("@")) "'$value" else value
      return "\"${safe.replace("\"", "\"\"")}\""
    }
    val csv = buildString {
      append("日期,平台,平台單號,助手單號,狀態,原始金額,抽成率(%),抽成金額,淨額\r\n")
      rows.forEach { row ->
        val cells = listOf(row.optString("date"), row.optString("platform"), row.optString("platformOrderId"), row.optString("orderId"), row.optString("status"),
          "%.2f".format(Locale.US, row.optDouble("originalAmount")), "%.2f".format(Locale.US, row.optDouble("commissionRate")),
          "%.2f".format(Locale.US, row.optDouble("commissionAmount")), "%.2f".format(Locale.US, row.optDouble("netAmount")))
        append(cells.joinToString(",") { csvCell(it) }).append("\r\n")
      }
    }
    JSONObject().put("ok", true).put("platform", platform).put("fromDate", from.toString()).put("toDate", to.toString())
      .put("rates", JSONObject().put("uber", uberRate).put("foodpanda", pandaRate))
      .put("totals", JSONObject().put("grossAmount", grossImpact).put("commissionAmount", commissions).put("netAmount", net).put("orderCount", rows.size).put("voidedCount", voidedCount))
      .put("orders", JSONArray().also { output -> rows.forEach { output.put(it) } })
      .put("daily", JSONArray().also { output -> byDay.values.forEach { output.put(it) } }).put("csv", csv)
  }
  fun saveDeliveryCommissionRates(uberRate: Double, foodpandaRate: Double): JSONObject = synchronized(lock) {
    if (!engineerConfig().optBoolean("reconciliationModuleEnabled", true)) return@synchronized JSONObject().put("ok", false).put("error", "reconciliation_module_disabled")
    if (!uberRate.isFinite() || uberRate !in 0.0..100.0 || !foodpandaRate.isFinite() || foodpandaRate !in 0.0..100.0) {
      return@synchronized JSONObject().put("ok", false).put("error", "commission_rate_must_be_between_0_and_100")
    }
    val config = engineerConfig().put("uberCommissionRate", uberRate).put("foodpandaCommissionRate", foodpandaRate)
    putObj("engineer_config", config)
    JSONObject().put("ok", true).put("uberCommissionRate", uberRate).put("foodpandaCommissionRate", foodpandaRate)
  }
  fun isDeliveryCaptureKnown(platform: String, platformOrderId: String): Boolean = synchronized(lock) {
    if (platform !in setOf("uber", "foodpanda")) return@synchronized false
    val externalId = platformOrderId.trim().take(80)
    if (externalId.isBlank()) return@synchronized false
    val platformKey = if (platform == "uber") "UberEats" else "foodpanda"
    val normalizedId = externalId.uppercase(Locale.ROOT)
    val orderKey = "${platformKey}_$normalizedId"
    val legacyCustomerPrefix = "${orderKey}_"
    val dedupe = obj("delivery_dedupe")
    var timestamp = dedupe.optLong(orderKey, 0L)
    val keys = dedupe.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      if (key.startsWith(legacyCustomerPrefix)) timestamp = maxOf(timestamp, dedupe.optLong(key, 0L))
    }
    fun includeRecentRecord(records: JSONArray) {
      for (index in 0 until records.length()) {
        val record = records.optJSONObject(index) ?: continue
        if (!record.optString("platform", record.optString("source")).equals(platform, true) ||
          !record.optString("platformOrderId").trim().equals(externalId, true)) continue
        val at = record.optLong("lastPrintedAtEpochMs", 0L).takeIf { it > 0L }
          ?: record.optLong("capturedAtEpochMs", 0L).takeIf { it > 0L }
          ?: runCatching { java.time.Instant.parse(record.optString("createdAt")).toEpochMilli() }.getOrDefault(0L)
        timestamp = maxOf(timestamp, at)
      }
    }
    includeRecentRecord(arr("delivery_snapshots"))
    includeRecentRecord(arr("orders"))
    val age = System.currentTimeMillis() - timestamp
    timestamp > 0L && age in 0..(24L * 60 * 60 * 1000)
  }
  fun recordDeliveryCapture(platform: String, platformOrderId: String, captured: JSONObject, rawNodes: JSONArray, forceReprint: Boolean = false): JSONObject? = synchronized(lock) {
    if (platform !in setOf("uber", "foodpanda") || (!forceReprint && !deliveryPlatformEnabled(platform))) return@synchronized null
    val autoPrintEnabled = platform != "uber" || engineerConfig().optBoolean("autoPrint", true)
    val externalId = platformOrderId.trim().take(80)
    if (externalId.isBlank()) return@synchronized null
    val items = captured.optJSONArray("items") ?: return@synchronized null
    if (items.length() !in 1..100) return@synchronized null
    var units = 0
    for (index in 0 until items.length()) {
      val item = items.optJSONObject(index) ?: return@synchronized null
      val quantity = item.optInt("quantity", 0)
      if (quantity !in 1..99 || item.optString("name").isBlank()) return@synchronized null
      units += quantity
    }
    val total = captured.optDouble("total", 0.0)
    if (!total.isFinite() || total < 0.0) return@synchronized null
    val amountAvailable = captured.optBoolean("amountAvailable", total > 0.0 && !captured.optBoolean("totalEstimated", false))
    val now = System.currentTimeMillis()
    val normalizedPlatform = if (platform == "uber") "UberEats" else "foodpanda"
    val normalizedOrderId = externalId.uppercase(Locale.ROOT)
    val key = "${normalizedPlatform}_$normalizedOrderId"
    val dedupe = obj("delivery_dedupe")
    val snapshots = arr("delivery_snapshots")
    val retrySnapshotIndex = (0 until snapshots.length()).firstOrNull { index ->
      val snapshot = snapshots.optJSONObject(index) ?: return@firstOrNull false
      snapshot.optString("platform").equals(platform, true) &&
        snapshot.optString("platformOrderId").trim().equals(externalId, true) &&
        snapshot.optBoolean("printDispatchFailed", false) && !snapshot.optBoolean("printSubmitted", false)
    }
    if (!forceReprint && retrySnapshotIndex != null) {
      val retrySnapshot = snapshots.optJSONObject(retrySnapshotIndex) ?: return@synchronized null
      val retryOrderId = retrySnapshot.optString("orderId")
      val allOrders = arr("orders")
      val retryOrder = (0 until allOrders.length()).mapNotNull { allOrders.optJSONObject(it) }
        .firstOrNull { it.optString("id") == retryOrderId && !it.optBoolean("reprintFlag", false) }
        ?: return@synchronized null
      val note = captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS)
      retryOrder.put("total", total).put("amount", total).put("amountAvailable", amountAvailable)
        .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable))
        .put("items", JSONArray(items.toString())).put("note", note)
        .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
        .put("units", units).put("nativePrintPending", autoPrintEnabled).put("printDispatchFailed", false)
        .put("printSubmitted", false).put("printed", platform == "uber")
      retrySnapshot.put("total", total).put("amount", total).put("amountAvailable", amountAvailable)
        .put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable))
        .put("items", JSONArray(items.toString())).put("note", note)
        .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
        .put("nativePrintPending", autoPrintEnabled).put("printDispatchFailed", false).put("printSubmitted", false)
        .put("printed", platform == "uber")
        .put("capturedAt", java.time.Instant.ofEpochMilli(now).toString()).put("capturedAtEpochMs", now)
      if (!prefs.edit().putString("delivery_snapshots", snapshots.toString()).putString("orders", allOrders.toString()).commit()) return@synchronized null
      return@synchronized JSONObject(retryOrder.toString())
    }
    if (!forceReprint && isDeliveryCaptureKnown(platform, externalId)) return@synchronized null

    val id = UUID.randomUUID().toString().replace("-", "").take(12)
    val autoAccept = true
    val platformLabel = if (platform == "uber") "Uber Eats 外送" else "foodpanda 外送"
    val sourceLabel = if (forceReprint) "$platformLabel 補印" else platformLabel
    val nowIso = java.time.Instant.ofEpochMilli(now).toString()
    val order = JSONObject()
      .put("id", id).put("orderId", id).put("orderType", "DELIVERY")
      .put("source", platform).put("sourceLabel", sourceLabel).put("platformOrderId", externalId)
      .put("status", if (autoAccept) "preparing" else "pending").put("autoAccept", autoAccept).put("phone", "外送平台顧客").put("phoneNumber", "外送平台顧客")
      .put("deviceId", "accessibility:$platform").put("pickupTime", "")
      .put("serviceMode", "delivery").put("tableNumber", "").put("carrierId", "")
      .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
      .put("note", captured.optString("note").take(MAX_DELIVERY_NOTE_CHARS)).put("totalEstimated", captured.optBoolean("totalEstimated", !amountAvailable))
      .put("amountAvailable", amountAvailable).put("items", JSONArray(items.toString()))
      .put("total", total).put("amount", total).put("units", units).put("reprintFlag", forceReprint)
      .put("reprintTarget", if (forceReprint && operationMode() == "dual") "host" else "local")
      .put("createdAt", nowIso).put("capturedAt", nowIso).put("deliverySnapshotId", key)
      .put("nativePrintPending", autoPrintEnabled && autoAccept && !forceReprint)
      .put("printed", platform == "uber")
    val fullSnapshot = JSONObject(captured.toString())
      .put("snapshotId", if (forceReprint) "$key:reprint:$now" else key).put("platform", platform).put("platformOrderId", externalId)
      .put("cutleryRequired", captured.optBoolean("cutleryRequired", false))
      .put("orderId", id).put("capturedAt", nowIso).put("capturedAtEpochMs", now).put("printSubmitted", false)
      .put("nativePrintPending", autoPrintEnabled && autoAccept && !forceReprint)
      .put("printed", platform == "uber")
      .put("capturedText", "").put("rawAccessibilityNodes", JSONArray()).put("reprintFlag", forceReprint)
    fullSnapshot.remove("customerName")
    val cutoff = now - 180L * 24 * 60 * 60 * 1000
    val retained = JSONArray()
    for (index in 0 until snapshots.length()) {
      val old = snapshots.optJSONObject(index) ?: continue
      if (old.optLong("capturedAtEpochMs", 0L) >= cutoff) retained.put(old)
    }
    retained.put(fullSnapshot)
    putArr("delivery_snapshots", retained)
    if (!forceReprint) {
      dedupe.put(key, now).put(identityHash("delivery", "$platform:$externalId"), now)
      val dedupeKeys = dedupe.keys().asSequence().toList()
      dedupeKeys.forEach { storedKey -> if (now - dedupe.optLong(storedKey, 0L) >= 24L * 60 * 60 * 1000) dedupe.remove(storedKey) }
      putObj("delivery_dedupe", dedupe)
    }
    val allOrders = arr("orders"); allOrders.put(order); putArr("orders", allOrders)
    JSONObject(order.toString())
  }
  fun ordersForPhoneToday(phone: String): JSONArray = synchronized(lock) {
    val target = phone.trim()
    val today = LocalDate.now(ZoneId.of("Asia/Taipei"))
    val matches = mutableListOf<Pair<java.time.Instant, JSONObject>>()
    val all = arr("orders")
    for (index in 0 until all.length()) {
      val order = all.optJSONObject(index) ?: continue
      val orderPhone = order.optString("phoneNumber").ifBlank { order.optString("phone") }.trim()
      if (orderPhone != target) continue
      val createdAt = runCatching { java.time.Instant.parse(order.optString("createdAt")) }.getOrNull() ?: continue
      if (createdAt.atZone(ZoneId.of("Asia/Taipei")).toLocalDate() == today) {
        val customerSafe = JSONObject(order.toString())
        customerSafe.remove("carrierId")
        customerSafe.put("carrierBound", order.optString("carrierId").isNotBlank())
        matches += createdAt to customerSafe
      }
    }
    JSONArray().also { result -> matches.sortedByDescending { it.first }.forEach { result.put(it.second) } }
  }

  fun todayCount(): Int = synchronized(lock) {
    val today = LocalDate.now(ZoneId.of("Asia/Taipei")); val all = arr("orders")
    (0 until all.length()).count { index ->
      val order = all.optJSONObject(index) ?: return@count false
      if (order.optBoolean("reprintFlag", false)) return@count false
      if (order.optString("status") in setOf("rejected", "cancelled", "canceled", "voided", "void")) return@count false
      val createdAt = order.optString("createdAt", "")
      runCatching { java.time.Instant.parse(createdAt).atZone(ZoneId.of("Asia/Taipei")).toLocalDate() == today }.getOrDefault(false)
    }
  }
  private fun todaySalesAmountLocked(): Double {
    val today = LocalDate.now(ZoneId.of("Asia/Taipei")); val all = arr("orders")
    var total = 0.0
    for (index in 0 until all.length()) {
      val order = all.optJSONObject(index) ?: continue
      if (order.optBoolean("reprintFlag", false)) continue
      if (order.optString("status") in setOf("rejected", "cancelled", "canceled", "voided", "void")) continue
      val createdAt = runCatching { java.time.Instant.parse(order.optString("createdAt")) }.getOrNull() ?: continue
      if (createdAt.atZone(ZoneId.of("Asia/Taipei")).toLocalDate() != today) continue
      total += order.optDouble("total", order.optDouble("amount", 0.0))
    }
    return total
  }
  fun todaySalesAmount(): Double = synchronized(lock) { todaySalesAmountLocked() }
  fun localOperations(): JSONObject = synchronized(lock) {
    val config = settings()
    JSONObject().put("temporaryClosed", config.optBoolean("temporaryClosed", false))
      .put("weeklyOpenDays", JSONArray((config.optJSONArray("weeklyOpenDays") ?: JSONArray(weekKeys)).toString()))
      .put("businessHours", JSONObject((config.optJSONObject("businessHours") ?: JSONObject()).toString()))
      .put("todaySalesAmount", todaySalesAmountLocked())
  }
  fun saveLocalOperations(payload: JSONObject): JSONObject = synchronized(lock) {
    val config = settings()
    if (payload.has("businessHours")) {
      val hours = payload.optJSONObject("businessHours")
        ?: throw IllegalArgumentException("businessHours must be an object")
      fun validTime(key: String): String {
        val value = hours.optString(key, "")
        if (!value.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) {
          throw IllegalArgumentException("businessHours.$key must use strict HH:mm")
        }
        LocalTime.parse(value)
        return value
      }
      config.put("businessHours", JSONObject().put("open", validTime("open")).put("close", validTime("close")))
    }
    if (payload.has("temporaryClosed")) config.put("temporaryClosed", payload.optBoolean("temporaryClosed", false))
    payload.optJSONArray("weeklyOpenDays")?.let { input ->
      val selected = JSONArray(); val seen = mutableSetOf<String>()
      for (index in 0 until input.length()) {
        val day = input.optString(index).lowercase()
        if (day in weekKeys && seen.add(day)) selected.put(day)
      }
      config.put("weeklyOpenDays", selected)
    }
    putObj("settings", config)
    localOperations()
  }
  private fun scanEnabled(config: JSONObject): Boolean = config.optBoolean("acceptingOrders", true) &&
    config.optBoolean("hqEnabled", true) && !config.optBoolean("temporaryClosed", false) && withinBusinessHours()

  fun withinBusinessHours(): Boolean {
    val config = settings()
    val todayKey = weekKeys.getOrNull(LocalDate.now(ZoneId.of("Asia/Taipei")).dayOfWeek.value - 1) ?: return false
    val openDays = config.optJSONArray("weeklyOpenDays") ?: JSONArray(weekKeys)
    if ((0 until openDays.length()).none { openDays.optString(it).equals(todayKey, ignoreCase = true) }) return false
    val window = config.optJSONObject("businessHours") ?: return false
    return try {
      val now = LocalTime.now(ZoneId.of("Asia/Taipei")); val open = LocalTime.parse(window.optString("open", "")); val close = LocalTime.parse(window.optString("close", ""))
      if (open <= close) !now.isBefore(open) && now.isBefore(close) else !now.isBefore(open) || now.isBefore(close)
    } catch (_: Exception) { false }
  }
  fun ping(): JSONObject {
    val config = settings()
    val inHours = withinBusinessHours()
    val enabled = config.optBoolean("acceptingOrders", true) && config.optBoolean("hqEnabled", true) &&
      !config.optBoolean("temporaryClosed", false) && inHours
    return JSONObject().put("status", "online").put("storeName", config.optString("storeName", "橘點 OrangePOS"))
      .put("hqEnabled", config.optBoolean("hqEnabled", true)).put("acceptingOrders", enabled).put("scanEnabled", enabled)
      .put("temporaryClosed", config.optBoolean("temporaryClosed", false))
      .put("isWithinBusinessHours", inHours).put("withinBusinessHours", inHours)
      .put("todayOrderCount", todayCount()).put("todaySalesAmount", todaySalesAmount()).put("businessHours", config.optJSONObject("businessHours"))
      .put("maxOrderAmount", config.optInt("maxOrderAmount", 1500)).put("maxOrderUnits", config.optInt("maxOrderUnits", 15))
  }

  data class CreateResult(val status: Int, val json: JSONObject)
  fun createOrder(payload: JSONObject, clientIp: String = "", trustedStorefrontMenu: JSONObject? = null, internalStaffOrder: Boolean = false, internalQuickInvoiceOrder: Boolean = false): CreateResult = synchronized(lock) {
    val entitlement = licenseStatus()
    if (!entitlement.optBoolean("valid")) return@synchronized CreateResult(403, JSONObject().put("error", "license_expired").put("message", "7 天試用已到期，請輸入本機離線授權碼。"))
    val staffOrder = internalStaffOrder
    val quickInvoiceOrder = internalQuickInvoiceOrder
    if (staffOrder && !engineerConfig().optBoolean("staffOrderModuleEnabled", false)) return@synchronized CreateResult(403, JSONObject().put("error", "staff_order_module_disabled"))
    if (quickInvoiceOrder && !engineerConfig().optBoolean("quickInvoiceModuleEnabled", false)) return@synchronized CreateResult(403, JSONObject().put("error", "quick_invoice_module_disabled"))
    val wifiLocalOrder = payload.optBoolean("_wifiLocalOrder", false)
    val phone = cleanText(payload.optString("phone", ""), 20)
    val customerName = cleanText(payload.optString("customerName").ifBlank { payload.optString("pickupName").ifBlank { payload.optString("name") } }, 40)
    val serviceMode = payload.optString("serviceMode", "remote")
    if (serviceMode !in setOf("remote", "instore_dinein", "instore_takeout")) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_service_mode"))
    if ((staffOrder || quickInvoiceOrder) && serviceMode == "remote") return@synchronized CreateResult(400, JSONObject().put("error", "local_paid_order_requires_instore_mode"))
    val autoAccept = if (staffOrder || quickInvoiceOrder) true else engineerConfig().optBoolean("autoAcceptOrders", true)
    payload.put("autoAccept", autoAccept)
    if (serviceMode == "remote" && !phone.matches(Regex("09[0-9]{8}"))) return@synchronized CreateResult(400, JSONObject().put("error", "phone_must_match_09XXXXXXXX"))
    val menu = menu()
    if (trustedStorefrontMenu != null) {
      val cachedTables = trustedStorefrontMenu.optJSONArray("tables")
      if ((menu.optJSONArray("tables")?.length() ?: 0) == 0 && cachedTables != null) menu.put("tables", JSONArray(cachedTables.toString()))
      val cachedGroups = trustedStorefrontMenu.optJSONArray("groups") ?: JSONArray()
      val currentGroups = menu.optJSONArray("groups") ?: JSONArray()
      val mergedGroups = JSONArray()
      val seenGroupIds = mutableSetOf<String>()
      for (index in 0 until currentGroups.length()) {
        val group = currentGroups.optJSONObject(index) ?: continue
        val id = group.optString("id", group.optString("groupId")).trim()
        if (id.isBlank() || seenGroupIds.add(id)) mergedGroups.put(group)
      }
      for (index in 0 until cachedGroups.length()) {
        val group = cachedGroups.optJSONObject(index) ?: continue
        val id = group.optString("id", group.optString("groupId")).trim()
        if (id.isBlank() || seenGroupIds.add(id)) mergedGroups.put(group)
      }
      if (mergedGroups.length() > 0) menu.put("groups", mergedGroups)
      trustedStorefrontMenu.optJSONArray("orderNoteGroups")?.let { menu.put("orderNoteGroups", JSONArray(it.toString())) }
    }
    val tableNumber = cleanText(payload.optString("tableNumber", ""), 40)
    if (serviceMode == "instore_dinein") {
      if (tableNumber.isBlank()) return@synchronized CreateResult(400, JSONObject().put("error", "table_required"))
      val configuredTables = menu().optJSONArray("tables") ?: JSONArray()
      val allowedTables = if (configuredTables.length() == 0) (1..20).map(Int::toString).toSet() else
        (0 until configuredTables.length()).mapNotNull { index -> configuredTables.optString(index).trim().takeIf { it.isNotBlank() } }.toSet()
      if (tableNumber !in allowedTables) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_table_number"))
    }
    val config = settings()
    if (!scanEnabled(config) && !staffOrder && !quickInvoiceOrder) return@synchronized CreateResult(403, JSONObject().put("error", "orders_not_accepted"))
    val blacklist = config.optJSONArray("blacklist") ?: JSONArray()
    if (phone.isNotBlank() && (0 until blacklist.length()).any { blacklist.optString(it) == phone }) return@synchronized CreateResult(403, JSONObject().put("error", "phone_blocked"))
    val allOrders = arr("orders"); val deviceId = payload.optString("deviceId", "").take(50)
    if (!deviceId.matches(Regex("[A-Za-z0-9._:-]{1,50}"))) return@synchronized CreateResult(400, JSONObject().put("error", "device_id_required"))
    val clientRequestId = payload.optString("clientRequestId", "").trim().take(50)
    if (clientRequestId.isNotBlank() && !clientRequestId.matches(Regex("[A-Za-z0-9._:-]{1,50}"))) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_request_id"))
    if (clientRequestId.isNotBlank()) {
      val previous = (0 until allOrders.length()).asSequence().mapNotNull { allOrders.optJSONObject(it) }
        .firstOrNull { it.optString("clientRequestId") == clientRequestId && it.optString("deviceId") == deviceId }
      if (previous != null) return@synchronized CreateResult(200, JSONObject().put("success", true).put("idempotent", true).put("order", JSONObject(previous.toString())))
    }
    val captcha = payload.optString("captcha", "").trim()
    if (serviceMode == "remote") {
      val lockState = captchaLockStatus(phone, clientIp)
      val lockedUntil = lockState.optLong("lockedUntil", 0L)
      if (lockedUntil > System.currentTimeMillis()) return@synchronized captchaLockedResult(lockState, lockedUntil)
      if (!captcha.matches(Regex("[0-9]{4}")) || !hasCaptcha(deviceId, captcha)) return@synchronized invalidCaptchaResult(deviceId, phone, clientIp)
      clearCaptchaFailures(phone, clientIp)
    }

    val inputItems = payload.optJSONArray("items") ?: return@synchronized CreateResult(400, JSONObject().put("error", "items_required"))
    if (inputItems.length() !in 1..100) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_items"))
    val products = mutableMapOf<String, JSONObject>()
    fun indexProduct(product: JSONObject, category: JSONObject? = null) {
      val indexed = JSONObject(product.toString())
      if (!indexed.has("categoryId") && category != null) indexed.put("categoryId", category.optString("id", category.optString("categoryId")))
      if (!indexed.has("categoryName") && category != null) indexed.put("categoryName", category.optString("name", category.optString("label")))
      listOf("id", "productId", "code", "name").map { indexed.optString(it).trim() }.filter { it.isNotEmpty() }.forEach { key -> products.putIfAbsent(key, indexed) }
    }
    val menuRoots = listOfNotNull(menu, menu.optJSONObject("data"), menu.optJSONObject("menu"), menu.optJSONObject("payload")?.optJSONObject("state"), menu.optJSONObject("state"), trustedStorefrontMenu)
    for (menuRoot in menuRoots) {
      val categories = menuRoot.optJSONArray("categories") ?: JSONArray()
      for (ci in 0 until categories.length()) {
        val category = categories.optJSONObject(ci) ?: continue
        val items = category.optJSONArray("items") ?: category.optJSONArray("products") ?: category.optJSONArray("menuItems") ?: continue
        for (ii in 0 until items.length()) items.optJSONObject(ii)?.let { product -> indexProduct(product, category) }
      }
      for (key in listOf("products", "items", "menuItems")) {
        val items = menuRoot.optJSONArray(key) ?: continue
        for (ii in 0 until items.length()) items.optJSONObject(ii)?.let { product -> indexProduct(product) }
      }
    }
    val orderItems = JSONArray(); var computedTotal = 0.0; var units = 0
    val orderExtras = menu.optJSONArray("orderExtras") ?: JSONArray()
    for (i in 0 until inputItems.length()) {
      val input = inputItems.optJSONObject(i) ?: return@synchronized CreateResult(400, JSONObject().put("error", "invalid_item"))
      val quantity = input.optInt("quantity", input.optInt("qty", 1))
      if (quantity !in 1..99) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_quantity"))
      if (quickInvoiceOrder) {
        if (inputItems.length() != 1 || quantity != 1) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_quick_invoice_line"))
        val amount = input.optDouble("unitPrice", input.optDouble("amount", Double.NaN))
        if (!amount.isFinite() || amount <= 0.0 || amount > 1_000_000.0) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_quick_invoice_amount"))
        val name = cleanText(input.optString("name", "快速金額"), 60).ifBlank { "快速金額" }
        orderItems.put(JSONObject().put("id", "quick-amount").put("productId", "quick-amount").put("name", name)
          .put("quantity", 1).put("qty", 1).put("unitPrice", amount).put("price", amount).put("printLabel", false)
          .put("customizations", JSONArray()).put("choices", JSONArray()))
        units += 1
        computedTotal += amount
        continue
      }
      if (input.optBoolean("isOrderExtra", false)) {
        val extraId = input.optString("orderExtraId", input.optString("productId", input.optString("id"))).trim()
        val extra = (0 until orderExtras.length()).mapNotNull { orderExtras.optJSONObject(it) }
          .firstOrNull { it.optString("id").trim() == extraId }
          ?: return@synchronized CreateResult(400, JSONObject().put("error", "order_extra_unavailable"))
        val extraName = cleanText(extra.optString("name")); val extraPrice = extra.optDouble("price", Double.NaN)
        if (extraName.isBlank() || !extraPrice.isFinite() || extraPrice <= 0.0) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_order_extra"))
        units += quantity
        orderItems.put(JSONObject().put("id", extraId).put("productId", extraId).put("orderExtraId", extraId)
          .put("isOrderExtra", true).put("printLabel", false).put("name", extraName).put("quantity", quantity).put("qty", quantity)
          .put("unitPrice", extraPrice).put("price", extraPrice).put("customizations", JSONArray()).put("choices", JSONArray()))
        computedTotal += extraPrice * quantity
        continue
      }
      val productId = input.optString("productId", input.optString("id", input.optString("code", ""))).take(100)
      val product = products[productId] ?: products[input.optString("name").trim()]
        ?: return@synchronized CreateResult(400, JSONObject().put("error", "product_unavailable").put("reason", "product_not_found"))
      val available = product.opt("available") ?: product.opt("isAvailable") ?: product.opt("enabled") ?: product.opt("active")
      val unavailableStatus = product.optString("status").lowercase() in setOf("disabled", "soldout", "sold_out", "unavailable", "停售", "售罄", "禁賣")
      val unavailableFlag = when (available) {
        is Boolean -> !available
        is Number -> available.toInt() == 0
        is String -> available.trim().lowercase() in setOf("false", "0", "no", "off", "disabled", "soldout", "sold_out", "unavailable", "停售", "售罄", "禁賣")
        else -> false
      }
      val basePrice = product.optDouble("price", product.optDouble("amount", product.optDouble("unitPrice", 0.0)))
      val unavailableReason = when {
        !product.optBoolean("active", true) || !product.optBoolean("available", true) -> "product_inactive"
        product.optBoolean("isMarketPrice", false) || product.optBoolean("isVariablePrice", false) -> "variable_price_product"
        product.optBoolean("soldOut", false) || product.optBoolean("soldout", false) || product.optBoolean("unavailable", false) || unavailableFlag || unavailableStatus -> "product_sold_out"
        isTimePriced(product) -> "time_priced_product"
        basePrice <= 0.0 -> "invalid_product_price"
        else -> null
      }
      if (unavailableReason != null) return@synchronized CreateResult(400, JSONObject().put("error", "product_unavailable").put("reason", unavailableReason))
      units += quantity
      val groups = customizationGroups(menu, product)
      val suppliedCustomizations = input.optJSONArray("customizations")
      val customizations = suppliedCustomizations?.takeIf { it.length() > 0 } ?: input.optJSONArray("choices") ?: JSONArray()
      val normalizedCustomizations = JSONArray(); val paidCustomizations = mutableListOf<JSONObject>()
      val selectedCounts = mutableMapOf<String, Int>()
      var discountCustomizationTotal = 0.0
      for (oi in 0 until customizations.length()) {
        val selected = customizations.optJSONObject(oi) ?: return@synchronized CreateResult(400, JSONObject().put("error", "invalid_customization"))
        val requestedGroupName = selected.optString("group").trim(); val requestedGroupId = selected.optString("groupId").trim()
        val requestedChoiceName = selected.optString("name").trim(); val requestedOptionId = selected.optString("optionId").trim()
        var matched: JSONObject? = null; var groupId = ""; var groupName = ""; var optionId = ""; var choiceName = ""
        for (group in groups) {
          val currentGroupName = group.optString("name", group.optString("title", group.optString("label")))
          val currentGroupId = group.optString("id", group.optString("groupId", group.optString("customizationId"))).trim()
          if (requestedGroupId.isNotEmpty()) { if (currentGroupId != requestedGroupId) continue }
          else if (currentGroupName != requestedGroupName) continue
          val choices = group.optJSONArray("choices") ?: group.optJSONArray("options") ?: group.optJSONArray("items") ?: JSONArray()
          for (ch in 0 until choices.length()) {
            val choice = choices.optJSONObject(ch) ?: continue
            val currentOptionId = choice.optString("id", choice.optString("optionId", choice.optString("choiceId"))).trim()
            val currentChoiceName = choice.optString("label", choice.optString("name", choice.optString("title")))
            val sameChoice = if (requestedOptionId.isNotEmpty()) currentOptionId == requestedOptionId else currentChoiceName == requestedChoiceName
            if (sameChoice) {
              matched = choice; groupId = currentGroupId; groupName = currentGroupName
              optionId = currentOptionId; choiceName = currentChoiceName; break
            }
          }
          if (matched != null) break
        }
        val choice = matched ?: return@synchronized CreateResult(400, JSONObject().put("error", "customization_unavailable"))
        val groupKey = groupId.ifBlank { groupName }
        selectedCounts[groupKey] = (selectedCounts[groupKey] ?: 0) + 1
        val choicePrice = choice.optDouble("price", choice.optDouble("extraPrice", choice.optDouble("addPrice", 0.0)))
        if (!choicePrice.isFinite() || choicePrice < -100000.0 || choicePrice > 100000.0) {
          return@synchronized CreateResult(400, JSONObject().put("error", "invalid_item_price"))
        }
        val normalizedChoice = JSONObject().put("group", cleanText(groupName)).put("groupId", cleanText(groupId))
          .put("name", cleanText(choiceName)).put("optionId", cleanText(optionId)).put("price", choicePrice).put("quantity", 1)
        if (choicePrice > 0.0) paidCustomizations += normalizedChoice else {
          normalizedCustomizations.put(normalizedChoice)
          if (choicePrice < 0.0) discountCustomizationTotal += choicePrice
        }
      }
      for (group in groups) {
        val name = group.optString("name", group.optString("title", group.optString("label")))
        val id = group.optString("id", group.optString("groupId", name)); val count = selectedCounts[id] ?: 0
        val multiple = if (group.has("multi")) group.optBoolean("multi", false) else group.optBoolean("multiple", group.optBoolean("isMultiple", group.optString("mode").lowercase() in setOf("multiple", "multi", "checkbox", "multi_select")))
        val declaredMaximum = group.optInt("maxSelect", group.optInt("maxSelections", group.optInt("max", 0)))
        val maximum = if (declaredMaximum > 0) { if (multiple) declaredMaximum else minOf(declaredMaximum, 1) } else if (multiple) 99 else 1
        if (maximum > 0 && count > maximum) return@synchronized CreateResult(400, JSONObject().put("error", "customization_count_invalid"))
      }
      if (basePrice < 0 || basePrice > 100000) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_item_price"))
      if (basePrice + discountCustomizationTotal < 0.0) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_item_price"))
      val canonicalProductId = product.optString("id", product.optString("productId", product.optString("code", productId))).trim()
      if (canonicalProductId.length !in 1..50) return@synchronized CreateResult(400, JSONObject().put("error", "product_id_too_long"))
      val printsLabel = product.optBoolean("printLabel", product.optBoolean("printLabels", product.optBoolean("printSticker", true)))
      val serverLine = JSONObject().put("id", canonicalProductId).put("productId", canonicalProductId).put("name", cleanText(product.optString("name", input.optString("name"))))
        .put("quantity", quantity).put("qty", quantity).put("unitPrice", basePrice).put("price", basePrice)
        .put("printLabel", printsLabel).put("customizations", normalizedCustomizations).put("choices", JSONArray(normalizedCustomizations.toString()))
      orderItems.put(serverLine); computedTotal += (basePrice + discountCustomizationTotal) * quantity
      paidCustomizations.forEachIndexed { paidIndex, selected ->
        val addonPrice = selected.optDouble("price", 0.0)
        if (!addonPrice.isFinite() || addonPrice <= 0.0 || addonPrice > 100000.0) {
          return@synchronized CreateResult(400, JSONObject().put("error", "invalid_item_price"))
        }
        val addonId = "${canonicalProductId}_addon_${i + 1}_${paidIndex + 1}"
        orderItems.put(JSONObject().put("id", addonId).put("productId", addonId).put("itemId", addonId)
          .put("sourceProductId", canonicalProductId).put("isPaidCustomization", true)
          .put("customizationGroup", selected.optString("group")).put("name", selected.optString("name"))
          .put("quantity", quantity).put("qty", quantity).put("unitPrice", addonPrice).put("price", addonPrice)
          .put("printLabel", false).put("customizations", JSONArray()).put("choices", JSONArray()))
        computedTotal += addonPrice * quantity
      }
    }
    val orderNoteGroups = if (quickInvoiceOrder) JSONArray() else menu.optJSONArray("orderNoteGroups") ?: JSONArray()
    val suppliedOrderNoteSelections = payload.optJSONArray("orderNoteSelections") ?: JSONArray()
    val noteCounts = mutableMapOf<String, Int>()
    val validatedOrderNoteSelections = JSONArray()
    val freeOrderNoteLabels = mutableListOf<String>()
    for (selectionIndex in 0 until suppliedOrderNoteSelections.length()) {
      val selection = suppliedOrderNoteSelections.optJSONObject(selectionIndex)
        ?: return@synchronized CreateResult(400, JSONObject().put("error", "invalid_order_note_selection"))
      val requestedGroupId = selection.optString("groupId").trim()
      val requestedOptionId = selection.optString("optionId").trim()
      val group = (0 until orderNoteGroups.length()).mapNotNull { orderNoteGroups.optJSONObject(it) }
        .firstOrNull { it.optString("id", it.optString("groupId")).trim() == requestedGroupId }
        ?: return@synchronized CreateResult(400, JSONObject().put("error", "order_note_unavailable"))
      val options = group.optJSONArray("options") ?: group.optJSONArray("choices") ?: group.optJSONArray("items") ?: JSONArray()
      val option = (0 until options.length()).mapNotNull { options.optJSONObject(it) }
        .firstOrNull { it.optString("id", it.optString("optionId")).trim() == requestedOptionId }
        ?: return@synchronized CreateResult(400, JSONObject().put("error", "order_note_unavailable"))
      if (!option.optBoolean("active", true) || option.optBoolean("soldOut", false) || option.optBoolean("unavailable", false)) {
        return@synchronized CreateResult(400, JSONObject().put("error", "order_note_unavailable"))
      }
      val groupId = group.optString("id", group.optString("groupId")).trim()
      val groupName = cleanText(group.optString("name", "整單備註"))
      val optionId = option.optString("id", option.optString("optionId")).trim()
      val optionName = cleanText(option.optString("name", option.optString("label")))
      val price = option.optDouble("price", option.optDouble("extraPrice", 0.0))
      if (optionId.isBlank() || optionName.isBlank() || !price.isFinite() || price < 0.0 || price > 100000.0) {
        return@synchronized CreateResult(400, JSONObject().put("error", "invalid_order_note_price"))
      }
      val groupKey = groupId.ifBlank { groupName }
      noteCounts[groupKey] = (noteCounts[groupKey] ?: 0) + 1
      validatedOrderNoteSelections.put(JSONObject().put("groupId", groupId).put("groupName", groupName)
        .put("optionId", optionId).put("optionName", optionName).put("price", price))
      if (price > 0.0) {
        units += 1
        orderItems.put(JSONObject().put("id", "order_note_${selectionIndex + 1}")
          .put("productId", "order_note_${selectionIndex + 1}").put("itemId", "order_note_${selectionIndex + 1}")
          .put("isOrderExtra", true).put("isOrderNoteExtra", true).put("customizationGroup", groupName)
          .put("name", "$groupName：$optionName").put("quantity", 1).put("qty", 1).put("unitPrice", price)
          .put("price", price).put("printLabel", false).put("customizations", JSONArray()).put("choices", JSONArray()))
        computedTotal += price
      } else {
        freeOrderNoteLabels += "$groupName：$optionName"
      }
    }
    for (index in 0 until orderNoteGroups.length()) {
      val group = orderNoteGroups.optJSONObject(index) ?: continue
      val id = group.optString("id", group.optString("groupId")).trim()
      val name = group.optString("name", "整單備註")
      val count = noteCounts[id.ifBlank { name }] ?: 0
      val required = group.optBoolean("required", false)
      val minimum = group.optInt("minSelect", if (required) 1 else 0).coerceAtLeast(0)
      val multi = group.optBoolean("multi", group.optBoolean("multiple", false))
      val declaredMaximum = group.optInt("maxSelect", group.optInt("maxSelections", 0))
      val maximum = if (declaredMaximum > 0) declaredMaximum else if (multi) Int.MAX_VALUE else 1
      if (count < minimum || count > maximum) return@synchronized CreateResult(400, JSONObject().put("error", "order_note_selection_count_invalid"))
    }
    val unitCap = config.optInt("maxOrderUnits", 15)
    val amountCap = config.optInt("maxOrderAmount", 1500).let { if (it <= 0) Int.MAX_VALUE else it }
    if (!staffOrder && !quickInvoiceOrder && units > unitCap) return@synchronized CreateResult(400, JSONObject().put("error", "order_units_exceed_limit").put("maxOrderUnits", unitCap))
    if (computedTotal <= 0 || (!staffOrder && !quickInvoiceOrder && computedTotal > amountCap)) return@synchronized CreateResult(400, JSONObject().put("error", "order_total_exceeds_limit").put("maxOrderAmount", amountCap))
    if (serviceMode == "remote" && !consumeCaptcha(deviceId, captcha)) return@synchronized invalidCaptchaResult(deviceId, phone, clientIp)
    val orderId = UUID.randomUUID().toString().replace("-", "").take(12)
    val orderType = when (serviceMode) { "remote" -> "REMOTE"; "instore_dinein" -> "DINE_IN"; else -> "TAKEOUT" }
    val sourceType = when (serviceMode) { "remote" -> "remote"; "instore_dinein" -> "dine_in"; else -> "takeout" }
    val baseSourceLabel = when { staffOrder -> "現場代點"; quickInvoiceOrder -> "快速金額開票"; else -> when (serviceMode) { "remote" -> "遠端點餐"; "instore_dinein" -> "桌邊掃碼"; else -> "線上外帶" } }
    val now = java.time.Instant.now()
    val twoHoursAgo = now.minusSeconds(2 * 60 * 60L)
    val isAdditionalOrder = (phone.isNotBlank() || serviceMode == "instore_dinein") && (0 until allOrders.length()).any { index ->
      val old = allOrders.optJSONObject(index) ?: return@any false
      val oldPhone = old.optString("phoneNumber").ifBlank { old.optString("phone") }.trim()
      val createdAt = runCatching { java.time.Instant.parse(old.optString("createdAt")) }.getOrNull() ?: return@any false
      val inRecentWindow = !createdAt.isBefore(twoHoursAgo) && !createdAt.isAfter(now)
      val sameCustomer = phone.isNotBlank() && oldPhone == phone
      val sameActiveTable = serviceMode == "instore_dinein" && old.optString("serviceMode") == "instore_dinein" &&
        old.optString("tableNumber").trim() == tableNumber && old.optString("status") in setOf("pending", "preparing", "ready")
      inRecentWindow && (sameCustomer || sameActiveTable)
    }
    val submittedNoteRaw = payload.optString("note", payload.optString("remarks", ""))
      .replace(Regex("[\\u0000-\\u001f\\u007f]"), " ").replace(Regex("\\s+"), " ").trim()
    val submittedNote = submittedNoteRaw.take(if (wifiLocalOrder) 300 else 50)
    val uniqueFreeNotes = freeOrderNoteLabels.map { "整單備註：$it" }.filterNot { submittedNote.contains(it) }
    val completeNote = (uniqueFreeNotes + submittedNote).filter { it.isNotBlank() }.joinToString("；").take(if (wifiLocalOrder) 300 else 50)
    val orderNote = if (wifiLocalOrder) (if (isAdditionalOrder) listOf("【追加訂單】", completeNote).filter { it.isNotBlank() }.joinToString(" ") else completeNote).take(300)
      else cleanText(if (isAdditionalOrder) listOf("【追加訂單】", completeNote).filter { it.isNotBlank() }.joinToString(" ") else completeNote)
    val sourceLabel = if (isAdditionalOrder) "【追加訂單】$baseSourceLabel" else baseSourceLabel
    val orderPhone = if (phone.isNotBlank()) phone else "店內顧客"
    val requestedCarrierId = cleanText(payload.optString("carrierId", ""), 8).uppercase(Locale.ROOT)
    if (requestedCarrierId.isNotEmpty() && !requestedCarrierId.matches(Regex("/[A-Z0-9.+-]{7}"))) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_carrier_id"))
    val invoiceType = payload.optString("invoiceType", "paper")
    if (invoiceType !in setOf("paper", "mobile_carrier", "company", "donation")) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_invoice_type"))
    val buyerTaxId = cleanText(payload.optString("buyerTaxId", ""), 8)
    val donationCode = cleanText(payload.optString("donationCode", ""), 7)
    if (buyerTaxId.isNotBlank() && !buyerTaxId.matches(Regex("[0-9]{8}"))) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_buyer_tax_id"))
    if (donationCode.isNotBlank() && !donationCode.matches(Regex("[0-9]{3,7}"))) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_donation_code"))
    if (invoiceType == "mobile_carrier" && requestedCarrierId.isBlank()) return@synchronized CreateResult(400, JSONObject().put("error", "carrier_id_required"))
    if (invoiceType == "company" && buyerTaxId.isBlank()) return@synchronized CreateResult(400, JSONObject().put("error", "buyer_tax_id_required"))
    if (invoiceType == "donation" && donationCode.isBlank()) return@synchronized CreateResult(400, JSONObject().put("error", "donation_code_required"))
    val carrierId = requestedCarrierId
    val ticketNumber = when {
      staffOrder && serviceMode == "instore_dinein" -> "內用 ${nextDailyTicketNumber("staff_dinein_ticket")}號"
      staffOrder -> "外帶 ${nextDailyTicketNumber("staff_takeout_ticket")}號"
      quickInvoiceOrder -> "金額單 ${nextDailyTicketNumber("quick_invoice_ticket")}號"
      serviceMode == "remote" -> "線上點餐 ${nextDailyTicketNumber("online_qr_ticket")}號"
      wifiLocalOrder && serviceMode == "instore_dinein" -> "內用 ${nextDailyTicketNumber("wifi_local_dinein_ticket")}號"
      wifiLocalOrder && serviceMode == "instore_takeout" -> "外帶 ${nextDailyTicketNumber("wifi_local_takeout_ticket")}號"
      operationMode() == "single" && serviceMode == "instore_dinein" -> "內用 ${nextDailyTicketNumber("dinein_qr_ticket")}號"
      operationMode() == "single" && serviceMode == "instore_takeout" -> "外帶 ${nextDailyTicketNumber("takeout_qr_ticket")}號"
      else -> ""
    }
    val pickupTime = cleanText(payload.optString("pickupTime").ifBlank { payload.optString("scheduledTime") })
    val order = JSONObject().put("id", orderId).put("orderId", orderId).put("orderType", orderType)
      .put("source", if (staffOrder) "staff_order" else if (quickInvoiceOrder) "quick_invoice" else if (wifiLocalOrder) "wifi_local" else "qr_remote").put("sourceType", if (staffOrder || quickInvoiceOrder) baseSourceLabel else sourceType)
      .put("sourceLabel", if (staffOrder || quickInvoiceOrder) baseSourceLabel else if (wifiLocalOrder) "店內 Wi-Fi $baseSourceLabel" else sourceLabel).put("status", if (autoAccept) "preparing" else "pending")
      .put("orderNumber", ticketNumber).put("shortOrderId", ticketNumber).put("queueNumber", ticketNumber).put("ticketNumber", ticketNumber)
      .put("phone", cleanText(orderPhone, 20)).put("phoneNumber", cleanText(orderPhone, 20)).put("customerPhone", cleanText(orderPhone, 20))
      .put("deviceId", deviceId).put("pickupTime", pickupTime).put("scheduledTime", pickupTime)
      .put("serviceMode", serviceMode).put("tableNumber", tableNumber).put("carrierId", carrierId).put("invoiceType", invoiceType)
      .put("buyerTaxId", buyerTaxId).put("donationCode", donationCode).put("clientRequestId", clientRequestId)
      .put("isAdditionalOrder", isAdditionalOrder).put("note", orderNote).put("remarks", orderNote).put("orderNote", orderNote)
      .put("ticketNumber", ticketNumber).put("items", orderItems).put("orderNoteSelections", validatedOrderNoteSelections)
      .put("total", computedTotal).put("amount", computedTotal).put("units", units).put("createdAt", now.toString())
    if (staffOrder || quickInvoiceOrder) order.put("paymentStatus", "unpaid").put("paid", false)
    if (customerName.isNotBlank()) order.put("customerName", customerName)
    allOrders.put(order); putArr("orders", allOrders)
    CreateResult(201, JSONObject().put("success", true).put("order", order))
  }

  fun removeOrder(id: String): Boolean = synchronized(lock) {
    val all = arr("orders"); val kept = org.json.JSONArray(); var removed = false
    for (i in 0 until all.length()) { val item = all.optJSONObject(i) ?: continue; if (item.optString("id") == id) removed = true else kept.put(item) }
    if (removed) putArr("orders", kept); removed
  }

  private fun nextDailyTicketNumber(counter: String): String {
    val today = LocalDate.now(ZoneId.of("Asia/Taipei")).toString()
    val start = 1
    val dayKey = "${counter}_day"
    val nextKey = "${counter}_next"
    val next = if (prefs.getString(dayKey, "") == today) prefs.getInt(nextKey, start) else start
    check(prefs.edit().putString(dayKey, today).putInt(nextKey, next + 1).commit()) { "Could not persist the daily QR order counter" }
    return next.toString().padStart(3, '0')
  }

  private fun formatDineInTableNumber(value: String): String {
    val table = value.trim()
    if (table.endsWith("桌")) return table
    return if (table.endsWith("號")) "${table}桌" else if (table.matches(Regex("[0-9]+"))) "${table}號桌" else "${table}桌"
  }

  /** Imports an operator-supplied delivery order; it does not read another app's screen or events. */
  fun importDeliveryOrder(payload: JSONObject): JSONObject = synchronized(lock) {
    val platform = when (payload.optString("source").trim().lowercase(Locale.ROOT)) {
      "uber", "uber eats", "uber_eats", "ubereats" -> "uber"
      "foodpanda", "food panda" -> "foodpanda"
      else -> return@synchronized JSONObject().put("ok", false).put("error", "unsupported_source")
    }
    if (!deliveryPlatformEnabled(platform)) {
      return@synchronized JSONObject().put("ok", false).put("error", "source_disabled")
    }

    val rawPlatformId = payload.optString("platformOrderId", payload.optString("orderId")).trim()
    if (!rawPlatformId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}")) ||
      rawPlatformId.uppercase(Locale.ROOT).startsWith("TEST")) {
      return@synchronized JSONObject().put("ok", false).put("error", "invalid_platform_order_id")
    }
    val platformOrderId = rawPlatformId
    val itemsInput = payload.optJSONArray("items")
      ?: return@synchronized JSONObject().put("ok", false).put("error", "items_required")
    if (itemsInput.length() !in 1..100) {
      return@synchronized JSONObject().put("ok", false).put("error", "invalid_items")
    }

    val items = JSONArray()
    var computedTotal = 0.0
    var units = 0
    for (index in 0 until itemsInput.length()) {
      val input = itemsInput.optJSONObject(index)
        ?: return@synchronized JSONObject().put("ok", false).put("error", "invalid_item")
      val name = cleanImportText(input.optString("name", input.optString("productName")), 120)
      val quantity = input.optInt("quantity", input.optInt("qty", 0))
      val unitPrice = input.optDouble("unitPrice", input.optDouble("price", Double.NaN))
      if (name.isBlank() || quantity !in 1..99 || !unitPrice.isFinite() || unitPrice !in 0.0..100_000.0) {
        return@synchronized JSONObject().put("ok", false).put("error", "invalid_item_fields")
      }

      val customizationsInput = input.optJSONArray("customizations") ?: input.optJSONArray("choices") ?: JSONArray()
      if (customizationsInput.length() > 50) {
        return@synchronized JSONObject().put("ok", false).put("error", "too_many_customizations")
      }
      val customizations = JSONArray()
      var customizationTotal = 0.0
      for (optionIndex in 0 until customizationsInput.length()) {
        val option = customizationsInput.opt(optionIndex)
        val normalized = when (option) {
          is JSONObject -> {
            val optionPrice = option.optDouble("price", 0.0)
            val optionName = cleanImportText(option.optString("name", option.optString("label")), 120)
            if (!optionPrice.isFinite() || optionPrice !in -100_000.0..100_000.0 || optionName.isBlank()) {
              return@synchronized JSONObject().put("ok", false).put("error", "invalid_customization")
            }
            customizationTotal += optionPrice
            JSONObject().put("group", cleanImportText(option.optString("group"), 80))
              .put("name", optionName).put("price", optionPrice)
          }
          is String -> {
            val optionName = cleanImportText(option, 120)
            if (optionName.isBlank()) return@synchronized JSONObject().put("ok", false).put("error", "invalid_customization")
            JSONObject().put("group", "").put("name", optionName).put("price", 0.0)
          }
          else -> return@synchronized JSONObject().put("ok", false).put("error", "invalid_customization")
        }
        customizations.put(normalized)
      }
      val effectiveUnitPrice = unitPrice + customizationTotal
      if (!effectiveUnitPrice.isFinite() || effectiveUnitPrice < 0.0) {
        return@synchronized JSONObject().put("ok", false).put("error", "invalid_item_total")
      }
      units += quantity
      if (units > 1000) return@synchronized JSONObject().put("ok", false).put("error", "too_many_units")
      computedTotal += effectiveUnitPrice * quantity
      if (!computedTotal.isFinite() || computedTotal > 1_000_000.0) {
        return@synchronized JSONObject().put("ok", false).put("error", "invalid_total")
      }
      val itemId = cleanImportText(input.optString("id", "${platformOrderId}_$index"), 100)
      val productId = cleanImportText(input.optString("productId", input.optString("id")), 100)
      items.put(JSONObject().put("id", itemId).put("productId", productId).put("name", name)
        .put("quantity", quantity).put("qty", quantity).put("unitPrice", unitPrice).put("price", unitPrice)
        .put("customizations", customizations).put("choices", JSONArray(customizations.toString())))
    }

    val total = payload.optDouble("total", Double.NaN)
    if (!total.isFinite() || total <= 0.0 || total > 1_000_000.0) {
      return@synchronized JSONObject().put("ok", false).put("error", "invalid_total")
    }
    if (kotlin.math.abs(total - computedTotal) > 0.01) {
      return@synchronized JSONObject().put("ok", false).put("error", "total_mismatch")
    }

    val now = System.currentTimeMillis()
    val duplicateKey = identityHash("external-order", "$platform:$platformOrderId")
    val duplicateLocks = obj("external_order_locks")
    duplicateLocks.keys().asSequence().toList().forEach { key ->
      if (duplicateLocks.optLong(key, 0L) <= now - 24L * 60 * 60 * 1000) duplicateLocks.remove(key)
    }
    val existing = arr("orders")
    if (duplicateLocks.optLong(duplicateKey, 0L) > now - 24L * 60 * 60 * 1000 ||
      (0 until existing.length()).any { index ->
        val previous = existing.optJSONObject(index) ?: return@any false
        val createdAt = runCatching { java.time.Instant.parse(previous.optString("createdAt")).toEpochMilli() }.getOrDefault(0L)
        previous.optString("source") == platform && previous.optString("platformOrderId") == platformOrderId &&
          createdAt > now - 24L * 60 * 60 * 1000 && createdAt <= now
      }) {
      return@synchronized JSONObject().put("ok", false).put("error", "duplicate_order_24h")
    }

    val createdAt = java.time.Instant.ofEpochMilli(now).toString()
    val sourceLabel = if (platform == "uber") "Uber Eats" else "foodpanda"
    val orderId = "DLV${UUID.randomUUID().toString().replace("-", "").take(12)}"
    val order = JSONObject().put("id", orderId).put("orderId", orderId).put("orderType", "DELIVERY")
      .put("source", platform).put("sourceType", "MANUAL_IMPORT").put("sourceLabel", sourceLabel)
      .put("platformOrderId", platformOrderId).put("status", "pending").put("autoAccept", false)
      .put("phone", "外送平台顧客").put("phoneNumber", "外送平台顧客")
      .put("pickupTime", cleanImportText(payload.optString("pickupTime"), 80)).put("serviceMode", "delivery")
      .put("note", cleanImportText(payload.optString("note"), 200)).put("items", items)
      .put("total", total).put("amount", total).put("units", units)
      .put("createdAt", createdAt).put("updatedAt", createdAt).put("capturedAt", createdAt)
    val allOrders = JSONArray(existing.toString()).put(order)
    duplicateLocks.put(duplicateKey, now)
    if (!prefs.edit().putString("orders", allOrders.toString())
        .putString("external_order_locks", duplicateLocks.toString()).commit()) {
      return@synchronized JSONObject().put("ok", false).put("error", "local_save_failed")
    }
    JSONObject().put("ok", true).put("order", JSONObject(order.toString()))
  }

  private fun cleanImportText(value: String?, limit: Int): String =
    (value ?: "").replace(Regex("[\\u0000-\\u001f\\u007f]"), " ").replace(Regex("\\s+"), " ").trim().take(limit.coerceIn(0, 200))

  /** Imports one Worker-queued QR order while retaining its server identity and customer ticket. */
  fun importPendingCloudOrder(source: JSONObject): JSONObject = synchronized(lock) {
    val cloudId = source.optString("id").ifBlank { source.optString("orderId") }.trim()
    if (!cloudId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,199}"))) {
      return@synchronized JSONObject().put("ok", false).put("error", "invalid_cloud_order_id")
    }
    val localOrderId = if (cloudId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) cloudId else {
      val digest = MessageDigest.getInstance("SHA-256").digest(cloudId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }.take(24)
      "QRO$digest"
    }
    val allOrders = arr("orders")
    val existing = (0 until allOrders.length()).asSequence().mapNotNull { allOrders.optJSONObject(it) }
      .firstOrNull { it.optString("id") == localOrderId || it.optString("cloudOrderId") == cloudId || it.optString("clientRequestId") == cloudId }
    if (existing != null) return@synchronized JSONObject().put("ok", true).put("duplicate", true)
      .put("order", JSONObject(existing.toString()))

    val rawMode = source.optString("mode").ifBlank { source.optString("serviceMode") }.trim().lowercase(Locale.ROOT)
    val serviceMode = when (rawMode) {
      "remote", "qr_remote" -> "remote"
      "dinein", "dine_in", "instore_dinein" -> "instore_dinein"
      "takeout", "instore_takeout" -> "instore_takeout"
      else -> return@synchronized JSONObject().put("ok", false).put("error", "invalid_cloud_order_mode")
    }
    val inputItems = source.optJSONArray("items")
      ?: return@synchronized JSONObject().put("ok", false).put("error", "items_required")
    if (inputItems.length() !in 1..100) return@synchronized JSONObject().put("ok", false).put("error", "invalid_items")
    val items = JSONArray()
    var units = 0
    var computedTotal = 0.0
    for (index in 0 until inputItems.length()) {
      val input = inputItems.optJSONObject(index)
        ?: return@synchronized JSONObject().put("ok", false).put("error", "invalid_item")
      val name = cleanImportText(input.optString("name", input.optString("productName")), 120)
      val quantity = input.optInt("quantity", input.optInt("qty", 0))
      val unitPrice = input.optDouble("unitPrice", input.optDouble("price", Double.NaN))
      if (name.isBlank() || quantity !in 1..99 || !unitPrice.isFinite() || unitPrice !in 0.0..100_000.0) {
        return@synchronized JSONObject().put("ok", false).put("error", "invalid_item_fields")
      }
      val customizations = input.optJSONArray("customizations") ?: input.optJSONArray("choices") ?: JSONArray()
      if (customizations.length() > 50) return@synchronized JSONObject().put("ok", false).put("error", "too_many_customizations")
      val itemId = cleanImportText(input.optString("id", input.optString("productId", "${localOrderId}_$index")), 100)
      val copy = JSONObject(input.toString()).put("id", itemId).put("productId", input.optString("productId", itemId))
        .put("name", name).put("quantity", quantity).put("qty", quantity).put("unitPrice", unitPrice).put("price", unitPrice)
        .put("customizations", JSONArray(customizations.toString())).put("choices", JSONArray(customizations.toString()))
      items.put(copy)
      units += quantity
      if (units > 1000) return@synchronized JSONObject().put("ok", false).put("error", "too_many_units")
      val customizationTotal = (0 until customizations.length()).sumOf { optionIndex ->
        val option = customizations.optJSONObject(optionIndex)
        option?.optDouble("price", 0.0)?.takeIf { it.isFinite() } ?: 0.0
      }
      computedTotal += (unitPrice + customizationTotal) * quantity
    }
    val suppliedTotal = source.optDouble("total", source.optDouble("amount", Double.NaN))
    val total = if (suppliedTotal.isFinite()) suppliedTotal else computedTotal
    if (!total.isFinite() || total <= 0.0 || total > 1_000_000.0 || !computedTotal.isFinite()) {
      return@synchronized JSONObject().put("ok", false).put("error", "invalid_total")
    }
    val now = System.currentTimeMillis()
    val createdAt = when (val raw = source.opt("createdAt")) {
      is Number -> runCatching { java.time.Instant.ofEpochMilli(raw.toLong()).toString() }.getOrDefault(java.time.Instant.ofEpochMilli(now).toString())
      is String -> raw.toLongOrNull()?.let { millis -> runCatching { java.time.Instant.ofEpochMilli(millis).toString() }.getOrNull() }
        ?: runCatching { java.time.Instant.parse(raw).toString() }.getOrDefault(java.time.Instant.ofEpochMilli(now).toString())
      else -> java.time.Instant.ofEpochMilli(now).toString()
    }
    val config = engineerConfig()
    val autoAccept = config.optBoolean("autoAcceptOrders", true)
    val ticketNumber = cleanImportText(source.optString("orderNumber"), 80).ifBlank {
      when {
        serviceMode == "remote" -> "線上點餐 ${nextDailyTicketNumber("online_qr_ticket")}號"
        operationMode() == "single" && serviceMode == "instore_dinein" -> "內用 ${nextDailyTicketNumber("dinein_qr_ticket")}號"
        operationMode() == "single" && serviceMode == "instore_takeout" -> "外帶 ${nextDailyTicketNumber("takeout_qr_ticket")}號"
        else -> ""
      }
    }
    val orderType = when (serviceMode) { "remote" -> "REMOTE"; "instore_dinein" -> "DINE_IN"; else -> "TAKEOUT" }
    val sourceType = when (serviceMode) { "remote" -> "remote"; "instore_dinein" -> "dine_in"; else -> "takeout" }
    val sourceLabel = when (serviceMode) { "remote" -> "遠端點餐"; "instore_dinein" -> "現場內用"; else -> "現場外帶" }
    val phone = cleanImportText(source.optString("phone").ifBlank { source.optString("phoneNumber") }, 20)
      .ifBlank { if (serviceMode == "remote") "" else "店內顧客" }
    val pickupTime = cleanImportText(source.optString("pickupTime").ifBlank { source.optString("scheduledTime") }, 80)
    val note = cleanImportText(source.optString("note").ifBlank { source.optString("remarks") }, 200)
    val tableNumber = cleanImportText(source.optString("tableNumber"), 40)
    if (serviceMode == "instore_dinein" && tableNumber.isBlank()) {
      return@synchronized JSONObject().put("ok", false).put("error", "table_required")
    }
    val order = JSONObject().put("id", localOrderId).put("orderId", localOrderId).put("cloudOrderId", cloudId)
      .put("clientRequestId", source.optString("clientRequestId").ifBlank { cloudId })
      .put("orderType", orderType).put("source", "qr_remote").put("sourceType", sourceType).put("sourceLabel", sourceLabel)
      .put("status", if (autoAccept) "preparing" else "pending").put("autoAccept", autoAccept)
      .put("orderNumber", ticketNumber).put("shortOrderId", ticketNumber).put("queueNumber", ticketNumber).put("ticketNumber", ticketNumber)
      .put("phone", phone).put("phoneNumber", phone).put("customerPhone", phone).put("pickupTime", pickupTime).put("scheduledTime", pickupTime)
      .put("serviceMode", serviceMode).put("tableNumber", tableNumber).put("note", note).put("remarks", note).put("orderNote", note)
      .put("items", items).put("total", total).put("amount", total).put("units", units).put("createdAt", createdAt)
      .put("updatedAt", java.time.Instant.ofEpochMilli(now).toString())
    allOrders.put(order)
    if (!prefs.edit().putString("orders", allOrders.toString()).commit()) {
      return@synchronized JSONObject().put("ok", false).put("error", "local_save_failed")
    }
    JSONObject().put("ok", true).put("duplicate", false).put("order", JSONObject(order.toString()))
  }

  fun isCloudPendingOrderHandled(id: String): Boolean = synchronized(lock) {
    val handled = arr("cloud_pending_order_ids")
    (0 until handled.length()).any { handled.optString(it) == id }
  }

  fun markCloudPendingOrderHandled(id: String): Boolean = synchronized(lock) {
    if (!id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,199}"))) return@synchronized false
    val handled = arr("cloud_pending_order_ids")
    if ((0 until handled.length()).any { handled.optString(it) == id }) return@synchronized true
    handled.put(id)
    prefs.edit().putString("cloud_pending_order_ids", handled.toString()).commit()
  }

  fun updateStatus(id: String, status: String, blockPhone: Boolean = false): JSONObject? = synchronized(lock) {
    if (status !in setOf("preparing", "ready", "rejected", "cancelled", "canceled")) return@synchronized null
    val all = arr("orders")
    for (i in 0 until all.length()) {
      val item = all.optJSONObject(i) ?: continue
      if (item.optString("id") != id) continue
      if (status in setOf("cancelled", "canceled") && operationMode() != "single" && item.optString("serviceMode") != "delivery") return@synchronized null
      if (status == "preparing" && item.optString("status") !in setOf("pending", "preparing")) return@synchronized null
      if (status == "rejected" && item.optString("status") != "pending") return@synchronized null
      if (status == "ready" && item.optString("status") !in setOf("preparing", "ready")) return@synchronized null
      if (status in setOf("cancelled", "canceled") && item.optString("status") !in setOf("preparing", "ready")) return@synchronized null
      item.put("status", status).put("updatedAt", java.time.Instant.now().toString())
      if (status == "rejected") item.put("rejectionReason", "store_rejected")
      if (blockPhone) {
        val config = settings(); val blacklist = config.optJSONArray("blacklist") ?: JSONArray(); val phone = item.optString("phone")
        if ((0 until blacklist.length()).none { blacklist.optString(it) == phone }) blacklist.put(phone)
        config.put("blacklist", blacklist); putObj("settings", config)
      }
      putArr("orders", all); return@synchronized JSONObject(item.toString())
    }
    null
  }
  fun markOrderPaid(id: String, payment: JSONObject): JSONObject? = synchronized(lock) {
    if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@synchronized null
    val all = arr("orders")
    for (i in 0 until all.length()) {
      val item = all.optJSONObject(i) ?: continue
      if (item.optString("id") != id) continue
      if (item.optString("status") in setOf("cancelled", "canceled", "rejected") || item.optBoolean("paid") || item.optString("paymentStatus") == "paid") return@synchronized null
      val total = item.optDouble("total", Double.NaN)
      val tender = payment.optDouble("paidAmount", Double.NaN)
      if (!total.isFinite() || total <= 0.0 || total % 1.0 != 0.0 || !tender.isFinite() || tender % 1.0 != 0.0 || tender < total || tender > 1_000_000_000.0) return@synchronized null
      val invoiceType = payment.optString("invoiceType", item.optString("invoiceType", "paper"))
      if (invoiceType !in setOf("paper", "mobile_carrier", "company", "donation")) return@synchronized null
      val carrier = payment.optString("carrierId", item.optString("carrierId", "")).uppercase(Locale.ROOT)
      val taxId = payment.optString("buyerTaxId", item.optString("buyerTaxId", "")).filter { it.isDigit() }
      val donation = payment.optString("donationCode", item.optString("donationCode", "")).filter { it.isDigit() }
      val profileInput = payment.optJSONObject("sellerProfile")
      val sellerProfile = profileInput?.let {
        JSONObject()
          .put("sellerName", it.optString("sellerName").trim().take(200))
          .put("taxId", it.optString("taxId").filter(Char::isDigit).take(8))
          .put("address", it.optString("address").trim().take(200))
          .put("telephone", it.optString("telephone").filter { char -> char.isDigit() || char in "+()- " }.take(20))
      }
      if (invoiceType == "mobile_carrier" && !carrier.matches(Regex("/[A-Z0-9.+-]{7}"))) return@synchronized null
      if (invoiceType == "company" && !taxId.matches(Regex("[0-9]{8}"))) return@synchronized null
      if (invoiceType == "donation" && !donation.matches(Regex("[0-9]{3,7}"))) return@synchronized null
      // A safely reopened payment may still carry the previous (already voided) invoice fields.
      // Keep the invoice in its bounded history, but never present it as the new payment's invoice.
      item.remove("invoiceStatus")
      item.remove("invoiceError")
      item.remove("invoice")
      item.remove("invoiceNumber")
      item.put("paymentStatus", "paid").put("paid", true).put("paidAmount", tender.toLong())
        .put("changeAmount", (tender - total).toLong()).put("paymentMethod", "cash")
        .put("paidAt", java.time.Instant.now().toString()).put("paymentOrigin", "local_checkout").put("invoiceType", invoiceType)
        .put("carrierId", carrier).put("buyerTaxId", taxId).put("donationCode", donation)
        .put("buyerName", payment.optString("buyerName", item.optString("buyerName", "" )).take(100))
        .put("buyerAddress", payment.optString("buyerAddress", item.optString("buyerAddress", "")).take(200))
        .put("buyerPhone", payment.optString("buyerPhone", item.optString("buyerPhone", "")).filter { it.isDigit() }.take(20))
        .put("buyerEmail", payment.optString("buyerEmail", item.optString("buyerEmail", "")).take(100))
        .put("updatedAt", java.time.Instant.now().toString())
      if (sellerProfile != null) item.put("sellerProfile", sellerProfile) else item.remove("sellerProfile")
      if (!prefs.edit().putString("orders", all.toString()).commit()) return@synchronized null
      return@synchronized JSONObject(item.toString())
    }
    null
  }
  fun reopenOrderPayment(id: String): JSONObject? = synchronized(lock) {
    if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@synchronized null
    val all = arr("orders")
    for (i in 0 until all.length()) {
      val item = all.optJSONObject(i) ?: continue
      if (item.optString("id") != id) continue
      if (item.optString("paymentStatus") != "paid" || item.optString("status") in setOf("cancelled", "canceled", "rejected")) return@synchronized null
      val priorPayments = item.optJSONArray("paymentHistory") ?: JSONArray()
      val paymentHistory = JSONArray()
      for (index in (priorPayments.length() - 49).coerceAtLeast(0) until priorPayments.length()) priorPayments.optJSONObject(index)?.let { paymentHistory.put(JSONObject(it.toString())) }
      paymentHistory.put(JSONObject().put("paymentStatus", "paid").put("paidAmount", item.optLong("paidAmount"))
        .put("changeAmount", item.optLong("changeAmount")).put("paymentMethod", item.optString("paymentMethod"))
        .put("paidAt", item.optString("paidAt")).put("invoiceStatus", item.optString("invoiceStatus"))
        .put("invoiceNumber", item.optString("invoiceNumber", item.optJSONObject("invoice")?.optString("invoiceNumber", "") ?: "")))
      item.put("paymentHistory", paymentHistory)
      item.put("paymentStatus", "unpaid").put("paid", false).put("paidAmount", 0).put("changeAmount", 0)
        .put("invoiceIssueAttempt", item.optInt("invoiceIssueAttempt", 0) + 1)
        .put("paymentReopenedAt", java.time.Instant.now().toString()).put("updatedAt", java.time.Instant.now().toString())
      if (!prefs.edit().putString("orders", all.toString()).commit()) return@synchronized null
      return@synchronized JSONObject(item.toString())
    }
    null
  }
  fun pending(): JSONArray = JSONArray().also { out -> val all = orders(); for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { it.optString("status") == "pending" }?.let(out::put) }
  fun history(): JSONArray = JSONArray().also { out -> val all = orders(); for (i in 0 until all.length()) all.optJSONObject(i)?.let(out::put) }
  fun order(id: String): JSONObject? = synchronized(lock) {
    val all = arr("orders")
    for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { it.optString("id") == id }?.let { return@synchronized JSONObject(it.toString()) }
    null
  }
  fun markReprintPrintSubmitted(id: String): Boolean = synchronized(lock) {
    if (!id.matches(Regex("[A-Za-z0-9_-]{1,120}"))) return@synchronized false
    val all = arr("orders")
    for (i in 0 until all.length()) {
      val item = all.optJSONObject(i) ?: continue
      if (item.optString("id") != id) continue
      if (!item.optBoolean("reprintFlag") || item.optString("reprintTarget") != "local") return@synchronized false
      if (item.optBoolean("reprintPrintSubmitted")) return@synchronized true
      item.put("reprintPrintSubmitted", true).put("reprintPrintSubmittedAt", java.time.Instant.now().toString())
      putArr("orders", all)
      return@synchronized true
    }
    false
  }
  fun engineerConfig(): JSONObject = synchronized(lock) {
    val config = obj("engineer_config")
    val encrypted = try { JSONObject(prefs.getString("engineer_secret_fields", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
    val secretFields = listOf("ecpayHashKey", "ecpayHashIV", "amegoAppKey", "mofQrAesKey", "testEcpayHashKey", "testEcpayHashIV", "testAmegoAppKey", "testMofQrAesKey", "smtpPassword")
    secretFields.forEach { name -> if (encrypted.has(name)) config.put(name, runCatching { SecretVault.decrypt(encrypted.optString(name)) }.getOrDefault("")) else if (!config.has(name)) config.put(name, "") }
    for (key in listOf("invoiceProvider", "invoiceEnvironment", "ecpayMerchantId", "amegoSellerTaxId", "invoicePrefix", "invoiceNextNumber", "invoiceRemaining", "testEcpayMerchantId", "testAmegoSellerTaxId", "testInvoicePrefix", "testInvoiceNextNumber", "testInvoiceRemaining", "invoiceAutoIssue", "bossEmail", "closingSendTime", "smtpHost", "smtpPort", "smtpUser", "smtpUseTls", "businessLicenseCode")) {
      if (!config.has(key)) config.put(key, when (key) { "invoiceProvider" -> "amego"; "invoiceEnvironment" -> "test"; "invoiceAutoIssue" -> false; "smtpPort" -> 465; "smtpUseTls" -> true; "invoiceRemaining", "testInvoiceRemaining" -> -1; else -> "" })
    }
    if (!config.has("printerModuleEnabled")) config.put("printerModuleEnabled", true)
    if (!config.has("invoiceModuleEnabled")) config.put("invoiceModuleEnabled", true)
    if (!config.has("staffOrderModuleEnabled")) config.put("staffOrderModuleEnabled", false)
    if (!config.has("quickInvoiceModuleEnabled")) config.put("quickInvoiceModuleEnabled", false)
    if (!config.has("eInvoiceModuleEnabled")) config.put("eInvoiceModuleEnabled", false)
    if (!config.has("reconciliationModuleEnabled")) config.put("reconciliationModuleEnabled", true)
    if (!config.has("stealthModeEnabled")) config.put("stealthModeEnabled", false)
    config.put("redirectServerUrl", normalizedRedirectServerUrl(config.optString("redirectServerUrl")))
    if (config.optString("storeId").isBlank()) config.put("storeId", "store01")
    if (config.optString("operationMode") !in setOf("dual", "single")) config.put("operationMode", "dual")
    if (!config.has("autoAcceptOrders")) config.put("autoAcceptOrders", true)
    if (!config.has("autoOpenDeliveryOrderDetails")) config.put("autoOpenDeliveryOrderDetails", true)
    if (!config.has("autoPrint")) config.put("autoPrint", true)
    if (!config.has("uberCommissionRate")) config.put("uberCommissionRate", 32.0)
    if (!config.has("foodpandaCommissionRate")) config.put("foodpandaCommissionRate", 32.0)
    if (!config.has("dualSafOrderEnabled")) config.put("dualSafOrderEnabled", true)
    if (!config.has("dualWifiOrderEnabled")) config.put("dualWifiOrderEnabled", true)
    if (!config.has("lanPosHostPort")) config.put("lanPosHostPort", 8899)
    config.put("lanPosHostPort", config.optInt("lanPosHostPort", 8899).coerceIn(1, 65535))
    val modes = config.optJSONObject("modes") ?: JSONObject()
    if (!modes.has("single") && !modes.has("dual") && !modes.has("uber") && !modes.has("foodpanda")) {
      modes.put("single", config.optString("operationMode") == "single")
        .put("dual", config.optString("operationMode") != "single")
    }
    for (key in listOf("single", "dual", "uber", "foodpanda")) if (!modes.has(key)) modes.put(key, false)
    config.put("modes", modes)
    config
  }
  fun modes(): JSONObject = JSONObject(engineerConfig().optJSONObject("modes")?.toString() ?: "{}")
  fun shouldRunNetworkServer(): Boolean = modes().optBoolean("single", false) || modes().optBoolean("dual", false)
  fun shouldRunBackgroundService(): Boolean = shouldRunNetworkServer() || modes().optBoolean("uber", false) || modes().optBoolean("foodpanda", false)
  fun dualModeEnabled(): Boolean = modes().optBoolean("dual", false)
  fun deliveryPlatformEnabled(platform: String): Boolean = when (platform) {
    "uber" -> modes().optBoolean("uber", false)
    "foodpanda" -> modes().optBoolean("foodpanda", false)
    else -> false
  }
  fun operationMode(): String = synchronized(lock) {
    val config = engineerConfig()
    val modes = config.optJSONObject("modes")
    if (modes?.optBoolean("dual", false) == true) "dual"
    else if (modes?.optBoolean("single", false) == true) "single"
    else "single"
  }
  fun saveEngineerConfig(config: JSONObject) = synchronized(lock) {
    val saved = JSONObject(config.toString())
    val currentConfig = engineerConfig()
    for ((key, defaultValue) in listOf("printerModuleEnabled" to true, "invoiceModuleEnabled" to true, "reconciliationModuleEnabled" to true, "stealthModeEnabled" to false)) {
      if (!saved.has(key)) saved.put(key, currentConfig.optBoolean(key, defaultValue))
    }
    for (key in listOf("staffOrderModuleEnabled", "quickInvoiceModuleEnabled", "eInvoiceModuleEnabled")) {
      if (!saved.has(key)) saved.put(key, currentConfig.optBoolean(key, false))
    }
    val secretFields = listOf("ecpayHashKey", "ecpayHashIV", "amegoAppKey", "mofQrAesKey", "testEcpayHashKey", "testEcpayHashIV", "testAmegoAppKey", "testMofQrAesKey", "smtpPassword")
    val encrypted = try { JSONObject(prefs.getString("engineer_secret_fields", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
    secretFields.forEach { name ->
      val value = saved.optString(name, "")
      if (value.isNotEmpty()) encrypted.put(name, SecretVault.encrypt(value))
      saved.remove(name)
    }
    if (saved.optString("invoiceProvider") !in setOf("amego", "ecpay")) throw IllegalArgumentException("invoiceProvider must be amego or ecpay")
    if (saved.optString("invoiceEnvironment") !in setOf("test", "production")) throw IllegalArgumentException("invoiceEnvironment must be test or production")
    val remaining = saved.optInt("invoiceRemaining", -1)
    if (remaining < -1) throw IllegalArgumentException("invoiceRemaining must be -1 or greater")
    if (!saved.has("dualSafOrderEnabled")) saved.put("dualSafOrderEnabled", currentConfig.optBoolean("dualSafOrderEnabled", true))
    if (!saved.has("dualWifiOrderEnabled")) saved.put("dualWifiOrderEnabled", currentConfig.optBoolean("dualWifiOrderEnabled", true))
    if (!saved.has("lanPosHostPort")) saved.put("lanPosHostPort", currentConfig.optInt("lanPosHostPort", 8899))
    val hostPort = saved.optInt("lanPosHostPort", 8899)
    if (hostPort !in 1..65535) throw IllegalArgumentException("lanPosHostPort must be between 1 and 65535")
    saved.put("redirectServerUrl", normalizedRedirectServerUrl(saved.optString("redirectServerUrl")))
    if (saved.optString("storeId").isBlank()) saved.put("storeId", "store01")
    if (saved.optString("operationMode") !in setOf("dual", "single")) saved.put("operationMode", "dual")
    if (!saved.has("autoAcceptOrders")) saved.put("autoAcceptOrders", true)
    if (!saved.has("autoOpenDeliveryOrderDetails")) saved.put("autoOpenDeliveryOrderDetails", true)
    if (!saved.has("autoPrint")) saved.put("autoPrint", currentConfig.optBoolean("autoPrint", true))
    for (rateKey in listOf("uberCommissionRate", "foodpandaCommissionRate")) {
      if (!saved.has(rateKey)) saved.put(rateKey, 32.0)
      val rate = saved.optDouble(rateKey, 32.0)
      if (!rate.isFinite() || rate !in 0.0..100.0) throw IllegalArgumentException("$rateKey must be between 0 and 100")
    }
    val suppliedModes = saved.optJSONObject("modes")
    val modes = if (suppliedModes == null) JSONObject()
      .put("single", saved.optString("operationMode") == "single")
      .put("dual", saved.optString("operationMode") != "single") else JSONObject(suppliedModes.toString())
    for (key in listOf("single", "dual", "uber", "foodpanda")) modes.put(key, modes.optBoolean(key, false))
    saved.put("modes", modes)
    if (modes.optBoolean("dual")) saved.put("operationMode", "dual")
    else if (modes.optBoolean("single")) saved.put("operationMode", "single")
    check(prefs.edit().putString("engineer_secret_fields", encrypted.toString()).commit()) { "Could not persist encrypted settings" }
    putObj("engineer_config", saved)
  }
  fun saveInvoiceResult(order: JSONObject): Boolean = synchronized(lock) {
    val id = order.optString("id"); if (id.isBlank()) return@synchronized false
    val all = arr("orders")
    for (i in 0 until all.length()) {
      val current = all.optJSONObject(i) ?: continue
      if (current.optString("id") == id) {
        val previousInvoice = current.optJSONObject("invoice")
        val nextInvoice = order.optJSONObject("invoice")
        val previousNumber = previousInvoice?.optString("invoiceNumber").orEmpty()
        val nextNumber = nextInvoice?.optString("invoiceNumber").orEmpty()
        fun archiveInvoice(invoice: JSONObject, status: String) {
          val number = invoice.optString("invoiceNumber").trim()
          if (number.isBlank()) return
          val history = current.optJSONArray("invoiceHistory") ?: JSONArray()
          val index = (0 until history.length()).firstOrNull { history.optJSONObject(it)?.optString("invoiceNumber") == number }
          val archived = JSONObject(invoice.toString()).put("invoiceStatus", status)
          if (index == null) history.put(archived) else history.put(index, archived)
          val bounded = JSONArray()
          for (historyIndex in (history.length() - 50).coerceAtLeast(0) until history.length()) {
            history.optJSONObject(historyIndex)?.let { bounded.put(JSONObject(it.toString())) }
          }
          current.put("invoiceHistory", bounded)
        }
        if (previousInvoice != null && previousNumber.isNotBlank() && nextNumber.isNotBlank() && previousNumber != nextNumber) {
          archiveInvoice(previousInvoice, current.optString("invoiceStatus", "issued"))
        }
        if (nextInvoice != null && order.optString("invoiceStatus") in setOf("voided", "rejected")) {
          archiveInvoice(nextInvoice, order.optString("invoiceStatus"))
        }
        for (key in listOf("invoiceStatus", "invoiceError", "invoice", "invoiceNumber", "invoiceIssueAttempt")) if (order.has(key)) current.put(key, order.get(key))
        return@synchronized prefs.edit().putString("orders", all.toString()).commit()
      }
    }
    false
  }
  fun licenseStatus(): JSONObject = synchronized(lock) {
    val now = System.currentTimeMillis()
    var first = prefs.getLong("license_trial_started_at", 0L)
    if (first <= 0L) { first = now; prefs.edit().putLong("license_trial_started_at", first).commit() }
    val androidId = runCatching { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty().ifBlank { "local-device" }
    val digest = MessageDigest.getInstance("SHA-256").digest(("OrangePOS:" + androidId).toByteArray(Charsets.UTF_8))
    val machine = ((digest[0].toInt() and 255) * 256 + (digest[1].toInt() and 255)) % 10000
    val machineCode = machine.toString().padStart(4, '0')
    val activatedMachine = prefs.getString("license_permanent_machine_code", "").orEmpty()
    val taipeiDate = LocalDate.now(ZoneId.of("Asia/Taipei"))
    val monthDay = taipeiDate.monthValue * 100 + taipeiDate.dayOfMonth
    val expected = (monthDay * taipeiDate.dayOfWeek.value + machineCode.toInt()).toString()
    val entered = engineerConfig().optString("businessLicenseCode").trim().filter { it.isDigit() }
    val trialEnd = first + 7L * 24 * 60 * 60 * 1000
    val alreadyActivated = activatedMachine == machineCode
    val activated = alreadyActivated || (entered.isNotEmpty() && entered == expected)
    if (!alreadyActivated && activated) prefs.edit().putString("license_permanent_machine_code", machineCode).commit()
    JSONObject().put("machineCode", machineCode).put("trialStartedAt", java.time.Instant.ofEpochMilli(first).toString())
      .put("trialEndsAt", java.time.Instant.ofEpochMilli(trialEnd).toString()).put("trialDaysRemaining", maxOf(0L, (trialEnd-now+86_399_999L)/86_400_000L))
      .put("licensed", activated).put("valid", activated || now < trialEnd)
  }
  fun dailySalesCsv(): String = synchronized(lock) {
    val date = LocalDate.now(ZoneId.of("Asia/Taipei")); val lines = mutableListOf("日期,訂單編號,狀態,電話,金額,發票號碼")
    val all = arr("orders")
    fun cell(v: String) = "\"${v.replace("\"", "\"\"")}\""
    for (i in 0 until all.length()) {
      val order = all.optJSONObject(i) ?: continue
      val instant = runCatching { java.time.Instant.parse(order.optString("createdAt")) }.getOrNull() ?: continue
      if (instant.atZone(ZoneId.of("Asia/Taipei")).toLocalDate() != date) continue
      val invoice = order.optJSONObject("invoice")?.optString("invoiceNumber").orEmpty()
      lines += listOf(date.toString(), order.optString("id"), order.optString("status"), order.optString("phoneNumber", order.optString("phone")), order.optDouble("total").toString(), invoice).joinToString(",") { cell(it) }
    }
    lines.joinToString("\r\n")
  }
  fun badLoginCount() = prefs.getInt("hq_bad_login_count", 0)
  fun setBadLoginCount(value: Int) = prefs.edit().putInt("hq_bad_login_count", value).apply()
  fun lockUntil() = prefs.getLong("hq_lock_until", 0L)
  fun setLockUntil(value: Long) = prefs.edit().putLong("hq_lock_until", value).apply()
  fun setHqToken(token: String, expiry: Long) = prefs.edit().putString("hq_session_token", token).putLong("hq_session_expiry", expiry).apply()
  fun validHqToken(token: String): Boolean = token.isNotBlank() && token == prefs.getString("hq_session_token", null) && System.currentTimeMillis() < prefs.getLong("hq_session_expiry", 0L)
  fun makeCaptcha(deviceId: String): JSONObject = synchronized(lock) {
    if (!deviceId.matches(Regex("[A-Za-z0-9._:-]{1,120}"))) return@synchronized JSONObject().put("error", "device_id_required")
    val challenges = obj("captcha_challenges")
    val now = System.currentTimeMillis()
    val keys = challenges.keys().asSequence().toList()
    keys.forEach { key -> if ((challenges.optJSONObject(key)?.optLong("expiresAt", 0L) ?: 0L) < now) challenges.remove(key) }
    val code = SecureRandom().nextInt(10000).toString().padStart(4, '0')
    val expiresAt = now + 5 * 60_000L
    challenges.put(deviceId, JSONObject().put("code", code).put("expiresAt", expiresAt))
    prefs.edit().putString("captcha_challenges", challenges.toString()).commit()
    JSONObject().put("code", code).put("expiresAt", expiresAt)
  }
  private fun hasCaptcha(deviceId: String, code: String): Boolean {
    val challenge = obj("captcha_challenges").optJSONObject(deviceId) ?: return false
    return challenge.optLong("expiresAt", 0L) >= System.currentTimeMillis() && challenge.optString("code") == code
  }
  private fun consumeCaptcha(deviceId: String, code: String): Boolean {
    val challenges = obj("captcha_challenges")
    val challenge = challenges.optJSONObject(deviceId) ?: return false
    if (challenge.optLong("expiresAt", 0L) < System.currentTimeMillis() || challenge.optString("code") != code) return false
    challenges.remove(deviceId)
    return prefs.edit().putString("captcha_challenges", challenges.toString()).commit()
  }
  private fun identityHash(kind: String, value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.trim().lowercase().toByteArray(Charsets.UTF_8))
    val hash = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    return "$kind:$hash"
  }
  fun captchaClientKey(clientIp: String): String = if (clientIp.isBlank()) "ip-unavailable" else identityHash("ip", clientIp.take(128)).substringAfter(':').take(24)
  private fun captchaIdentityKeys(phone: String, clientIp: String): List<String> {
    val keys = mutableListOf<String>()
    if (phone.matches(Regex("09[0-9]{8}"))) keys += identityHash("phone", phone)
    if (clientIp.isNotBlank()) keys += identityHash("ip", clientIp.take(128))
    return keys.distinct()
  }
  fun captchaLockStatus(phone: String, clientIp: String): JSONObject = synchronized(lock) {
    val states = obj("captcha_lockouts")
    val now = System.currentTimeMillis()
    var lockedUntil = 0L
    var changed = false
    captchaIdentityKeys(phone, clientIp).forEach { key ->
      val entry = states.optJSONObject(key) ?: return@forEach
      val until = entry.optLong("lockedUntil", 0L)
      if (until > now) lockedUntil = maxOf(lockedUntil, until)
      else if (until > 0L || (entry.optInt("count", 0) > 0 && now - entry.optLong("updatedAt", now) > 24 * 60 * 60_000L)) {
        states.put(key, JSONObject().put("count", 0).put("lockedUntil", 0L).put("updatedAt", now))
        changed = true
      }
    }
    if (changed) putObj("captcha_lockouts", states)
    val remaining = if (lockedUntil > now) ((lockedUntil - now + 999) / 1000).toInt() else 0
    JSONObject().put("lockedUntil", lockedUntil).put("retryAfterSeconds", remaining).put("clientKey", captchaClientKey(clientIp))
  }
  private fun recordCaptchaFailure(phone: String, clientIp: String): JSONObject = synchronized(lock) {
    val states = obj("captcha_lockouts")
    val now = System.currentTimeMillis()
    val keys = captchaIdentityKeys(phone, clientIp)
    var failCount = 0
    keys.forEach { key ->
      val previous = states.optJSONObject(key)
      val expired = previous?.optLong("lockedUntil", 0L)?.let { it > 0L && it <= now } == true
      val stale = previous?.optLong("updatedAt", now)?.let { now - it > 24 * 60 * 60_000L } == true
      val count = (if (expired || stale) 0 else previous?.optInt("count", 0) ?: 0) + 1
      failCount = maxOf(failCount, count)
      states.put(key, JSONObject().put("count", count).put("lockedUntil", 0L).put("updatedAt", now))
    }
    val lockedUntil = if (failCount >= 3) now + 300_000L else 0L
    if (lockedUntil > 0L) keys.forEach { key -> states.put(key, JSONObject().put("count", 0).put("lockedUntil", lockedUntil).put("updatedAt", now)) }
    val keysToPrune = states.keys().asSequence().toList()
    keysToPrune.forEach { key -> if (now - (states.optJSONObject(key)?.optLong("updatedAt", now) ?: now) > 24 * 60 * 60_000L) states.remove(key) }
    putObj("captcha_lockouts", states)
    JSONObject().put("failCount", failCount).put("remainingAttempts", if (lockedUntil > 0L) 0 else maxOf(0, 3 - failCount))
      .put("lockedUntil", lockedUntil).put("retryAfterSeconds", if (lockedUntil > 0L) 300 else 0).put("clientKey", captchaClientKey(clientIp))
  }
  private fun clearCaptchaFailures(phone: String, clientIp: String) = synchronized(lock) {
    val states = obj("captcha_lockouts")
    val now = System.currentTimeMillis()
    captchaIdentityKeys(phone, clientIp).forEach { key -> states.put(key, JSONObject().put("count", 0).put("lockedUntil", 0L).put("updatedAt", now)) }
    putObj("captcha_lockouts", states)
  }
  private fun captchaLockedResult(lockState: JSONObject, lockedUntil: Long): CreateResult {
    val seconds = maxOf(0L, (lockedUntil - System.currentTimeMillis() + 999) / 1000).toInt()
    return CreateResult(423, JSONObject().put("error", "captcha_locked")
      .put("message", "驗證碼連續輸入錯誤 3 次，系統已暫停接單 5 分鐘，請稍後再試。")
      .put("failCount", 3).put("remainingAttempts", 0).put("lockedUntil", lockedUntil)
      .put("retryAfterSeconds", seconds).put("clientKey", lockState.optString("clientKey", "ip-unavailable")))
  }
  private fun invalidCaptchaResult(deviceId: String, phone: String, clientIp: String): CreateResult {
    val failure = recordCaptchaFailure(phone, clientIp)
    val lockedUntil = failure.optLong("lockedUntil", 0L)
    if (lockedUntil > System.currentTimeMillis()) return captchaLockedResult(failure, lockedUntil)
    val challenge = makeCaptcha(deviceId)
    val response = JSONObject().put("error", "captcha_invalid").put("failCount", failure.optInt("failCount", 1))
      .put("remainingAttempts", failure.optInt("remainingAttempts", 2)).put("clientKey", failure.optString("clientKey", "ip-unavailable"))
    if (!challenge.has("error")) response.put("captchaCode", challenge.optString("code")).put("captchaExpiresAt", challenge.optLong("expiresAt"))
    return CreateResult(400, response)
  }
  fun hqStatus(): JSONObject { val s = settings(); return JSONObject().put("acceptingOrders", s.optBoolean("acceptingOrders", true)) }

  private fun jsonObjectRows(value: Any?): List<JSONObject> = when (value) {
    is JSONArray -> (0 until value.length()).mapNotNull { value.optJSONObject(it) }
    is JSONObject -> {
      if (listOf("choices", "options", "items").any { value.has(it) } || (value.has("id") && value.has("name"))) listOf(value)
      else value.keys().asSequence().mapNotNull { key ->
        val entry = value.opt(key)
        when (entry) {
          is JSONObject -> JSONObject(entry.toString()).also { if (!it.has("id")) it.put("id", key); if (!it.has("name")) it.put("name", key) }
          is JSONArray -> JSONObject().put("id", key).put("name", key).put("options", entry)
          else -> null
        }
      }.toList()
    }
    else -> emptyList()
  }

  private fun jsonValues(value: Any?): List<Any?> = when (value) {
    is JSONArray -> (0 until value.length()).map { value.opt(it) }
    is JSONObject -> if (value.has("id") || value.has("groupId") || value.has("customizationId")) listOf(value) else value.keys().asSequence().map { value.opt(it) }.toList()
    null, JSONObject.NULL -> emptyList()
    else -> listOf(value)
  }

  private fun customizationGroups(menu: JSONObject, product: JSONObject): List<JSONObject> {
    val roots = listOfNotNull(menu, menu.optJSONObject("data"))
    val global = mutableListOf<JSONObject>()
    for (root in roots) for (key in listOf("modifierGroups", "groups", "customizations", "customizationGroups", "optionGroups")) global += jsonObjectRows(root.opt(key))
    val byId = mutableMapOf<String, JSONObject>()
    for (group in global) for (key in listOf("id", "customizationId", "groupId", "optionGroupId")) {
      val id = group.optString(key).trim(); if (id.isNotEmpty()) byId.putIfAbsent(id, group)
    }
    val result = mutableListOf<JSONObject>()
    val seen = mutableSetOf<String>()
    fun add(group: JSONObject?) {
      if (group == null) return
      val identity = group.optString("id", group.optString("groupId", group.optString("customizationId", group.optString("name", group.optString("title"))))).trim()
      if (identity.isNotEmpty() && seen.add(identity)) result += group
    }
    fun resolve(value: Any?) {
      when (value) {
        is JSONObject -> {
          val id = value.optString("customizationId", value.optString("groupId", value.optString("optionGroupId", value.optString("id")))).trim()
          val isFullGroup = listOf("choices", "options", "items").any { value.has(it) }
          if (isFullGroup) add(value) else if (id.isNotEmpty()) add(byId[id])
        }
        is Number, is String -> byId[value.toString()]?.let(::add)
      }
    }
    for (key in listOf("modifierGroups", "customizationGroups", "optionGroups", "customizations", "groups", "options")) {
      for (group in jsonObjectRows(product.opt(key))) resolve(group)
    }
    for (key in listOf("modifierGroupIds", "customizationIds", "groupIds", "optionGroupIds", "customizationGroupIds")) {
      jsonValues(product.opt(key)).forEach(::resolve)
    }

    val categoryKeys = mutableSetOf<String>()
    for (key in listOf("categoryId", "categoryName", "category")) {
      val value = product.opt(key)
      when (value) {
        is JSONObject -> listOf("id", "name").forEach { field -> value.optString(field).takeIf { it.isNotBlank() }?.let(categoryKeys::add) }
        is String, is Number -> value.toString().takeIf { it.isNotBlank() }?.let(categoryKeys::add)
      }
    }
    val categories = roots.flatMap { jsonObjectRows(it.opt("categories")) }
    for (category in categories) {
      val keys = listOf(category.optString("id"), category.optString("categoryId"), category.optString("name"), category.optString("label")).filter { it.isNotBlank() }
      if (keys.none { it in categoryKeys }) continue
      for (key in listOf("modifierGroups", "customizationGroups", "optionGroups", "customizations", "groups")) {
        jsonObjectRows(category.opt(key)).forEach(::resolve)
      }
      for (key in listOf("modifierGroupIds", "customizationIds", "groupIds", "optionGroupIds", "customizationGroupIds")) jsonValues(category.opt(key)).forEach(::resolve)
    }
    for (group in global) {
      val associated = mutableListOf<String>()
      for (key in listOf("categoryId", "categoryName", "category")) group.optString(key).takeIf { it.isNotBlank() }?.let(associated::add)
      for (key in listOf("categoryIds", "categories")) jsonValues(group.opt(key)).forEach { value ->
        when (value) {
          is JSONObject -> listOf("id", "categoryId", "name").forEach { field -> value.optString(field).takeIf { it.isNotBlank() }?.let(associated::add) }
          is String, is Number -> associated += value.toString()
        }
      }
      if (associated.any { it in categoryKeys }) add(group)
    }
    return result
  }

  private fun isTimePriced(item: JSONObject): Boolean {
    if (item.optBoolean("isTimePrice", false) || item.optBoolean("time_priced", false) || item.optBoolean("priceByTime", false)) return true
    return when (val value = item.opt("timePrice")) {
      null, JSONObject.NULL -> false
      is Boolean -> value
      is Number -> value.toDouble() != 0.0
      is String -> value.isNotBlank() && value != "0" && !value.equals("false", ignoreCase = true)
      else -> true
    }
  }
}
