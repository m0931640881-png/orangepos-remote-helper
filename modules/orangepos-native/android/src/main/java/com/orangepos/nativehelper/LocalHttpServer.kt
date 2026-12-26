package com.orangepos.nativehelper

import android.content.Context
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.documentfile.provider.DocumentFile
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
    val storeApiPath = Regex("^/(store[a-z0-9_-]*)(/api/.*)$", RegexOption.IGNORE_CASE).matchEntire(req.path)
    if (storeApiPath != null) return route(req.copy(path = storeApiPath.groupValues[2]))
    if (req.method == "OPTIONS") return if (req.path.startsWith("/api/")) json(200, JSONObject().put("ok", true)) else Response(204, "text/plain; charset=utf-8", "")
    if (req.method == "GET") staticAsset(req.path)?.let { return Response(200, it.first, it.second) }
    if (req.path.startsWith("/api/menu-manager/") && !isLoopback(req)) return error(403, "menu_manager_local_only")
    if (req.path == "/api/menu-manager/menu" && req.method == "GET") {
      if (store.operationMode() == "dual") runCatching { SafSync.importMenuIfPresent(context, force = true) }
        .onFailure { Log.w(TAG, "menu refresh before local editor response failed", it) }
      return json(200, JSONObject().put("mode", store.operationMode()).put("menu", store.menu()))
    }
    if (req.path == "/api/menu-manager/save" && req.method == "POST") {
      if (store.operationMode() != "single") return json(409, JSONObject().put("error", "dual_mode_read_only").put("message", "雙機版菜單由橘點 POS 主機統一管理。"))
      val body = parseBody(req) ?: return error(400, "invalid_json")
      val editorMenu = SafSync.unwrapMenu(body) ?: return invalidMenu(SafSync.menuValidationError(body))
      val canonical = SafSync.menuSyncPayload(editorMenu, store.settings(), store.menu())
        ?: return invalidMenu(SafSync.menuValidationError(editorMenu))
      store.saveMenu(canonical)
      val snapshotError = SafSync.writeMenuSyncSnapshot(context, canonical)
      return json(200, JSONObject().put("ok", true).put("menu", canonical)
        .put("menuSyncSaved", snapshotError == null).put("menuSyncError", snapshotError ?: ""))
    }
    if (req.path == "/api/menu-manager/file" && req.method == "POST") return exportMenuManagerFile(req)
    if (req.path == "/api/ping" && req.method == "GET") {
      val ping = store.ping().put("hqModules", store.hqModuleAccess())
      return json(200, ping)
    }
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
      val customerSafe = JSONObject(order.toString())
      customerSafe.remove("carrierId")
      customerSafe.put("carrierBound", order.optString("carrierId").isNotBlank())
      return json(200, JSONObject().put("order", customerSafe).put("id", id).put("status", order.optString("status")))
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
        "/api/hq/modules" -> when (req.method) {
          "GET" -> return json(200, JSONObject().put("modules", store.hqModuleAccess()))
          "POST" -> {
            val body = parseBody(req) ?: return error(400, "invalid_json")
            val module = body.optString("module").trim()
            val enabled = body.opt("enabled") as? Boolean ?: return error(400, "enabled_boolean_required")
            val result = store.setHqModuleAccess(module, enabled)
            return json(if (result.optBoolean("ok")) 200 else 400, result)
          }
          else -> return error(405, "method_not_allowed")
        }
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

  private fun staticAsset(path: String): Pair<String, String>? {
    val asset = when (path) {
      "/", "/index.html" -> "index.html"
      "/hq-orangepos", "/hq-orangepos/" -> "hq-orangepos.html"
      "/hq-monitor.html" -> "hq-monitor.html"
      "/menu-manager", "/menu-manager/" -> "menu-manager.html"
      else -> if (Regex("^/store[a-z0-9_-]*/?$", RegexOption.IGNORE_CASE).matches(path)) "index.html" else return null
    }
    return try { context.assets.open("web/$asset").bufferedReader().use { ("text/html; charset=utf-8" to it.readText()) } } catch (_: Exception) { "text/html; charset=utf-8" to fallbackPage(asset) }
  }
  private fun isLoopback(req: Request): Boolean = runCatching {
    val address = java.net.InetAddress.getByName(req.remoteIp)
    address.isLoopbackAddress
  }.getOrDefault(false)

  private fun exportMenuManagerFile(req: Request): Response {
    val body = parseBody(req) ?: return error(400, "invalid_json")
    return when (body.optString("kind")) {
      "template" -> {
        val content = body.optString("content")
        val header = "分類名稱,商品名稱,價格,客製化群組,是否必選(是/否),選擇方式(單選/多選),最多可選數量,選項名稱,加價金額"
        if (content.toByteArray(StandardCharsets.UTF_8).size > 512 * 1024 || !content.removePrefix("\uFEFF").startsWith(header)) return error(400, "invalid_csv_template")
        val bytes = (if (content.startsWith("\uFEFF")) content else "\uFEFF$content").toByteArray(StandardCharsets.UTF_8)
        writeDownload("OrangePOS_Menu_Template.csv", "text/csv", bytes)
      }
      "menu" -> {
        if (store.operationMode() != "single") return json(409, JSONObject().put("error", "dual_mode_read_only").put("message", "雙機版菜單由橘點 POS 主機管理，不可由小助手匯出。"))
        val source = SafSync.unwrapMenu(body) ?: return invalidMenu(SafSync.menuValidationError(body))
        val canonical = SafSync.menuSyncPayload(source, store.settings(), store.menu())
          ?: return invalidMenu(SafSync.menuValidationError(source))
        val bytes = (canonical.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > 10 * 1_048_576) return error(413, "menu_sync_too_large")
        writeDownload("menu_sync.json", "application/json", bytes)
      }
      else -> error(400, "unknown_file_kind")
    }
  }

  private fun writeDownload(fileName: String, mimeType: String, bytes: ByteArray): Response {
    return try {
      val uri: android.net.Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/OrangePOS/"
        val existing = context.contentResolver.query(
          MediaStore.Downloads.EXTERNAL_CONTENT_URI,
          arrayOf(MediaStore.MediaColumns._ID),
          "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
          arrayOf(fileName, relativePath), null
        )
        existing?.use { cursor ->
          while (cursor.moveToNext()) {
            val id = cursor.getLong(0)
            context.contentResolver.delete(android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null)
          }
        }
        val values = ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
          put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
          put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val created = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: return json(500, JSONObject().put("error", "download_destination_unavailable"))
        try {
          context.contentResolver.openOutputStream(created, "w")?.use { it.write(bytes); it.flush() }
            ?: throw IllegalStateException("download_output_stream_unavailable")
          context.contentResolver.update(created, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
          created
        } catch (failure: Exception) {
          context.contentResolver.delete(created, null, null)
          throw failure
        }
      } else {
        val tree = SafSync.folderUri(context) ?: return json(409, JSONObject().put("error", "download_unavailable_before_android_10").put("message", "此 Android 版本需先授權 Download/OrangePOS 共用資料夾。"))
        val root = DocumentFile.fromTreeUri(context, tree)?.takeIf { it.isDirectory && it.canWrite() }
          ?: return error(409, "shared_folder_permission_unavailable")
        root.findFile(fileName)?.let { if (!it.delete()) return error(409, "download_replace_failed") }
        val target = root.createFile(mimeType, fileName) ?: return error(500, "download_create_failed")
        val output = context.contentResolver.openOutputStream(target.uri, "wt") ?: return error(500, "download_open_failed")
        output.use { it.write(bytes); it.flush() }
        target.uri
      }
      json(200, JSONObject().put("ok", true).put("fileName", fileName).put("uri", uri.toString()).put("folder", "Download/OrangePOS"))
    } catch (error: Exception) {
      Log.w(TAG, "menu manager file export failed", error)
      json(500, JSONObject().put("error", "download_write_failed").put("message", error.message ?: "無法寫入 Download/OrangePOS。"))
    }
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
    if (store.operationMode() == "dual" && !store.isHqModuleAllowed("dual")) return error(403, "hq_module_disabled")
    val exported = SafSync.menuSyncPayload(body, store.settings(), store.menu())
      ?: return invalidMenu(SafSync.menuValidationError(body))
    if (store.operationMode() == "single") {
      store.saveMenu(exported)
      val snapshotError = SafSync.writeMenuSyncSnapshot(context, exported)
      return json(200, JSONObject().put("ok", true).put("saved", true).put("menu", exported)
        .put("menuSyncSaved", snapshotError == null).put("menuSyncError", snapshotError ?: ""))
    }
    var sentByLan = false
    var savedFile: String? = null
    if (LanPosSync.enabled(context)) sentByLan = LanPosSync.sendMenu(context, exported)
    if (!sentByLan) {
      val writeError = SafSync.writeMenuUpdate(context, exported)
      if (writeError != null) return error(409, if (LanPosSync.enabled(context)) "lan_send_failed_and_$writeError" else writeError)
      savedFile = context.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
        .getString("last_hq_menu_update_file", "")
    }
    store.saveMenu(exported)
    val snapshotError = SafSync.writeMenuSyncSnapshot(context, exported)
    return json(200, JSONObject().put("saved", true).put("lanSent", sentByLan)
      .put("sharedFolderSaved", snapshotError == null || savedFile != null)
      .put("menuSyncSaved", snapshotError == null).put("menuSyncError", snapshotError ?: "")
      .put("sharedFolderFile", if (snapshotError == null) "menu_sync.json" else savedFile ?: "")
      .put("menuVersion", exported.optLong("updatedAt")).put("menu", exported))
  }

  private fun invalidMenu(message: String): Response =
    json(400, JSONObject().put("error", "invalid_menu").put("message", message))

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
