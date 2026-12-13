package com.orangepos.nativehelper

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class LocalHttpServer(private val context: Context) {
  companion object { private const val TAG = "OrangePOSHttp"; private const val PORT = 8080; private const val MAX_BODY = 1_048_576; private const val ORDER_POST_LIMIT = 30; private const val ORDER_POST_WINDOW_MS = 60_000L }
  private val store = LocalStore(context)
  private val running = AtomicBoolean(false)
  private val orderPostWindows = ConcurrentHashMap<String, java.util.ArrayDeque<Long>>()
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

  private data class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: String)
  private data class Response(val status: Int, val contentType: String = "application/json; charset=utf-8", val body: String)
  private fun handle(client: Socket) {
    try {
      client.soTimeout = 8000
      val input = BufferedInputStream(client.getInputStream())
      val request = readRequest(input) ?: return
      val response = route(request, client.inetAddress?.hostAddress ?: "unknown")
      val body = response.body.toByteArray(StandardCharsets.UTF_8)
      val reason = when (response.status) { 200 -> "OK"; 201 -> "Created"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; 413 -> "Payload Too Large"; 429 -> "Too Many Requests"; 423 -> "Locked"; else -> "Error" }
      val headers = "HTTP/1.1 ${response.status} $reason\r\n" +
        "Content-Type: ${response.contentType}\r\nContent-Length: ${body.size}\r\n" +
        "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
        "Access-Control-Allow-Headers: Content-Type, Authorization\r\nAccess-Control-Max-Age: 600\r\n" +
        "X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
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

  private fun route(req: Request, clientIp: String): Response {
    if (req.method == "OPTIONS") return Response(204, "text/plain; charset=utf-8", "")
    if (req.method == "GET") staticAsset(req.path)?.let { return Response(200, it.first, it.second) }
    if (req.path == "/api/ping" && req.method == "GET") return json(200, store.ping())
    if (req.path == "/api/menu" && req.method == "GET") return json(200, store.menu())
    if (req.path == "/api/captcha" && req.method == "GET") {
      val deviceId = req.query["deviceId"]?.take(120) ?: return error(400, "device_id_required")
      val challenge = store.makeCaptcha(deviceId)
      return if (challenge.has("error")) json(400, challenge) else json(200, challenge)
    }
    if (req.path == "/api/order-status" && req.method == "GET") {
      val id = req.query["id"]?.take(80) ?: return error(400, "id_required")
      val order = findOrder(id) ?: return error(404, "order_not_found")
      return json(200, JSONObject().put("order", order).put("id", id).put("status", order.optString("status")))
    }
    if (req.path == "/api/orders" && req.method == "GET") {
      if (!authorized(req)) return error(401, "hq_auth_required")
      return json(200, JSONObject().put("orders", activeOrders()))
    }
    if (req.path == "/api/orders" && req.method == "POST") {
      if (!allowOrderPost(clientIp)) return error(429, "order_rate_limited")
      val payload = parseBody(req) ?: return error(400, "invalid_json")
      val result = store.createOrder(payload)
      return json(result.status, result.json)
    }
    if (req.path == "/api/hq/login" && req.method == "POST") return login(req)
    if (req.path.startsWith("/api/hq/")) {
      if (!authorized(req)) return error(401, "hq_auth_required")
      when (req.path) {
        "/api/hq/config" -> if (req.method == "GET") return json(200, store.hqStatus()) else if (req.method == "POST") return updateHqSettings(req)
        "/api/hq/menu" -> if (req.method == "GET") return json(200, store.menu()) else if (req.method == "POST") return updateHqMenu(req)
        "/api/hq/settings" -> if (req.method == "POST") return updateHqSettings(req)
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
        val hostOrder = JSONObject(order.toString())
        if (hostOrder.optString("status") == "pending") hostOrder.put("status", "preparing").put("updatedAt", java.time.Instant.now().toString())
        if (store.engineerConfig().optBoolean("dualDeviceEnabled", true) && !SafSync.writeIncomingOrder(context, hostOrder)) return error(409, "host_folder_write_failed")
        val updated = if (order.optString("status") == "pending") store.updateStatus(id, "preparing") ?: return error(409, "order_state_changed") else order
        return json(200, JSONObject().put("ok", true).put("order", updated).put("resent", order.optString("status") != "pending"))
      }
      val current = findOrder(id) ?: return error(404, "order_not_found")
      if (current.optString("status") != "pending") return error(409, "order_not_pending")
      val block = action == "reject-block" || runCatching { JSONObject(req.body).optBoolean("blockPhone", false) }.getOrDefault(false)
      val updated = store.updateStatus(id, "rejected", block) ?: return error(404, "order_not_found")
      return json(200, updated)
    }
    return error(if (req.path.startsWith("/api/")) 404 else 404, "not_found")
  }

  private fun staticAsset(path: String): Pair<String, String>? {
    val asset = when (path) { "/", "/index.html" -> "index.html"; "/hq-orangepos", "/hq-orangepos/" -> "hq-orangepos.html"; "/hq-monitor.html" -> "hq-monitor.html"; else -> return null }
    return try { context.assets.open("web/$asset").bufferedReader().use { ("text/html; charset=utf-8" to it.readText()) } } catch (_: Exception) { "text/html; charset=utf-8" to fallbackPage(asset) }
  }
  private fun fallbackPage(file: String) = "<!doctype html><html lang=\"zh-Hant\"><meta charset=\"utf-8\"><title>OrangePOS</title><body><h1>OrangePOS Remote Helper</h1><p>Missing bundled page: ${file.replace("<", "")}</p></body></html>"
  private fun parseBody(req: Request): JSONObject? = try { JSONObject(req.body) } catch (_: Exception) { null }
  private fun allowOrderPost(clientIp: String): Boolean {
    val window = orderPostWindows.computeIfAbsent(clientIp) { java.util.ArrayDeque<Long>() }
    synchronized(window) {
      val now = System.currentTimeMillis()
      while (window.peekFirst()?.let { now - it >= ORDER_POST_WINDOW_MS } == true) window.removeFirst()
      if (window.size >= ORDER_POST_LIMIT) return false
      window.addLast(now)
      return true
    }
  }
  private fun json(status: Int, obj: JSONObject) = Response(status, "application/json; charset=utf-8", obj.toString())
  private fun error(status: Int, code: String) = json(status, JSONObject().put("error", code))
  private fun findOrder(id: String) = store.orders().let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) }.firstOrNull { it.optString("id") == id } }
  private fun activeOrders() = store.orders().let { list -> org.json.JSONArray().also { out -> for (i in 0 until list.length()) list.optJSONObject(i)?.takeIf { it.optString("status") in setOf("pending", "preparing", "ready") }?.let(out::put) } }

  private fun login(req: Request): Response {
    val body = parseBody(req) ?: return error(400, "invalid_json")
    val now = System.currentTimeMillis()
    if (store.lockUntil() > now) return json(423, JSONObject().put("error", "login_locked").put("retryAfter", store.lockUntil()).put("retryAfterSeconds", ((store.lockUntil() - now + 999) / 1000)))
    if (body.optString("password") != store.hqPassword()) {
      val attempts = store.badLoginCount() + 1
      if (attempts >= 3) { store.setBadLoginCount(0); store.setLockUntil(now + 30 * 60_000L); return json(423, JSONObject().put("error", "login_locked").put("retryAfter", now + 30 * 60_000L).put("retryAfterSeconds", 1800)) }
      store.setBadLoginCount(attempts)
      return json(401, JSONObject().put("error", "invalid_credentials").put("attemptsRemaining", 3 - attempts))
    }
    store.setBadLoginCount(0); store.setLockUntil(0)
    val token = java.util.UUID.randomUUID().toString()
    store.setHqToken(token, now + 12 * 60 * 60_000L)
    return json(200, JSONObject().put("token", token).put("expiresAt", now + 12 * 60 * 60_000L))
  }
  private fun authorized(req: Request): Boolean {
    val header = req.headers["authorization"] ?: return false
    return store.validHqToken(header.removePrefix("Bearer ").trim())
  }
  private fun updateHqMenu(req: Request): Response {
    val body = parseBody(req) ?: return error(400, "invalid_json")
    if (!body.has("categories") || body.optJSONArray("categories") == null) return error(400, "categories_required")
    store.saveMenu(body)
    return json(200, JSONObject().put("saved", true).put("menu", body))
  }
  private fun updateHqSettings(req: Request): Response {
    val body = parseBody(req) ?: return error(400, "invalid_json")
    val merged = store.settings()
    val values = body.optJSONObject("settings") ?: body
    val allowed = setOf("storeName", "acceptingOrders", "maxOrderTotal", "maxOrdersPerPhone", "maxOrderAmount", "maxOrderUnits", "hqEnabled", "businessHours", "blacklist")
    val keys = values.keys()
    while (keys.hasNext()) { val key = keys.next(); if (key in allowed) merged.put(key, values.get(key)) }
    if (merged.optInt("maxOrderAmount", 1500) !in 0..100000 || merged.optInt("maxOrderUnits", 15) !in 1..1000) return error(400, "invalid_caps")
    store.saveSettings(merged)
    return json(200, JSONObject().put("saved", true).put("settings", merged))
  }
}
