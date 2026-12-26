package com.orangepos.nativehelper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import com.orangepos.printer.NativeDeliveryPrintDispatcher

class OrangePOSModule : Module() {
  private val rasterScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val context get() = appContext.reactContext?.applicationContext
    ?: throw IllegalStateException("React application context is unavailable")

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

    Function("stopVoicePlayback") {
      OrangePOSServerService.stopVoicePlayback()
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

    Function("allocateDailyCallNumber") { orderId: String ->
      jsonObjectToMap(LocalStore(context).allocateDailyCallNumber(orderId))
    }

    Function("resetDailyCallNumber") {
      jsonObjectToMap(LocalStore(context).resetDailyCallNumber())
    }

    Function("getPrintTemplates") {
      LocalStore(context).printTemplates().toString()
    }

    Function("canEncodeTraditionalBig5") { text: String ->
      runCatching { java.nio.charset.Charset.forName("Big5").newEncoder().canEncode(text) }.getOrDefault(false)
    }

    AsyncFunction("renderPrintTemplateRaster") { kind: String, templateJson: String, documentJson: String, paperWidthMm: Int, labelWidthMm: Int, labelHeightMm: Int, promise: Promise ->
      if (templateJson.toByteArray(Charsets.UTF_8).size > 1_000_000 || documentJson.toByteArray(Charsets.UTF_8).size > 1_000_000) {
        promise.resolve(mapOf("ok" to false, "error" to "template_or_document_too_large"))
      } else {
        rasterScope.launch {
          try {
            val bytes = PrintTemplateRasterRenderer.render(kind, templateJson, documentJson, paperWidthMm, labelWidthMm, labelHeightMm)
            promise.resolve(mapOf("ok" to true, "payloadBase64" to Base64.encodeToString(bytes, Base64.NO_WRAP), "bytes" to bytes.size))
          } catch (error: Exception) {
            promise.resolve(mapOf("ok" to false, "error" to (error.message ?: "raster_render_failed")))
          }
        }
      }
    }

    AsyncFunction("renderEInvoiceCertificateRaster") { invoiceJson: String, sellerName: String, paperWidthMm: Int, promise: Promise ->
      if (invoiceJson.toByteArray(Charsets.UTF_8).size > 1_000_000 || sellerName.length > 200) {
        promise.resolve(mapOf("ok" to false, "error" to "invoice_data_too_large"))
      } else {
        rasterScope.launch {
          try {
            val bytes = EInvoiceCertificateRasterRenderer.render(invoiceJson, sellerName, paperWidthMm)
            promise.resolve(mapOf("ok" to true, "payloadBase64" to Base64.encodeToString(bytes, Base64.NO_WRAP), "bytes" to bytes.size))
          } catch (error: Exception) {
            promise.resolve(mapOf("ok" to false, "error" to (error.message ?: "einvoice_raster_render_failed")))
          }
        }
      }
    }

    AsyncFunction("renderEcpayInvoiceHtmlRaster") { invoiceHtmlUrl: String, paperWidthMm: Int, promise: Promise ->
      if (invoiceHtmlUrl.length > 8000) {
        promise.resolve(mapOf("ok" to false, "error" to "invoice_html_url_too_large"))
      } else {
        rasterScope.launch {
          try {
            val bytes = EcpayInvoiceHtmlRasterRenderer.render(context, invoiceHtmlUrl, paperWidthMm)
            promise.resolve(mapOf("ok" to true, "payloadBase64" to Base64.encodeToString(bytes, Base64.NO_WRAP), "bytes" to bytes.size))
          } catch (error: Exception) {
            promise.resolve(mapOf("ok" to false, "error" to (error.message ?: "ecpay_html_raster_render_failed")))
          }
        }
      }
    }

    Function("getMenuEditorState") {
      val store = LocalStore(context)
      val menu = SafSync.canonicalMenu(store.menu(), "hq", store.menu())
        ?: JSONObject().put("updatedAt", System.currentTimeMillis()).put("updatedBy", "hq")
          .put("tables", org.json.JSONArray()).put("kitchenPrinters", org.json.JSONArray())
          .put("categories", org.json.JSONArray()).put("items", org.json.JSONArray())
          .put("modifierGroups", org.json.JSONArray()).put("addons", org.json.JSONArray())
      JSONObject().put("ok", true).put("menu", menu).put("syncInfo", store.menuSyncInfo()).toString()
    }

    Function("createStaffOrder") { rawJson: String ->
      if (rawJson.toByteArray(Charsets.UTF_8).size > 100_000) return@Function JSONObject().put("ok", false).put("error", "order_too_large").toString()
      val payload = try { JSONObject(rawJson) } catch (_: Exception) { return@Function JSONObject().put("ok", false).put("error", "invalid_json").toString() }
      payload.put("phone", "").put("customerName", "現場代點").put("pickupName", "現場代點")
      val result = LocalStore(context).createOrder(payload, "staff-app", internalStaffOrder = true)
      val success = result.status in 200..299
      JSONObject().put("ok", success).put("order", result.json.optJSONObject("order"))
        .put("error", if (success) "" else result.json.optString("message", result.json.optString("error", "staff_order_failed")))
        .put("status", result.status).toString()
    }

    Function("createQuickInvoice") { rawJson: String ->
      if (rawJson.toByteArray(Charsets.UTF_8).size > 100_000) return@Function JSONObject().put("ok", false).put("error", "order_too_large").toString()
      val payload = try { JSONObject(rawJson) } catch (_: Exception) { return@Function JSONObject().put("ok", false).put("error", "invalid_json").toString() }
      val result = LocalStore(context).createOrder(payload, "quick-invoice-app", internalQuickInvoiceOrder = true)
      val success = result.status in 200..299
      JSONObject().put("ok", success).put("order", result.json.optJSONObject("order"))
        .put("error", if (success) "" else result.json.optString("message", result.json.optString("error", "quick_invoice_failed")))
        .put("status", result.status).toString()
    }

    AsyncFunction("settleOrder") { id: String, paymentJson: String, promise: Promise ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}")) || paymentJson.toByteArray(Charsets.UTF_8).size > 16_384) {
        promise.resolve(mapOf("ok" to false, "error" to "invalid_payment_request"))
      } else {
        rasterScope.launch {
          val result = runCatching {
            val store = LocalStore(context)
            val payment = JSONObject(paymentJson)
            val paidOrder = store.markOrderPaid(id, payment)
              ?: throw IllegalArgumentException("訂單不存在、已收款、已取消，或付款金額／發票欄位無效。")
            val invoiced = EInvoiceService.issueIfEnabled(context, paidOrder)
            val invoiceResultSaved = !invoiced.has("invoiceStatus") || store.saveInvoiceResult(invoiced)
            val saved = JSONObject((store.order(id) ?: invoiced).toString())
            if (!invoiceResultSaved) {
              for (key in listOf("invoiceStatus", "invoiceError", "invoice", "invoiceNumber", "invoiceIssueAttempt")) if (invoiced.has(key)) saved.put(key, invoiced.get(key))
            }
            mapOf("ok" to true, "order" to jsonObjectToMap(saved), "warning" to if (invoiceResultSaved) "" else "收款已保存，但發票處理結果未能持久化到訂單；請停止重試開票並人工核對本機與服務商紀錄。")
          }.getOrElse { error -> mapOf("ok" to false, "error" to (error.message ?: "settlement_failed")) }
          promise.resolve(result)
        }
      }
    }

    AsyncFunction("reopenPaidOrder") { id: String, reason: String, promise: Promise ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}")) || reason.length > 100) {
        promise.resolve(mapOf("ok" to false, "error" to "invalid_reopen_request"))
      } else {
        rasterScope.launch {
          val result = runCatching {
            val store = LocalStore(context)
            val order = store.order(id) ?: throw IllegalArgumentException("找不到訂單。")
            if (order.optString("paymentStatus") != "paid") throw IllegalArgumentException("此訂單目前不是已收款狀態。")
            val voidResult = EInvoiceService.voidIfIssued(context, order, reason.ifBlank { "收款重開" })
            if (!voidResult.optBoolean("ok")) {
              return@runCatching mapOf("ok" to false, "error" to voidResult.optString("error", "電子發票作廢未確認；為避免帳務不一致，未恢復未收款。"), "invoiceVoid" to jsonObjectToMap(voidResult))
            }
            val updatedInvoice = JSONObject(order.toString()).put("invoiceStatus", voidResult.optString("invoiceStatus", "not_issued"))
            if (voidResult.has("error")) updatedInvoice.put("invoiceError", voidResult.optString("error")) else updatedInvoice.remove("invoiceError")
            if (!store.saveInvoiceResult(updatedInvoice)) throw IllegalStateException("服務商已確認作廢，但發票結果未能持久化；付款狀態保持已收款，請重新整理後重試本機重開。")
            val reopened = store.reopenOrderPayment(id) ?: throw IllegalArgumentException("作廢確認完成，但付款狀態未能更新；請重新整理訂單並人工核對。")
            mapOf("ok" to true, "order" to jsonObjectToMap(reopened), "invoiceVoid" to jsonObjectToMap(voidResult))
          }.getOrElse { error -> mapOf("ok" to false, "error" to (error.message ?: "reopen_failed")) }
          promise.resolve(result)
        }
      }
    }

    Function("saveMenuFromHelper") { rawJson: String ->
      if (rawJson.toByteArray(Charsets.UTF_8).size > 1_000_000) {
        return@Function JSONObject().put("ok", false).put("error", "menu_too_large").toString()
      }
      val input = try { JSONObject(rawJson) } catch (_: Exception) {
        return@Function JSONObject().put("ok", false).put("error", "invalid_json").toString()
      }
      val store = LocalStore(context)
      SafSync.menuValidationError(input)?.let { reason ->
        return@Function JSONObject().put("ok", false).put("error", "invalid_menu").put("reason", reason).toString()
      }
      val canonical = SafSync.canonicalMenu(input, "hq", store.menu())
        ?: return@Function JSONObject().put("ok", false).put("error", "invalid_menu")
          .put("reason", "invalid category, item, modifier-group, or field value").toString()
      val now = System.currentTimeMillis()
      canonical.put("updatedAt", now).put("updatedBy", "hq")
      if (!store.saveMenuVersioned(canonical, "helper_local", "local_only", "本機")) {
        return@Function JSONObject().put("ok", false).put("error", "stale_menu_version").toString()
      }
      var status = "local_only"
      var target = "本機"
      var message = "菜單已儲存於小助手本機。"
      var error = ""
      if (store.dualModeEnabled()) {
        val lanEnabled = LanPosSync.enabled(context)
        if (lanEnabled && LanPosSync.sendMenu(context, canonical)) {
          status = "pending_host_confirmation"; target = "POS 主機 LAN"; message = "已送交 POS 主機菜單確認佇列；HTTP ACK 不代表已套用。"
        } else if (SafSync.hasAccess(context)) {
          val safError = SafSync.writeMenuUpdate(context, canonical)
          if (safError == null) {
            status = "pending_host_confirmation"; target = "Download/OrangePOS SAF"; message = "已寫入主機菜單確認檔與固定快照；待主機確認套用。"
          } else {
            status = "error"; target = if (lanEnabled) "LAN／SAF" else "SAF"; error = safError
            message = "本機已儲存，但送往主機失敗：$safError"
          }
        } else {
          status = "sync_unavailable"; target = if (lanEnabled) "LAN／SAF" else "SAF"
          error = if (lanEnabled) "LAN 主機未確認，且尚未授權共同資料夾。" else "尚未設定可用的 LAN 主機或共同資料夾。"
          message = "本機已儲存；遠端同步通道不可用。"
        }
      }
      store.recordMenuSyncState(status, target, error.ifBlank { null }, if (status == "pending_host_confirmation") now else null)
      JSONObject().put("ok", true).put("menu", canonical).put("syncInfo", store.menuSyncInfo())
        .put("message", message).toString()
    }

    Function("recordPrintedTestOrder") { order: Map<String, Any?> ->
      LocalStore(context).recordPrintedTestOrder(mapToJsonObject(order))
    }

    Function("recordPrintedDeliveryOrder") { order: Map<String, Any?> ->
      LocalStore(context).recordPrintedDeliveryOrder(mapToJsonObject(order))?.let(::jsonObjectToMap)
    }

    AsyncFunction("printDeliveryReceipt") { orderJson: String, printerSettingsJson: String, storeName: String, copies: Int, promise: Promise ->
      if (orderJson.toByteArray(Charsets.UTF_8).size > 256 * 1024 || printerSettingsJson.toByteArray(Charsets.UTF_8).size > 256 * 1024) {
        promise.resolve(mapOf("ok" to false, "error" to "delivery_receipt_payload_too_large"))
      } else {
        val order = runCatching { JSONObject(orderJson) }.getOrNull()
        val settings = runCatching { JSONObject(printerSettingsJson) }.getOrNull()
        if (order == null || settings == null || order.optString("serviceMode") != "delivery") {
          promise.resolve(mapOf("ok" to false, "error" to "invalid_delivery_receipt_payload"))
        } else {
          settings.optJSONArray("profiles")?.let { profiles ->
            val receiptProfiles = JSONArray()
            for (index in 0 until profiles.length()) {
              val profile = profiles.optJSONObject(index) ?: continue
              if (profile.optBoolean("enabled", false) && profile.optString("purpose") in setOf("receipt", "both")) {
                receiptProfiles.put(JSONObject(profile.toString()).put("purpose", "receipt"))
              }
            }
            settings.put("profiles", receiptProfiles)
          } ?: settings.optJSONObject("labelPrinter")?.put("enabled", false)

          var enqueueError = ""
          val queued = runCatching {
            NativeDeliveryPrintDispatcher.print(context, order, settings, storeName, copies.coerceIn(1, 5)) { success, message ->
              promise.resolve(if (success) mapOf("ok" to true, "message" to message) else mapOf("ok" to false, "error" to message))
            }
          }.getOrElse { error ->
            enqueueError = error.message ?: "native_delivery_receipt_failed"
            false
          }
          if (!queued) promise.resolve(mapOf("ok" to false, "error" to enqueueError.ifBlank { "native_delivery_receipt_not_queued" }))
        }
      }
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

    Function("notifyManualCapturePrintResult") { platform: String, platformOrderId: String, success: Boolean ->
      DeliveryOrderAccessibilityService.notifyManualCapturePrintResult(context, platform, platformOrderId, success)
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
      store.updateStatus(id, "preparing") != null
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

    Function("syncSharedFolderMenu") {
      val access = SafSync.hasAccess(context)
      val applied = if (access) SafSync.importMenuIfPresent(context) else false
      val store = LocalStore(context)
      val syncInfo = store.menuSyncInfo()
      mapOf(
        "ok" to (access && syncInfo.optString("status") != "error"),
        "applied" to applied,
        "status" to syncInfo.optString("status"),
        "updatedAt" to store.menuUpdatedAt(),
        "error" to syncInfo.optString("error"),
      )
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
      val voiceEnabled = json.optBoolean("voiceEnabled", json.optBoolean("orderSoundEnabled", previous.optBoolean("voiceEnabled", previous.optBoolean("orderSoundEnabled", true))))
      json.put("voiceEnabled", voiceEnabled).put("orderSoundEnabled", voiceEnabled)
      val tunnelConfigChanged = previous.optString("cloudflareTunnelToken", previous.optString("cloudflareToken")) != token.trim() ||
        previous.optString("storeId") != json.optString("storeId") ||
        previous.optString("publicUrl") != json.optString("publicUrl") ||
        previous.optString("redirectServerUrl") != json.optString("redirectServerUrl")
      // The authoritative folder grant is the persisted SAF URI, not a URI supplied by JavaScript.
      json.put("folderUri", SafSync.folderUri(context)?.toString() ?: "")
      if (!json.has("stealthModeEnabled")) json.put("stealthModeEnabled", safeStealthModeEnabled(context))
      val configuredHost = json.optString("lanPosHostIp", "").trim()
      if (configuredHost.isNotBlank() && !LanPosSync.setHost(context, configuredHost)) throw IllegalArgumentException("lan_pos_ip_must_be_private_ipv4")
      val hostPort = json.optInt("lanPosHostPort", 8899)
      if (hostPort !in 1..65535) throw IllegalArgumentException("lan_pos_port_must_be_between_1_and_65535")
      json.put("lanPosHostPort", hostPort)
      localStore.saveEngineerConfig(json)
      if (!voiceEnabled || json.optString("orderSound") == "silent") OrangePOSServerService.stopVoicePlayback()
      if (tunnelConfigChanged && localStore.shouldRunNetworkServer()) {
        OrangePOSServerService.requestTunnelReconnect(context)
      }
      val stealthModeEnabled = runCatching { json.optBoolean("stealthModeEnabled", false) }.getOrDefault(false)
      applyLauncherIconVisibility(context, stealthModeEnabled)
      OrangePOSServerService.reconcileNetworkService(context)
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
      result["lanPosHostPort"] = LanPosSync.hostPort(context)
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
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val wifiAddress = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
          connectivity.activeNetwork?.let { network ->
            connectivity.getNetworkCapabilities(network)
              ?.takeIf { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) }
              ?.let { connectivity.getLinkProperties(network)?.linkAddresses?.asSequence() }
              ?.mapNotNull { it.address as? Inet4Address }
              ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.isSiteLocalAddress }
              ?.hostAddress
          }
        } else null
        val address = wifiAddress ?: Collections.list(NetworkInterface.getNetworkInterfaces())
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

    Function("getInvoiceQuotaWarnings") {
      jsonObjectToMap(EInvoiceService.quotaWarnings(context))
    }

    AsyncFunction("syncInvoiceProvider") { promise: Promise ->
      rasterScope.launch {
        try {
          promise.resolve(jsonObjectToMap(EInvoiceService.syncProvider(context)))
        } catch (error: Exception) {
          promise.resolve(mapOf("ok" to false, "status" to "failed", "message" to (error.message ?: "provider_sync_failed")))
        }
      }
    }

    Function("openAccessibilitySettings") {
      runCatching {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
      }.getOrDefault(false)
    }

    Function("isDeliveryAccessibilityEnabled") {
      val manager = context.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager
      val expected = "${context.packageName}/${DeliveryOrderAccessibilityService::class.java.name}"
      manager.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .any { info -> info.resolveInfo.serviceInfo.let { service -> "${service.packageName}/${service.name}" == expected } }
    }

    Function("openAppDetailsSettings") {
      runCatching {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}"))
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
      }.getOrDefault(false)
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
