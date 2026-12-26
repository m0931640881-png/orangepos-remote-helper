package com.orangepos.nativehelper

import android.content.Context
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

internal object SafSync {
  private const val TAG = "OrangePOSSaf"
  private const val PREFS = "orangepos_remote_helper"
  private const val URI_KEY = "shared_folder_tree_uri"
  private const val MAX_MENU_BYTES = 10 * 1_048_576
  private val MENU_METADATA_FIELDS = listOf("businessHours", "weeklyOpenDays", "announcements", "announcement", "notice", "notices", "homeNotice", "simpleNotes", "orderExtras", "storeName", "logo", "logoUrl", "posters", "carouselPosters", "theme", "storeTheme", "store_theme", "stylePack", "storeId", "orderNoteGroups", "orderNotes")
  private val BACKUP_NAME_PATTERN = Regex("^OrangePOS_FullBackup_(\\d{8})_(\\d{4})\\.json$", RegexOption.IGNORE_CASE)

  fun folderUri(context: Context): Uri? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(URI_KEY, null)?.let(Uri::parse)
  fun saveFolderUri(context: Context, uri: Uri) { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(URI_KEY, uri.toString()).apply() }
  fun hasAccess(context: Context): Boolean = runCatching { folder(context) != null }.getOrDefault(false)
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
      .filter { it.isFile && it.canRead() && it.length() in 1..MAX_MENU_BYTES }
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

  private fun menuCandidates(source: JSONObject): List<JSONObject> {
    val candidates = mutableListOf<JSONObject>()
    fun add(value: JSONObject?) { if (value != null && candidates.none { it === value }) candidates += value }
    fun addWrapped(value: JSONObject?, depth: Int) {
      if (value == null || depth > 3) return
      add(value.optJSONObject("state"))
      addWrapped(value.optJSONObject("state"), depth + 1)
      add(value.optJSONObject("menu"))
      addWrapped(value.optJSONObject("menu"), depth + 1)
      add(value.optJSONObject("payload"))
      addWrapped(value.optJSONObject("payload"), depth + 1)
      add(value.optJSONObject("data"))
      addWrapped(value.optJSONObject("data"), depth + 1)
      add(value)
    }
    addWrapped(source, 0)
    return candidates
  }

  fun unwrapMenu(source: JSONObject): JSONObject? = menuCandidates(source).firstOrNull { it.optJSONArray("categories") != null }

  fun menuValidationError(source: JSONObject): String {
    val candidates = menuCandidates(source)
    val state = candidates.firstOrNull { it.has("categories") }
      ?: return "缺少 categories 陣列（允許 menu、payload 或 data 包裹）。"
    val categories = state.optJSONArray("categories") ?: return "categories 必須是 JSON 陣列。"
    val sourceItems = state.optJSONArray("items")?.takeIf { it.length() > 0 }
      ?: state.optJSONArray("products") ?: state.optJSONArray("items")
    val categoryItems = JSONArray()
    if (sourceItems == null || sourceItems.length() == 0) for (index in 0 until categories.length()) {
      val category = categories.optJSONObject(index) ?: continue
      val nested = category.optJSONArray("items") ?: category.optJSONArray("products") ?: category.optJSONArray("menuItems") ?: continue
      for (itemIndex in 0 until nested.length()) categoryItems.put(nested.opt(itemIndex))
    }
    if (sourceItems == null && categoryItems.length() == 0) return "缺少 items 或 products 陣列（亦可將商品放在分類的 items/products 中）。"
    val categoryIds = mutableSetOf<String>()
    for (index in 0 until categories.length()) {
      val category = categories.optJSONObject(index) ?: return "categories[$index] 必須是物件。"
      val id = category.optString("id", category.optString("categoryId")).trim()
      val name = category.optString("name", category.optString("label")).trim()
      if (id.isBlank()) return "categories[$index] 缺少 id/categoryId。"
      if (name.isBlank()) return "categories[$index] 缺少 name/label。"
      if (!categoryIds.add(id)) return "categories 含重複 id：$id。"
    }
    val items = if (sourceItems != null && sourceItems.length() > 0) sourceItems else categoryItems
    for (index in 0 until items.length()) {
      val item = items.optJSONObject(index) ?: return "商品陣列第 ${index + 1} 項必須是物件。"
      if (item.optString("id", item.optString("itemId", item.optString("productId"))).trim().isBlank()) return "商品陣列第 ${index + 1} 項缺少 id/itemId/productId。"
      if (item.optString("name", item.optString("productName")).trim().isBlank()) return "商品陣列第 ${index + 1} 項缺少 name/productName。"
      val price = item.optDouble("price", item.optDouble("unitPrice", Double.NaN))
      if (!price.isFinite() || price < 0) return "商品陣列第 ${index + 1} 項的 price/unitPrice 必須是 0 或以上數字。"
    }
    return "分類或商品資料無效，請檢查必填欄位與重複識別碼。"
  }

