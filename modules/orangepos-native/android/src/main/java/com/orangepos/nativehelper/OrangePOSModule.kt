package com.orangepos.nativehelper

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.ComponentName
import android.content.Intent
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.functions.Coroutine
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.io.IOException
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class OrangePOSModule : Module() {
  private val context get() = appContext.reactContext?.applicationContext
    ?: throw IllegalStateException("React application context is unavailable")

  private suspend fun cloneCk710Protocol(): Map<String, Any?> {
    val query = "STR_BCAST\u0000\u0000\u0000\u0000\u0000\u0000\u0000RQ1.0.0\u0000".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00, 0x1c, 0x64, 0x31)
    val udp = linkedMapOf<String, Any?>("found" to false, "responseHex" to "", "host" to "", "byteCount" to 0)
    val tcpProbes = mutableListOf<Map<String, Any?>>()
    val bluetoothProbes = mutableListOf<Map<String, Any?>>()
    var targetHost = ""
    var capturedUdp = byteArrayOf()
    val foundHosts = linkedMapOf<String, ByteArray>()
    runCatching {
      DatagramSocket().use { socket ->
        socket.broadcast = true
        socket.soTimeout = 350
        socket.send(DatagramPacket(query, query.size, InetAddress.getByName("255.255.255.255"), 22222))
        val deadline = android.os.SystemClock.elapsedRealtime() + 1100L
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
          try {
            val bytes = ByteArray(2048)
            val packet = DatagramPacket(bytes, bytes.size)
            socket.receive(packet)
            val data = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            if (data.size == 302 && data.copyOfRange(0, 9).contentEquals("STR_BCAST".toByteArray(Charsets.US_ASCII)) && String(data.copyOfRange(0xcc, 0xec), Charsets.US_ASCII).contains("TSP143IIILAN")) {
              foundHosts[packet.address.hostAddress ?: continue] = data
            }
          } catch (_: java.net.SocketTimeoutException) { }
        }
      }
    }.onFailure { udp["error"] = it.message ?: it.javaClass.simpleName }
    if (foundHosts.size == 1) {
      targetHost = foundHosts.keys.first()
      capturedUdp = foundHosts.values.first()
      udp["found"] = true; udp["host"] = targetHost; udp["responseHex"] = toHex(capturedUdp); udp["byteCount"] = capturedUdp.size
    } else if (foundHosts.size > 1) {
      udp["error"] = "discovery_ambiguous_multiple_printers"; udp["candidateHosts"] = foundHosts.keys.toList()
    } else if (udp["error"] == null) udp["error"] = "no_valid_302_byte_star_sdp_response"

    val probeCommands = listOf(
      "10 14 06" to byteArrayOf(0x10,0x14,0x06,0x04,0x00,0x01,0x03,0x14,0x01,0x06,0x02,0x08),
      "10 14 08" to byteArrayOf(0x10,0x14,0x08,0x01,0x03,0x14,0x01,0x06,0x02,0x08),
    )
    if (targetHost.isNotBlank()) {
      runCatching {
        Socket().use { socket ->
          socket.connect(InetSocketAddress(targetHost, 9100), 900)
          socket.soTimeout = 120
          probeCommands.forEach { (label, command) ->
            socket.getOutputStream().write(command); socket.getOutputStream().flush()
            val response = readSocketResponse(socket)
            tcpProbes += mapOf("commandHex" to label, "txHex" to toHex(command), "responseHex" to toHex(response), "byteCount" to response.size, "ok" to response.isNotEmpty())
          }
        }
      }.onFailure { error ->
        if (tcpProbes.isEmpty()) probeCommands.forEach { (label, _) -> tcpProbes += mapOf("commandHex" to label, "txHex" to toHex(probeCommands.first { it.first == label }.second), "responseHex" to "", "byteCount" to 0, "ok" to false, "error" to (error.message ?: error.javaClass.simpleName)) }
      }
    } else {
      probeCommands.forEach { (label, command) -> tcpProbes += mapOf("commandHex" to label, "txHex" to toHex(command), "responseHex" to "", "byteCount" to 0, "ok" to false, "error" to "no_unique_ck710_discovered") }
    }
    probeCommands.forEach { (label, command) ->
      if (tcpProbes.none { it["commandHex"] == label }) tcpProbes += mapOf("commandHex" to label, "txHex" to toHex(command), "responseHex" to "", "byteCount" to 0, "ok" to false, "error" to "probe_interrupted")
    }

    val statusCommand = "10 04 12 02" to byteArrayOf(0x10,0x04,0x12,0x02)
    val allCommands = probeCommands + statusCommand
    val bt = linkedMapOf<String, Any?>("deviceName" to "Star Micronics", "connected" to false)
    try {
      val adapter = BluetoothAdapter.getDefaultAdapter()
      runCatching { adapter?.cancelDiscovery() }
      val matches = adapter?.bondedDevices?.filter { runCatching { it.name == "Star Micronics" }.getOrDefault(false) }.orEmpty()
      when (matches.size) {
        0 -> bt["error"] = "paired_device_named_Star_Micronics_not_found"
        1 -> {
          val device = matches.single()
          val socket = connectPairedStar(device)
          socket.use { connected ->
            bt["connected"] = true
            allCommands.forEach { (label, command) ->
              connected.outputStream.write(command); connected.outputStream.flush()
              val response = readBluetoothResponse(connected)
              bluetoothProbes += mapOf("commandHex" to label, "txHex" to toHex(command), "responseHex" to toHex(response), "byteCount" to response.size, "ok" to response.isNotEmpty())
            }
          }
        }
        else -> bt["error"] = "multiple_paired_devices_named_Star_Micronics"
      }
    } catch (error: SecurityException) {
      bt["error"] = "bluetooth_permission_missing:${error.message ?: ""}"
    } catch (error: Exception) {
      bt["error"] = error.message ?: error.javaClass.simpleName
    }
    allCommands.forEach { (label, command) ->
      if (bluetoothProbes.none { it["commandHex"] == label }) bluetoothProbes += mapOf("commandHex" to label, "txHex" to toHex(command), "responseHex" to "", "byteCount" to 0, "ok" to false, "error" to (bt["error"] ?: "probe_interrupted"))
    }

    val localIp = localIpv4ForClone()
    val profile = org.json.JSONObject()
      .put("capturedAt", System.currentTimeMillis())
      .put("virtualName", "STR_T-002")
      .put("localIp", localIp)
      .put("udp", mapToJsonObject(udp))
      .put("udpResponseHex", if (capturedUdp.isNotEmpty()) toHex(capturedUdp) else "")
      .put("tcp", org.json.JSONObject().put("host", targetHost).put("port", 9100).put("probes", mapsToJsonArray(tcpProbes)))
      .put("bluetooth", org.json.JSONObject().put("deviceName", "Star Micronics").put("connected", bt["connected"] == true).put("probes", mapsToJsonArray(bluetoothProbes)).put("error", bt["error"] ?: ""))
    runCatching {
      val store = LocalStore(context)
      val config = store.engineerConfig().put("ck710CloneProfile", profile)
        .put("virtualPrinterBluetoothEnabled", true).put("virtualPrinterTcpEnabled", true)
      store.saveEngineerConfig(config)
      BluetoothPrinterBridgeService.applyCloneProfile(context, profile)
    }.onFailure { return mapOf("ok" to false, "error" to "clone_profile_save_failed", "detail" to (it.message ?: it.javaClass.simpleName), "udp" to udp, "tcp" to tcpProbes, "bluetooth" to bluetoothProbes) }
    val identity = runCatching { LocalStore(context).engineerConfig().optString("virtualPrinterIdentity", "TM-m30-ORANGE") }.getOrDefault("TM-m30-ORANGE")
      .takeIf { it in BluetoothPrinterBridgeService.ALLOWED_IDENTITIES } ?: "TM-m30-ORANGE"
    val started = BluetoothPrinterBridgeService.start(context, identity, true, true)
    return mapOf("ok" to true, "udp" to udp, "tcp" to tcpProbes, "bluetooth" to bluetoothProbes, "applied" to mapOf("virtualName" to "STR_T-002", "localIp" to localIp, "sdpListenerRequested" to (udp["found"] == true), "tcp9100Enabled" to true, "bluetoothSppEnabled" to true, "serviceStarted" to (started["ok"] == true), "udpTemplateApplied" to (capturedUdp.isNotEmpty()), "tcpReplyOverridesApplied" to tcpProbes.count { (it["responseHex"] as? String).orEmpty().isNotBlank() }, "bluetoothReplyOverridesApplied" to bluetoothProbes.count { (it["responseHex"] as? String).orEmpty().isNotBlank() }, "serviceResult" to started))
  }

  private fun connectPairedStar(device: BluetoothDevice): BluetoothSocket {
    val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    var last: Exception? = null
    for (secure in listOf(true, false)) {
      val socket = if (secure) device.createRfcommSocketToServiceRecord(uuid) else device.createInsecureRfcommSocketToServiceRecord(uuid)
      val thread = Thread({ try { socket.connect() } catch (_: Exception) { } }, "CK710-SPP-Probe-Connect")
      thread.start(); thread.join(2500)
      if (socket.isConnected) return socket
      runCatching { socket.close() }
      if (thread.isAlive) thread.interrupt()
      last = IOException("${if (secure) "secure" else "insecure"}_spp_connect_timeout_or_failed")
    }
    throw last ?: IOException("spp_connect_failed")
  }

  private fun readSocketResponse(socket: Socket): ByteArray {
    val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(128)
    val deadline = android.os.SystemClock.elapsedRealtime() + 700L
    while (out.size() < 512 && android.os.SystemClock.elapsedRealtime() < deadline) {
      try { val n = socket.getInputStream().read(buffer, 0, minOf(buffer.size, 512 - out.size())); if (n < 0) break; if (n > 0) out.write(buffer, 0, n) }
      catch (_: java.net.SocketTimeoutException) { if (out.size() > 0) break }
    }
    return out.toByteArray()
  }

  private fun readBluetoothResponse(socket: BluetoothSocket): ByteArray {
    val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(128); val deadline = android.os.SystemClock.elapsedRealtime() + 900L
    var lastByteAt = 0L
    while (android.os.SystemClock.elapsedRealtime() < deadline && out.size() < 512) {
      val available = runCatching { socket.inputStream.available() }.getOrDefault(0)
      if (available > 0) { val n = socket.inputStream.read(buffer, 0, minOf(buffer.size, available, 512 - out.size())); if (n > 0) { out.write(buffer, 0, n); lastByteAt = android.os.SystemClock.elapsedRealtime() } }
      else if (out.size() > 0 && android.os.SystemClock.elapsedRealtime() - lastByteAt > 120) break
      else Thread.sleep(20)
    }
    return out.toByteArray()
  }

  private fun toHex(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xff) }

  private fun localIpv4ForClone(): String = runCatching {
    Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence().filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }.flatMap { Collections.list(it.inetAddresses).asSequence() }
      .filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress ?: ""
  }.getOrDefault("")

  private fun mapsToJsonArray(rows: List<Map<String, Any?>>): org.json.JSONArray = org.json.JSONArray().also { array -> rows.forEach { array.put(mapToJsonObject(it)) } }

  override fun definition() = ModuleDefinition {
    Name("OrangePOSNative")

    Function("startServer") {
      OrangePOSServerService.start(context)
      true
    }

    Function("stopServer") {
      OrangePOSServerService.stop(context)
      true
    }

    Function("reconnectTunnel") {
      OrangePOSServerService.requestTunnelReconnect(context)
      true
    }

    Function("previewOrderSound") { sound: String ->
      OrangePOSServerService.previewOrderAlert(context, sound)
      true
    }

    Function("previewDeliveryTestAlert") {
      OrangePOSServerService.announceDeliveryTest(context)
      true
    }

    Function("getPendingOrders") {
      jsonArrayToList(LocalStore(context).pending())
    }

    Function("getOrderHistory") {
      jsonArrayToList(LocalStore(context).history())
    }

    Function("getMenuEditorState") {
      val store = LocalStore(context)
      val menu = SafSync.canonicalMenu(store.menu(), "hq", store.menu())
        ?: JSONObject().put("updatedAt", 0L).put("updatedBy", "hq")
          .put("tables", JSONArray()).put("categories", JSONArray()).put("items", JSONArray())
          .put("modifierGroups", JSONArray()).put("addons", JSONArray())
      JSONObject().put("ok", true).put("menu", menu).toString()
    }

    val saveMenuFromHelper: suspend (String) -> String = { rawJson ->
      withContext(Dispatchers.IO) {
        if (rawJson.toByteArray(Charsets.UTF_8).size > 1_000_000) {
          JSONObject().put("ok", false).put("error", "menu_too_large").toString()
        } else {
          val input = runCatching { JSONObject(rawJson) }.getOrNull()
          if (input == null) {
            JSONObject().put("ok", false).put("error", "invalid_json").toString()
          } else {
            val store = LocalStore(context)
            val currentMenu = store.menu()
            val menuSource = SafSync.unwrapMenu(input) ?: input
            val canonical = SafSync.canonicalMenu(input, "hq", currentMenu)
            val updatedAt = menuSource.optLong("updatedAt", input.optLong("updatedAt", 0L)).takeIf { it > 0L } ?: System.currentTimeMillis()
            when {
              canonical == null -> JSONObject().put("ok", false).put("error", "invalid_menu")
                .put("message", SafSync.menuValidationError(input)).toString()
              currentMenu.optLong("updatedAt", 0L) > updatedAt -> JSONObject().put("ok", false).put("error", "stale_menu_version").toString()
              else -> {
                canonical.put("updatedAt", updatedAt).put("updatedBy", "hq")
                store.saveMenu(canonical)
                var syncMessage = "菜單已更新至小助手本機快取。"
                if (store.operationMode() != "single") {
                  val lanEnabled = LanPosSync.enabled(context)
                  if (lanEnabled && LanPosSync.sendMenu(context, canonical)) {
                    syncMessage = "本機菜單已更新，並已送交 POS 主機 LAN 菜單同步路徑。"
                  } else if (SafSync.hasAccess(context)) {
                    val safError = SafSync.writeMenuUpdate(context, canonical)
                    syncMessage = if (safError == null) "本機菜單已更新，並已寫入既有 SAF menu_sync.json 待主機套用。" else "本機菜單已更新，但 LAN／SAF 同步失敗：$safError"
                  } else {
                    syncMessage = "本機菜單已更新；LAN 未確認且沒有可用 SAF 共享資料夾。"
                  }
                }
                val snapshotError = SafSync.writeMenuSyncSnapshot(context, canonical)
                syncMessage += if (snapshotError == null) " 已匯出完整菜單至共享目錄 menu_sync.json。" else " menu_sync.json 匯出未完成：$snapshotError"
                JSONObject().put("ok", true).put("menu", canonical).put("message", syncMessage)
                  .put("menuSyncSaved", snapshotError == null).put("menuSyncError", snapshotError ?: "").toString()
              }
            }
          }
        }
      }
    }
    AsyncFunction("saveMenuFromHelper") Coroutine saveMenuFromHelper

    Function("recordPrintedTestOrder") { order: Map<String, Any?> ->
      LocalStore(context).recordPrintedTestOrder(mapToJsonObject(order))
    }

    Function("recordPrintedDeliveryOrder") { order: Map<String, Any?> ->
      LocalStore(context).recordPrintedDeliveryOrder(mapToJsonObject(order))?.let(::jsonObjectToMap)
    }

    Function("markReprintPrintSubmitted") { id: String ->
      LocalStore(context).markReprintPrintSubmitted(id)
    }

    Function("markDeliverySnapshotPrintSubmitted") { id: String ->
      LocalStore(context).markDeliverySnapshotPrintSubmitted(id)
    }

    Function("markDeliverySnapshotPrintFailed") { id: String ->
      LocalStore(context).markDeliverySnapshotPrintFailed(id)
    }

    Function("markInvoicePrintResult") { id: String, status: String, error: String ->
      LocalStore(context).markInvoicePrintResult(id, status, error)
    }

    Function("claimInvoiceProofPrint") { id: String ->
      LocalStore(context).claimInvoiceProofPrint(id)
    }

    Function("getOrderById") { id: String ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@Function null
      LocalStore(context).order(id)?.let(::jsonObjectToMap)
    }

    Function("issueDeliveryInvoice") { id: String ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@Function null
      val store = LocalStore(context)
      val order = store.order(id) ?: return@Function null
      if (order.optString("serviceMode") != "delivery" || order.optString("source") !in setOf("uber", "foodpanda") || order.optBoolean("reprintFlag")) {
        return@Function jsonObjectToMap(order)
      }
      val config = store.engineerConfig()
      if (config.optBoolean("invoiceModuleEnabled", true) && config.optBoolean("invoiceAutoIssue", false) &&
        config.optJSONObject("invoicePrinter")?.optBoolean("enabled", false) != true) {
        val blocked = JSONObject(order.toString()).put("invoiceStatus", "blocked")
          .put("invoiceError", "電子發票專用印表機未啟用；為避免開立後無法自動列印，本次未呼叫發票服務商。")
        store.saveInvoiceResult(blocked)
        return@Function jsonObjectToMap(blocked)
      }
      val result = EInvoiceService.issueIfEnabled(context, order)
      if (result.has("invoiceStatus") && !store.saveInvoiceResult(result)) {
        return@Function jsonObjectToMap(JSONObject(result.toString()).put("invoiceStatus", "unknown")
          .put("invoiceError", "服務商結果已取得，但本機訂單狀態無法持久保存；請先向服務商核對，不得盲目重送。"))
      }
      jsonObjectToMap(store.order(id) ?: result)
    }

    Function("completeDeliveryCaptureDispatch") { id: String ->
      NotificationReprintReceiver.completeCaptureDispatch(id)
      true
    }

    Function("startBluetoothPrinterBridge") { identity: String, bluetoothEnabled: Boolean, tcpEnabled: Boolean ->
      BluetoothPrinterBridgeService.start(context, identity, bluetoothEnabled, tcpEnabled)
    }

    Function("stopBluetoothPrinterBridge") {
      BluetoothPrinterBridgeService.stop(context)
    }

    Function("getBluetoothPrinterBridgeStatus") {
      BluetoothPrinterBridgeService.status(context)
    }

    val cloneCk710Probe: suspend () -> Map<String, Any?> = {
      withContext(Dispatchers.IO) { cloneCk710Protocol() }
    }
    AsyncFunction("cloneCk710PrinterProtocol") Coroutine cloneCk710Probe

    Function("getReceiptMenuCatalog") {
      val menu = LocalStore(context).menu()
      val categories = mutableListOf<Map<String, Any?>>()
      val products = mutableListOf<Map<String, Any?>>()
      val seenCategoryIds = mutableSetOf<String>()
      val seenProductIds = mutableSetOf<String>()
      val roots = listOfNotNull(menu, menu.optJSONObject("data"), menu.optJSONObject("menu"),
        menu.optJSONObject("payload")?.optJSONObject("state"), menu.optJSONObject("state"))
      fun addProduct(product: JSONObject, categoryId: String, categoryName: String, productIndex: Int) {
        val id = product.optString("id", product.optString("productId", product.optString("code", product.optString("name")))).trim()
        val name = product.optString("name", product.optString("label")).trim()
        if (id.isBlank() || name.isBlank() || !seenProductIds.add(id)) return
        products += mapOf("id" to id, "name" to name, "categoryId" to categoryId, "categoryName" to categoryName,
          "sortOrder" to product.optInt("sortOrder", product.optInt("sort", productIndex)))
      }
      roots.forEach { root ->
        val categoryArray = root.optJSONArray("categories") ?: JSONArray()
        for (categoryIndex in 0 until categoryArray.length()) {
          val category = categoryArray.optJSONObject(categoryIndex) ?: continue
          val categoryId = category.optString("id", category.optString("categoryId")).trim()
          val categoryName = category.optString("name", category.optString("label")).trim()
          val categoryKey = categoryId.ifBlank { "name:$categoryName" }
          val categorySort = category.optInt("sortOrder", category.optInt("sort", categoryIndex))
          if (categoryKey.isNotBlank() && seenCategoryIds.add(categoryKey)) {
            categories += mapOf("id" to categoryId, "name" to categoryName, "sortOrder" to categorySort)
          }
          val items = category.optJSONArray("items") ?: category.optJSONArray("products") ?: category.optJSONArray("menuItems") ?: JSONArray()
          for (productIndex in 0 until items.length()) items.optJSONObject(productIndex)?.let {
            addProduct(it, categoryId, categoryName, productIndex)
          }
        }
        for (key in listOf("products", "items", "menuItems")) {
          val items = root.optJSONArray(key) ?: continue
          for (productIndex in 0 until items.length()) items.optJSONObject(productIndex)?.let { product ->
            addProduct(product, product.optString("categoryId"), product.optString("categoryName"), productIndex)
          }
        }
      }
      mapOf("categories" to categories.sortedBy { it["sortOrder"] as? Int ?: Int.MAX_VALUE }, "products" to products)
    }

    Function("requestBluetoothPrinterDiscoverability") {
      val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        ?: return@Function mapOf("ok" to false, "error" to "bluetooth_not_supported")
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        return@Function mapOf("ok" to false, "error" to "bluetooth_advertise_permission_missing")
      }
      if (!adapter.isEnabled) return@Function mapOf("ok" to false, "error" to "bluetooth_disabled")
      try {
        val intent = Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
          .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        mapOf("ok" to true, "durationSeconds" to 300, "userConfirmationRequired" to true)
      } catch (error: Exception) {
        mapOf("ok" to false, "error" to (error.message ?: "discoverability_request_failed"))
      }
    }

    Function("claimLatestPrintedDeliverySnapshot") {
      LocalStore(context).claimLatestPrintedDeliverySnapshot()?.let(::jsonObjectToMap)
    }

    Function("releaseLatestPrintedDeliverySnapshotClaim") { claimId: String ->
      LocalStore(context).releaseLatestPrintedDeliverySnapshotClaim(claimId)
      true
    }

    Function("importDeliveryOrder") { rawJson: String ->
      if (rawJson.toByteArray(Charsets.UTF_8).size > 256 * 1024) {
        return@Function mapOf("ok" to false, "error" to "payload_too_large")
      }
      val payload = try { JSONObject(rawJson) } catch (_: Exception) {
        return@Function mapOf("ok" to false, "error" to "invalid_json")
      }
      jsonObjectToMap(LocalStore(context).importDeliveryOrder(payload))
    }

    Function("acceptOrder") { id: String ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@Function false
      val store = LocalStore(context)
      val order = store.order(id) ?: return@Function false
      if (order.optString("status") != "pending") return@Function false
      val accepted = JSONObject(order.toString()).put("status", "preparing").put("updatedAt", java.time.Instant.now().toString())
      if (store.operationMode() == "dual" && !LanPosSync.dispatchIncomingOrder(context, accepted)) return@Function false
      val updated = store.updateStatus(id, "preparing") ?: return@Function false
      val invoiceOrder = EInvoiceService.issueIfEnabled(context, updated)
      if (invoiceOrder.has("invoiceStatus")) {
        store.saveInvoiceResult(invoiceOrder)
        if (store.operationMode() == "dual") LanPosSync.dispatchIncomingOrder(context, invoiceOrder)
      }
      true
    }

    Function("rejectOrder") { id: String, blockPhone: Boolean ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@Function false
      LocalStore(context).updateStatus(id, "rejected", blockPhone) != null
    }

    Function("setOrderStatus") { id: String, status: String ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}")) || status !in setOf("preparing", "ready", "rejected", "cancelled")) {
        mapOf("ok" to false, "error" to "invalid_order_or_status")
      } else {
        val store = LocalStore(context)
        val order = store.updateStatus(id, status)
        if (order == null) mapOf("ok" to false, "error" to "order_not_found_or_invalid_transition")
        else {
          val voidResult = if (status in setOf("cancelled", "canceled")) EInvoiceService.voidIfIssued(context, order, "訂單取消") else org.json.JSONObject().put("ok", true)
          val resultOrder = if (status in setOf("cancelled", "canceled")) JSONObject(order.toString()).put("invoiceStatus", voidResult.optString("invoiceStatus", "not_issued")).also { updated ->
            if (voidResult.has("error")) updated.put("invoiceError", voidResult.optString("error"))
            store.saveInvoiceResult(updated)
          } else order
          mapOf("ok" to true, "order" to jsonObjectToMap(resultOrder), "invoiceVoid" to jsonObjectToMap(voidResult))
        }
      }
    }

    Function("pickSharedFolder") {
      try {
        val intent = Intent(context, SharedFolderPickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        mapOf("launched" to true, "suggestedFolder" to "Download/OrangePOS")
      } catch (e: Exception) {
        mapOf("launched" to false, "error" to (e.message ?: "picker_unavailable"))
      }
    }

    Function("pickUsbBackupFolder") {
      try {
        val intent = Intent(context, SharedFolderPickerActivity::class.java)
          .putExtra(SharedFolderPickerActivity.EXTRA_USB_BACKUP, true)
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        mapOf("launched" to true, "suggestedFolder" to "USB 隨身碟資料夾")
      } catch (e: Exception) {
        mapOf("launched" to false, "error" to (e.message ?: "picker_unavailable"))
      }
    }

    Function("exportBackupToUsb") {
      jsonObjectToMap(UsbBackupRestore.export(context))
    }

    Function("restoreBackupFromUsb") {
      jsonObjectToMap(UsbBackupRestore.restore(context))
    }

    Function("testSharedFolder") {
      jsonObjectToMap(SafSync.test(context))
    }

    Function("scanLanPosHost") {
      LanPosSync.startScan(context)
      LanPosSync.status(context)
    }

    Function("getLanPosStatus") {
      LanPosSync.status(context)
    }

    Function("saveEngineerConfig") { config: Map<String, Any?> ->
      // The tunnel token remains in app-private storage and is never written to the POS host folder.
      val localStore = LocalStore(context)
      val previous = localStore.engineerConfig()
      val json = mapToJsonObject(config)
      val token = json.optString("cloudflareToken", json.optString("cloudflareTunnelToken"))
      json.remove("cloudflareToken")
      json.put("cloudflareTunnelToken", token)
      val tunnelConfigChanged = previous.optString("cloudflareTunnelToken", previous.optString("cloudflareToken")) != token ||
        previous.optString("storeId") != json.optString("storeId") ||
        previous.optString("publicUrl") != json.optString("publicUrl") ||
        previous.optString("redirectServerUrl") != json.optString("redirectServerUrl")
      // The authoritative folder grant is the persisted SAF URI, not a URI supplied by JavaScript.
      json.put("folderUri", SafSync.folderUri(context)?.toString() ?: "")
      if (!json.has("stealthModeEnabled")) json.put("stealthModeEnabled", safeStealthModeEnabled(context))
      val configuredHost = json.optString("lanPosHostIp", "").trim()
      if (configuredHost.isNotBlank() && !LanPosSync.setHost(context, configuredHost)) throw IllegalArgumentException("lan_pos_ip_must_be_private_ipv4")
      localStore.saveEngineerConfig(json)
      val stealthModeEnabled = runCatching { json.optBoolean("stealthModeEnabled", false) }.getOrDefault(false)
      applyLauncherIconVisibility(context, stealthModeEnabled)
      OrangePOSServerService.reconcileNetworkService(context)
      if (tunnelConfigChanged) OrangePOSServerService.requestTunnelReconnect(context)
      mapOf("saved" to true, "hasTunnelToken" to token.isNotBlank())
    }

    Function("getEngineerConfig") {
      val saved = runCatching { LocalStore(context).engineerConfig() }.getOrElse { error ->
        android.util.Log.w("OrangePOSNative", "Unable to read engineer config; using safe defaults", error)
        JSONObject()
      }
      val stealthModeEnabled = runCatching { saved.optBoolean("stealthModeEnabled", false) }.getOrDefault(false)
      applyLauncherIconVisibility(context, stealthModeEnabled)
      val result = jsonObjectToMap(saved).toMutableMap()
      result["stealthModeEnabled"] = stealthModeEnabled
      result["cloudflareToken"] = saved.optString("cloudflareTunnelToken", saved.optString("cloudflareToken"))
      result["folderUri"] = SafSync.folderUri(context)?.toString() ?: ""
      result["backupFolderUri"] = UsbBackupRestore.folderUri(context)?.toString() ?: ""
      result["lanPosHostIp"] = LanPosSync.rememberedHost(context)
      result["lanPosStatus"] = LanPosSync.status(context)
      result["latestTunnelUrl"] = OrangePOSServerService.latestTunnelUrl
      result["tunnelReportStatus"] = OrangePOSServerService.tunnelReportStatus
      result["tunnelReportAt"] = OrangePOSServerService.tunnelReportAt
      result["tunnelReportMessage"] = OrangePOSServerService.tunnelReportMessage
      result["tunnelLogTail"] = OrangePOSServerService.tunnelLogTail
      result
    }

    Function("getServerStatus") {
      try {
        Socket().use { socket ->
          socket.connect(java.net.InetSocketAddress("127.0.0.1", 8080), 350)
          true
        }
      } catch (_: Exception) { false }
    }

    Function("getLanBaseUrl") {
      runCatching {
        val address = Collections.list(NetworkInterface.getNetworkInterfaces())
          .asSequence()
          .filter { it.isUp && !it.isLoopback }
          .flatMap { Collections.list(it.inetAddresses).asSequence() }
          .filterIsInstance<Inet4Address>()
          .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.isSiteLocalAddress }
          ?.hostAddress
        address?.let { "http://$it:8080" } ?: ""
      }.getOrDefault("")
    }

    Function("getLocalOperations") {
      jsonObjectToMap(LocalStore(context).localOperations())
    }

    Function("saveLocalOperations") { config: Map<String, Any?> ->
      jsonObjectToMap(LocalStore(context).saveLocalOperations(mapToJsonObject(config)))
    }

    Function("getDeliveryReport") { platform: String, fromDate: String, toDate: String, search: String ->
      jsonObjectToMap(LocalStore(context).deliveryReport(platform, fromDate, toDate, search))
    }

    Function("getDeliverySnapshot") { orderId: String ->
      LocalStore(context).deliverySnapshot(orderId)?.let(::jsonObjectToMap)
    }

    Function("saveDeliveryCommissionRates") { uberRate: Double, foodpandaRate: Double ->
      jsonObjectToMap(LocalStore(context).saveDeliveryCommissionRates(uberRate, foodpandaRate))
    }

    Function("exportDeliveryReportCsv") { platform: String, fromDate: String, toDate: String, search: String ->
      val report = LocalStore(context).deliveryReport(platform, fromDate, toDate, search)
      if (!report.optBoolean("ok")) return@Function jsonObjectToMap(report)
      val fileName = "OrangePOS_delivery_${platform}_${fromDate}_${toDate}_${System.currentTimeMillis()}.csv"
      val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/OrangePOS/Reports")
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
      }
      var uri: android.net.Uri? = null
      try {
        uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: return@Function mapOf("ok" to false, "error" to "csv_destination_unavailable")
        val csv = report.optString("csv")
        context.contentResolver.openOutputStream(uri, "w")?.use { output -> output.write(csv.toByteArray(Charsets.UTF_8)) }
          ?: throw IllegalStateException("csv_output_stream_unavailable")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
        mapOf("ok" to true, "fileName" to fileName, "uri" to uri.toString(), "rowCount" to (report.optJSONArray("orders")?.length() ?: 0))
      } catch (error: Exception) {
        uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        mapOf("ok" to false, "error" to (error.message ?: "csv_export_failed"))
      }
    }

    Function("getLicenseStatus") {
      jsonObjectToMap(LocalStore(context).licenseStatus())
    }

    Function("activateOfflineTrial") { code: String ->
      jsonObjectToMap(LocalStore(context).activateOfflineTrial(code.trim()))
    }

    Function("activatePermanentLicense") { engineerPassword: String ->
      jsonObjectToMap(LocalStore(context).activatePermanentLicense(engineerPassword))
    }

    Function("getInvoiceQuotaWarnings") {
      jsonObjectToMap(EInvoiceService.quotaWarnings(context))
    }


    Function("openBatteryOptimizationSettings") {
      runCatching {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) else Intent(Settings.ACTION_SETTINGS)
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
      }.getOrDefault(false)
    }

    Function("isIgnoringBatteryOptimizations") {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) true
      else {
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        powerManager.isIgnoringBatteryOptimizations(context.packageName)
      }
    }
  }

  private fun jsonArrayToList(value: JSONArray): List<Map<String, Any?>> =
    (0 until value.length()).mapNotNull { value.optJSONObject(it)?.let(::jsonObjectToMap) }

  private fun safeStealthModeEnabled(context: android.content.Context): Boolean = try {
    LocalStore(context).engineerConfig().optBoolean("stealthModeEnabled", false)
  } catch (error: Exception) {
    android.util.Log.w("OrangePOSNative", "Unable to read launcher visibility; defaulting to visible", error)
    false
  }

  private fun applyLauncherIconVisibility(context: android.content.Context, hidden: Boolean) {
    try {
      val component = ComponentName(context.packageName, "${context.packageName}.LauncherAlias")
      context.packageManager.setComponentEnabledSetting(
        component,
        if (hidden) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        android.content.pm.PackageManager.DONT_KILL_APP,
      )
    } catch (error: Exception) {
      // Older installs may not yet have the alias. Keep config reads/saves usable until the next build installs it.
      android.util.Log.w("OrangePOSNative", "Unable to change launcher alias visibility; keeping current icon state", error)
    }
  }

  private fun jsonObjectToMap(value: JSONObject): Map<String, Any?> {
    val output = mutableMapOf<String, Any?>()
    val keys = value.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      output[key] = jsonValue(value.opt(key))
    }
    return output
  }

  private fun jsonValue(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> jsonObjectToMap(value)
    is JSONArray -> (0 until value.length()).map { index -> jsonValue(value.opt(index)) }
    else -> value
  }

  private fun mapToJsonObject(value: Map<String, Any?>): JSONObject = JSONObject().also { output ->
    value.forEach { (key, item) -> output.put(key, toJsonValue(item)) }
  }

  private fun toJsonValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray, is String, is Number, is Boolean -> value
    is Map<*, *> -> JSONObject().also { objectValue -> value.forEach { (key, item) -> if (key is String) objectValue.put(key, toJsonValue(item)) } }
    is Iterable<*> -> JSONArray().also { array -> value.forEach { array.put(toJsonValue(it)) } }
    else -> value.toString()
  }
}
