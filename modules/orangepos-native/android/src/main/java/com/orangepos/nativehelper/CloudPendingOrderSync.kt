package com.orangepos.nativehelper

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/** Low-frequency cloud fallback. Real-time POST /api/orders remains the primary delivery path. */
internal object CloudPendingOrderSync {
  private const val TAG = "CloudPendingSync"
  private const val BASE_URL = "https://orangepos-tw.com"
  private const val CONNECT_TIMEOUT_MS = 5_000
  private const val READ_TIMEOUT_MS = 8_000
  private const val MAX_RESPONSE_BYTES = 1_048_576
  private val running = AtomicBoolean(false)

  fun poll(context: Context) {
    if (!running.compareAndSet(false, true)) return
    try {
      val app = context.applicationContext
      val store = LocalStore(app)
      if (!store.shouldRunNetworkServer()) return
      val settings = store.settings()
      if (!settings.optBoolean("acceptingOrders", true) || !settings.optBoolean("hqEnabled", true) ||
        settings.optBoolean("temporaryClosed", false) || !store.withinBusinessHours() || !hasValidatedInternet(app)) return

      val config = store.engineerConfig()
      val storeId = config.optString("storeId").trim()
      if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) {
        Log.w(TAG, "Skipping pending poll: invalid storeId")
        return
      }
      val bearer = optionalStoreBearer(config)
      val encodedStoreId = URLEncoder.encode(storeId, "UTF-8")
      val response = requestJson(
        "$BASE_URL/api/pending-orders?storeId=$encodedStoreId",
        "GET",
        storeId,
        bearer,
        null,
      ) ?: return
      if (!response.optBoolean("ok", false)) {
        Log.w(TAG, "Pending endpoint returned ok=false")
        return
      }

      val orders = response.optJSONArray("orders") ?: JSONArray()
      val acknowledgedIds = LinkedHashSet<String>()
      for (index in 0 until orders.length()) {
        val remoteOrder = orders.optJSONObject(index) ?: continue
        val id = remoteOrder.optString("id").ifBlank { remoteOrder.optString("orderId") }.trim()
        if (!id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,199}"))) continue
        if (store.isCloudPendingOrderHandled(id)) {
          acknowledgedIds.add(id)
          continue
        }

        val imported = store.importPendingCloudOrder(remoteOrder)
        if (!imported.optBoolean("ok", false)) {
          Log.w(TAG, "Cloud order $id was rejected locally: ${imported.optString("error")}")
          continue
        }
        val order = imported.optJSONObject("order") ?: continue
        val wasAlreadyPresent = imported.optBoolean("duplicate", false)
        if (!wasAlreadyPresent && store.dualModeEnabled()) {
          if (!LanPosSync.dispatchIncomingOrder(app, order)) {
            store.removeOrder(order.optString("id"))
            Log.w(TAG, "Cloud order $id could not be dispatched to the POS host")
            continue
          }
        }
        if (!store.markCloudPendingOrderHandled(id)) {
          Log.e(TAG, "Could not persist processed cloud order id $id; ACK withheld")
          continue
        }
        acknowledgedIds.add(id)
        if (!wasAlreadyPresent && !store.dualModeEnabled() && order.optBoolean("autoAccept", true)) {
          OrangePOSServerService.notifyNewLocalOrder(app)
        }
      }

      val pendingMenu = response.optJSONObject("pendingMenu")
      var menuAck = false
      if (pendingMenu != null) {
        menuAck = if (store.dualModeEnabled()) {
          val error = SafSync.writeMenuUpdate(app, pendingMenu)
          if (error != null) Log.w(TAG, "Pending HQ menu could not be queued for POS host: $error")
          error == null
        } else {
          applyPendingMenuLocally(store, pendingMenu)
        }
      }

      // ACK only IDs durably received (or already received), and only mark menuAck when applied/queued.
      // Send the ACK request whenever this poll returned work; omitted failed IDs remain queued.
      if (orders.length() > 0 || pendingMenu != null) {
        val ack = JSONObject().put("storeId", storeId)
          .put("orderIds", JSONArray().also { target -> acknowledgedIds.forEach { id -> target.put(id) } })
          .put("menuAck", menuAck)
        if (!postAck(storeId, bearer, ack)) Log.w(TAG, "Cloud queue ACK failed; processed IDs will be acknowledged on a later poll")
      }
    } catch (error: Exception) {
      Log.w(TAG, "Pending order/menu poll failed", error)
    } finally {
      running.set(false)
    }
  }

  private fun applyPendingMenuLocally(store: LocalStore, pendingMenu: JSONObject): Boolean {
    val canonical = SafSync.canonicalMenu(pendingMenu, "hq", store.menu()) ?: return false
    val currentVersion = store.menuUpdatedAt()
    if (canonical.optLong("updatedAt", 0L) < currentVersion) return true
    if (canonical.optLong("updatedAt", 0L) <= 0L) canonical.put("updatedAt", System.currentTimeMillis())
    return store.saveMenuVersioned(
      canonical,
      "hq_cloud",
      "synced",
      "Cloudflare pending menu",
      syncedAtMs = System.currentTimeMillis(),
    )
  }

  private fun hasValidatedInternet(context: Context): Boolean {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      val network = manager.activeNetwork ?: return false
      val capabilities = manager.getNetworkCapabilities(network) ?: return false
      capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } else {
      @Suppress("DEPRECATION")
      manager.activeNetworkInfo?.isConnected == true
    }
  }

  private fun optionalStoreBearer(config: JSONObject): String = listOf(
    "storeSecurityToken",
    "storeSecurityKey",
    "storeToken",
    "storeApiToken",
    "apiToken",
  ).firstNotNullOfOrNull { key -> config.optString(key).trim().takeIf(String::isNotEmpty) }.orEmpty()

  private fun requestJson(url: String, method: String, storeId: String, bearer: String, body: JSONObject?): JSONObject? {
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
      requestMethod = method
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      instanceFollowRedirects = false
      setRequestProperty("Content-Type", "application/json")
      setRequestProperty("X-Store-Id", storeId)
      if (bearer.isNotBlank()) setRequestProperty("Authorization", "Bearer $bearer")
      if (body != null) doOutput = true
    }
    return try {
      if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
      val status = connection.responseCode
      if (status !in 200..299) {
        Log.w(TAG, "$method ${connection.url.path} returned HTTP $status")
        null
      } else {
        val text = readBounded(connection.inputStream)
        if (text.isBlank()) null else JSONObject(text)
      }
    } finally {
      connection.disconnect()
    }
  }

  private fun postAck(storeId: String, bearer: String, body: JSONObject): Boolean {
    val connection = (URL("$BASE_URL/api/ack-orders").openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      instanceFollowRedirects = false
      doOutput = true
      setRequestProperty("Content-Type", "application/json")
      setRequestProperty("X-Store-Id", storeId)
      if (bearer.isNotBlank()) setRequestProperty("Authorization", "Bearer $bearer")
    }
    return try {
      connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
      val status = connection.responseCode
      status in 200..299
    } finally {
      connection.disconnect()
    }
  }

  private fun readBounded(input: InputStream): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8_192)
    input.use { stream ->
      while (true) {
        val count = stream.read(buffer)
        if (count < 0) break
        if (output.size() + count > MAX_RESPONSE_BYTES) throw IllegalStateException("pending response exceeds size limit")
        output.write(buffer, 0, count)
      }
    }
    return output.toString(Charsets.UTF_8.name())
  }
}
