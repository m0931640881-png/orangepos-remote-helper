package com.orangepos.nativehelper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.security.SecureRandom

/** All operational state is kept in app-private SharedPreferences; there is no remote database. */
internal class LocalStore(context: Context) {
  companion object { private val processLock = Any() }
  private val prefs = context.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
  private val lock = processLock
  private fun obj(key: String, fallback: JSONObject = JSONObject()): JSONObject = try { JSONObject(prefs.getString(key, fallback.toString()) ?: fallback.toString()) } catch (_: Exception) { JSONObject(fallback.toString()) }
  private fun arr(key: String): JSONArray = try { JSONArray(prefs.getString(key, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
  private fun putObj(key: String, value: JSONObject) { prefs.edit().putString(key, value.toString()).apply() }
  private fun putArr(key: String, value: JSONArray) { prefs.edit().putString(key, value.toString()).apply() }

  fun settings(): JSONObject = synchronized(lock) {
    val source = obj("settings", JSONObject().put("storeName", "橘點 OrangePOS").put("acceptingOrders", true)
      .put("maxOrderAmount", 1500).put("maxOrderUnits", 15).put("maxOrderTotal", 1500).put("maxOrdersPerPhone", 15)
      .put("hqEnabled", true).put("businessHours", JSONObject().put("open", "09:00").put("close", "21:00"))
      .put("blacklist", JSONArray()).put("timezone", "Asia/Taipei"))
    if (!source.has("storeName")) source.put("storeName", "橘點 OrangePOS")
    if (!source.has("acceptingOrders")) source.put("acceptingOrders", true)
    if (!source.has("maxOrderAmount")) source.put("maxOrderAmount", source.optInt("maxOrderTotal", 1500))
    if (!source.has("maxOrderUnits")) source.put("maxOrderUnits", source.optInt("maxOrdersPerPhone", 15))
    // Keep the first implementation's cap names compatible with the current web settings page.
    source.put("maxOrderTotal", source.optInt("maxOrderAmount", 1500))
    source.put("maxOrdersPerPhone", source.optInt("maxOrderUnits", 15))
    if (!source.has("hqEnabled")) source.put("hqEnabled", true)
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
      .put("acceptingOrders", config.optBoolean("acceptingOrders", true))
    saved
  }
  fun saveMenu(menu: JSONObject) = synchronized(lock) { putObj("menu", menu) }
  fun saveSettings(settings: JSONObject) = synchronized(lock) { putObj("settings", settings) }
  fun orders(): JSONArray = synchronized(lock) { arr("orders") }

  fun todayCount(): Int = synchronized(lock) {
    val today = LocalDate.now(ZoneId.of("Asia/Taipei")); val all = arr("orders")
    (0 until all.length()).count { index ->
      val createdAt = all.optJSONObject(index)?.optString("createdAt", "") ?: return@count false
      runCatching { java.time.Instant.parse(createdAt).atZone(ZoneId.of("Asia/Taipei")).toLocalDate() == today }.getOrDefault(false)
    }
  }
  fun withinBusinessHours(): Boolean {
    val window = settings().optJSONObject("businessHours") ?: return true
    return try {
      val now = LocalTime.now(ZoneId.of("Asia/Taipei")); val open = LocalTime.parse(window.optString("open", "00:00")); val close = LocalTime.parse(window.optString("close", "23:59"))
      if (open <= close) !now.isBefore(open) && now.isBefore(close) else !now.isBefore(open) || now.isBefore(close)
    } catch (_: Exception) { true }
  }
  fun ping(): JSONObject {
    val config = settings()
    return JSONObject().put("status", "online").put("storeName", config.optString("storeName", "橘點 OrangePOS"))
      .put("hqEnabled", config.optBoolean("hqEnabled", true)).put("acceptingOrders", config.optBoolean("acceptingOrders", true))
      .put("isWithinBusinessHours", withinBusinessHours()).put("withinBusinessHours", withinBusinessHours())
      .put("todayOrderCount", todayCount()).put("businessHours", config.optJSONObject("businessHours"))
      .put("maxOrderAmount", config.optInt("maxOrderAmount", 1500)).put("maxOrderUnits", config.optInt("maxOrderUnits", 15))
  }

  data class CreateResult(val status: Int, val json: JSONObject)
  fun createOrder(payload: JSONObject): CreateResult = synchronized(lock) {
    val phone = payload.optString("phone", "").trim()
    if (!phone.matches(Regex("09[0-9]{8}"))) return@synchronized CreateResult(400, JSONObject().put("error", "phone_must_match_09XXXXXXXX"))
    val config = settings()
    if (!config.optBoolean("acceptingOrders", true) || !config.optBoolean("hqEnabled", true) || !withinBusinessHours()) return@synchronized CreateResult(403, JSONObject().put("error", "orders_not_accepted"))
    val blacklist = config.optJSONArray("blacklist") ?: JSONArray()
    if ((0 until blacklist.length()).any { blacklist.optString(it) == phone }) return@synchronized CreateResult(403, JSONObject().put("error", "phone_blocked"))
    val allOrders = arr("orders"); val deviceId = payload.optString("deviceId", "").take(120)
    val duplicate = (0 until allOrders.length()).any { index ->
      val old = allOrders.optJSONObject(index) ?: return@any false
      old.optString("status") in listOf("pending", "preparing") && (old.optString("phone") == phone || (deviceId.isNotBlank() && old.optString("deviceId") == deviceId))
    }
    if (duplicate) return@synchronized CreateResult(409, JSONObject().put("error", "duplicate_active_order"))
    if (!deviceId.matches(Regex("[A-Za-z0-9._:-]{1,120}"))) return@synchronized CreateResult(400, JSONObject().put("error", "device_id_required"))
    val captcha = payload.optString("captcha", "").trim()
    if (!captcha.matches(Regex("[0-9]{4}")) || !hasCaptcha(deviceId, captcha)) return@synchronized CreateResult(400, JSONObject().put("error", "captcha_invalid"))

    val inputItems = payload.optJSONArray("items") ?: return@synchronized CreateResult(400, JSONObject().put("error", "items_required"))
    if (inputItems.length() !in 1..100) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_items"))
    val menu = menu()
    val products = mutableMapOf<String, JSONObject>()
    val categories = menu.optJSONArray("categories") ?: JSONArray()
    for (ci in 0 until categories.length()) {
      val category = categories.optJSONObject(ci) ?: continue
      val items = category.optJSONArray("items") ?: category.optJSONArray("products") ?: category.optJSONArray("menuItems") ?: continue
      for (ii in 0 until items.length()) items.optJSONObject(ii)?.let { product ->
        val id = product.optString("id"); if (id.isNotBlank()) products[id] = product
      }
    }
    val orderItems = JSONArray(); var computedTotal = 0.0; var units = 0
    for (i in 0 until inputItems.length()) {
      val input = inputItems.optJSONObject(i) ?: return@synchronized CreateResult(400, JSONObject().put("error", "invalid_item"))
      val productId = input.optString("productId", input.optString("id", "")).take(100)
      val product = products[productId] ?: return@synchronized CreateResult(400, JSONObject().put("error", "product_unavailable"))
      val available = product.opt("available") ?: product.opt("isAvailable") ?: product.opt("enabled") ?: product.opt("active")
      val unavailableStatus = product.optString("status").lowercase() in setOf("disabled", "soldout", "sold_out", "unavailable", "停售", "售罄", "禁賣")
      if (product.optBoolean("soldOut", false) || product.optBoolean("soldout", false) || product.optBoolean("unavailable", false) ||
        (available is Boolean && !available) || (available is Number && available.toInt() == 0) || unavailableStatus || isTimePriced(product) || product.optDouble("price", 0.0) <= 0.0) {
        return@synchronized CreateResult(400, JSONObject().put("error", "product_unavailable"))
      }
      val quantity = input.optInt("quantity", input.optInt("qty", 1))
      if (quantity !in 1..99) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_quantity"))
      units += quantity
      val groups = product.optJSONArray("options") ?: product.optJSONArray("customizationGroups") ?: product.optJSONArray("customizations") ?: JSONArray()
      val customizations = input.optJSONArray("customizations") ?: JSONArray(); val normalizedCustomizations = JSONArray(); val selectedCounts = mutableMapOf<String, Int>()
      var unitPrice = product.optDouble("price", 0.0)
      for (oi in 0 until customizations.length()) {
        val selected = customizations.optJSONObject(oi) ?: return@synchronized CreateResult(400, JSONObject().put("error", "invalid_customization"))
        val groupName = selected.optString("group"); val choiceName = selected.optString("name")
        var matched: JSONObject? = null; var groupId = ""
        for (gi in 0 until groups.length()) {
          val group = groups.optJSONObject(gi) ?: continue
          if (group.optString("name") != groupName) continue
          groupId = group.optString("id", groupName)
          val choices = group.optJSONArray("choices") ?: group.optJSONArray("options") ?: group.optJSONArray("items") ?: JSONArray()
          for (ch in 0 until choices.length()) {
            val choice = choices.optJSONObject(ch) ?: continue
            if (choice.optString("label", choice.optString("name", choice.optString("title"))) == choiceName) { matched = choice; break }
          }
          break
        }
        val choice = matched ?: return@synchronized CreateResult(400, JSONObject().put("error", "customization_unavailable"))
        selectedCounts[groupId] = (selectedCounts[groupId] ?: 0) + 1
        val choicePrice = choice.optDouble("price", choice.optDouble("extraPrice", choice.optDouble("addPrice", 0.0))); unitPrice += choicePrice
        normalizedCustomizations.put(JSONObject().put("group", groupName).put("name", choiceName).put("price", choicePrice))
      }
      for (gi in 0 until groups.length()) {
        val group = groups.optJSONObject(gi) ?: continue; val id = group.optString("id", group.optString("name")); val count = selectedCounts[id] ?: 0
        val required = group.optBoolean("required", group.optBoolean("isRequired", false))
        val minimum = group.optInt("min", if (required) 1 else 0)
        val maximum = group.optInt("max", group.optInt("maxSelections", if (group.optString("mode") == "multiple" || group.optBoolean("multiple", false)) 99 else 1))
        if (count < minimum || (maximum > 0 && count > maximum)) return@synchronized CreateResult(400, JSONObject().put("error", "customization_count_invalid"))
      }
      if (unitPrice < 0 || unitPrice > 100000) return@synchronized CreateResult(400, JSONObject().put("error", "invalid_item_price"))
      val serverLine = JSONObject().put("id", productId).put("productId", productId).put("name", product.optString("name"))
        .put("quantity", quantity).put("qty", quantity).put("unitPrice", unitPrice).put("price", unitPrice).put("customizations", normalizedCustomizations)
      orderItems.put(serverLine); computedTotal += unitPrice * quantity
    }
    val unitCap = config.optInt("maxOrderUnits", 15)
    val amountCap = config.optInt("maxOrderAmount", 1500).let { if (it <= 0) Int.MAX_VALUE else it }
    if (units > unitCap) return@synchronized CreateResult(400, JSONObject().put("error", "order_units_exceed_limit").put("maxOrderUnits", unitCap))
    if (computedTotal <= 0 || computedTotal > amountCap) return@synchronized CreateResult(400, JSONObject().put("error", "order_total_exceeds_limit").put("maxOrderAmount", amountCap))
    if (!consumeCaptcha(deviceId, captcha)) return@synchronized CreateResult(400, JSONObject().put("error", "captcha_invalid"))
    val order = JSONObject().put("id", UUID.randomUUID().toString().replace("-", "").take(12)).put("status", "pending")
      .put("phone", phone).put("deviceId", deviceId).put("pickupTime", payload.optString("pickupTime", ""))
      .put("items", orderItems).put("total", computedTotal).put("amount", computedTotal).put("units", units).put("createdAt", java.time.Instant.now().toString())
    allOrders.put(order); putArr("orders", allOrders)
    CreateResult(201, JSONObject().put("success", true).put("order", order))
  }

  /** Imports only an operator-supplied order JSON; it never reads another app's screen or events. */
  fun importDeliveryOrder(payload: JSONObject): JSONObject = synchronized(lock) {
    val source = when (payload.optString("source").trim().lowercase()) {
      "ubereats", "uber eats", "uber_eats" -> "UberEats"
      "foodpanda", "food panda" -> "foodpanda"
      else -> return@synchronized JSONObject().put("ok", false).put("error", "unsupported_source")
    }
    val config = engineerConfig()
    val enabled = if (source == "UberEats") config.optBoolean("uberEatsEnabled", false) else config.optBoolean("foodpandaEnabled", false)
    if (!enabled) return@synchronized JSONObject().put("ok", false).put("error", "source_disabled")
    val platformOrderId = cleanText(payload.optString("platformOrderId", payload.optString("orderId")), 80)
    if (platformOrderId.isBlank()) return@synchronized JSONObject().put("ok", false).put("error", "order_id_required")
    val now = System.currentTimeMillis()
    val lockKey = "$source:$platformOrderId"
    val duplicateLocks = obj("external_order_locks")
    duplicateLocks.keys().asSequence().toList().forEach { key ->
      if (duplicateLocks.optLong(key, 0L) <= now - 24 * 60 * 60 * 1000L) duplicateLocks.remove(key)
    }
    if (duplicateLocks.optLong(lockKey, 0L) > now - 24 * 60 * 60 * 1000L) {
      return@synchronized JSONObject().put("ok", false).put("error", "duplicate_order_24h")
    }
    val inputItems = payload.optJSONArray("items")
      ?: return@synchronized JSONObject().put("ok", false).put("error", "items_required")
    if (inputItems.length() !in 1..100) return@synchronized JSONObject().put("ok", false).put("error", "invalid_items")
    val items = JSONArray()
    var computedTotal = 0.0
    var units = 0
    for (index in 0 until inputItems.length()) {
      val input = inputItems.optJSONObject(index)
        ?: return@synchronized JSONObject().put("ok", false).put("error", "invalid_item")
      val name = cleanText(input.optString("name", input.optString("productName")), 160)
      val quantity = input.optInt("quantity", input.optInt("qty", 0))
      val unitPrice = input.optDouble("unitPrice", input.optDouble("price", Double.NaN))
      if (name.isBlank() || quantity !in 1..99 || !unitPrice.isFinite() || unitPrice < 0.0 || unitPrice > 100000.0) {
        return@synchronized JSONObject().put("ok", false).put("error", "invalid_item_fields")
      }
      val customizations = JSONArray()
      var customizationTotal = 0.0
      val rawCustomizations = input.optJSONArray("customizations") ?: JSONArray()
      if (rawCustomizations.length() > 50) return@synchronized JSONObject().put("ok", false).put("error", "too_many_customizations")
      for (optionIndex in 0 until rawCustomizations.length()) {
        val option = rawCustomizations.opt(optionIndex)
        val normalized = when (option) {
          is JSONObject -> {
            val optionPrice = option.optDouble("price", 0.0)
            if (!optionPrice.isFinite() || optionPrice !in -100000.0..100000.0) {
              return@synchronized JSONObject().put("ok", false).put("error", "invalid_customization_price")
            }
            customizationTotal += optionPrice
            JSONObject()
              .put("group", cleanText(option.optString("group"), 80))
              .put("name", cleanText(option.optString("name", option.optString("label")), 120))
              .put("price", optionPrice)
          }
          is String -> JSONObject().put("group", "").put("name", cleanText(option, 120)).put("price", 0.0)
          else -> return@synchronized JSONObject().put("ok", false).put("error", "invalid_customization")
        }
        customizations.put(normalized)
      }
      units += quantity
      if (units > 1000) return@synchronized JSONObject().put("ok", false).put("error", "too_many_units")
      computedTotal += (unitPrice + customizationTotal) * quantity
      items.put(JSONObject()
        .put("id", cleanText(input.optString("id", "${platformOrderId}_$index"), 100))
        .put("productId", cleanText(input.optString("productId", input.optString("id", "")), 100))
        .put("name", name).put("quantity", quantity).put("unitPrice", unitPrice)
        .put("customizations", customizations))
    }
    val total = payload.optDouble("total", computedTotal)
    if (!total.isFinite() || total <= 0.0 || total > 1_000_000.0) {
      return@synchronized JSONObject().put("ok", false).put("error", "invalid_total")
    }
    if (kotlin.math.abs(total - computedTotal) > 0.01) {
      return@synchronized JSONObject().put("ok", false).put("error", "total_mismatch")
    }
    val createdAt = java.time.Instant.now().toString()
    val sourceLabel = if (source == "UberEats") "Uber Eats" else "foodpanda"
    val order = JSONObject()
      .put("id", "DLV${UUID.randomUUID().toString().replace("-", "").take(12)}")
      .put("orderType", "REMOTE").put("source", source).put("sourceType", "MANUAL_IMPORT")
      .put("sourceLabel", sourceLabel).put("platformOrderId", platformOrderId)
      .put("status", "pending").put("phone", "").put("pickupTime", cleanText(payload.optString("pickupTime"), 80))
      .put("items", items).put("total", total).put("units", units)
      .put("createdAt", createdAt).put("updatedAt", createdAt).put("capturedAt", createdAt)
    order.put("snapshot", JSONObject(order.toString()))
    val allOrders = arr("orders").put(order)
    duplicateLocks.put(lockKey, now)
    val saved = prefs.edit().putString("orders", allOrders.toString()).putString("external_order_locks", duplicateLocks.toString()).commit()
    if (!saved) return@synchronized JSONObject().put("ok", false).put("error", "local_save_failed")
    JSONObject().put("ok", true).put("order", JSONObject(order.toString()))
  }

  private fun cleanText(value: String, maxLength: Int): String =
    value.filterNot { it.isISOControl() }.trim().take(maxLength)

  fun updateStatus(id: String, status: String, blockPhone: Boolean = false): JSONObject? = synchronized(lock) {
    if (status !in setOf("preparing", "ready", "rejected")) return@synchronized null
    val all = arr("orders")
    for (i in 0 until all.length()) {
      val item = all.optJSONObject(i) ?: continue
      if (item.optString("id") != id) continue
      if (status == "preparing" && item.optString("status") !in setOf("pending", "preparing")) return@synchronized null
      if (status == "rejected" && item.optString("status") != "pending") return@synchronized null
      if (status == "ready" && item.optString("status") !in setOf("preparing", "ready")) return@synchronized null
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
  fun pending(): JSONArray = JSONArray().also { out -> val all = orders(); for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { it.optString("status") == "pending" }?.let(out::put) }
  fun history(): JSONArray = JSONArray().also { out -> val all = orders(); for (i in 0 until all.length()) all.optJSONObject(i)?.let(out::put) }
  fun order(id: String): JSONObject? = synchronized(lock) {
    val all = arr("orders")
    for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { it.optString("id") == id }?.let { return@synchronized JSONObject(it.toString()) }
    null
  }
  fun engineerConfig(): JSONObject = synchronized(lock) { obj("engineer_config") }
  fun saveEngineerConfig(config: JSONObject) = synchronized(lock) { putObj("engineer_config", JSONObject(config.toString())) }
  fun hqPassword(): String = prefs.getString("hq_password", "88996688") ?: "88996688"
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
  fun hqStatus(): JSONObject { val s = settings(); return JSONObject().put("storeName", s.optString("storeName")).put("acceptingOrders", s.optBoolean("acceptingOrders", true)).put("hqEnabled", s.optBoolean("hqEnabled", true)).put("todayOrderCount", todayCount()).put("businessHours", s.optJSONObject("businessHours") ?: JSONObject()).put("maxOrderAmount", s.optInt("maxOrderAmount", 1500)).put("maxOrderUnits", s.optInt("maxOrderUnits", 15)) }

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
