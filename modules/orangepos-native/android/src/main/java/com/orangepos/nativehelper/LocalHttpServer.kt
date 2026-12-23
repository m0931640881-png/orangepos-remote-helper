package com.orangepos.nativehelper

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class LocalHttpServer(private val context: Context) {
  companion object {
    private const val TAG = "OrangePOSHttp"
    private const val PORT = 8080
    private const val MAX_BODY = 1_048_576
    private val HQ_PASSWORD_HASH = hexToBytes("f707975cf616b703a34d22327ab5113fa763556437a6676c05f9a9225b970219")
    private val ENGINEER_PASSWORD_HASH = hexToBytes("965dea16e1258d066988aa6306715b3c370a3dfb7f1e172c7741c65c779629e6")

    private fun hexToBytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
  }
  private val store = LocalStore(context)
  private val running = AtomicBoolean(false)
  @Volatile private var workers = Executors.newFixedThreadPool(8)
  @Volatile private var socket: ServerSocket? = null

  fun start(): Boolean {
    if (!running.compareAndSet(false, true)) return true
    if (workers.isShutdown) workers = Executors.newFixedThreadPool(8)
    Thread {
      try {
        val server = ServerSocket(PORT, 32, java.net.InetAddress.getByName("0.0.0.0"))
        socket = server
        while (running.get()) {
          val client = try { server.accept() } catch (e: Exception) { if (running.get()) Log.w(TAG, "accept failed", e); break }
          workers.execute { handle(client) }
        }
      } catch (e: Exception) { Log.e(TAG, "Unable to bind 0.0.0.0:$PORT", e) }
      finally { running.set(false); try { socket?.close() } catch (_: Exception) {}; socket = null }
    }.apply { name = "OrangePOS-HTTP-Listener"; isDaemon = true; start() }
    return true
  }

  fun stop() {
    running.set(false)
    try { socket?.close() } catch (_: Exception) {}
    workers.shutdownNow()
  }

  fun isRunning(): Boolean = running.get() && socket?.isBound == true && socket?.isClosed == false

  private data class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: String, val remoteIp: String = "")
  private data class Response(val status: Int, val contentType: String = "application/json; charset=utf-8", val body: String)
  private data class PrintTemplatePersistResult(val error: String? = null, val sharedFolderSaved: Boolean = false, val sharedFolderSkipped: Boolean = false)
  private fun handle(client: Socket) {
    try {
      client.soTimeout = 8000
      val input = BufferedInputStream(client.getInputStream())
      val request = (readRequest(input) ?: return).copy(remoteIp = client.inetAddress.hostAddress.orEmpty())
      val response = route(request)
      val body = response.body.toByteArray(StandardCharsets.UTF_8)
      val reason = when (response.status) { 200 -> "OK"; 201 -> "Created"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; 413 -> "Payload Too Large"; 429 -> "Too Many Requests"; 423 -> "Locked"; else -> "Error" }
      val headers = "HTTP/1.1 ${response.status} $reason\r\n" +
        "Content-Type: ${response.contentType}\r\nContent-Length: ${body.size}\r\n" +
        "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
        "Access-Control-Allow-Headers: Content-Type, Authorization\r\nAccess-Control-Max-Age: 600\r\n" +
        "X-Content-Type-Options: nosniff\r\nCache-Control: no-store, no-cache, must-revalidate, max-age=0\r\nPragma: no-cache\r\nExpires: 0\r\nConnection: close\r\n\r\n"
      val out = client.getOutputStream(); out.write(headers.toByteArray(StandardCharsets.US_ASCII)); out.write(body); out.flush()
    } catch (e: Exception) { Log.d(TAG, "request ended: ${e.message}") }
    finally { try { client.close() } catch (_: Exception) {} }
  }

  private fun readRequest(input: BufferedInputStream): Request? {
    fun line(limit: Int = 8192): String? {
      val bytes = ByteArrayOutputStream()
      while (bytes.size() <= limit) {
        val value = input.read(); if (value < 0) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
        if (value == 10) break
        if (value != 13) bytes.write(value)
      }
      if (bytes.size() > limit) throw IllegalArgumentException("header too long")
      return bytes.toString("UTF-8")
    }
    val first = line() ?: return null
    val parts = first.split(' ')
    if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw IllegalArgumentException("bad request line")
    val headers = mutableMapOf<String, String>()
    while (true) {
      val h = line() ?: throw IllegalArgumentException("truncated headers")
      if (h.isEmpty()) break
      val colon = h.indexOf(':'); if (colon <= 0) throw IllegalArgumentException("bad header")
      headers[h.substring(0, colon).trim().lowercase()] = h.substring(colon + 1).trim()
    }
    if (headers.containsKey("transfer-encoding")) throw IllegalArgumentException("chunked requests not supported")
    val len = headers["content-length"]?.toIntOrNull() ?: 0
    if (len < 0 || len > MAX_BODY) throw IllegalArgumentException("body too large")
    val raw = ByteArray(len); var offset = 0
    while (offset < len) { val n = input.read(raw, offset, len - offset); if (n < 0) throw IllegalArgumentException("truncated body"); offset += n }
    val url = parts[1].split('?', limit = 2)
    val path = URLDecoder.decode(url[0], "UTF-8")
    val query = mutableMapOf<String, String>()
    if (url.size > 1) url[1].split('&').forEach { val p = it.split('=', limit = 2); query[URLDecoder.decode(p[0], "UTF-8")] = URLDecoder.decode(p.getOrElse(1) { "" }, "UTF-8") }
    return Request(parts[0].uppercase(), path, query, headers, String(raw, StandardCharsets.UTF_8))
  }

  private fun route(req: Request): Response {
    if (req.path == "/local-order") {
      if (!isLanClient(req)) return error(403, "local_order_lan_only")
      if (req.method != "GET") return error(405, "method_not_allowed")
      val page = StorefrontPageCache.renderedLocalPage(context)
        ?: return Response(503, "text/html; charset=utf-8", localOrderCacheMissPage())
      return Response(200, "text/html; charset=utf-8", page)
    }
    if (req.path.startsWith("/api/local-order/") && !isLanClient(req)) return error(403, "local_order_lan_only")
    if (req.method == "OPTIONS") return if (req.path.startsWith("/api/")) json(200, JSONObject().put("ok", true)) else Response(204, "text/plain; charset=utf-8", "")
    if (req.method == "GET") staticAsset(req.path)?.let { return Response(200, it.first, it.second) }
    if (req.path == "/api/ping" && req.method == "GET") return json(200, store.ping())
    if (req.path == "/api/local-order/menu" && req.method == "GET") {
      if (store.operationMode() == "dual") runCatching { SafSync.importMenuIfPresent(context) }
        .onFailure { Log.w(TAG, "local-order menu refresh failed", it) }
      val theme = StorefrontPageCache.themeMetadata(context)
      return json(200, JSONObject().put("ok", true).put("storeId", store.engineerConfig().optString("storeId"))
        .put("updatedAt", store.menuUpdatedAt()).put("menu", store.menu())
        .put("themeAvailable", theme != null).put("theme", theme ?: JSONObject()))
    }
    if (req.path == "/api/local-order/orders") return createLocalOrder(req)
    if (req.path == "/api/menu" && req.method == "GET") {
      if (store.operationMode() == "dual") runCatching { SafSync.importMenuIfPresent(context) }.onFailure { Log.w(TAG, "menu refresh before response failed", it) }
      return json(200, store.menu())
    }
    if (req.path == "/api/captcha" && req.method == "GET") {
      val deviceId = req.query["deviceId"]?.take(120) ?: return error(400, "device_id_required")
      val phone = req.query["phone"]?.trim()?.take(20).orEmpty()
      val clientIp = clientIp(req)
      val lockState = store.captchaLockStatus(phone, clientIp)
      val lockedUntil = lockState.optLong("lockedUntil", 0L)
      if (lockedUntil > System.currentTimeMillis()) {
        val seconds = maxOf(0L, (lockedUntil - System.currentTimeMillis() + 999) / 1000).toInt()
        return json(423, lockState.put("error", "captcha_locked").put("message", "驗證碼連續輸入錯誤 3 次，系統已暫停接單 5 分鐘，請稍後再試。")
          .put("failCount", 3).put("remainingAttempts", 0).put("retryAfterSeconds", seconds))
      }
      val challenge = store.makeCaptcha(deviceId)
      challenge.put("clientKey", lockState.optString("clientKey", "ip-unavailable"))
      return if (challenge.has("error")) json(400, challenge) else json(200, challenge)
    }
    if (req.path == "/api/order-lookup" && req.method == "GET") {
      val phone = req.query["phone"]?.trim()?.take(20) ?: return error(400, "phone_required")
      if (!phone.matches(Regex("09[0-9]{8}"))) return error(400, "phone_must_match_09XXXXXXXX")
      // The foreground service's 2-second SAF scan updates ready status in this same local store.
      val orders = store.ordersForPhoneToday(phone)
      return json(200, JSONObject().put("phone", phone).put("orders", orders).put("count", orders.length()))
    }
    if (req.path == "/api/order-status" && req.method == "GET") {
      val id = req.query["id"]?.take(80) ?: return error(400, "id_required")
      val order = findOrder(id) ?: return error(404, "order_not_found")
      if (order.optString("source") == "wifi_local" && !isLanClient(req)) return error(404, "order_not_found")
      val customerSafe = JSONObject(order.toString())
      customerSafe.remove("carrierId")
      customerSafe.put("carrierBound", order.optString("carrierId").isNotBlank())
      if (order.optString("source") == "wifi_local") customerSafe.put("number", order.optString("orderNumber"))
      return json(200, JSONObject().put("ok", true).put("order", customerSafe).put("id", id).put("status", order.optString("status")))
    }
    if (req.path == "/api/orders" && req.method == "GET") {
      if (!authorized(req)) return error(401, "hq_auth_required")
      return json(200, JSONObject().put("orders", activeOrders()))
    }
    if (req.path in setOf("/api/orders", "/api/order") && req.method == "POST") {
      val rateLimit = store.consumeOrderIpRateLimit(clientIp(req))
      if (!rateLimit.optBoolean("ok")) {
        rateLimit.put("error", "ip_rate_limit_exceeded")
          .put("message", "此網路位址每分鐘最多送出 3 筆訂單，請稍後再試。")
        return json(429, rateLimit)
      }
      val payload = parseBody(req) ?: return error(400, "invalid_json")
      val operationMode = store.operationMode()
      if (operationMode == "dual") runCatching { SafSync.importMenuIfPresent(context, force = true) }
        .onFailure { Log.w(TAG, "menu refresh before order validation failed", it) }
      val result = store.createOrder(payload, clientIp(req))
      if (result.status !in 200..299) return json(result.status, result.json)
      val createdOrder = result.json.optJSONObject("order") ?: return error(500, "order_creation_failed")
      if (operationMode == "single") {
        val autoAccepted = createdOrder.optBoolean("autoAccept", true)
        if (!autoAccepted) return json(result.status, JSONObject().put("success", true).put("order", createdOrder).put("autoAccepted", false))
        if (!result.json.optBoolean("idempotent", false)) OrangePOSServerService.notifyNewLocalOrder(context)
        val invoiceOrder = if (!result.json.optBoolean("idempotent", false)) EInvoiceService.issueIfEnabled(context, createdOrder) else createdOrder
        if (invoiceOrder.has("invoiceStatus")) store.saveInvoiceResult(invoiceOrder)
        return json(result.status, JSONObject().put("success", true).put("order", invoiceOrder).put("autoAccepted", autoAccepted))
      }
      if (createdOrder.optBoolean("autoAccept", true)) {
        val hostOrder = JSONObject(createdOrder.toString()).put("status", "preparing").put("updatedAt", java.time.Instant.now().toString())
        if (!sendOrderToHost(hostOrder)) {
          store.removeOrder(createdOrder.optString("id"))
          return error(409, "host_folder_write_failed")
        }
        val updated = store.updateStatus(createdOrder.optString("id"), "preparing") ?: hostOrder
        val invoiceOrder = EInvoiceService.issueIfEnabled(context, updated)
        if (invoiceOrder.has("invoiceStatus")) {
          store.saveInvoiceResult(invoiceOrder)
          sendOrderToHost(invoiceOrder)
        }
        return json(result.status, JSONObject().put("success", true).put("order", invoiceOrder).put("autoAccepted", true))
      }
      if (!sendOrderToHost(createdOrder)) {
        store.removeOrder(createdOrder.optString("id"))
        return error(409, "host_folder_write_failed")
      }
      return json(result.status, result.json)
    }
    if (req.path == "/api/hq/login" && req.method == "POST") return try {
      login(req)
    } catch (e: Exception) {
      Log.e(TAG, "HQ login failed", e)
      json(500, JSONObject().put("ok", false).put("error", "登入服務暫時無法使用"))
    }
    if (req.path.startsWith("/api/hq/")) {
      if (!authorized(req)) return error(401, "hq_auth_required")
      when (req.path) {
        "/api/lan/menu-sync" -> if (req.method == "GET") return json(200, SafSync.canonicalMenu(store.menu(), "pos") ?: JSONObject())
        "/api/hq/config" -> if (req.method == "GET") return json(200, store.hqStatus()) else if (req.method == "POST") return updateHqSettings(req)
        "/api/hq/print-template" -> if (req.method == "POST") return updateHqPrintTemplates(req)
        "/api/hq/menu" -> if (req.method == "GET") {
          if (store.operationMode() == "dual") runCatching { SafSync.importMenuIfPresent(context, force = true) }
            .onFailure { Log.w(TAG, "menu refresh before HQ editor response failed", it) }
          return json(200, store.menu())
        } else if (req.method == "POST") return updateHqMenu(req)
        "/api/hq/settings" -> if (req.method == "POST") return updateHqSettings(req)
        "/api/hq/delivery-report" -> if (req.method == "GET") {
          val platform = req.query["platform"] ?: "all"
          val from = req.query["from"] ?: return error(400, "from_date_required")
          val to = req.query["to"] ?: return error(400, "to_date_required")
          return json(200, store.deliveryReport(platform, from, to, req.query["search"].orEmpty()))
        }
        "/api/hq/commission-rates" -> if (req.method == "POST") {
          val payload = parseBody(req) ?: return error(400, "invalid_json")
          val result = store.saveDeliveryCommissionRates(payload.optDouble("uber", Double.NaN), payload.optDouble("foodpanda", Double.NaN))
          return json(if (result.optBoolean("ok")) 200 else 400, result)
        }
      }
      return error(404, "not_found")
    }
    val orderAction = Regex("^/api/orders/([A-Za-z0-9_-]{1,80})/(accept|reject|reject-block)$").matchEntire(req.path)
    if (orderAction != null && req.method == "POST") {
      if (!authorized(req)) return error(401, "hq_auth_required")
      val id = orderAction.groupValues[1]; val action = orderAction.groupValues[2]
      if (action == "accept") {
        val order = findOrder(id) ?: return error(404, "order_not_found")
        if (order.optString("status") !in setOf("pending", "preparing", "ready")) return error(409, "order_not_active")
        if (store.operationMode() == "single") {
          val updated = if (order.optString("status") == "pending") store.updateStatus(id, "preparing") ?: return error(409, "order_state_changed") else order
          val invoiceOrder = EInvoiceService.issueIfEnabled(context, updated)
          if (invoiceOrder.has("invoiceStatus")) store.saveInvoiceResult(invoiceOrder)
          return json(200, JSONObject().put("ok", true).put("order", invoiceOrder).put("resent", false))
        }
        val hostOrder = JSONObject(order.toString())
        if (hostOrder.optString("status") == "pending") hostOrder.put("status", "preparing").put("updatedAt", java.time.Instant.now().toString())
        if (!sendOrderToHost(hostOrder)) return error(409, "host_folder_write_failed")
        val updated = if (order.optString("status") == "pending") store.updateStatus(id, "preparing") ?: return error(409, "order_state_changed") else order
        val invoiceOrder = EInvoiceService.issueIfEnabled(context, updated)
        if (invoiceOrder.has("invoiceStatus")) {
          store.saveInvoiceResult(invoiceOrder)
          sendOrderToHost(invoiceOrder)
        }
        return json(200, JSONObject().put("ok", true).put("order", invoiceOrder).put("resent", order.optString("status") != "pending"))
      }
      val current = findOrder(id) ?: return error(404, "order_not_found")
      if (current.optString("status") != "pending") return error(409, "order_not_pending")
      val block = action == "reject-block" || runCatching { JSONObject(req.body).optBoolean("blockPhone", false) }.getOrDefault(false)
      val updated = store.updateStatus(id, "rejected", block) ?: return error(404, "order_not_found")
      return json(200, updated)
    }
    val cancelOrder = Regex("^/api/orders/([A-Za-z0-9_-]{1,80})/(cancel|cancelled|canceled)$").matchEntire(req.path)
    if (cancelOrder != null && req.method == "POST") {
      if (!authorized(req)) return error(401, "hq_auth_required")
      val id = cancelOrder.groupValues[1]
      if (store.operationMode() != "single" && findOrder(id)?.optString("serviceMode") != "delivery") return error(409, "local_cancel_single_mode_only")
      val updated = store.updateStatus(id, "cancelled") ?: return error(409, "order_not_cancellable")
      val voidResult = EInvoiceService.voidIfIssued(context, updated, "訂單取消")
      val invoiceStatus = voidResult.optString("invoiceStatus", "not_issued")
      val invoiceUpdated = JSONObject(updated.toString()).put("invoiceStatus", invoiceStatus)
      if (voidResult.has("error")) invoiceUpdated.put("invoiceError", voidResult.optString("error"))
      store.saveInvoiceResult(invoiceUpdated)
      return json(200, JSONObject().put("ok", true).put("order", invoiceUpdated).put("invoiceVoid", voidResult))
    }
    return error(if (req.path.startsWith("/api/")) 404 else 404, "not_found")
  }

  private fun createLocalOrder(req: Request): Response {
    if (req.method != "POST") return error(405, "method_not_allowed")
    if (!isLanClient(req)) return error(403, "local_order_lan_only")
    val rate = store.consumeWifiLocalIpRateLimit(clientIp(req))
    if (!rate.optBoolean("ok")) return json(429, JSONObject().put("ok", false).put("error", "local_order_rate_limited")
      .put("message", "送單速度過快，請稍後再試。請勿重複點擊送單。")
      .put("retryAfterSeconds", rate.optInt("retryAfterSeconds", 60)))
    val body = parseBody(req) ?: return error(400, "invalid_json")
    val configuredStoreId = store.engineerConfig().optString("storeId").trim()
    if (body.optString("storeId") != configuredStoreId) return error(409, "store_id_mismatch")
    if (body.has("remoteDetails") || body.optString("mode").equals("remote", true) || body.optString("mode") == "遠端預約") {
      return error(400, "remote_mode_not_supported_on_local_order")
    }
    val requestedMode = body.optString("mode").trim().lowercase()
    val tableName = body.optString("tableName").trim().take(40)
    val serviceMode = when {
      requestedMode in setOf("內用", "dinein", "dine_in", "instore_dinein") -> "instore_dinein"
      requestedMode in setOf("現場外帶", "外帶", "takeout", "instore_takeout") -> "instore_takeout"
      requestedMode.isBlank() && tableName.isNotBlank() -> "instore_dinein"
      requestedMode.isBlank() -> "instore_takeout"
      else -> return error(400, "invalid_local_order_mode")
    }
    val lines = body.optJSONArray("lines") ?: return error(400, "items_required")
    if (lines.length() !in 1..100) return error(400, "invalid_items")
    val items = org.json.JSONArray()
    for (index in 0 until lines.length()) {
      val line = lines.optJSONObject(index) ?: return error(400, "invalid_item")
      val choices = line.optJSONArray("choices") ?: org.json.JSONArray()
      items.put(JSONObject().put("productId", line.optString("productId").take(100))
        .put("quantity", line.optInt("quantity", 0)).put("customizations", org.json.JSONArray(choices.toString())))
    }
    val clientIp = clientIp(req)
    val deviceHash = java.security.MessageDigest.getInstance("SHA-256")
      .digest(clientIp.toByteArray(StandardCharsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    val clientRequestId = body.optString("clientRequestId").trim().take(50)
    if (!clientRequestId.matches(Regex("[A-Za-z0-9._:-]{1,50}"))) return error(400, "invalid_request_id")
    val payload = JSONObject().put("_wifiLocalOrder", true).put("source", "wifi_local")
      .put("storeId", configuredStoreId).put("serviceMode", serviceMode)
      .put("tableNumber", if (serviceMode == "instore_dinein") tableName else "")
      .put("deviceId", "wifi-$deviceHash").put("clientRequestId", clientRequestId)
      .put("items", items).put("orderNoteSelections", body.optJSONArray("orderNoteSelections") ?: org.json.JSONArray())
      .put("note", body.optString("note").take(300)).put("pickupTime", body.optString("pickupTime").take(80))
    if (store.operationMode() == "dual") runCatching { SafSync.importMenuIfPresent(context, force = true) }
      .onFailure { Log.w(TAG, "menu refresh before local-order validation failed", it) }
    val trustedStorefrontMenu = StorefrontPageCache.themeMetadata(context)?.optJSONObject("menuData")
    val result = store.createOrder(payload, clientIp, trustedStorefrontMenu)
    if (result.status !in 200..299) {
      val failure = JSONObject(result.json.toString()).put("ok", false)
      if (!failure.has("message")) failure.put("message", failure.optString("error", "訂單驗證失敗。"))
      return json(result.status, failure)
    }
    val createdOrder = result.json.optJSONObject("order") ?: return error(500, "order_creation_failed")
    if (result.json.optBoolean("idempotent", false)) return localOrderSuccess(result.status, createdOrder, createdOrder.optBoolean("autoAccept", true))
    val operationMode = store.operationMode()
    if (operationMode == "single") {
      val autoAccepted = createdOrder.optBoolean("autoAccept", true)
      if (!autoAccepted) return localOrderSuccess(result.status, createdOrder, false)
      OrangePOSServerService.notifyNewLocalOrder(context)
      val invoiceOrder = EInvoiceService.issueIfEnabled(context, createdOrder)
      if (invoiceOrder.has("invoiceStatus")) store.saveInvoiceResult(invoiceOrder)
      return localOrderSuccess(result.status, invoiceOrder, true)
    }
    if (createdOrder.optBoolean("autoAccept", true)) {
      val hostOrder = JSONObject(createdOrder.toString()).put("status", "preparing").put("updatedAt", java.time.Instant.now().toString())
      if (!sendOrderToHost(hostOrder)) {
        store.removeOrder(createdOrder.optString("id"))
        return error(409, "host_folder_write_failed")
      }
      val updated = store.updateStatus(createdOrder.optString("id"), "preparing") ?: hostOrder
      val invoiceOrder = EInvoiceService.issueIfEnabled(context, updated)
      if (invoiceOrder.has("invoiceStatus")) {
        store.saveInvoiceResult(invoiceOrder)
        sendOrderToHost(invoiceOrder)
      }
      return localOrderSuccess(result.status, invoiceOrder, true)
    }
    if (!sendOrderToHost(createdOrder)) {
      store.removeOrder(createdOrder.optString("id"))
      return error(409, "host_folder_write_failed")
    }
    return localOrderSuccess(result.status, createdOrder, false)
  }

  private fun localOrderSuccess(status: Int, order: JSONObject, autoAccepted: Boolean): Response {
    val customerOrder = JSONObject(order.toString()).put("number", order.optString("orderNumber"))
    return json(status, JSONObject().put("ok", true).put("success", true).put("order", customerOrder).put("autoAccepted", autoAccepted))
  }

  private fun isLanClient(req: Request): Boolean = runCatching {
    val address = java.net.InetAddress.getByName(req.remoteIp.trim())
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress) false
    else address.isSiteLocalAddress || address.isLinkLocalAddress ||
      (address is java.net.Inet6Address && ((address.address[0].toInt() and 0xff) and 0xfe) == 0xfc)
  }.getOrDefault(false)

  private fun localOrderCacheMissPage() = "<!doctype html><html lang=\"zh-Hant\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>店內點餐尚未快取</title><body style=\"font:16px system-ui,sans-serif;max-width:560px;margin:12vh auto;padding:24px;color:#26382b;background:#f4f7f4\"><h1>店內點餐頁尚未快取</h1><p>請先讓小助手在可連網狀態完成門市頁同步，之後此頁即可離線顯示已快取的品牌門面、菜單與海報。</p><p>同步完成後重新整理此網址。</p></body></html>"

  private fun staticAsset(path: String): Pair<String, String>? {
    val storeId = store.engineerConfig().optString("storeId").trim()
    val isConfiguredStoreRoot = storeId.matches(Regex("[A-Za-z0-9_-]{1,80}")) && path in setOf("/$storeId", "/$storeId/")
    val assetPath = if (isConfiguredStoreRoot) "/" else path
    val asset = when (assetPath) { "/", "/index.html" -> "index.html"; "/hq-orangepos", "/hq-orangepos/" -> "hq-orangepos.html"; "/hq-monitor.html" -> "hq-monitor.html"; else -> return null }
    return try { context.assets.open("web/$asset").bufferedReader().use { ("text/html; charset=utf-8" to it.readText()) } } catch (_: Exception) { "text/html; charset=utf-8" to fallbackPage(asset) }
  }
  private fun fallbackPage(file: String) = "<!doctype html><html lang=\"zh-Hant\"><meta charset=\"utf-8\"><title>OrangePOS</title><body><h1>OrangePOS Remote Helper</h1><p>Missing bundled page: ${file.replace("<", "")}</p></body></html>"
  private fun parseBody(req: Request): JSONObject? = try { JSONObject(req.body) } catch (_: Exception) { null }
  private fun json(status: Int, obj: JSONObject) = Response(status, "application/json; charset=utf-8", obj.toString())
  private fun error(status: Int, code: String) = json(status, JSONObject().put("error", code))
  private fun clientIp(req: Request): String {
    val remote = req.remoteIp.trim().take(128)
    val isLocalProxy = remote == "127.0.0.1" || remote == "::1" || remote == "0:0:0:0:0:0:0:1"
    if (isLocalProxy) {
      val forwarded = req.headers["cf-connecting-ip"]?.trim()?.take(128).orEmpty()
      if (forwarded.isNotEmpty() && android.util.Patterns.IP_ADDRESS.matcher(forwarded).matches()) return forwarded
    }
    return remote
  }
  private fun sendOrderToHost(order: JSONObject): Boolean = if (store.operationMode() == "dual") {
    LanPosSync.dispatchIncomingOrder(context, order)
  } else {
    SafSync.writeIncomingOrder(context, order)
  }
  private fun findOrder(id: String) = store.orders().let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) }.firstOrNull { it.optString("id") == id } }
  private fun activeOrders() = store.orders().let { list -> org.json.JSONArray().also { out -> for (i in 0 until list.length()) list.optJSONObject(i)?.takeIf { it.optString("status") in setOf("pending", "preparing", "ready") }?.let(out::put) } }

  private fun login(req: Request): Response {
    val body = parseBody(req) ?: return json(400, JSONObject().put("ok", false).put("error", "密碼錯誤"))
    val now = System.currentTimeMillis()
    if (store.lockUntil() > now) return json(423, JSONObject().put("ok", false).put("error", "登入暫時鎖定").put("retryAfter", store.lockUntil()).put("retryAfterSeconds", ((store.lockUntil() - now + 999) / 1000)))
    val passwordDigest = MessageDigest.getInstance("SHA-256").digest(body.optString("password").toByteArray(StandardCharsets.UTF_8))
    val hqMatch = MessageDigest.isEqual(passwordDigest, HQ_PASSWORD_HASH)
    val engineerMatch = MessageDigest.isEqual(passwordDigest, ENGINEER_PASSWORD_HASH)
    if (!hqMatch && !engineerMatch) {
      val attempts = store.badLoginCount() + 1
      if (attempts >= 3) { store.setBadLoginCount(0); store.setLockUntil(now + 30 * 60_000L); return json(423, JSONObject().put("ok", false).put("error", "密碼錯誤").put("retryAfter", now + 30 * 60_000L).put("retryAfterSeconds", 1800)) }
      store.setBadLoginCount(attempts)
      return json(401, JSONObject().put("ok", false).put("error", "密碼錯誤").put("attemptsRemaining", 3 - attempts))
    }
    store.setBadLoginCount(0); store.setLockUntil(0)
    val token = java.util.UUID.randomUUID().toString()
    store.setHqToken(token, now + 12 * 60 * 60_000L)
    return json(200, JSONObject().put("ok", true).put("token", token).put("expiresAt", now + 12 * 60 * 60_000L))
  }
  private fun authorized(req: Request): Boolean {
    val header = req.headers["authorization"] ?: return false
    return store.validHqToken(header.removePrefix("Bearer ").trim())
  }
  private fun updateHqMenu(req: Request): Response {
    val body = parseBody(req) ?: return error(400, "invalid_json")
    if (!body.has("categories") || body.optJSONArray("categories") == null) return error(400, "categories_required")
    val printTemplates = if (body.has("printTemplates")) {
      body.optJSONObject("printTemplates") ?: return error(400, "invalid_print_templates")
    } else null
    if (printTemplates != null) {
      val templateError = validatePrintTemplates(printTemplates)
      if (templateError != null) return error(400, templateError)
    }
    val exported = SafSync.menuSyncPayload(body, store.settings(), store.menu())
      ?: return error(400, "invalid_menu")
    if (store.operationMode() == "single") {
      if (!store.saveMenuVersioned(exported, "hq_lan", "local_only", "HQ 本機")) return error(409, "stale_menu_version")
      printTemplates?.let { templates ->
        persistPrintTemplates(templates).error?.let { Log.w(TAG, "HQ menu saved, but attached print templates were not fully relayed: $it") }
      }
      return json(200, JSONObject().put("ok", true).put("saved", true).put("menu", exported))
    }
    var sentByLan = false
    var savedFile: String? = null
    val lanEnabled = LanPosSync.enabled(context)
    if (lanEnabled) sentByLan = LanPosSync.sendMenu(context, exported)
    val sharedFolderWritable = SafSync.hasWritableSharedFolder(context)
    // Publish the SAF event whenever the authorized shared folder is writable; otherwise keep
    // the HQ snapshot locally and still accept it instead of rejecting for missing SAF access.
    val writeError = if (sharedFolderWritable) SafSync.writeMenuUpdate(context, exported) else null
    val sharedFolderSkipped = !sharedFolderWritable
    if (writeError != null && !sentByLan) {
      return error(409, if (lanEnabled) "lan_send_failed_and_$writeError" else writeError)
    }
    if (writeError == null && !sharedFolderSkipped) {
      savedFile = context.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
        .getString("last_hq_menu_update_file", "")
    }
    val target = when {
      sentByLan && writeError == null && !sharedFolderSkipped -> "LAN+SAF"
      sentByLan -> "LAN"
      sharedFolderSkipped -> "LOCAL"
      else -> "SAF"
    }
    val syncState = if (!sentByLan && sharedFolderSkipped) "local_only" else "pending_host_confirmation"
    val source = when { sentByLan -> "hq_lan"; sharedFolderSkipped -> "hq_local"; else -> "hq_saf" }
    if (!store.saveMenuVersioned(exported, source, syncState,
        target, syncedAtMs = System.currentTimeMillis())) return error(409, "stale_menu_version")
    var templateError: String? = null
    printTemplates?.let { templates ->
      templateError = persistPrintTemplates(templates).error
      templateError?.let { Log.w(TAG, "HQ menu saved, but attached print templates were not fully relayed: $it") }
    }
    return json(200, JSONObject().put("ok", true).put("saved", true).put("savedLocally", true).put("lanSent", sentByLan)
      .put("sharedFolderSaved", !sharedFolderSkipped && savedFile != null && templateError == null)
      .put("sharedFolderSkipped", sharedFolderSkipped)
      .put("sharedFolderFile", savedFile ?: "").put("sharedFolderError", writeError ?: templateError ?: "")
      .put("menuVersion", exported.optLong("updatedAt")).put("menu", exported))
  }

  private fun updateHqPrintTemplates(req: Request): Response {
    val body = parseBody(req) ?: return error(400, "invalid_json")
    val templates = if (body.has("printTemplates")) {
      body.optJSONObject("printTemplates") ?: return error(400, "invalid_print_templates")
    } else body
    validatePrintTemplates(templates)?.let { return error(400, it) }
    val persistence = persistPrintTemplates(templates)
    if (persistence.error != null) {
      return json(409, JSONObject().put("ok", false).put("savedLocally", persistence.error != "print_templates_local_save_failed")
        .put("sharedFolderSaved", false).put("error", persistence.error))
    }
    return json(200, JSONObject().put("ok", true).put("saved", true)
      .put("sharedFolderSaved", persistence.sharedFolderSaved).put("sharedFolderSkipped", persistence.sharedFolderSkipped)
      .put("sharedFolderFile", if (persistence.sharedFolderSaved) "print_templates.json" else ""))
  }

  private fun validatePrintTemplates(templates: JSONObject): String? {
    val supported = setOf("receipt", "hold", "kitchen", "callNumber", "label")
    for (key in supported) {
      if (templates.has(key) && templates.optJSONObject(key) == null) return "invalid_print_template_$key"
    }
    return null
  }

  private fun defaultPrintTemplate(kind: String): JSONObject = JSONObject()
    .put("enabled", true)
    .put("cutMode", "whole_order")
    .put("totalQuantity", true)
    .put("itemDivider", false)
    .put("dividerWidthRatio", if (kind == "kitchen" || kind == "hold") 0.66 else 1.0)
    .put("hideIfEmpty", true)
    .put("modifierWrapMode", "whole_token")
    .put("footerFreeText", "")
    .put("blocks", JSONArray())
    .put("customFields", JSONArray())

  private fun completePrintTemplates(templates: JSONObject): JSONObject {
    val supported = listOf("receipt", "hold", "kitchen", "callNumber", "label")
    val completed = JSONObject(templates.toString())
    for (kind in supported) {
      val supplied = templates.opt(kind)
      if (templates.has(kind) && supplied !is JSONObject) throw IllegalArgumentException("invalid_print_template_$kind")
      val template = if (supplied is JSONObject) JSONObject(supplied.toString()) else JSONObject()
      val defaults = defaultPrintTemplate(kind)
      val defaultKeys = defaults.keys()
      while (defaultKeys.hasNext()) {
        val key = defaultKeys.next()
        if (!template.has(key) || template.isNull(key)) template.put(key, defaults.get(key))
      }
      when (val blocks = template.opt("blocks")) {
        is JSONArray -> for (index in 0 until blocks.length()) {
          blocks.optJSONObject(index)?.let { block -> if (!block.has("hideIfEmpty") || block.isNull("hideIfEmpty")) block.put("hideIfEmpty", true) }
        }
        is JSONObject -> {
          val keys = blocks.keys()
          while (keys.hasNext()) blocks.optJSONObject(keys.next())?.let { block ->
            if (!block.has("hideIfEmpty") || block.isNull("hideIfEmpty")) block.put("hideIfEmpty", true)
          }
        }
      }
      completed.put(kind, template)
    }
    return completed
  }

  private fun persistPrintTemplates(templates: JSONObject): PrintTemplatePersistResult {
    val completed = try { completePrintTemplates(templates) } catch (error: Exception) {
      return PrintTemplatePersistResult(error = error.message ?: "invalid_print_templates")
    }
    validatePrintTemplates(completed)?.let { return PrintTemplatePersistResult(error = it) }
    if (!store.savePrintTemplates(JSONObject(completed.toString()))) return PrintTemplatePersistResult(error = "print_templates_local_save_failed")
    if (store.operationMode() != "dual" || !SafSync.hasWritableSharedFolder(context)) {
      return PrintTemplatePersistResult(sharedFolderSkipped = true)
    }
    val sharedError = SafSync.writePrintTemplates(context, completed)
    return PrintTemplatePersistResult(error = sharedError, sharedFolderSaved = sharedError == null)
  }

  private fun updateHqSettings(req: Request): Response {
    val body = parseBody(req) ?: return error(400, "invalid_json")
    val merged = store.settings()
    val values = body.optJSONObject("settings") ?: body
    val allowed = setOf("acceptingOrders")
    val keys = values.keys()
    while (keys.hasNext()) { val key = keys.next(); if (key in allowed) merged.put(key, values.get(key)) }
    store.saveSettings(merged)
    OrangePOSServerService.requestTunnelStatusReport(context)
    return json(200, JSONObject().put("saved", true).put("settings", store.hqStatus()))
  }
}
