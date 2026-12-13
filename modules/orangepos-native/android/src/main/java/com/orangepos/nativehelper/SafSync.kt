package com.orangepos.nativehelper

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal object SafSync {
  private const val TAG = "OrangePOSSaf"
  private const val PREFS = "orangepos_remote_helper"
  private const val URI_KEY = "shared_folder_tree_uri"

  fun folderUri(context: Context): Uri? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(URI_KEY, null)?.let(Uri::parse)
  fun saveFolderUri(context: Context, uri: Uri) { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(URI_KEY, uri.toString()).apply() }
  fun hasAccess(context: Context): Boolean = runCatching { folder(context) != null }.getOrDefault(false)
  private fun folder(context: Context): DocumentFile? = folderUri(context)?.let { DocumentFile.fromTreeUri(context, it) }?.takeIf { it.exists() && it.isDirectory && it.canRead() }
  private fun readBounded(context: Context, file: DocumentFile, limit: Int): String? {
    val input = context.contentResolver.openInputStream(file.uri) ?: return null
    input.use { source ->
      val buffer = ByteArray(8192); val output = ByteArrayOutputStream(); var total = 0
      while (true) {
        val count = source.read(buffer); if (count < 0) break
        total += count; if (total > limit) return null
        output.write(buffer, 0, count)
      }
      return String(output.toByteArray(), StandardCharsets.UTF_8)
    }
  }

  fun test(context: Context): JSONObject {
    val uri = folderUri(context) ?: return JSONObject().put("ok", false).put("error", "folder_not_selected")
    val root = folder(context) ?: return JSONObject().put("ok", false).put("error", "folder_permission_unavailable")
    val menuFile = root.findFile("menu_sync.json")?.takeIf { it.isFile && it.canRead() }
    val menuReadable = menuFile?.let { it.length() <= 1_048_576 && readBounded(context, it, 1_048_576) != null } ?: false
    return JSONObject().put("ok", true).put("uri", uri.toString()).put("displayName", root.name ?: "OrangePOS")
      .put("canRead", root.canRead()).put("canWrite", root.canWrite()).put("menuFileFound", menuFile != null)
      .put("menuReadable", menuReadable)
  }

  fun writeIncomingOrder(context: Context, order: JSONObject): Boolean {
    return try {
    val root = folder(context) ?: return false
    val id = order.optString("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,80}")) } ?: return false
    val incoming = root.findFile("incoming_orders")?.takeIf { it.isDirectory } ?: root.createDirectory("incoming_orders") ?: return false
    val name = "order_$id.json"
    incoming.findFile(name)?.delete()
    val output = incoming.createFile("application/json", name) ?: return false
    val source = when (order.optString("source")) { "UberEats", "foodpanda" -> order.optString("source"); else -> "QR" }
    val safeItems = org.json.JSONArray()
    var safeUnits = 0
    val items = order.optJSONArray("items") ?: org.json.JSONArray()
    for (index in 0 until items.length()) {
      val item = items.optJSONObject(index) ?: continue
      val customizations = org.json.JSONArray()
      val safeOptions = org.json.JSONArray()
      val options = item.optJSONArray("customizations")?.takeIf { it.length() > 0 }
        ?: item.optJSONArray("options") ?: org.json.JSONArray()
      for (optionIndex in 0 until options.length()) {
        when (val option = options.opt(optionIndex)) {
          is JSONObject -> {
            val group = cleanForPos(option.optString("group"), 80)
            val optionName = cleanForPos(option.optString("name", option.optString("label")), 120)
            customizations.put(JSONObject().put("group", group).put("name", optionName)
              .put("price", option.optDouble("price", 0.0).takeIf { it.isFinite() } ?: 0.0))
            safeOptions.put(if (group.isBlank()) optionName else "$group：$optionName")
          }
          is String -> {
            val optionName = cleanForPos(option, 120)
            customizations.put(JSONObject().put("group", "").put("name", optionName).put("price", 0.0))
            safeOptions.put(optionName)
          }
        }
      }
      val quantity = item.optInt("quantity", item.optInt("qty", 1)).coerceIn(1, 999)
      val unitPrice = item.optDouble("unitPrice", item.optDouble("price", 0.0)).takeIf { it.isFinite() } ?: 0.0
      safeUnits = (safeUnits + quantity).coerceAtMost(1000)
      safeItems.put(JSONObject()
        .put("id", cleanForPos(item.optString("id", item.optString("itemId")), 100))
        .put("productId", cleanForPos(item.optString("productId", item.optString("id", item.optString("itemId"))), 100))
        .put("name", cleanForPos(item.optString("name"), 160))
        .put("quantity", quantity).put("qty", quantity).put("unitPrice", unitPrice).put("price", unitPrice)
        .put("customizations", customizations).put("options", safeOptions))
    }
    val createdAt = cleanForPos(order.optString("createdAt"), 40).ifBlank { java.time.Instant.now().toString() }
    val safeOrder = JSONObject()
      .put("id", id).put("orderType", "REMOTE").put("source", source)
      .put("sourceType", cleanForPos(order.optString("sourceType", if (source == "QR") "QR" else "MANUAL_IMPORT"), 40))
      .put("sourceLabel", cleanForPos(order.optString("sourceLabel", when (source) { "UberEats" -> "Uber Eats"; "foodpanda" -> "foodpanda"; else -> "QR" }), 80))
      .put("status", "preparing").put("items", safeItems)
      .put("platformOrderId", cleanForPos(order.optString("platformOrderId"), 80))
      .put("phone", cleanForPos(order.optString("phone"), 40))
      .put("deviceId", cleanForPos(order.optString("deviceId"), 120))
      .put("pickupTime", cleanForPos(order.optString("pickupTime"), 80))
      .put("total", order.optDouble("total", 0.0).takeIf { it.isFinite() } ?: 0.0)
      .put("amount", order.optDouble("total", order.optDouble("amount", 0.0)).takeIf { it.isFinite() } ?: 0.0)
      .put("units", order.optInt("units", safeUnits).coerceIn(0, 1000))
      .put("createdAt", createdAt).put("updatedAt", java.time.Instant.now().toString())
    context.contentResolver.openOutputStream(output.uri, "wt")?.bufferedWriter(StandardCharsets.UTF_8)?.use { it.write(safeOrder.toString(2)) } ?: return false
    true
    } catch (e: Exception) { Log.w(TAG, "Could not write incoming order to SAF directory", e); false }
  }

  private fun cleanForPos(value: String, maxLength: Int): String = value.filterNot { it.isISOControl() }.trim().take(maxLength)

  fun importMenuIfPresent(context: Context): Boolean {
    return try {
    val root = folder(context) ?: return false
    val file = root.findFile("menu_sync.json") ?: return false
    if (!file.isFile || !file.canRead() || file.length() > 1_048_576) return false
    val text = readBounded(context, file, 1_048_576) ?: return false
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (prefs.getString("menu_sync_sha256", null) == digest) return false
    val menu = JSONObject(text)
    if (menu.optJSONArray("categories") == null) return false
    LocalStore(context).saveMenu(menu)
    prefs.edit().putString("menu_sync_sha256", digest).apply()
    true
    } catch (e: Exception) { Log.w(TAG, "menu_sync.json import failed", e); false }
  }

  fun processReadyFiles(context: Context): Int {
    return try {
    val root = folder(context) ?: return 0
    val readyFolder = root.findFile("ready_orders")?.takeIf { it.isDirectory } ?: return 0
    val candidates = readyFolder.listFiles().filter { it.isFile && it.name?.matches(Regex("ready_[A-Za-z0-9_-]{1,80}\\.json")) == true }
    var changed = 0
    for (file in candidates) {
      try {
        if (file.length() > 128_000 || !file.canRead()) continue
        val body = readBounded(context, file, 128_000) ?: continue
        val json = JSONObject(body)
        val id = json.optString("id", json.optString("orderId")).takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,80}")) }
          ?: file.name?.removePrefix("ready_")?.removeSuffix(".json")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,80}")) } ?: continue
        if (LocalStore(context).updateStatus(id, "ready") != null) {
          changed++
          file.delete()
        }
      } catch (e: Exception) { Log.w(TAG, "Ignoring malformed ready status file ${file.name}", e) }
    }
    changed
    } catch (e: Exception) { Log.w(TAG, "SAF ready-file scan failed", e); 0 }
  }
}
