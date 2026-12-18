package com.orangepos.nativehelper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.facebook.react.HeadlessJsTaskService
import com.facebook.react.jstasks.HeadlessJsTaskConfig
import com.facebook.react.bridge.Arguments
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class NotificationReprintReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    if (action !in setOf(ACTION_REPRINT_LAST, ACTION_TEST_DELIVERY)) return
    val message = if (action == ACTION_TEST_DELIVERY) "正在列印測試外送單 TEST-001..." else "正在補印最後一單..."
    Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
    HeadlessJsTaskService.acquireWakeLockNow(context.applicationContext)
    try {
      context.startService(Intent(context, NotificationReprintTaskService::class.java)
        .setAction(action).putExtra(EXTRA_TASK_ACTION, action))
    } catch (error: Exception) {
      Log.e("OrangePOSReprint", "Could not start headless reprint task", error)
      Toast.makeText(context.applicationContext, "背景補印未能啟動，請確認小助手服務仍在執行。", Toast.LENGTH_LONG).show()
    }
  }

  companion object {
    const val ACTION_REPRINT_LAST = "com.orangepos.nativehelper.ACTION_REPRINT_LAST"
    const val ACTION_TEST_DELIVERY = "com.orangepos.nativehelper.ACTION_TEST_DELIVERY"
    const val ACTION_PRINT_CAPTURE = "com.orangepos.nativehelper.ACTION_PRINT_CAPTURE"
    const val ACTION_PRINT_VIRTUAL_TEST = "com.orangepos.nativehelper.ACTION_PRINT_VIRTUAL_TEST"
    const val ACTION_PRINT_VIRTUAL_FALLBACK = "com.orangepos.nativehelper.ACTION_PRINT_VIRTUAL_FALLBACK"
    const val EXTRA_TASK_ACTION = "task_action"
    const val EXTRA_ORDER_JSON = "order_json"
    private val activeCaptureIds = ConcurrentHashMap.newKeySet<String>()

    fun dispatchCapture(context: Context, order: JSONObject): Boolean {
      val id = order.optString("id").trim()
      if (id.isBlank() || !order.optBoolean("nativePrintPending") || order.optBoolean("printSubmitted") || order.optBoolean("printDispatchFailed")) return false
      if (!activeCaptureIds.add(id)) return false
      val appContext = context.applicationContext
      val claimed = LocalStore(appContext).claimDeliveryPrintDispatch(id)
      if (claimed == null) { activeCaptureIds.remove(id); return false }
      val encoded = claimed.toString()
      if (encoded.toByteArray(Charsets.UTF_8).size > 256 * 1024) {
        LocalStore(appContext).markDeliverySnapshotPrintFailed(id)
        activeCaptureIds.remove(id)
        return false
      }
      return try {
        HeadlessJsTaskService.acquireWakeLockNow(appContext)
        appContext.startService(Intent(appContext, NotificationReprintTaskService::class.java)
          .setAction(ACTION_PRINT_CAPTURE).putExtra(EXTRA_TASK_ACTION, ACTION_PRINT_CAPTURE).putExtra(EXTRA_ORDER_JSON, encoded))
        val items = claimed.optJSONArray("items")
        val itemCount = if (items == null) 0 else (0 until items.length()).sumOf { index ->
          items.optJSONObject(index)?.optInt("quantity", 0)?.coerceAtLeast(0) ?: 0
        }
        OrangePOSServerService.announceCapturedDeliveryOrder(
          appContext,
          id,
          claimed.optString("platform"),
          claimed.optString("platformOrderId", id.takeLast(6)),
          itemCount,
        )
        true
      } catch (error: Exception) {
        activeCaptureIds.remove(id)
        LocalStore(appContext).markDeliverySnapshotPrintFailed(id)
        Log.e("OrangePOSReprint", "Could not start persisted virtual-printer capture task $id", error)
        false
      }
    }

    fun dispatchVirtualPrinterTest(context: Context): Boolean {
      val appContext = context.applicationContext
      return try {
        HeadlessJsTaskService.acquireWakeLockNow(appContext)
        appContext.startService(Intent(appContext, NotificationReprintTaskService::class.java)
          .setAction(ACTION_PRINT_VIRTUAL_TEST).putExtra(EXTRA_TASK_ACTION, ACTION_PRINT_VIRTUAL_TEST))
        true
      } catch (error: Exception) {
        Log.e("OrangePOSReprint", "Could not start virtual-printer test-strip task", error)
        false
      }
    }

    fun dispatchVirtualPrinterFallback(context: Context, capture: JSONObject): Boolean {
      val encoded = capture.toString()
      if (encoded.toByteArray(Charsets.UTF_8).size > 256 * 1024) return false
      val appContext = context.applicationContext
      return try {
        HeadlessJsTaskService.acquireWakeLockNow(appContext)
        appContext.startService(Intent(appContext, NotificationReprintTaskService::class.java)
          .setAction(ACTION_PRINT_VIRTUAL_FALLBACK)
          .putExtra(EXTRA_TASK_ACTION, ACTION_PRINT_VIRTUAL_FALLBACK)
          .putExtra(EXTRA_ORDER_JSON, encoded))
        true
      } catch (error: Exception) {
        Log.e("OrangePOSReprint", "Could not start virtual-printer print-only fallback", error)
        false
      }
    }

    fun completeCaptureDispatch(orderId: String) {
      activeCaptureIds.remove(orderId.trim())
    }
  }
}

class NotificationReprintTaskService : HeadlessJsTaskService() {
  override fun getTaskConfig(intent: Intent?): HeadlessJsTaskConfig? {
    val action = intent?.getStringExtra(NotificationReprintReceiver.EXTRA_TASK_ACTION) ?: intent?.action
    if (action !in setOf(NotificationReprintReceiver.ACTION_REPRINT_LAST, NotificationReprintReceiver.ACTION_TEST_DELIVERY, NotificationReprintReceiver.ACTION_PRINT_CAPTURE, NotificationReprintReceiver.ACTION_PRINT_VIRTUAL_TEST, NotificationReprintReceiver.ACTION_PRINT_VIRTUAL_FALLBACK)) return null
    val data = Arguments.createMap().apply {
      putString("action", action)
      intent?.getStringExtra(NotificationReprintReceiver.EXTRA_ORDER_JSON)?.let { putString("orderJson", it) }
    }
    return HeadlessJsTaskConfig(
      "OrangePOSBackgroundReprint",
      data,
      90_000L,
      false,
    )
  }
}
