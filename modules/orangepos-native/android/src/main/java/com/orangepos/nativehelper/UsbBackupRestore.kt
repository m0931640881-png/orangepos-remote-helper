package com.orangepos.nativehelper

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.Instant

/** Export and restore the engineer configuration through a persisted Android SAF tree grant. */
internal object UsbBackupRestore {
  private const val TAG = "OrangePOSBackup"
  private const val PREFS = "orangepos_remote_helper"
  private const val URI_KEY = "usb_backup_folder_tree_uri"
  private const val FILE_NAME = "orangepos_helper_backup.json"
  private const val MAX_BACKUP_BYTES = 12 * 1024 * 1024
  private const val DEFAULT_REDIRECT_SERVER_URL = "https://orangepos-tw.com"
  private const val PREVIOUS_DEFAULT_REDIRECT_SERVER_URL = "https://orangepos.orangepos-tw.workers.dev"
  private const val LEGACY_DEFAULT_REDIRECT_SERVER_URL = "https://orangepos.m0931640881.workers.dev"

  fun folderUri(context: Context): Uri? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    .getString(URI_KEY, null)?.let(Uri::parse)

  fun saveFolderUri(context: Context, uri: Uri) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(URI_KEY, uri.toString()).apply()
  }

  fun export(context: Context): JSONObject {
    return try {
    val uri = folderUri(context) ?: return error("usb_folder_not_selected")
    val root = DocumentFile.fromTreeUri(context, uri)?.takeIf { it.exists() && it.isDirectory && it.canWrite() }
      ?: return error("usb_folder_permission_unavailable")

    val store = LocalStore(context)
    val settings = store.settings()
    val engineer = store.engineerConfig()
    val modes = store.modes()
    val operationMode = if (modes.optBoolean("dual", false)) "dual" else "single"
    val token = engineer.optString("cloudflareTunnelToken", engineer.optString("cloudflareToken"))
    val backup = JSONObject()
      .put("backupType", "orangepos_helper_backup")
      .put("formatVersion", 1)
      .put("createdAt", Instant.now().toString())
      .put("cloudflareToken", token)
      .put("cloudflareTunnelToken", token)
      .put("publicUrl", engineer.optString("publicUrl", ""))
      .put("redirectServerUrl", engineer.optString("redirectServerUrl", DEFAULT_REDIRECT_SERVER_URL).let { if (it in setOf(LEGACY_DEFAULT_REDIRECT_SERVER_URL, PREVIOUS_DEFAULT_REDIRECT_SERVER_URL)) DEFAULT_REDIRECT_SERVER_URL else it })
      .put("storeId", engineer.optString("storeId", "store01"))
      .put("operationMode", operationMode)
      .put("modes", JSONObject(modes.toString()))
      // Keep the previous remote-helper flags readable by older backup consumers.
      .put("singleDeviceEnabled", modes.optBoolean("single", false))
      .put("dualDeviceEnabled", modes.optBoolean("dual", false))
      .put("uberEatsEnabled", modes.optBoolean("uber", false))
      .put("foodpandaEnabled", modes.optBoolean("foodpanda", false))
      .put("storeName", settings.optString("storeName", engineer.optString("storeName", "橘點門市")))
      .put("acceptingOrders", settings.optBoolean("acceptingOrders", true))
      .put("hqEnabled", settings.optBoolean("hqEnabled", true))
      .put("businessHours", settings.optJSONObject("businessHours") ?: JSONObject().put("open", "09:00").put("close", "21:00"))
      .put("blacklist", settings.optJSONArray("blacklist") ?: JSONArray())
      .put("maxOrderAmount", settings.optInt("maxOrderAmount", 1500))
      .put("maxOrderUnits", settings.optInt("maxOrderUnits", 15))
      .put("maxOrderTotal", settings.optInt("maxOrderTotal", settings.optInt("maxOrderAmount", 1500)))
      .put("maxOrdersPerPhone", settings.optInt("maxOrdersPerPhone", settings.optInt("maxOrderUnits", 15)))
      .put("menu", store.menu())

    val file = root.findFile(FILE_NAME) ?: root.createFile("application/json", FILE_NAME)
      ?: return error("usb_backup_file_create_failed")
    val output = context.contentResolver.openOutputStream(file.uri, "wt")
      ?: return error("usb_backup_file_open_failed")
    output.bufferedWriter(StandardCharsets.UTF_8).use { it.write(backup.toString(2)) }
    JSONObject().put("ok", true).put("fileName", FILE_NAME).put("uri", uri.toString())
      .put("menuCategoryCount", backup.optJSONObject("menu")?.optJSONArray("categories")?.length() ?: 0)
    } catch (e: Exception) {
      Log.w(TAG, "USB backup export failed", e)
      error("usb_backup_export_failed", e.message)
    }
  }

  fun restore(context: Context): JSONObject {
    return try {
    val uri = folderUri(context) ?: return error("usb_folder_not_selected")
    val root = DocumentFile.fromTreeUri(context, uri)?.takeIf { it.exists() && it.isDirectory && it.canRead() }
      ?: return error("usb_folder_permission_unavailable")
    val file = root.findFile(FILE_NAME)?.takeIf { it.isFile && it.canRead() }
      ?: return error("usb_backup_file_not_found")
    if (file.length() !in 1L..MAX_BACKUP_BYTES.toLong()) return error("usb_backup_file_invalid_size")
    val input = context.contentResolver.openInputStream(file.uri) ?: return error("usb_backup_file_open_failed")
    val bytes = input.use { source ->
      val buffer = ByteArray(8192)
      val output = ByteArrayOutputStream()
      var total = 0
      while (true) {
        val count = source.read(buffer)
        if (count < 0) break
        total += count
        if (total > MAX_BACKUP_BYTES) return error("usb_backup_file_too_large")
        output.write(buffer, 0, count)
      }
      output.toByteArray()
    }
    val backup = JSONObject(String(bytes, StandardCharsets.UTF_8))
    if (backup.optString("backupType") != "orangepos_helper_backup" || backup.optInt("formatVersion", -1) != 1) {
      return error("usb_backup_format_unsupported")
    }
    val menu = backup.optJSONObject("menu") ?: return error("usb_backup_menu_missing")
    if (menu.optJSONArray("categories") == null) return error("usb_backup_menu_invalid")
    val storeName = backup.optString("storeName", "橘點門市").trim().ifBlank { "橘點門市" }.take(120)
    val businessHours = backup.optJSONObject("businessHours")?.let { JSONObject(it.toString()) }
      ?: JSONObject().put("open", "09:00").put("close", "21:00")
    val blacklist = JSONArray()
    val sourceBlacklist = backup.optJSONArray("blacklist") ?: JSONArray()
    for (index in 0 until minOf(sourceBlacklist.length(), 10000)) {
      val phone = sourceBlacklist.optString(index).trim()
      if (phone.matches(Regex("09[0-9]{8}"))) blacklist.put(phone)
    }
    val amountCap = backup.optInt("maxOrderAmount", backup.optInt("maxOrderTotal", 1500)).coerceIn(0, 1_000_000)
    val unitsCap = backup.optInt("maxOrderUnits", backup.optInt("maxOrdersPerPhone", 15)).coerceIn(1, 10000)
    val settings = JSONObject()
      .put("storeName", storeName)
      .put("acceptingOrders", backup.optBoolean("acceptingOrders", true))
      .put("hqEnabled", backup.optBoolean("hqEnabled", true))
      .put("businessHours", businessHours)
      .put("blacklist", blacklist)
      .put("maxOrderAmount", amountCap)
      .put("maxOrderUnits", unitsCap)
      .put("maxOrderTotal", amountCap)
      .put("maxOrdersPerPhone", unitsCap)
      .put("timezone", "Asia/Taipei")
    val restoredMenu = JSONObject(menu.toString()).put("storeName", storeName)
    val token = backup.optString("cloudflareToken", backup.optString("cloudflareTunnelToken"))
    val publicUrl = backup.optString("publicUrl", "").trim().take(2048)
    val suppliedRedirectServerUrl = backup.optString("redirectServerUrl", DEFAULT_REDIRECT_SERVER_URL).trim().take(2048)
    val redirectServerUrl = if (suppliedRedirectServerUrl.isBlank() || suppliedRedirectServerUrl in setOf(LEGACY_DEFAULT_REDIRECT_SERVER_URL, PREVIOUS_DEFAULT_REDIRECT_SERVER_URL)) DEFAULT_REDIRECT_SERVER_URL else suppliedRedirectServerUrl
    val storeId = backup.optString("storeId", "store01").trim().take(80).ifBlank { "store01" }
    val legacyModeFallback = backup.optString("operationMode", "dual").takeIf { it in setOf("single", "dual") } ?: "dual"
    val suppliedModes = backup.optJSONObject("modes")
    val localModes = JSONObject()
      .put("single", suppliedModes?.optBoolean("single", backup.optBoolean("singleDeviceEnabled", legacyModeFallback == "single"))
        ?: backup.optBoolean("singleDeviceEnabled", legacyModeFallback == "single"))
      .put("dual", suppliedModes?.optBoolean("dual", backup.optBoolean("dualDeviceEnabled", legacyModeFallback == "dual"))
        ?: backup.optBoolean("dualDeviceEnabled", legacyModeFallback == "dual"))
      .put("uber", suppliedModes?.optBoolean("uber", backup.optBoolean("uberEatsEnabled", false))
        ?: backup.optBoolean("uberEatsEnabled", false))
      .put("foodpanda", suppliedModes?.optBoolean("foodpanda", backup.optBoolean("foodpandaEnabled", false))
        ?: backup.optBoolean("foodpandaEnabled", false))
    val restoredOperationMode = if (localModes.optBoolean("dual", false)) "dual" else if (localModes.optBoolean("single", false)) "single" else legacyModeFallback
    val engineer = JSONObject()
      .put("cloudflareTunnelToken", token)
      .put("publicUrl", publicUrl)
      .put("redirectServerUrl", redirectServerUrl)
      .put("storeId", storeId)
      .put("storeName", storeName)
      .put("operationMode", restoredOperationMode)
      .put("modes", localModes)

    val store = LocalStore(context)
    store.saveSettings(settings)
    store.saveMenu(restoredMenu)
    store.saveEngineerConfig(engineer)
    JSONObject().put("ok", true).put("storeName", storeName).put("cloudflareToken", token)
      .put("publicUrl", publicUrl).put("redirectServerUrl", redirectServerUrl).put("storeId", storeId)
      .put("operationMode", restoredOperationMode).put("modes", JSONObject(localModes.toString()))
      .put("menuCategoryCount", restoredMenu.optJSONArray("categories")?.length() ?: 0)
      .put("hasSharedFolderAccess", SafSync.hasAccess(context)).put("backupFolderUri", uri.toString())
    } catch (e: Exception) {
      Log.w(TAG, "USB backup restore failed", e)
      error("usb_backup_restore_failed", e.message)
    }
  }

  private fun error(code: String, detail: String? = null): JSONObject = JSONObject().put("ok", false).put("error", code).apply {
    if (!detail.isNullOrBlank()) put("detail", detail.take(240))
  }
}
