package com.orangepos.nativehelper

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** Handles notification quick actions without opening the helper's main screen. */
class QuickActionProxyActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val action = intent?.getStringExtra(EXTRA_ACTION) ?: intent?.action
    when (action) {
      NotificationReprintReceiver.ACTION_REPRINT_LAST -> {
        val capturingScreenOrder = DeliveryOrderAccessibilityService.requestManualCapture(applicationContext)
        if (capturingScreenOrder) {
          Toast.makeText(applicationContext, "正在讀取目前外送訂單畫面...", Toast.LENGTH_SHORT).show()
        } else {
          Toast.makeText(applicationContext, "未偵測到外送訂單畫面，正在補印最後一單...", Toast.LENGTH_SHORT).show()
          NotificationReprintReceiver().onReceive(
            applicationContext,
            Intent(applicationContext, NotificationReprintReceiver::class.java)
              .setAction(NotificationReprintReceiver.ACTION_REPRINT_LAST),
          )
        }
      }
      NotificationReprintReceiver.ACTION_TEST_DELIVERY -> {
        Toast.makeText(applicationContext, "正在直接列印測試單 TEST-001...", Toast.LENGTH_SHORT).show()
        NotificationReprintReceiver().onReceive(
          applicationContext,
          Intent(applicationContext, NotificationReprintReceiver::class.java)
            .setAction(NotificationReprintReceiver.ACTION_TEST_DELIVERY),
        )
      }
      else -> Toast.makeText(applicationContext, "快捷操作無效，請重試。", Toast.LENGTH_SHORT).show()
    }
    finishAndRemoveTask()
    overridePendingTransition(0, 0)
  }

  companion object {
    const val EXTRA_ACTION = "com.orangepos.nativehelper.extra.QUICK_ACTION"
  }
}