  private fun isLocalRoutingField(key: String): Boolean {
    val normalized = key.lowercase()
    return normalized.contains("split") || normalized.contains("keyword") || normalized.contains("kitchen") ||
      normalized.contains("printer") || normalized.contains("station") || normalized.contains("routing")
  }

  private fun preserveLocalRoutingFields(target: JSONObject, local: JSONObject?) {
    if (local == null) return
    val keys = local.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      if (isLocalRoutingField(key) || !target.has(key)) target.put(key, local.get(key))
    }
  }

  private fun menuProjection(source: JSONObject): JSONObject? {
    val candidates = menuCandidates(source)
    val state = candidates.firstOrNull { it.optJSONArray("categories") != null } ?: return null
    return canonicalMenu(state, "pos", source)
  }

  /** Project any supported legacy/editor input onto the POS-owned canonical menu dictionary. */
  fun canonicalMenu(source: JSONObject, defaultUpdatedBy: String = "pos", fallback: JSONObject? = null): JSONObject? {
    return try {
      val wrappers = menuCandidates(source)
      val state = wrappers.firstOrNull { it.optJSONArray("categories") != null } ?: return null
      val sourceCategories = state.optJSONArray("categories") ?: return null
      val previous = fallback ?: JSONObject()
      val sourceItems = state.optJSONArray("items")?.takeIf { it.length() > 0 }
        ?: state.optJSONArray("products") ?: state.optJSONArray("items") ?: JSONArray()
      val sourceGroups = state.optJSONArray("modifierGroups") ?: state.optJSONArray("groups") ?: JSONArray()
      val categories = JSONArray()
      val categoryIds = mutableSetOf<String>()
      val previousCategories = previous.optJSONArray("categories") ?: JSONArray()
      val previousItems = previous.optJSONArray("items") ?: previous.optJSONArray("products") ?: JSONArray()
      fun localCategoryFor(id: String, name: String): JSONObject? {
        for (i in 0 until previousCategories.length()) {
          val old = previousCategories.optJSONObject(i) ?: continue
          if (old.optString("id", old.optString("categoryId")).trim() == id) return old
        }
        val normalizedName = name.trim().lowercase()
        if (normalizedName.isBlank()) return null
        for (i in 0 until previousCategories.length()) {
          val old = previousCategories.optJSONObject(i) ?: continue
          if (old.optString("name", old.optString("label")).trim().lowercase() == normalizedName) return old
        }
        return null
      }
      fun localItemFor(id: String, name: String, categoryId: String, categoryName: String): JSONObject? {
        for (i in 0 until previousItems.length()) {
          val old = previousItems.optJSONObject(i) ?: continue
          if (old.optString("id", old.optString("itemId", old.optString("productId"))).trim() == id) return old
        }
        val normalizedName = name.trim().lowercase()
        if (normalizedName.isBlank()) return null
        for (i in 0 until previousItems.length()) {
          val old = previousItems.optJSONObject(i) ?: continue
          if (old.optString("name", old.optString("productName")).trim().lowercase() != normalizedName) continue
          val oldCategoryId = old.optString("categoryId").trim()
          val oldCategory = localCategoryFor(oldCategoryId, "")
          val oldCategoryName = oldCategory?.let { it.optString("name", it.optString("label")).trim() }.orEmpty()
          if (oldCategoryId == categoryId || (categoryName.isNotBlank() && oldCategoryName.equals(categoryName, ignoreCase = true))) return old
        }
        return null
      }
      for (index in 0 until sourceCategories.length()) {
        val original = sourceCategories.optJSONObject(index) ?: return null
        val id = original.optString("id", original.optString("categoryId")).trim()
        val name = original.optString("name", original.optString("label")).trim()
        if (id.isBlank() || name.isBlank() || !categoryIds.add(id)) return null
        val category = JSONObject(original.toString())
        preserveLocalRoutingFields(category, localCategoryFor(id, name))
        category.put("id", id).put("name", name)
          .put("sortOrder", original.optInt("sortOrder", original.optInt("sort", index + 1)))
        categories.put(category)
      }
      val items = JSONArray()
      val seenItems = mutableSetOf<String>()
      val nestedItems = sourceItems.length() == 0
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
          if (id.isBlank() || name.isBlank() || !price.isFinite() || price < 0 || !seenItems.add(id)) return null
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
          val active = item.opt("active") != false
          val soldOut = item.opt("soldOut") == true
          val available = active && item.opt("available") != false && !soldOut
          val itemCategoryId = item.optString("categoryId", categoryId).ifBlank { categoryId }
          val normalizedItem = JSONObject(item.toString()).put("id", id).put("categoryId", itemCategoryId)
            .put("name", name).put("price", price)
            .put("isMarketPrice", item.optBoolean("isMarketPrice", item.optBoolean("isVariablePrice", item.optBoolean("timePrice", false))))
            .put("kitchenPrinter", item.optString("kitchenPrinter", item.optString("kitchenStation", item.optString("kitchen", ""))))
            .put("printLabel", item.optBoolean("printLabel", item.optBoolean("printLabels", item.optBoolean("printSticker", true))))
            .put("active", active).put("soldOut", soldOut).put("available", available).put("modifierGroupIds", refs)
          preserveLocalRoutingFields(normalizedItem, localItemFor(id, name, itemCategoryId, category.optString("name")))
          items.put(normalizedItem)
        }
      }
      // Top-level items not linked to a category are retained with an empty categoryId.
      if (!nestedItems) for (index in 0 until sourceItems.length()) {
        val item = sourceItems.optJSONObject(index) ?: continue
        val id = item.optString("id", item.optString("itemId", item.optString("productId"))).trim()
        if (id.isBlank() || id in seenItems) continue
        val name = item.optString("name").trim()
        val price = item.optDouble("price", 0.0)
        if (name.isBlank() || !price.isFinite() || price < 0) return null
        val active = item.opt("active") != false
        val soldOut = item.opt("soldOut") == true
        val available = active && item.opt("available") != false && !soldOut
        val itemCategoryId = item.optString("categoryId").ifBlank { "" }
        val normalizedItem = JSONObject(item.toString()).put("id", id).put("categoryId", itemCategoryId)
          .put("name", name).put("price", price)
          .put("isMarketPrice", item.optBoolean("isMarketPrice", item.optBoolean("isVariablePrice", item.optBoolean("timePrice", false))))
          .put("kitchenPrinter", item.optString("kitchenPrinter", item.optString("kitchenStation", "")))
          .put("printLabel", item.optBoolean("printLabel", item.optBoolean("printLabels", true)))
          .put("active", active).put("soldOut", soldOut).put("available", available)
          .put("modifierGroupIds", JSONArray(item.optJSONArray("modifierGroupIds")?.toString() ?: "[]"))
        preserveLocalRoutingFields(normalizedItem, localItemFor(id, name, itemCategoryId, ""))
        items.put(normalizedItem)
      }
      val groupMap = linkedMapOf<String, JSONObject>()
      fun addGroup(group: JSONObject, fallbackId: String = "") {
        val id = group.optString("id", group.optString("groupId", fallbackId)).trim()
        val name = group.optString("name", group.optString("title")).trim()
        if (id.isBlank() || name.isBlank() || groupMap.containsKey(id)) return
        val choices = group.optJSONArray("options") ?: group.optJSONArray("choices") ?: JSONArray()
        val options = JSONArray()
        for (oi in 0 until choices.length()) {
          val choice = choices.optJSONObject(oi) ?: continue
          val optionName = choice.optString("name", choice.optString("label")).trim()
          if (optionName.isBlank()) continue
          val optionId = choice.optString("id", choice.optString("optionId", "$id-option-$oi")).ifBlank { "$id-option-$oi" }
          val optionPrice = choice.optDouble("price", choice.optDouble("extraPrice", 0.0))
          if (!optionPrice.isFinite() || optionPrice < 0) continue
          options.put(JSONObject(choice.toString()).put("id", optionId).put("name", optionName).put("price", optionPrice))
        }
        groupMap[id] = JSONObject(group.toString()).put("id", id).put("name", name)
          .put("required", group.optBoolean("required", group.optInt("min", group.optInt("minSelect", 0)) > 0))
          .put("maxSelect", group.optInt("maxSelect", group.optInt("max", 1)).coerceAtLeast(0)).put("options", options)
      }
      for (index in 0 until sourceGroups.length()) sourceGroups.optJSONObject(index)?.let { addGroup(it) }
      for (index in 0 until items.length()) {
        val item = items.optJSONObject(index) ?: continue
        val groups = item.optJSONArray("modifierGroups") ?: item.optJSONArray("options") ?: JSONArray()
        for (gi in 0 until groups.length()) groups.optJSONObject(gi)?.let { addGroup(it, "${item.optString("id", "item")}-group-$gi") }
      }
      val modifierGroups = JSONArray().also { out -> groupMap.values.forEach(out::put) }
      val addonsSource = state.optJSONArray("addons") ?: state.optJSONArray("orderExtras") ?: JSONArray()
      val addons = JSONArray()
      for (index in 0 until addonsSource.length()) {
        val addon = addonsSource.optJSONObject(index) ?: return null
        val id = addon.optString("id", addon.optString("orderExtraId")).trim()
        val name = addon.optString("name", addon.optString("label")).trim()
        val price = addon.optDouble("price", 0.0)
        if (id.isBlank() || name.isBlank() || !price.isFinite() || price < 0) return null
        addons.put(JSONObject(addon.toString()).put("id", id).put("name", name).put("price", price))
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
      val updatedByRaw = state.optString("updatedBy", defaultUpdatedBy)
      val updatedBy = if (updatedByRaw in setOf("pos", "hq")) updatedByRaw else defaultUpdatedBy
      val updatedRaw = state.opt("updatedAt")
      val updatedAt = when (updatedRaw) {
        is Number -> updatedRaw.toLong()
        is String -> updatedRaw.toLongOrNull() ?: runCatching { Instant.parse(updatedRaw).toEpochMilli() }.getOrDefault(System.currentTimeMillis())
        else -> state.optLong("version", System.currentTimeMillis())
      }
      val canonical = JSONObject()
      for (key in MENU_METADATA_FIELDS) {
        for (candidate in listOf(state) + wrappers + previous) {
          if (candidate.has(key) && candidate.opt(key) != JSONObject.NULL) {
            canonical.put(key, candidate.opt(key))
            break
          }
        }
      }
      if (!canonical.has("orderNoteGroups")) canonical.put("orderNoteGroups", JSONArray())
      if (!canonical.has("orderNotes")) canonical.put("orderNotes", JSONArray())
      canonical.put("updatedAt", updatedAt).put("updatedBy", updatedBy)
        .put("tables", stringArray(state.optJSONArray("tables"), previous.optJSONArray("tables")))
        .put("kitchenPrinters", stringArray(state.optJSONArray("kitchenPrinters"), previous.optJSONArray("kitchenPrinters")))
        .put("categories", categories).put("items", items).put("products", JSONArray(items.toString()))
        .put("modifierGroups", modifierGroups).put("groups", JSONArray(modifierGroups.toString())).put("addons", addons)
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
    return JSONObject().put("ok", true).put("uri", uri.toString()).put("displayName", root.name ?: "OrangePOS")
      .put("canRead", root.canRead()).put("canWrite", root.canWrite()).put("menuFileFound", menuFile != null)
      .put("menuSourceFile", menuFile?.name ?: "")
      .put("menuReadable", menuReadable).put("menuBytes", menuFile?.length() ?: 0)
      .put("menuCategoryCount", parsed?.optJSONArray("categories")?.length() ?: 0)
      .put("menuProductCount", parsed?.let(::productCount) ?: 0)
      .put("menuGroupCount", parsed?.optJSONArray("modifierGroups")?.length() ?: 0)
  }

  fun menuSyncPayload(editorMenu: JSONObject, settings: JSONObject, previousMenu: JSONObject): JSONObject? {
    return try {
      val editor = JSONObject(editorMenu.toString())
      if (!editor.has("tables") && previousMenu.has("tables")) editor.put("tables", previousMenu.get("tables"))
      if (!editor.has("kitchenPrinters") && previousMenu.has("kitchenPrinters")) editor.put("kitchenPrinters", previousMenu.get("kitchenPrinters"))
      for (key in MENU_METADATA_FIELDS) if (!editor.has(key)) {
        when {
          settings.has(key) -> editor.put(key, settings.get(key))
          previousMenu.has(key) -> editor.put(key, previousMenu.get(key))
        }
      }
      editor.put("updatedAt", System.currentTimeMillis()).put("updatedBy", "hq")
      val canonical = canonicalMenu(editor, "hq", previousMenu) ?: return null
      canonical.put("updatedAt", System.currentTimeMillis()).put("updatedBy", "hq")
    } catch (error: Exception) {
      Log.w(TAG, "Could not convert HQ menu to canonical format", error)
      null
    }
  }

  fun writeMenuSync(context: Context, menu: JSONObject): String? {
    return try {
      if (menu.toString().toByteArray(StandardCharsets.UTF_8).size > MAX_MENU_BYTES) return "menu_sync_too_large"
      if (folderUri(context) == null) return "shared_folder_not_selected"
      val root = folder(context) ?: return "shared_folder_permission_unavailable"
      if (!root.canWrite()) return "shared_folder_read_only"
      val matches = root.listFiles().filter { it.name == "incoming_menus" }
      if (matches.size > 1) return "incoming_menus_duplicate_directories"
      val invalidAlternative = root.listFiles().any { Regex("^incoming_menus(?:\\s+\\(\\d+\\))?$", RegexOption.IGNORE_CASE).matches(it.name.orEmpty()) && it.name != "incoming_menus" }
      if (invalidAlternative) return "incoming_menus_duplicate_directory_detected"
      val incoming = matches.singleOrNull() ?: root.createDirectory("incoming_menus") ?: return "incoming_menus_create_failed"
      if (!incoming.isDirectory || !incoming.canWrite() || incoming.name != "incoming_menus") return "incoming_menus_unavailable"
      incoming.listFiles().filter { it.isFile && it.name?.matches(Regex("menu_\\d+\\.json")) == true }.forEach { previous ->
        if (!previous.delete()) Log.w(TAG, "Could not remove previous unread menu file ${previous.name}")
      }
      val fileName = "menu_${System.currentTimeMillis()}.json"
      val target = incoming.createFile("application/json", fileName) ?: return "incoming_menu_create_failed"
      if (!target.canWrite()) return "incoming_menu_read_only"
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("last_incoming_menu_file", "incoming_menus/$fileName").apply()
      val output = context.contentResolver.openOutputStream(target.uri, "wt") ?: return "menu_sync_open_failed"
      output.bufferedWriter(StandardCharsets.UTF_8).use { it.write(menu.toString(2)); it.write("\n") }
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("menu_sync_sha256").apply()
      null
    } catch (e: Exception) {
      Log.w(TAG, "Could not write menu_sync.json to SAF directory", e)
      "menu_sync_write_failed"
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
      val bytes = (menu.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8)
      if (bytes.size > MAX_MENU_BYTES) return "menu_sync_too_large"
      val root = folder(context) ?: return "shared_folder_permission_unavailable"
      if (!root.canWrite()) return "shared_folder_read_only"
      val matches = root.listFiles().filter { it.name == "menu_sync.json" }
      if (matches.size > 1) return "menu_sync_duplicate_files"
      val existing = matches.singleOrNull()
      if (existing != null && !existing.isFile) return "menu_sync_invalid_file"
      val target = existing ?: root.createFile("application/json", "menu_sync.json") ?: return "menu_sync_create_failed"
      val output = context.contentResolver.openOutputStream(target.uri, "wt") ?: return "menu_sync_open_failed"
      output.use { stream -> stream.write(bytes); stream.flush() }
      val digest = MessageDigest.getInstance("SHA-256")
        .digest("menu_sync.json\n${String(bytes, StandardCharsets.UTF_8)}".toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("menu_sync_sha256", digest).apply()
      null
    } catch (e: Exception) {
      Log.w(TAG, "Could not publish host-compatible menu_sync.json", e)
      "menu_sync_write_failed"
    }
  }

  fun writeMenuSyncSnapshot(context: Context, menu: JSONObject): String? {
    val canonical = canonicalMenu(menu, "hq", LocalStore(context).menu()) ?: return "invalid_menu: ${menuValidationError(menu)}"
    return writeHostMenuSnapshot(context, canonical)
  }

  /** Write the requested HQ event and a host-readable snapshot. Importing menu_sync.json
   * only updates the local menu; it never queues another HQ event, preventing echo loops.
   */
  fun writeMenuUpdate(context: Context, menu: JSONObject): String? {
    var createdFile: DocumentFile? = null
    return try {
      val canonical = canonicalMenu(menu, "hq", LocalStore(context).menu()) ?: return "invalid_menu"
      val bytes = (canonical.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8)
      if (bytes.size > MAX_MENU_BYTES) return "menu_update_too_large"
      val root = folder(context) ?: return "shared_folder_permission_unavailable"
      if (!root.canWrite()) return "shared_folder_read_only"
      val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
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
      val target = incoming.createFile("application/json", name) ?: return "menu_update_create_failed"
      createdFile = target
      val output = context.contentResolver.openOutputStream(target.uri, "wt") ?: return "menu_update_open_failed"
      output.use { it.write(bytes); it.flush() }
      val snapshotError = writeHostMenuSnapshot(context, canonical)
      if (snapshotError != null) { runCatching { target.delete() }; return snapshotError }
      prefs.edit().putString("last_hq_menu_update_content_hash", digest)
        .putString("last_hq_menu_update_version", canonical.optLong("updatedAt").toString())
        .putString("last_hq_menu_update_file", "incoming_menus/$name").apply()
      null
    } catch (error: Exception) {
      runCatching { createdFile?.delete() }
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

  fun importMenuIfPresent(context: Context, force: Boolean = false): Boolean {
    return try {
    val root = folder(context) ?: return false
    val file = menuSourceFile(context, root) ?: return false
    if (!file.isFile || !file.canRead() || file.length() > MAX_MENU_BYTES) return false
    val text = readBounded(context, file, MAX_MENU_BYTES) ?: return false
    val digest = MessageDigest.getInstance("SHA-256").digest("${file.name}\n$text".toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (!force && prefs.getString("menu_sync_sha256", null) == digest) return false
    val menu = menuProjection(JSONObject(text)) ?: return false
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
