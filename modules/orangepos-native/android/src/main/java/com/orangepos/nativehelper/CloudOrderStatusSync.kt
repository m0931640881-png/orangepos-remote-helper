package com.orangepos.nativehelper

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Best-effort cloud status notification; the local order state is always saved first. */
internal object CloudOrderStatusSync {
  private const val TAG = "OrangePOSCloudStatus"
  private const val ENDPOINT = "https://orangepos.orangepos-tw.workers.dev/api/order-status"

  fun enqueueReady(context: Context, localOrderId: String) {
    val app = context.applicationContext
    val store = LocalStore(app)
    val order = store.order(localOrderId) ?: return
    val clientRequestId = order.optString("clientRequestId").trim()
    if (order.optString("serviceMode") != "remote" && !clientRequestId.startsWith("qro_")) return

    val storeId = store.engineerConfig().optString("storeId", "store01").trim().ifBlank { "store01" }
    if (!storeId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return
    val cloudOrderId = order.optString("cloudOrderId").trim().ifBlank { clientRequestId.ifBlank {
      order.optString("orderId").takeIf { it.startsWith("qro_") }
        ?: order.optString("orderNumber").ifBlank { order.optString("id") }
    } }.trim()
    if (cloudOrderId.isBlank() || cloudOrderId.length > 120) return

    val body = JSONObject().put("storeId", storeId).put("orderId", cloudOrderId).put("status", "ready")
      .toString().toByteArray(Charsets.UTF_8)
    Thread({
      for (attempt in 0 until 2) {
        var connection: HttpURLConnection? = null
        try {
          connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_000
            readTimeout = 4_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
          }
          connection.outputStream.use { it.write(body) }
          val responseCode = connection.responseCode
          if (responseCode in 200..299) return@Thread
          Log.w(TAG, "Cloud ready update returned HTTP $responseCode (attempt ${attempt + 1}/2)")
        } catch (error: Exception) {
          Log.w(TAG, "Cloud ready update failed (attempt ${attempt + 1}/2)", error)
        } finally {
          connection?.disconnect()
        }
        if (attempt == 0) runCatching { Thread.sleep(300) }
      }
    }, "OrangePOS-ready-status-sync").apply {
      isDaemon = true
      start()
    }
  }
}
