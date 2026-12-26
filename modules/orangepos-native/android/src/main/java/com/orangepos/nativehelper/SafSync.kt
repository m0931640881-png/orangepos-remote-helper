package com.orangepos.nativehelper

import android.content.Context
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal object SafSync {
  private const val TAG = "OrangePOSSaf"
  private const val PREFS = "orangepos_remote_helper"
  private const val URI_KEY = "shared_folder_tree_uri"
  private const val MAX_MENU_BYTES = 1_000_000
  private val BACKUP_NAME_PATTERN = Regex("^OrangePOS_FullBackup_(\\d{8})_(\\d{4})\\.json$", RegexOption.IGNORE_CASE)
  private val MENU_WRAPPER_KEYS = listOf("menu", "payload", "data", "state")

  private fun menuEnvelopeObjects(source: JSONObject): List<JSONObject> {
    val objects = mutableListOf<JSONObject>()
    fun visit(value: JSONObject, depth: Int) {
      if (depth > 8 || objects.size >= 32) return
      objects.add(value)
      for (key in MENU_WRAPPER_KEYS) value.optJSONObject(key)?.let { visit(it, depth + 1) }
    }
    visit(source, 0)
    return objects
  }

  private fun menuState(source: JSONObject): JSONObject? {
    val candidates = menuEnvelopeObjects(source)
    fun arrays(candidate: JSONObject): List<JSONArray> {
      val result = mutableListOf<JSONArray>()
      candidate.optJSONArray("items")?.let(result::add)
      candidate.optJSONArray("products")?.let(result::add)
      val categories = candidate.optJSONArray("categories") ?: return result
      for (index in 0 until categories.length()) {
        val category = categories.optJSONObject(index) ?: continue
        for (key in listOf("items", "products", "menuItems")) category.optJSONArray(key)?.let(result::add)
      }
      return result
    }
    fun hasRows(candidate: JSONObject): Boolean = arrays(candidate).any { array ->
      (0 until array.length()).any { array.optJSONObject(it) != null }
    }
    fun hasItemArray(candidate: JSONObject): Boolean = arrays(candidate).isNotEmpty()
    return candidates.firstOrNull { candidate ->
      val categories = candidate.optJSONArray("categories") ?: return@firstOrNull false
      hasItemArray(candidate) && (hasRows(candidate) || categories.length() == 0)
    } ?: candidates.firstOrNull { candidate ->
      candidate.optJSONArray("categories") != null && hasItemArray(candidate)
    } ?: candidates.firstOrNull { it.optJSONArray("categories") != null }
  }

  fun menuValidationError(source: JSONObject): String? {
    val state = menuState(source) ?: return "missing required array: categories"
    val categories = state.optJSONArray("categories") ?: return "categories must be an array"
    for (key in listOf("items", "products", "groups", "modifierGroups", "tables", "orderNoteGroups", "orderNotes")) {
      val value = state.opt(key)
      if (value != null && value !== JSONObject.NULL && value !is JSONArray) return "$key must be an array"
    }
    for (index in 0 until categories.length()) {
      val category = categories.optJSONObject(index) ?: return "categories[$index] must be an object"
      for (key in listOf("items", "products", "menuItems")) {
        val nested = category.opt(key)
        if (nested != null && nested !== JSONObject.NULL && nested !is JSONArray) return "categories[$index].$key must be an array"
      }
    }
    val items = state.optJSONArray("items") ?: state.optJSONArray("products")
    val hasNestedItems = (0 until categories.length()).any { index ->
      val category = categories.optJSONObject(index) ?: return@any false
      listOf("items", "products", "menuItems").any { category.optJSONArray(it) != null }
    }
    if (items == null && !hasNestedItems) return "missing required array: items or products"
    if (items != null) for (index in 0 until items.length()) {
      if (items.optJSONObject(index) == null) return "items/products[$index] must be an object"
    }
    return null
  }

  fun menuPrintTemplates(source: JSONObject): Pair<Boolean, JSONObject?> {
    val holder = menuEnvelopeObjects(source).firstOrNull { it.has("printTemplates") } ?: return false to null
    return true to holder.optJSONObject("printTemplates")
  }

  fun folderUri(context: Context): Uri? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(URI_KEY, null)?.let(Uri::parse)
  fun saveFolderUri(context: Context, uri: Uri) { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(URI_KEY, uri.toString()).apply() }
  fun hasAccess(context: Context): Boolean = runCatching { folder(context) != null }.getOrDefault(false)
  fun hasWritableSharedFolder(context: Context): Boolean = runCatching { folder(context)?.canWrite() == true }.getOrDefault(false)
  private fun folder(context: Context): DocumentFile? = folderUri(context)?.let { DocumentFile.fromTreeUri(context, it) }?.takeIf { it.exists() && it.isDirectory && it.canRead() }
  private fun backupTimestamp(file: DocumentFile): Long? {
    val match = BACKUP_NAME_PATTERN.matchEntire(file.name ?: return null) ?: return null
    val localTimestamp = "${match.groupValues[1]}_${match.groupValues[2]}"
    return runCatching {
      LocalDateTime.parse(localTimestamp, DateTimeFormatter.ofPattern("uuuuMMdd_HHmm"))
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
  }

  private fun menuSourceFile(context: Context, root: DocumentFile): DocumentFile? {
    root.findFile("menu_sync.json")?.takeIf { it.isFile && it.canRead() && it.length() <= MAX_MENU_BYTES }?.let { return it }
    val backups = root.listFiles()
      .filter { it.isFile && it.canRead() && it.length() in 1L..MAX_MENU_BYTES.toLong() }
      .mapNotNull { file -> backupTimestamp(file)?.let { file to it } }
    val now = System.currentTimeMillis()
    val notFutureDated = backups.filter { it.second <= now + 10 * 60_000L }
    val selected = notFutureDated.maxByOrNull { it.second }
    return selected?.first
  }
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

  private fun atomicSafWrite(context: Context, parent: DocumentFile, finalName: String, bytes: ByteArray): Boolean {
    if (bytes.size > MAX_MENU_BYTES || !parent.canWrite()) return false
    val suffix = UUID.randomUUID().toString()
    val tempName = ".$finalName.tmp-$suffix"
    val backupName = ".$finalName.bak-$suffix"
    val temp = parent.createFile("application/octet-stream", tempName) ?: return false
    var backup: DocumentFile? = null
    var oldMoved = false
    var tempPublished = false
    var success = false
    try {
      val output = context.contentResolver.openOutputStream(temp.uri, "wt") ?: return false
      output.use { it.write(bytes); it.flush() }
      val staged = readBounded(context, temp, MAX_MENU_BYTES)?.toByteArray(StandardCharsets.UTF_8) ?: return false
      if (contentSha256(staged) != contentSha256(bytes)) return false
      val existing = parent.findFile(finalName)
      if (existing != null) {
        if (!existing.isFile || !existing.renameTo(backupName)) return false
        oldMoved = true
        backup = parent.findFile(backupName) ?: existing
      }
      if (!temp.renameTo(finalName)) return false
      tempPublished = true
      val published = parent.findFile(finalName) ?: return false
      val verified = readBounded(context, published, MAX_MENU_BYTES)?.toByteArray(StandardCharsets.UTF_8)
      if (verified == null || contentSha256(verified) != contentSha256(bytes)) {
        return false
      }
      backup?.delete()
      success = true
      return true
    } catch (error: Exception) {
      Log.w(TAG, "SAF atomic write failed for $finalName", error)
      return false
    } finally {
      if (!success) {
        if (tempPublished) parent.findFile(finalName)?.let { runCatching { it.delete() } }
        if (oldMoved) {
          val saved = parent.findFile(backupName) ?: backup
          if (saved != null && parent.findFile(finalName) == null) runCatching { saved.renameTo(finalName) }
        }
      }
      parent.findFile(tempName)?.let { runCatching { it.delete() } }
    }
  }

  private fun notifyMenuSyncError(context: Context, message: String) {
    try {
      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val channelId = "menu_sync_errors"
      if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
        NotificationChannel(channelId, "菜單同步錯誤", NotificationManager.IMPORTANCE_HIGH),
      )
      val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, channelId) else Notification.Builder(context)
      manager.notify(73104, builder.setSmallIcon(android.R.drawable.stat_notify_error)
        .setContentTitle("OrangePOS 菜單同步未完成").setContentText(message.take(180)).setAutoCancel(true).build())
    } catch (error: Exception) {
      Log.w(TAG, "Unable to post menu sync notification", error)
    }
  }

  private fun menuProjection(source: JSONObject): JSONObject? {
    return canonicalMenu(source, "pos", source)
  }

  private fun contentSha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it) }

  private fun sameHelperGroup(left: JSONObject, right: JSONObject): Boolean {
    if (left.optString("id") != right.optString("id") || left.optString("name") != right.optString("name")
      || left.opt("required") !is Boolean || right.opt("required") !is Boolean
      || left.opt("multi") !is Boolean || right.opt("multi") !is Boolean
      || left.optBoolean("required") != right.optBoolean("required") || left.optBoolean("multi") != right.optBoolean("multi")) return false
    val leftMax = left.opt("maxSelect"); val rightMax = right.opt("maxSelect")
    if (leftMax === JSONObject.NULL || rightMax === JSONObject.NULL) {
      if (leftMax !== JSONObject.NULL || rightMax !== JSONObject.NULL) return false
    } else if (leftMax !is Number || rightMax !is Number || leftMax.toLong() != rightMax.toLong()) return false
    val leftOptions = left.optJSONArray("options") ?: return false
    val rightOptions = right.optJSONArray("options") ?: return false
    if (leftOptions.length() != rightOptions.length()) return false
    for (index in 0 until leftOptions.length()) {
      val a = leftOptions.optJSONObject(index) ?: return false
      val b = rightOptions.optJSONObject(index) ?: return false
      val aPrice = a.opt("price"); val bPrice = b.opt("price")
      if (a.optString("id") != b.optString("id") || a.optString("name") != b.optString("name")
        || aPrice !is Number || bPrice !is Number || aPrice.toDouble() != bPrice.toDouble()
        || aPrice.toDouble() != aPrice.toLong().toDouble() || bPrice.toDouble() != bPrice.toLong().toDouble()
        || aPrice.toLong() != bPrice.toLong()) return false
    }
    return true
  }

  private fun helperSnapshotFromCanonical(menu: JSONObject): JSONObject? {
    return try {
    val categories = menu.optJSONArray("categories") ?: return null
    val sourceGroups = menu.optJSONArray("modifierGroups") ?: return null
    val sourceItems = menu.optJSONArray("items") ?: return null
    val groups = JSONArray()
    val groupsById = linkedMapOf<String, JSONObject>()
    for (index in 0 until sourceGroups.length()) {
      val group = sourceGroups.optJSONObject(index) ?: return null
      val id = group.optString("id").trim()
      val name = group.optString("name").trim()
      val rawMax = group.opt("maxSelect")
      val maxSelect: Any = when (rawMax) {
        null, JSONObject.NULL -> JSONObject.NULL
        is Number -> rawMax.toInt().takeIf { rawMax.toDouble() == it.toDouble() && it > 0 } ?: return null
        else -> return null
      }
      if (id.isBlank() || name.isBlank() || groupsById.containsKey(id)) return null
      val options = JSONArray()
      val sourceOptions = group.optJSONArray("options") ?: return null
      val optionIds = mutableSetOf<String>()
      for (optionIndex in 0 until sourceOptions.length()) {
        val option = sourceOptions.optJSONObject(optionIndex) ?: return null
        val optionId = option.optString("id").trim()
        val optionName = option.optString("name").trim()
        val price = option.optDouble("price", Double.NaN)
        if (optionId.isBlank() || optionName.isBlank() || !optionIds.add(optionId) || !price.isFinite() || price < -100_000_000 || price > 100_000_000 || price % 1.0 != 0.0) return null
        options.put(JSONObject().put("id", optionId).put("name", optionName).put("price", price.toLong()))
      }
      val remote = JSONObject().put("id", id).put("name", name).put("required", group.optBoolean("required", false))
        .put("multi", maxSelect === JSONObject.NULL || (maxSelect as? Int ?: 1) > 1).put("maxSelect", maxSelect).put("options", options)
      groupsById[id] = remote
      groups.put(remote)
    }
    val categoryIds = mutableSetOf<String>()
    val remoteCategories = JSONArray()
    for (index in 0 until categories.length()) {
      val category = categories.optJSONObject(index) ?: return null
      val id = category.optString("id").trim()
      val name = category.optString("name").trim()
      val sort = category.optInt("sortOrder", index + 1)
      if (id.isBlank() || name.isBlank() || sort < 0 || !categoryIds.add(id)) return null
      val color = category.optString("color").ifBlank { "#F15A24" }
      val remoteCategory = JSONObject().put("id", id).put("name", name).put("color", color).put("sort", sort)
      category.optString("kitchenKeywords").trim().takeIf { it.isNotEmpty() }?.let { remoteCategory.put("kitchenKeywords", it) }
      category.optString("kitchenPrinterProfileId").trim().takeIf { it.isNotEmpty() }?.let { remoteCategory.put("kitchenPrinterProfileId", it) }
      remoteCategories.put(remoteCategory)
    }
    val remoteProducts = JSONArray()
    val productIds = mutableSetOf<String>()
    for (index in 0 until sourceItems.length()) {
      val item = sourceItems.optJSONObject(index) ?: return null
      val id = item.optString("id").trim()
      val name = item.optString("name").trim()
      val categoryId = item.optString("categoryId").trim()
      val price = item.optDouble("price", Double.NaN)
      val refs = item.optJSONArray("modifierGroupIds") ?: JSONArray()
      if (id.isBlank() || name.isBlank() || !productIds.add(id) || categoryId !in categoryIds || !price.isFinite() || price < 0 || price > 100_000_000 || price % 1.0 != 0.0) return null
      val groupIds = JSONArray()
      val embedded = JSONArray()
      val seenRefs = mutableSetOf<String>()
      for (refIndex in 0 until refs.length()) {
        val groupId = refs.optString(refIndex)
        val remoteGroup = groupsById[groupId] ?: return null
        if (!seenRefs.add(groupId)) return null
        groupIds.put(groupId)
        embedded.put(JSONObject(remoteGroup.toString()))
      }
      remoteProducts.put(JSONObject().put("id", id).put("name", name).put("subtitle", "").put("categoryId", categoryId)
        .put("price", price.toLong()).put("isVariablePrice", item.optBoolean("isMarketPrice", false))
        .put("active", item.optBoolean("available", true)).put("available", item.optBoolean("available", true))
        .put("soldOut", item.optBoolean("soldOut", false)).put("kitchenPrinter", item.optString("kitchenPrinter"))
        .put("printLabel", item.optBoolean("printLabel", true)).put("modifierGroupIds", groupIds).put("modifierGroups", embedded))
    }
    val addons = JSONArray(menu.optJSONArray("addons")?.toString() ?: "[]")
    val updatedAt = menu.optLong("updatedAt", System.currentTimeMillis()).takeIf { it > 0L } ?: System.currentTimeMillis()
    val snapshot = JSONObject().put("format", "orangepos_menu_sync").put("schemaVersion", 1).put("updatedBy", "helper")
      .put("updatedAt", updatedAt).put("generatedAt", Instant.ofEpochMilli(updatedAt).toString()).put("categories", remoteCategories)
      .put("products", remoteProducts).put("items", JSONArray(sourceItems.toString()))
      .put("groups", JSONArray(groups.toString())).put("modifierGroups", groups)
      .put("tables", JSONArray(menu.optJSONArray("tables")?.toString() ?: "[]"))
      .put("orderNoteGroups", JSONArray(menu.optJSONArray("orderNoteGroups")?.toString() ?: "[]"))
      .put("orderNotes", JSONArray(menu.optJSONArray("orderNotes")?.toString() ?: "[]"))
      .put("addons", addons).put("kitchenPrinters", JSONArray(menu.optJSONArray("kitchenPrinters")?.toString() ?: "[]"))
    if (menu.has("printTemplates")) {
      val printTemplates = menu.optJSONObject("printTemplates") ?: return null
      snapshot.put("printTemplates", JSONObject(printTemplates.toString()))
    }
    snapshot
  } catch (error: Exception) {
    Log.w(TAG, "Could not build strict HelperMenuSnapshot", error)
    null
  }
  }

  private fun canonicalFromHelperSnapshot(source: JSONObject, previous: JSONObject): JSONObject? {
    return try {
    val schemaVersion = source.opt("schemaVersion")
    val generatedAt = source.opt("generatedAt") as? String ?: return null
    if (source.optString("format") !in setOf("orangepos.remote-menu", "orangepos_menu_sync")
      || schemaVersion !is Number || schemaVersion.toDouble() != 1.0 || source.optString("updatedBy") != "helper") return null
    val updatedAt = Instant.parse(generatedAt).toEpochMilli()
    val remoteCategories = source.optJSONArray("categories") ?: return null
    val remoteGroups = source.optJSONArray("modifierGroups") ?: return null
    val remoteProducts = source.optJSONArray("products") ?: return null
    val categories = JSONArray()
    val categoryIds = mutableSetOf<String>()
    for (index in 0 until remoteCategories.length()) {
      val category = remoteCategories.optJSONObject(index) ?: return null
      val id = category.optString("id").trim(); val name = category.optString("name").trim()
      val rawSort = category.opt("sort")
      val sortNumber = rawSort as? Number ?: return null
      val sort = sortNumber.toInt()
      if (id.isBlank() || id.length > 200 || name.isBlank() || category.optString("color").isBlank()
        || sortNumber.toDouble() != sort.toDouble() || sort < 0 || !categoryIds.add(id)) return null
      val canonicalCategory = JSONObject().put("id", id).put("name", name).put("sortOrder", sort).put("color", category.optString("color"))
      category.optString("kitchenKeywords").trim().takeIf { it.isNotEmpty() }?.let { canonicalCategory.put("kitchenKeywords", it) }
      category.optString("kitchenPrinterProfileId").trim().takeIf { it.isNotEmpty() }?.let { canonicalCategory.put("kitchenPrinterProfileId", it) }
      categories.put(canonicalCategory)
    }
    val groups = JSONArray(); val groupsById = linkedMapOf<String, JSONObject>()
    for (index in 0 until remoteGroups.length()) {
      val group = remoteGroups.optJSONObject(index) ?: return null
      val id = group.optString("id").trim(); val name = group.optString("name").trim()
      val maxRaw = group.opt("maxSelect")
      val maxSelect: Any = when (maxRaw) {
        null, JSONObject.NULL -> JSONObject.NULL
        is Number -> maxRaw.toInt().takeIf { maxRaw.toDouble() == it.toDouble() && it > 0 } ?: return null
        else -> return null
      }
      if (id.isBlank() || id.length > 200 || name.isBlank() || !group.has("required") || group.opt("required") !is Boolean
        || !group.has("multi") || group.opt("multi") !is Boolean || !group.has("maxSelect") || groupsById.containsKey(id)) return null
      val remoteOptions = group.optJSONArray("options") ?: return null
      val options = JSONArray(); val optionIds = mutableSetOf<String>()
      for (optionIndex in 0 until remoteOptions.length()) {
        val option = remoteOptions.optJSONObject(optionIndex) ?: return null
        val optionId = option.optString("id").trim(); val optionName = option.optString("name").trim()
        val rawPrice = option.opt("price")
        val price = (rawPrice as? Number)?.toDouble() ?: return null
        if (optionId.isBlank() || optionId.length > 200 || optionName.isBlank() || !optionIds.add(optionId) || !price.isFinite() || price < -100_000_000 || price > 100_000_000 || price % 1.0 != 0.0) return null
        options.put(JSONObject().put("id", optionId).put("name", optionName).put("price", price.toLong()))
      }
      val canonical = JSONObject().put("id", id).put("name", name).put("required", group.optBoolean("required"))
        .put("maxSelect", maxSelect).put("options", options)
      val helperGroup = JSONObject().put("id", id).put("name", name).put("required", group.optBoolean("required"))
        .put("multi", group.optBoolean("multi")).put("maxSelect", maxSelect).put("options", options)
      groupsById[id] = helperGroup; groups.put(canonical)
    }
    val items = JSONArray(); val productIds = mutableSetOf<String>()
    val previousItems = previous.optJSONArray("items") ?: JSONArray()
    for (index in 0 until remoteProducts.length()) {
      val product = remoteProducts.optJSONObject(index) ?: return null
      val id = product.optString("id").trim(); val name = product.optString("name").trim()
      val categoryId = product.optString("categoryId").trim(); val rawPrice = product.opt("price")
      val price = (rawPrice as? Number)?.toDouble() ?: return null
      if (id.isBlank() || id.length > 200 || name.isBlank() || !product.has("subtitle") || product.opt("subtitle") !is String
        || !productIds.add(id) || categoryId !in categoryIds || !price.isFinite() || price < 0 || price > 100_000_000 || price % 1.0 != 0.0
        || !product.has("isVariablePrice") || product.opt("isVariablePrice") !is Boolean || !product.has("active") || product.opt("active") !is Boolean
        || (product.has("available") && product.opt("available") !is Boolean)
        || (product.has("soldOut") && product.opt("soldOut") !is Boolean)) return null
      val previousItem = (0 until previousItems.length()).mapNotNull { previousItems.optJSONObject(it) }
        .firstOrNull { it.optString("id") == id }
      val available = product.optBoolean("active") && product.optBoolean("available", true) && !product.optBoolean("soldOut", false)
      val kitchenPrinter = if (product.has("kitchenPrinter")) {
        (product.opt("kitchenPrinter") as? String) ?: return null
      } else previousItem?.optString("kitchenPrinter").orEmpty()
      val printLabel = if (product.has("printLabel")) {
        (product.opt("printLabel") as? Boolean) ?: return null
      } else previousItem?.optBoolean("printLabel", true) ?: true
      val ids = product.optJSONArray("modifierGroupIds") ?: return null
      val embedded = product.optJSONArray("modifierGroups") ?: return null
      if (ids.length() != embedded.length()) return null
      val refs = JSONArray(); val seen = mutableSetOf<String>()
      for (refIndex in 0 until ids.length()) {
        val groupId = ids.optString(refIndex); val group = groupsById[groupId] ?: return null
        val embeddedGroup = embedded.optJSONObject(refIndex) ?: return null
        if (!sameHelperGroup(embeddedGroup, group) || !seen.add(groupId)) return null
        refs.put(groupId)
      }
      items.put(JSONObject().put("id", id).put("categoryId", categoryId).put("name", name).put("price", price.toLong())
        .put("isMarketPrice", product.optBoolean("isVariablePrice")).put("kitchenPrinter", kitchenPrinter)
        .put("printLabel", printLabel).put("available", available).put("active", available)
        .put("soldOut", product.optBoolean("soldOut", false)).put("modifierGroupIds", refs))
    }
    val old = previous
    val sourceTables = source.opt("tables")
    if (sourceTables != null && sourceTables !== JSONObject.NULL && sourceTables !is JSONArray) return null
    val tables = (sourceTables as? JSONArray) ?: old.optJSONArray("tables") ?: JSONArray()
    for (index in 0 until tables.length()) if (tables.opt(index) !is String || tables.optString(index).isBlank()) return null
    val sourceKitchenPrinters = source.opt("kitchenPrinters")
    if (sourceKitchenPrinters != null && sourceKitchenPrinters !== JSONObject.NULL && sourceKitchenPrinters !is JSONArray) return null
    val kitchenPrinters = (sourceKitchenPrinters as? JSONArray) ?: old.optJSONArray("kitchenPrinters") ?: JSONArray()
    for (index in 0 until kitchenPrinters.length()) if (kitchenPrinters.opt(index) !is String || kitchenPrinters.optString(index).isBlank()) return null
    val sourceAddons = source.opt("addons")
    if (sourceAddons != null && sourceAddons !== JSONObject.NULL && sourceAddons !is JSONArray) return null
    val addonSource = (sourceAddons as? JSONArray) ?: old.optJSONArray("addons") ?: JSONArray()
    val addons = JSONArray()
    for (index in 0 until addonSource.length()) {
      val addon = addonSource.optJSONObject(index) ?: return null
      val addonId = addon.optString("id").trim(); val addonName = addon.optString("name").trim()
      val addonPrice = addon.optDouble("price", Double.NaN)
      if (addonId.isBlank() || addonName.isBlank() || !addonPrice.isFinite() || addonPrice < 0 || addonPrice > 100_000_000 || addonPrice % 1.0 != 0.0) return null
      addons.put(JSONObject().put("id", addonId).put("name", addonName).put("price", addonPrice.toLong()))
    }
    fun preservedArray(key: String): JSONArray? {
      val raw = source.opt(key)
      return when {
        raw == null || raw === JSONObject.NULL -> old.optJSONArray(key)?.let { JSONArray(it.toString()) } ?: JSONArray()
        raw is JSONArray -> JSONArray(raw.toString())
        else -> null
      }
    }
    val orderNoteGroups = preservedArray("orderNoteGroups") ?: return null
    val orderNotes = preservedArray("orderNotes") ?: return null
    val canonical = JSONObject().put("updatedAt", updatedAt).put("updatedBy", "hq").put("tables", JSONArray(tables.toString()))
      .put("kitchenPrinters", JSONArray(kitchenPrinters.toString()))
      .put("categories", categories).put("items", items).put("modifierGroups", groups)
      .put("addons", addons).put("orderNoteGroups", orderNoteGroups).put("orderNotes", orderNotes)
    if (source.has("printTemplates")) {
      val printTemplates = source.optJSONObject("printTemplates") ?: return null
      canonical.put("printTemplates", JSONObject(printTemplates.toString()))
    } else old.optJSONObject("printTemplates")?.let { canonical.put("printTemplates", JSONObject(it.toString())) }
    canonical
  } catch (error: Exception) {
    Log.w(TAG, "Invalid HelperMenuSnapshot", error)
    null
  }
  }

  /** Project direct and wrapped legacy/editor inputs onto the POS-owned canonical menu dictionary. */
  fun canonicalMenu(source: JSONObject, defaultUpdatedBy: String = "pos", fallback: JSONObject? = null): JSONObject? {
    return try {
      val state = menuState(source) ?: return null
      val sourceCategories = state.optJSONArray("categories") ?: return null
      val previous = fallback ?: JSONObject()
      val topLevelItems = state.optJSONArray("items")
      val topLevelProducts = state.optJSONArray("products")
      val sourceItems = when {
        topLevelItems != null && topLevelItems.length() > 0 -> topLevelItems
        topLevelProducts != null -> topLevelProducts
        topLevelItems != null -> topLevelItems
        else -> JSONArray()
      }
      val sourceGroups = state.optJSONArray("modifierGroups")?.takeIf { it.length() > 0 }
        ?: state.optJSONArray("groups") ?: state.optJSONArray("modifierGroups") ?: JSONArray()
      val previousCategoryColors = mutableMapOf<String, String>()
      val oldCategories = previous.optJSONArray("categories") ?: JSONArray()
      for (index in 0 until oldCategories.length()) {
        val oldCategory = oldCategories.optJSONObject(index) ?: continue
        val oldId = oldCategory.optString("id").trim()
        val oldColor = oldCategory.optString("color").trim()
        if (oldId.isNotBlank() && oldColor.isNotBlank()) previousCategoryColors[oldId] = oldColor
      }
      val categories = JSONArray()
      val categoryIds = mutableSetOf<String>()
      for (index in 0 until sourceCategories.length()) {
        val original = sourceCategories.optJSONObject(index) ?: return null
        val id = original.optString("id", original.optString("categoryId")).trim()
        val name = original.optString("name", original.optString("label")).trim()
        val localCategory = (0 until oldCategories.length()).mapNotNull { oldCategories.optJSONObject(it) }
          .firstOrNull { it.optString("id").trim() == id }
          ?: (0 until oldCategories.length()).mapNotNull { oldCategories.optJSONObject(it) }
            .firstOrNull { it.optString("name").trim().equals(name, ignoreCase = true) }
        val rawSort = original.opt("sortOrder") ?: original.opt("sort") ?: index + 1
        val sortNumber = rawSort as? Number ?: return null
        val sort = sortNumber.toInt()
        if (id.isBlank() || id.length > 200 || name.isBlank() || sortNumber.toDouble() != sort.toDouble() || sort < 0 || !categoryIds.add(id)) return null
        val category = JSONObject().put("id", id).put("name", name).put("sortOrder", sort)
        val color = original.optString("color").trim().ifBlank { previousCategoryColors[id].orEmpty().ifBlank { localCategory?.optString("color").orEmpty() } }
        if (color.isNotBlank()) category.put("color", color)
        val kitchenKeywords = localCategory?.optString("kitchenKeywords").orEmpty().trim()
          .ifBlank { original.optString("kitchenKeywords").trim() }
        val kitchenPrinterProfileId = localCategory?.optString("kitchenPrinterProfileId").orEmpty().trim()
          .ifBlank { original.optString("kitchenPrinterProfileId").trim() }
        kitchenKeywords.takeIf { it.isNotEmpty() }?.let { category.put("kitchenKeywords", it) }
        kitchenPrinterProfileId.takeIf { it.isNotEmpty() }?.let { category.put("kitchenPrinterProfileId", it) }
        categories.put(category)
      }
      val items = JSONArray()
      val seenItems = mutableSetOf<String>()
      val nestedItems = (topLevelItems == null && topLevelProducts == null) || sourceItems.length() == 0
      for (ci in 0 until sourceCategories.length()) {
        val category = sourceCategories.optJSONObject(ci) ?: continue
        val categoryId = category.optString("id", category.optString("categoryId"))
        val candidates = if (nestedItems) {
          category.optJSONArray("items") ?: category.optJSONArray("products") ?: category.optJSONArray("menuItems") ?: JSONArray()
        } else JSONArray().also { matched ->
          for (index in 0 until sourceItems.length()) {
            val item = sourceItems.optJSONObject(index) ?: continue
            if (item.optString("categoryId") == categoryId || item.optString("category") == category.optString("name")) matched.put(item)
          }
        }
        for (index in 0 until candidates.length()) {
          val item = candidates.optJSONObject(index) ?: return null
          val id = item.optString("id", item.optString("itemId", item.optString("productId"))).trim()
          val name = item.optString("name", item.optString("productName")).trim()
          val price = item.optDouble("price", item.optDouble("unitPrice", 0.0))
          if (id.isBlank() || id.length > 200 || name.isBlank() || !price.isFinite() || price < 0 || price > 100_000_000 || price % 1.0 != 0.0 || !seenItems.add(id)) return null
          val rawCategoryId = item.optString("categoryId").trim()
          val itemCategoryId = rawCategoryId.takeIf { it in categoryIds } ?: categoryId
          val groupIds = item.optJSONArray("modifierGroupIds") ?: JSONArray()
          val refs = JSONArray()
          for (gi in 0 until groupIds.length()) if (groupIds.optString(gi).isNotBlank()) refs.put(groupIds.optString(gi))
          if (refs.length() == 0) {
            val embedded = item.optJSONArray("options") ?: item.optJSONArray("modifierGroups") ?: JSONArray()
            for (gi in 0 until embedded.length()) {
              val group = embedded.optJSONObject(gi) ?: continue
              val groupId = group.optString("id", "${id}-group-$gi")
              if (groupId.isNotBlank()) refs.put(groupId)
            }
          }
          val available = item.optBoolean("active", true) && item.optBoolean("available", true) &&
            !item.optBoolean("soldOut", false) && !item.optBoolean("unavailable", false)
          items.put(JSONObject().put("id", id).put("categoryId", itemCategoryId)
            .put("name", name).put("price", price)
            .put("isMarketPrice", item.optBoolean("isMarketPrice", item.optBoolean("isVariablePrice", item.optBoolean("timePrice", false))))
            .put("kitchenPrinter", item.optString("kitchenPrinter", item.optString("kitchenStation", item.optString("kitchen", ""))))
            .put("printLabel", item.optBoolean("printLabel", item.optBoolean("printLabels", item.optBoolean("printSticker", true))))
            .put("available", available).put("active", available).put("soldOut", item.optBoolean("soldOut", false)).put("modifierGroupIds", refs))
        }
      }
      // Top-level items not linked to a category are retained with an empty categoryId.
      if (!nestedItems) for (index in 0 until sourceItems.length()) {
        val item = sourceItems.optJSONObject(index) ?: continue
        val id = item.optString("id", item.optString("itemId", item.optString("productId"))).trim()
        if (id.isBlank() || id in seenItems) continue
        val name = item.optString("name").trim()
        val price = item.optDouble("price", 0.0)
        if (name.isBlank() || !price.isFinite() || price < 0 || price > 100_000_000 || price % 1.0 != 0.0) return null
        val available = item.optBoolean("active", true) && item.optBoolean("available", true) &&
          !item.optBoolean("soldOut", false) && !item.optBoolean("unavailable", false)
        items.put(JSONObject().put("id", id).put("categoryId", item.optString("categoryId").ifBlank { "" })
          .put("name", name).put("price", price)
          .put("isMarketPrice", item.optBoolean("isMarketPrice", item.optBoolean("isVariablePrice", item.optBoolean("timePrice", false))))
          .put("kitchenPrinter", item.optString("kitchenPrinter", item.optString("kitchenStation", "")))
          .put("printLabel", item.optBoolean("printLabel", item.optBoolean("printLabels", true))).put("available", available)
          .put("active", available).put("soldOut", item.optBoolean("soldOut", false))
          .put("modifierGroupIds", JSONArray(item.optJSONArray("modifierGroupIds")?.toString() ?: "[]")))
      }
      val groupMap = linkedMapOf<String, JSONObject>()
      fun addGroup(group: JSONObject, fallbackId: String = ""): Boolean {
        val id = group.optString("id", group.optString("groupId", fallbackId)).trim()
        val name = group.optString("name", group.optString("title")).trim()
        if (id.isBlank() || name.isBlank()) return false
        if (groupMap.containsKey(id)) return true
        val rawMax = if (group.has("maxSelect")) group.opt("maxSelect") else if (group.has("max")) group.opt("max") else 1
        val maxSelect: Any = when (rawMax) {
          null, JSONObject.NULL -> JSONObject.NULL
          is Number -> rawMax.toInt().takeIf { rawMax.toDouble() == it.toDouble() && it > 0 } ?: return false
          else -> return false
        }
        val choices = group.optJSONArray("options") ?: group.optJSONArray("choices") ?: JSONArray()
        val options = JSONArray()
        val optionIds = mutableSetOf<String>()
        for (oi in 0 until choices.length()) {
          val choice = choices.optJSONObject(oi) ?: return false
          val optionName = choice.optString("name", choice.optString("label")).trim()
          if (optionName.isBlank()) return false
          val optionId = choice.optString("id", choice.optString("optionId", "$id-option-$oi")).ifBlank { "$id-option-$oi" }
          val optionPrice = choice.optDouble("price", choice.optDouble("extraPrice", 0.0))
          if (!optionPrice.isFinite() || optionPrice < -100_000_000 || optionPrice > 100_000_000 || optionPrice % 1.0 != 0.0 || !optionIds.add(optionId)) return false
          options.put(JSONObject().put("id", optionId).put("name", optionName).put("price", optionPrice.toLong()))
        }
        groupMap[id] = JSONObject().put("id", id).put("name", name)
          .put("required", group.optBoolean("required", group.optInt("min", group.optInt("minSelect", 0)) > 0))
          .put("maxSelect", maxSelect).put("options", options)
        return true
      }
      for (index in 0 until sourceGroups.length()) {
        val group = sourceGroups.optJSONObject(index) ?: return null
        if (!addGroup(group)) return null
      }
      for (index in 0 until sourceItems.length()) {
        val item = sourceItems.optJSONObject(index) ?: continue
        val groups = item.optJSONArray("modifierGroups") ?: item.optJSONArray("options") ?: JSONArray()
        for (gi in 0 until groups.length()) {
          val group = groups.optJSONObject(gi) ?: return null
          if (!addGroup(group, "${item.optString("id", "item")}-group-$gi")) return null
        }
      }
      val modifierGroups = JSONArray().also { out -> groupMap.values.forEach(out::put) }
      val knownGroupIds = groupMap.keys
      for (index in 0 until items.length()) {
        val item = items.optJSONObject(index) ?: return null
        if (item.optString("categoryId") !in categoryIds) return null
        val refs = item.optJSONArray("modifierGroupIds") ?: JSONArray()
        for (refIndex in 0 until refs.length()) if (refs.optString(refIndex) !in knownGroupIds) return null
      }
      val addonsSource = state.optJSONArray("addons") ?: state.optJSONArray("orderExtras") ?: JSONArray()
      val addons = JSONArray()
      for (index in 0 until addonsSource.length()) {
        val addon = addonsSource.optJSONObject(index) ?: return null
        val id = addon.optString("id", addon.optString("orderExtraId")).trim()
        val name = addon.optString("name", addon.optString("label")).trim()
        val price = addon.optDouble("price", 0.0)
        if (id.isBlank() || id.length > 200 || name.isBlank() || !price.isFinite() || price < 0 || price > 100_000_000 || price % 1.0 != 0.0) return null
        addons.put(JSONObject().put("id", id).put("name", name).put("price", price))
      }
      fun stringArray(current: JSONArray?, old: JSONArray?): JSONArray {
        val src = current ?: old ?: JSONArray()
        val out = JSONArray(); val seen = mutableSetOf<String>()
        for (i in 0 until src.length()) {
          val value = src.opt(i)
          val text = if (value is JSONObject) value.optString("name", value.optString("number", value.optString("tableNumber"))) else value?.toString().orEmpty()
          if (text.isNotBlank() && seen.add(text)) out.put(text)
        }
        return out
      }
      fun preservedArray(key: String): JSONArray? {
        val raw = state.opt(key)
        return when {
          raw == null || raw === JSONObject.NULL -> previous.optJSONArray(key)?.let { JSONArray(it.toString()) } ?: JSONArray()
          raw is JSONArray -> JSONArray(raw.toString())
          else -> null
        }
      }
      val orderNoteGroups = preservedArray("orderNoteGroups") ?: return null
      val orderNotes = preservedArray("orderNotes") ?: return null
      val updatedByRaw = state.optString("updatedBy", defaultUpdatedBy)
      val updatedBy = if (updatedByRaw in setOf("pos", "hq")) updatedByRaw else defaultUpdatedBy
      val updatedRaw = state.opt("updatedAt")
      val updatedAt = when (updatedRaw) {
        is Number -> updatedRaw.toLong()
        is String -> updatedRaw.toLongOrNull() ?: runCatching { Instant.parse(updatedRaw).toEpochMilli() }.getOrDefault(System.currentTimeMillis())
        else -> state.optLong("version", System.currentTimeMillis())
      }
      val canonical = JSONObject().put("updatedAt", updatedAt).put("updatedBy", updatedBy)
        .put("tables", stringArray(state.optJSONArray("tables"), previous.optJSONArray("tables")))
        .put("kitchenPrinters", stringArray(state.optJSONArray("kitchenPrinters"), previous.optJSONArray("kitchenPrinters")))
        .put("categories", categories).put("items", items).put("modifierGroups", modifierGroups).put("addons", addons)
        .put("orderNoteGroups", orderNoteGroups).put("orderNotes", orderNotes)
      val (hasPrintTemplates, printTemplates) = menuPrintTemplates(source)
      if (hasPrintTemplates) {
        if (printTemplates == null) return null
        canonical.put("printTemplates", JSONObject(printTemplates.toString()))
      } else previous.optJSONObject("printTemplates")?.let { canonical.put("printTemplates", JSONObject(it.toString())) }
      canonical
    } catch (error: Exception) {
      Log.w(TAG, "Could not canonicalize menu dictionary", error)
      null
    }
  }

  private fun productCount(menu: JSONObject): Int {
    menu.optJSONArray("items")?.let { return it.length() }
    menu.optJSONArray("products")?.let { return it.length() }
    val categories = menu.optJSONArray("categories") ?: return 0
    return (0 until categories.length()).sumOf { i ->
      val category = categories.optJSONObject(i) ?: return@sumOf 0
      (category.optJSONArray("items") ?: category.optJSONArray("products") ?: category.optJSONArray("menuItems"))?.length() ?: 0
    }
  }

  fun test(context: Context): JSONObject {
    val uri = folderUri(context) ?: return JSONObject().put("ok", false).put("error", "folder_not_selected")
    val root = folder(context) ?: return JSONObject().put("ok", false).put("error", "folder_permission_unavailable")
    val menuFile = menuSourceFile(context, root)
    val text = menuFile?.takeIf { it.length() <= MAX_MENU_BYTES }?.let { readBounded(context, it, MAX_MENU_BYTES) }
    val parsed = text?.let { runCatching { menuProjection(JSONObject(it)) }.getOrNull() }
    val menuReadable = parsed != null
    val applyStartedAt = System.currentTimeMillis()
    val menuSaved = if (menuReadable) importMenuIfPresent(context, force = true, manualApply = true) else false
    val syncInfo = LocalStore(context).menuSyncInfo()
    val menuApplied = menuReadable && (menuSaved ||
      (syncInfo.optString("status") == "synced" && syncInfo.optLong("syncedAtMs") >= applyStartedAt))
    val menuApplyError = if (menuReadable && !menuApplied) syncInfo.optString("error").ifBlank {
      syncInfo.optString("status").ifBlank { "menu_apply_failed" }
    } else ""
    return JSONObject().put("ok", true).put("uri", uri.toString()).put("displayName", root.name ?: "OrangePOS")
      .put("canRead", root.canRead()).put("canWrite", root.canWrite()).put("menuFileFound", menuFile != null)
      .put("menuSourceFile", menuFile?.name ?: "")
      .put("menuReadable", menuReadable).put("menuBytes", menuFile?.length() ?: 0)
      .put("menuCategoryCount", parsed?.optJSONArray("categories")?.length() ?: 0)
      .put("menuProductCount", parsed?.let(::productCount) ?: 0)
      .put("menuGroupCount", parsed?.optJSONArray("modifierGroups")?.length() ?: 0)
      .put("menuApplied", menuApplied).put("menuApplyError", menuApplyError)
  }

  fun menuSyncPayload(editorMenu: JSONObject, settings: JSONObject, previousMenu: JSONObject): JSONObject? {
    return try {
      val state = menuState(editorMenu) ?: return null
      val editor = JSONObject(state.toString())
      if (!editor.has("tables") && previousMenu.has("tables")) editor.put("tables", previousMenu.get("tables"))
      if (!editor.has("kitchenPrinters") && previousMenu.has("kitchenPrinters")) editor.put("kitchenPrinters", previousMenu.get("kitchenPrinters"))
      editor.put("updatedAt", System.currentTimeMillis()).put("updatedBy", "hq")
      val (hasPrintTemplates, printTemplates) = menuPrintTemplates(editorMenu)
      if (hasPrintTemplates) {
        if (printTemplates == null) return null
        editor.put("printTemplates", JSONObject(printTemplates.toString()))
      }
      val canonical = canonicalMenu(editor, "hq", previousMenu) ?: return null
      // The canonical sync document contains menu dictionary keys only; operational metadata stays in settings.
      canonical.put("updatedAt", System.currentTimeMillis()).put("updatedBy", "hq")
    } catch (error: Exception) {
      Log.w(TAG, "Could not convert HQ menu to canonical format", error)
      null
    }
  }

  fun writeMenuSync(context: Context, menu: JSONObject): String? {
    return try {
      val canonical = canonicalMenu(menu, "hq", LocalStore(context).menu()) ?: return "invalid_menu"
      writeHostMenuSnapshot(context, canonical)
    } catch (e: Exception) {
      Log.w(TAG, "Could not publish menu_sync.json to SAF directory", e)
      "menu_sync_write_failed"
    }
  }

  fun writePrintTemplates(context: Context, templates: JSONObject): String? {
    return try {
      val bytes = (templates.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8)
      if (bytes.size > MAX_MENU_BYTES) return "print_templates_too_large"
      val root = folder(context) ?: return "shared_folder_permission_unavailable"
      if (!root.canWrite()) return "shared_folder_read_only"
      val matches = root.listFiles().filter { it.name == "print_templates.json" }
      if (matches.size > 1) return "print_templates_duplicate_files"
      val existing = matches.singleOrNull()
      if (existing != null && !existing.isFile) return "print_templates_invalid_file"
      if (!atomicSafWrite(context, root, "print_templates.json", bytes)) return "print_templates_atomic_write_failed"
      null
    } catch (error: Exception) {
      Log.w(TAG, "Could not publish print_templates.json to SAF directory", error)
      "print_templates_write_failed"
    }
  }

  fun writeIncomingOrder(context: Context, order: JSONObject): Boolean {
    return try {
    val root = folder(context) ?: return false
    val cleanOrder = cleanIncomingOrder(context, order) ?: return false
    val id = cleanOrder.optString("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,80}")) } ?: return false
    val entries = root.listFiles()
    val exactMatches = entries.filter { it.name == "incoming_orders" }
    val incoming = when {
      exactMatches.size > 1 -> return false
      exactMatches.size == 1 -> exactMatches.single().takeIf { it.isDirectory && it.canWrite() } ?: return false
      entries.any { Regex("^incoming_orders(?:\\s+\\(\\d+\\))?$", RegexOption.IGNORE_CASE).matches(it.name.orEmpty()) } -> return false
      else -> {
        val created = root.createDirectory("incoming_orders") ?: return false
        if (created.name != "incoming_orders" || !created.isDirectory || !created.canWrite()) {
          runCatching { created.delete() }
          return false
        }
        created
      }
    }
    // The granted SAF tree itself is the destination root; write directly to root/incoming_orders.
    val orderTail = cleanOrder.optString("queueNumber").ifBlank { cleanOrder.optString("orderNumber") }
    val safeTail = buildString {
      orderTail.forEach { character -> if (character.isLetterOrDigit() || character == '_' || character == '-') append(character) }
    }.take(80)
    val name = if (safeTail.isBlank()) "order_${id}.json" else "order_${id}_${safeTail}.json"
    val existing = incoming.findFile(name)
    if (existing != null && (!existing.isFile || !existing.canWrite())) return false
    val output = existing ?: incoming.createFile("application/json", name) ?: return false
    val stream = context.contentResolver.openOutputStream(output.uri, "wt") ?: return false
    stream.bufferedWriter(StandardCharsets.UTF_8).use { it.write(cleanOrder.toString(2)); it.write("\n") }
    if (name != "order_${id}.json") incoming.findFile("order_${id}.json")?.let { legacy ->
      if (legacy.isFile && !legacy.delete()) Log.w(TAG, "Could not remove legacy unsuffixed incoming order ${legacy.name}")
    }
    true
    } catch (e: Exception) { Log.w(TAG, "Could not write incoming order to SAF directory", e); false }
  }

  private fun writeHostMenuSnapshot(context: Context, menu: JSONObject): String? {
    return try {
      val snapshot = helperSnapshotFromCanonical(menu) ?: return "invalid_helper_menu_snapshot"
      val bytes = (snapshot.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8)
      if (bytes.size > MAX_MENU_BYTES) return "menu_sync_too_large"
      val root = folder(context) ?: return "shared_folder_permission_unavailable"
      if (!root.canWrite()) return "shared_folder_read_only"
      val matches = root.listFiles().filter { it.name == "menu_sync.json" }
      if (matches.size > 1) return "menu_sync_duplicate_files"
      val existing = matches.singleOrNull()
      if (existing != null && !existing.isFile) return "menu_sync_invalid_file"
      if (!atomicSafWrite(context, root, "menu_sync.json", bytes)) return "menu_sync_atomic_write_failed"
      val digest = contentSha256(bytes)
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("menu_sync_sha256", digest).apply()
      null
    } catch (e: Exception) {
      Log.w(TAG, "Could not publish host-compatible menu_sync.json", e)
      "menu_sync_write_failed"
    }
  }

  /** Write the requested HQ event and a host-readable snapshot. Importing menu_sync.json
   * only updates the local menu; it never queues another HQ event, preventing echo loops.
   */
  fun writeMenuUpdate(context: Context, menu: JSONObject): String? {
    return try {
      val canonical = canonicalMenu(menu, "hq", LocalStore(context).menu()) ?: return "invalid_menu"
      val snapshot = helperSnapshotFromCanonical(canonical) ?: return "invalid_helper_menu_snapshot"
      val cleanHashSource = JSONObject(canonical.toString()).also { it.remove("updatedAt"); it.remove("updatedBy") }
      val digest = contentSha256(cleanHashSource.toString().toByteArray(StandardCharsets.UTF_8))
      val bytesForSnapshot = (snapshot.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8)
      if (bytesForSnapshot.size > MAX_MENU_BYTES) return "menu_update_too_large"
      val root = folder(context) ?: return "shared_folder_permission_unavailable"
      if (!root.canWrite()) return "shared_folder_read_only"
      val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      val snapshotError = writeHostMenuSnapshot(context, canonical)
      if (snapshotError != null) return snapshotError
      if (prefs.getString("last_hq_menu_update_content_hash", null) == digest) return null
      val entries = root.listFiles()
      val exact = entries.filter { it.name == "incoming_menus" }
      if (exact.size > 1) return "incoming_menus_duplicate_directories"
      if (exact.isEmpty() && entries.any { Regex("^incoming_menus(?:\\s+\\(\\d+\\))?$", RegexOption.IGNORE_CASE).matches(it.name.orEmpty()) }) return "incoming_menus_duplicate_directory_detected"
      val incoming = exact.singleOrNull() ?: root.createDirectory("incoming_menus") ?: return "incoming_menus_create_failed"
      if (!incoming.isDirectory || !incoming.canWrite() || incoming.name != "incoming_menus") return "incoming_menus_unavailable"
      var stamp = System.currentTimeMillis()
      var name = "menu_$stamp.json"
      while (incoming.findFile(name) != null) { stamp++; name = "menu_$stamp.json" }
      val update = JSONObject().put("type", "MENU_UPDATE").put("updateId", "helper-menu-$stamp")
        .put("updatedBy", "helper").put("menuData", snapshot)
      val eventBytes = (update.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8)
      if (eventBytes.size > MAX_MENU_BYTES) return "menu_update_too_large"
      if (!atomicSafWrite(context, incoming, name, eventBytes)) return "menu_update_atomic_write_failed"
      prefs.edit().putString("last_hq_menu_update_content_hash", digest)
        .putString("last_hq_menu_update_version", canonical.optLong("updatedAt").toString())
        .putString("last_hq_menu_update_file", "incoming_menus/$name").apply()
      LocalStore(context).recordMenuSyncState("pending_host_confirmation", "SAF", syncedAtMs = System.currentTimeMillis())
      null
    } catch (error: Exception) {
      Log.w(TAG, "Could not write canonical HQ menu to incoming_menus", error)
      "menu_update_write_failed"
    }
  }

  private fun cleanForPos(value: String, maxLength: Int): String = value.filterNot { it.isISOControl() }.trim().take(maxLength)

  fun canonicalOrderPayload(context: Context, source: JSONObject): JSONObject? {
    return try {
      val id = source.optString("id").ifBlank { source.optString("orderId") }.trim()
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return null
      val mode = source.optString("orderType").trim().uppercase(java.util.Locale.ROOT)
      val serviceMode = source.optString("serviceMode").trim().lowercase(java.util.Locale.ROOT)
      val suppliedSourceType = source.optString("sourceType").trim().uppercase(java.util.Locale.ROOT)
      val sourceType = when {
        suppliedSourceType in setOf("DINE_IN", "TAKEOUT", "REMOTE") -> suppliedSourceType
        serviceMode == "instore_dinein" || mode == "DINE_IN" -> "DINE_IN"
        serviceMode == "remote" || mode == "REMOTE" -> "REMOTE"
        else -> "TAKEOUT"
      }
      val orderType = if (sourceType == "DINE_IN") "dine_in" else "takeout"
      val createdRaw = source.opt("createdAt")
      val rawMillis = when (createdRaw) {
        is Number -> createdRaw.toLong()
        is String -> createdRaw.trim().toLongOrNull()
          ?: runCatching { Instant.parse(createdRaw).toEpochMilli() }.getOrDefault(System.currentTimeMillis())
        else -> System.currentTimeMillis()
      }
      val createdAt = if (rawMillis in 1..99_999_999_999L) rawMillis * 1000L else rawMillis
      val lines = source.optJSONArray("items") ?: return null
      if (lines.length() !in 1..100) return null
      val items = JSONArray()
      var computedTotal = 0.0
      for (index in 0 until lines.length()) {
        val line = lines.optJSONObject(index) ?: return null
        val name = line.optString("name").ifBlank { line.optString("productName") }
          .replace(Regex("[\\u0000-\\u001f\\u007f]"), " ").trim().take(200)
        val itemId = line.optString("itemId").ifBlank { line.optString("productId").ifBlank { line.optString("id") } }
          .trim().ifBlank { name.ifBlank { "item_${index + 1}" } }
        val quantity = line.optInt("quantity", line.optInt("qty", 0))
        val unitPrice = line.optDouble("unitPrice", line.optDouble("price", 0.0))
        if (name.isBlank() || quantity !in 1..99 || !unitPrice.isFinite() || unitPrice < 0) return null
        val subtotal = line.optDouble("subtotal", unitPrice * quantity)
        if (!subtotal.isFinite() || subtotal < 0) return null
        val modifiers = JSONArray()
        val supplied = line.optJSONArray("modifiers") ?: line.optJSONArray("customizations")
          ?: line.optJSONArray("choices") ?: line.optJSONArray("options") ?: JSONArray()
        for (modifierIndex in 0 until minOf(supplied.length(), 50)) {
          val value = supplied.opt(modifierIndex)
          val option = value as? JSONObject
          val group = cleanForPos(option?.optString("group").orEmpty(), 80)
          val label = cleanForPos(option?.optString("name").orEmpty().ifBlank { option?.optString("label").orEmpty() }
            .ifBlank { option?.optString("text").orEmpty() }.ifBlank { value?.toString().orEmpty() }, 120)
          val text = if (group.isNotBlank() && label.isNotBlank()) "$group：$label" else label.ifBlank { group }
          if (text.isNotBlank()) modifiers.put(text.take(200))
        }
        items.put(JSONObject().put("itemId", itemId).put("productId", itemId).put("name", name).put("quantity", quantity)
          .put("unitPrice", unitPrice).put("subtotal", subtotal).put("modifiers", modifiers))
        computedTotal += subtotal
      }
      val total = source.optDouble("totalAmount", Double.NaN).takeIf { it.isFinite() && it >= 0 }
        ?: source.optDouble("total", Double.NaN).takeIf { it.isFinite() && it >= 0 }
        ?: source.optDouble("amount", Double.NaN).takeIf { it.isFinite() && it >= 0 }
        ?: computedTotal
      if (!total.isFinite() || total < 0) return null
      val table = if (sourceType == "DINE_IN") source.optString("tableNumber").trim().take(40) else ""
      if (sourceType == "DINE_IN" && table.isBlank()) return null
      val note = source.optString("note").ifBlank { source.optString("remarks") }
        .replace(Regex("[\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f\\u007f]"), " ").trim().take(2000)
      val isDelivery = serviceMode == "delivery" || source.optString("platformOrderId").isNotBlank() ||
        source.optString("source").trim().lowercase(java.util.Locale.ROOT) in setOf("uber", "ubereats", "uber_eats", "foodpanda")
      val platformOrderId = cleanForPos(source.optString("platformOrderId"), 80)
      val number = cleanForPos(
        if (isDelivery && platformOrderId.isNotBlank()) platformOrderId
        else source.optString("orderNumber").ifBlank {
          source.optString("shortOrderId").ifBlank { source.optString("ticketNumber").ifBlank { if (sourceType == "DINE_IN") displayDineInTable(table) else "" } }
        },
        80,
      ).ifBlank { id }
      val queueNumber = if (isDelivery && platformOrderId.isNotBlank()) platformOrderId
        else cleanForPos(source.optString("queueNumber"), 80).ifBlank { number }
      val phone = cleanForPos(source.optString("customerPhone").ifBlank { source.optString("phone").ifBlank { source.optString("phoneNumber") } }, 40)
      val pickupTime = cleanForPos(source.optString("pickupTime").ifBlank { source.optString("scheduledTime") }, 80)
      JSONObject().put("id", id).put("sourceType", sourceType).put("orderType", orderType)
        .put("tableNumber", table).put("createdAt", createdAt).put("totalAmount", total)
        .put("orderNumber", number).put("shortOrderId", number).put("queueNumber", queueNumber).put("ticketNumber", number)
        .put("customerPhone", phone).put("phone", phone).put("phoneNumber", phone)
        .put("pickupTime", pickupTime).put("scheduledTime", pickupTime)
        .put("note", note).put("items", items)
    } catch (error: Exception) {
      Log.w(TAG, "Could not canonicalize incoming order", error)
      null
    }
  }

  private fun cleanIncomingOrder(context: Context, source: JSONObject): JSONObject? = canonicalOrderPayload(context, source)

  private fun displayDineInTable(value: String): String {
    if (value.endsWith("桌")) return value
    return if (value.endsWith("號")) "${value}桌" else if (value.matches(Regex("[0-9]+"))) "${value}號桌" else "${value}桌"
  }

  fun writeHelperStatus(context: Context): Boolean {
    return try {
      val root = folder(context) ?: return false
      if (!root.canWrite()) return false
      val name = "helper_status.json"
      val existing = root.findFile(name)
      if (existing != null && !existing.isFile) return false
      val target = existing ?: root.createFile("application/json", name) ?: return false
      if (!target.canWrite()) return false
      val storeName = LocalStore(context).settings().optString("storeName").ifBlank { "橘點 OrangePOS" }
      val status = JSONObject().put("status", "online").put("storeName", storeName).put("updatedAt", java.time.Instant.now().toString())
      val output = context.contentResolver.openOutputStream(target.uri, "wt") ?: return false
      output.bufferedWriter(StandardCharsets.UTF_8).use { it.write(status.toString(2)); it.write("\n") }
      true
    } catch (e: Exception) {
      Log.w(TAG, "Could not write helper_status.json to SAF directory", e)
      false
    }
  }

  fun importMenuIfPresent(context: Context, force: Boolean = false, manualApply: Boolean = false): Boolean {
    return try {
    val root = folder(context) ?: return false
    val file = menuSourceFile(context, root) ?: return false
    if (!file.isFile || !file.canRead() || file.length() !in 1L..MAX_MENU_BYTES.toLong()) {
      val message = "${file.name} 超過 1,000,000 bytes 或為空檔；來源檔保留。"
      LocalStore(context).recordMenuSyncState("error", "SAF", message)
      notifyMenuSyncError(context, message)
      return false
    }
    val text = readBounded(context, file, MAX_MENU_BYTES) ?: run {
      val message = "${file.name} 無法完整讀取或超過 1,000,000 bytes；來源檔保留。"
      LocalStore(context).recordMenuSyncState("error", "SAF", message)
      notifyMenuSyncError(context, message)
      return false
    }
    val digest = contentSha256(text.toByteArray(StandardCharsets.UTF_8))
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val fileModified = file.lastModified()
    val fileLength = file.length()
    val checkedDigest = prefs.getString("menu_sync_last_checked_sha256", null)
    val checkedModified = prefs.getLong("menu_sync_last_checked_modified", Long.MIN_VALUE)
    val checkedLength = prefs.getLong("menu_sync_last_checked_size", -1L)
    if (!force && checkedDigest == digest && checkedModified == fileModified && checkedLength == fileLength) return false
    fun markChecked() {
      prefs.edit().putString("menu_sync_last_checked_sha256", digest)
        .putLong("menu_sync_last_checked_modified", fileModified).putLong("menu_sync_last_checked_size", fileLength).apply()
    }
    val store = LocalStore(context)
    val parsed = try { JSONObject(text) } catch (error: Exception) {
      markChecked()
      throw error
    }
    val menu = when {
      file.name == "menu_sync.json" && parsed.optString("format") == "orangepos.remote-menu" -> canonicalFromHelperSnapshot(parsed, store.menu())
      file.name == "menu_sync.json" && parsed.optString("format") == "orangepos_menu_sync" -> canonicalMenu(parsed, "hq", store.menu())
      else -> menuProjection(parsed)
    }
    if (menu == null) {
      markChecked()
      val message = "${file.name} 格式不符合主機 SAF 菜單規格；來源檔保留供檢查。"
      store.recordMenuSyncState("error", "SAF", message)
      notifyMenuSyncError(context, message)
      return false
    }
    val currentHash = store.menuSyncInfo().optString("contentHash")
    val currentVersion = store.menuUpdatedAt()
    val sourceChanged = prefs.getString("menu_sync_sha256", null) != digest
    val incomingHash = contentSha256(menu.toString().toByteArray(StandardCharsets.UTF_8))
    val now = System.currentTimeMillis()
    if (currentHash == incomingHash) {
      markChecked()
      store.recordMenuSyncState("synced", "SAF", syncedAtMs = now)
      prefs.edit().putString("menu_sync_sha256", digest).putLong("menu_sync_last_imported_modified", fileModified).apply()
      return false
    }
    val authoritativeMenuChanged = manualApply || (file.name == "menu_sync.json" && sourceChanged)
    if (menu.optLong("updatedAt") < currentVersion && !authoritativeMenuChanged) {
      markChecked()
      prefs.edit().putString("menu_sync_sha256", digest).apply()
      store.recordMenuSyncState("stale_ignored", "SAF", "較舊 SAF 菜單版本已略過；來源檔保留。")
      return false
    }
    if (authoritativeMenuChanged && menu.optLong("updatedAt") <= currentVersion) {
      menu.put("updatedAt", maxOf(now, currentVersion + 1L))
    }
    if (!store.saveMenuVersioned(menu, "pos_saf", "synced", "SAF", syncedAtMs = now)) {
      store.recordMenuSyncState("stale_ignored", "SAF", "較舊 SAF 菜單版本已略過；來源檔保留。")
      return false
    }
    markChecked()
    prefs.edit().putString("menu_sync_sha256", digest).putLong("menu_sync_last_imported_modified", fileModified).apply()
    true
    } catch (e: Exception) {
      val message = "SAF 菜單匯入失敗；來源檔保留：${e.message ?: "格式或讀取錯誤"}"
      Log.w(TAG, "menu_sync.json import failed", e)
      LocalStore(context).recordMenuSyncState("error", "SAF", message)
      notifyMenuSyncError(context, message)
      false
    }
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
        val store = LocalStore(context)
        if (store.updateStatus(id, "ready") != null) {
          CloudOrderStatusSync.enqueueReady(context, id)
          changed++
          file.delete()
        }
      } catch (e: Exception) { Log.w(TAG, "Ignoring malformed ready status file ${file.name}", e) }
    }
    changed
    } catch (e: Exception) { Log.w(TAG, "SAF ready-file scan failed", e); 0 }
  }
}
