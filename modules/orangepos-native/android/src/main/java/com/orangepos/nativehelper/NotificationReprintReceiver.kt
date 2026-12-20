package com.orangepos.nativehelper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.facebook.react.HeadlessJsTaskService
import com.facebook.react.jstasks.HeadlessJsTaskConfig
import com.facebook.react.bridge.Arguments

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
    const val EXTRA_TASK_ACTION = "task_action"
    const val EXTRA_ORDER_JSON = "order_json"
  }
}

class NotificationReprintTaskService : HeadlessJsTaskService() {
  override fun getTaskConfig(intent: Intent?): HeadlessJsTaskConfig? {
    val action = intent?.getStringExtra(NotificationReprintReceiver.EXTRA_TASK_ACTION) ?: intent?.action
    if (action !in setOf(NotificationReprintReceiver.ACTION_REPRINT_LAST, NotificationReprintReceiver.ACTION_TEST_DELIVERY, NotificationReprintReceiver.ACTION_PRINT_CAPTURE)) return null
    val data = Arguments.createMap().apply {
      putString("action", action)
      intent?.getStringExtra(NotificationReprintReceiver.EXTRA_ORDER_JSON)?.let { putString("orderJson", it) }
    }
    return HeadlessJsTaskConfig(
      "OrangePOSBackgroundReprint",
      data,
      90_000L,
      action == NotificationReprintReceiver.ACTION_PRINT_CAPTURE,
    )
  }
}
