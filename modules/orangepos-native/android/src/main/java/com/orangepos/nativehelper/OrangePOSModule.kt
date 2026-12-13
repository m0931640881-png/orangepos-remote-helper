package com.orangepos.nativehelper

import android.content.Intent
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.net.Socket

class OrangePOSModule : Module() {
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

    Function("getPendingOrders") {
      jsonArrayToList(LocalStore(context).pending())
    }

    Function("getOrderHistory") {
      jsonArrayToList(LocalStore(context).history())
    }

    Function("importDeliveryOrder") { rawJson: String ->
      if (rawJson.length > 256_000) return@Function mapOf("ok" to false, "error" to "payload_too_large")
      val payload = try { JSONObject(rawJson) } catch (_: Exception) {
        return@Function mapOf("ok" to false, "error" to "invalid_json")
      }
      jsonObjectToMap(LocalStore(context).importDeliveryOrder(payload))
    }

    Function("acceptOrder") { id: String ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@Function false
      val store = LocalStore(context)
      val order = store.order(id) ?: return@Function false
      if (order.optString("status") !in setOf("pending", "preparing", "ready")) return@Function false
      // The host-side JSON is created only after the employee explicitly accepts or re-sends.
      val hostOrder = JSONObject(order.toString())
      if (hostOrder.optString("status") == "pending") hostOrder.put("status", "preparing").put("updatedAt", java.time.Instant.now().toString())
      if (store.engineerConfig().optBoolean("dualDeviceEnabled", true) && !SafSync.writeIncomingOrder(context, hostOrder)) return@Function false
      if (order.optString("status") == "pending") store.updateStatus(id, "preparing") != null else true
    }

    Function("rejectOrder") { id: String, blockPhone: Boolean ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@Function false
      LocalStore(context).updateStatus(id, "rejected", blockPhone) != null
    }

    Function("setOrderStatus") { id: String, status: String ->
      if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}")) || status !in setOf("preparing", "ready", "rejected")) {
        mapOf("ok" to false, "error" to "invalid_order_or_status")
      } else {
        val order = LocalStore(context).updateStatus(id, status)
        if (order == null) mapOf("ok" to false, "error" to "order_not_found_or_invalid_transition")
        else mapOf("ok" to true, "order" to jsonObjectToMap(order))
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

    Function("saveEngineerConfig") { config: Map<String, Any?> ->
      // The tunnel token remains in app-private storage and is never written to the POS host folder.
      val json = mapToJsonObject(config)
      val token = json.optString("cloudflareToken", json.optString("cloudflareTunnelToken"))
      json.remove("cloudflareToken")
      json.put("cloudflareTunnelToken", token)
      // The authoritative folder grant is the persisted SAF URI, not a URI supplied by JavaScript.
      json.put("folderUri", SafSync.folderUri(context)?.toString() ?: "")
      LocalStore(context).saveEngineerConfig(json)
      mapOf("saved" to true, "hasTunnelToken" to token.isNotBlank())
    }

    Function("getEngineerConfig") {
      val saved = LocalStore(context).engineerConfig()
      val result = jsonObjectToMap(saved).toMutableMap()
      result["cloudflareToken"] = saved.optString("cloudflareTunnelToken", saved.optString("cloudflareToken"))
      result["folderUri"] = SafSync.folderUri(context)?.toString() ?: ""
      result["backupFolderUri"] = UsbBackupRestore.folderUri(context)?.toString() ?: ""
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

    Function("openBatteryOptimizationSettings") {
      try {
        context.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
      } catch (_: Exception) { false }
    }
  }

  private fun jsonArrayToList(value: JSONArray): List<Map<String, Any?>> =
    (0 until value.length()).mapNotNull { value.optJSONObject(it)?.let(::jsonObjectToMap) }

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
