package com.orangepos.nativehelper

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Caches the store's real server-rendered storefront (theme, logo, posters, notices and menu).
 * No undocumented theme endpoint or synthetic theme data is used. */
internal object StorefrontPageCache {
  private const val TAG = "OrangePOSStorefront"
  private const val ORIGIN = "https://orangepos-tw.com"
  private const val MAX_HTML_BYTES = 4 * 1024 * 1024
  private const val MAX_AGE_MS = 24L * 60L * 60L * 1000L

  fun syncIfDue(context: Context): Boolean {
    val app = context.applicationContext
    val store = LocalStore(app)
    if (!store.shouldRunNetworkServer()) return false
    val storeId = store.engineerConfig().optString("storeId").trim()
    if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return false
    val prefs = app.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
    val attemptKey = "storefront_cache_attempt_ms_$storeId"
    val now = System.currentTimeMillis()
    val metadata = themeMetadata(app)
    val hasCache = metadata?.optString("storeId") == storeId && cacheFile(app, storeId).isFile
    val cachedAt = metadata?.optLong("cachedAt", 0L) ?: 0L
    if (hasCache && now - cachedAt < MAX_AGE_MS) return false
    val retryDelay = if (hasCache) TimeUnit.HOURS.toMillis(6) else TimeUnit.MINUTES.toMillis(15)
    if (now - prefs.getLong(attemptKey, 0L) < retryDelay) return false
    prefs.edit().putLong(attemptKey, now).apply()
    return runCatching { downloadAndCache(app, storeId) }
      .onFailure { Log.w(TAG, "Could not refresh rendered storefront cache", it) }
      .getOrDefault(false)
  }

  private fun downloadAndCache(context: Context, storeId: String): Boolean {
    val connection = URL("$ORIGIN/$storeId/").openConnection() as HttpURLConnection
    connection.connectTimeout = 8_000
    connection.readTimeout = 12_000
    connection.requestMethod = "GET"
    connection.setRequestProperty("Accept", "text/html,application/xhtml+xml")
    connection.setRequestProperty("Cache-Control", "no-cache")
    connection.instanceFollowRedirects = true
    try {
      val status = connection.responseCode
      if (status != HttpURLConnection.HTTP_OK) throw IllegalStateException("storefront HTTP $status")
      val contentType = connection.contentType.orEmpty().lowercase()
      if (!contentType.contains("text/html")) throw IllegalStateException("unexpected storefront content type")
      val bytes = connection.inputStream.use { readBounded(it, MAX_HTML_BYTES) }
      val html = String(bytes, StandardCharsets.UTF_8)
      val contextData = embeddedJson(html, "contextData")
      val menuData = embeddedJson(html, "menuData")
      if (contextData.optString("storeId") != storeId) throw IllegalStateException("storefront storeId mismatch")
      if (!menuData.has("categories") || !menuData.has("products")) throw IllegalStateException("storefront menu is incomplete")
      val orderPost = Regex("""fetch\(\s*(['"])\/api\/orders\1\s*,\s*\{\s*method:\s*(['"])POST\2""")
      if (!orderPost.containsMatchIn(html)) throw IllegalStateException("storefront order endpoint contract changed")

      val directory = File(context.filesDir, "storefront-cache")
      if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("cannot create storefront cache directory")
      val target = cacheFile(context, storeId)
      val temporary = File(directory, target.name + ".tmp")
      temporary.writeBytes(bytes)
      if (!temporary.renameTo(target)) {
        target.delete()
        if (!temporary.renameTo(target)) throw IllegalStateException("cannot atomically replace storefront cache")
      }

      val themeCss = embeddedStyle(html, "orangePosStoreTheme")
      val assetsCss = embeddedStyle(html, "orangePosStorefrontAssets")
      val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
      val cachedAt = System.currentTimeMillis()
      val metadata = JSONObject()
        .put("storeId", storeId)
        .put("updatedAt", cachedAt)
        .put("cachedAt", cachedAt)
        .put("htmlFile", target.name)
        .put("sha256", digest)
        .put("themeCss", themeCss)
        .put("assetsCss", assetsCss)
        .put("contextData", contextData)
        .put("menuData", menuData)
      context.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
        .edit().putString("store_theme:$storeId", metadata.toString()).apply()
      Log.i(TAG, "Cached rendered storefront for $storeId (${bytes.size} bytes)")
      return true
    } finally {
      connection.disconnect()
    }
  }

  fun renderedLocalPage(context: Context): String? {
    val storeId = LocalStore(context).engineerConfig().optString("storeId").trim()
    if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return null
    val file = cacheFile(context, storeId)
    if (!file.isFile || file.length() !in 1..MAX_HTML_BYTES.toLong()) return null
    val html = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
    val orderPost = Regex("""fetch\(\s*(['"])\/api\/orders\1\s*,\s*\{\s*method:\s*(['"])POST\2""")
    if (!orderPost.containsMatchIn(html)) return null
    val localHtml = orderPost.replace(html) { "fetch('/api/local-order/orders',{method:'POST'" }
    if (localHtml == html || localHtml.contains("fetch('/api/orders',{method:'POST'")) return null
    val offlineFontLinks = Regex("""<link\b[^>]*href=["']https?://fonts\.(?:googleapis|gstatic)\.com[^"']*["'][^>]*>""", RegexOption.IGNORE_CASE)
    return offlineFontLinks.replace(localHtml, "")
  }

  fun themeMetadata(context: Context): JSONObject? {
    val storeId = LocalStore(context).engineerConfig().optString("storeId").trim()
    if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return null
    val raw = context.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
      .getString("store_theme:$storeId", null) ?: return null
    return runCatching { JSONObject(raw) }.getOrNull()
  }

  private fun cacheFile(context: Context, storeId: String) = File(File(context.filesDir, "storefront-cache"), "storefront_$storeId.html")

  private fun embeddedJson(html: String, id: String): JSONObject {
    val pattern = Regex("""<script[^>]*id=[\"']${Regex.escape(id)}[\"'][^>]*>(.*?)</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    val raw = pattern.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    if (raw.isBlank()) throw IllegalStateException("missing $id")
    return JSONObject(raw)
  }

  private fun embeddedStyle(html: String, id: String): String {
    val pattern = Regex("""<style[^>]*id=[\"']${Regex.escape(id)}[\"'][^>]*>(.*?)</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    return pattern.find(html)?.groupValues?.getOrNull(1).orEmpty()
  }

  private fun readBounded(input: java.io.InputStream, maximum: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
      val count = input.read(buffer)
      if (count < 0) break
      if (output.size() + count > maximum) throw IllegalStateException("storefront exceeds cache size limit")
      output.write(buffer, 0, count)
    }
    return output.toByteArray()
  }
}
