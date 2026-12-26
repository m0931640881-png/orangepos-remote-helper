package com.orangepos.nativehelper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import com.facebook.react.HeadlessJsTaskService
import com.orangepos.printer.NativeDeliveryPrintDispatcher
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Reads the two supported merchant applications and scrolls only their vertical order lists. */
class DeliveryOrderAccessibilityService : AccessibilityService() {
  private data class ScreenLine(val text: String, val left: Int, val top: Int)
  private data class PreparingCard(val platform: String, val orderId: String, val idBounds: Rect, val cardBounds: Rect)
  private data class CardText(val text: String, val bounds: Rect)
  private val handler = Handler(Looper.getMainLooper())
  private var smartReprintOverlay: LinearLayout? = null
  private var manualCaptureKeepDetail = false
  private var scanPrintMode = false
  private val capturePending = AtomicBoolean(false)
  private val manualCaptureQueued = AtomicBoolean(false)
  private val notificationTestQueued = AtomicBoolean(false)
  private val notificationTestTimeout = Runnable {
    if (notificationTestQueued.compareAndSet(true, false)) {
      Toast.makeText(applicationContext, "未返回 Uber Eats 或 foodpanda 畫面，測試外送單已取消。", Toast.LENGTH_LONG).show()
    }
  }
  private var manualCaptureActive = false
  private val allowedPackages = setOf("com.ubercab.eats.merchant", "com.global.foodpanda.vendor")
  private val captureRunnable = Runnable { captureCurrentOrder() }
  private val scanLines = mutableListOf<ScreenLine>()
  private var activeScanOrderId = ""
  private var activeScanPlatform = ""
  private var scanPageCount = 0
  private var scanNoProgressCount = 0
  private var scanStartedAt = 0L
  private var lastPageSignature = ""
  private var scanLastTouchedAt = 0L
  private var verticalScrollTargetFound = false
  private var lastHistoricalPrintOrderId = ""
  private var lastHistoricalPrintAt = 0L
  private var manualOperationPauseUntil = 0L
  private var automatedInteractionSuppressUntil = 0L
  private var captureNotBeforeAt = 0L
  private var observedScreenSignature = ""
  private var observedScreenSinceAt = 0L
  private var lastDeliveryContentEventUptime = 0L
 private var activeListOrderId = ""
  private var manualRescanTargetKey = ""
  private var lastProcessedOrderCode = ""
  private var lastProcessedPlatform = ""
  private var lastProcessedAt = 0L
  private var observedOrderDetail = false
  private var observedDetailPlatform = ""
  private var observedDetailOrderCode = ""
  private var pendingBackFallbackOrderKey = ""
  private var pendingBackFallbackPlatform = ""
  private var listStableAfterAt = 0L
  private var lastMerchantPlatform = ""
 private val recentAutomaticClicks = mutableMapOf<String, Long>()
 private val printedOrderIds = mutableSetOf<String>()
  private val completedDetailOrderIds = ConcurrentHashMap<String, Long>()
  private var completedDetailOrderIdsLoaded = false
  private val autoBackedOrderIds = mutableSetOf<String>()
  private var safeReturnScheduledOrderKey = ""
  private var preparingListTopSignature = ""
  private var preparingListLastSignature = ""
  private var preparingListIdleSignature = ""
  private var preparingListNoProgressCount = 0
  private var returningPreparingListToTop = false
  private var lastPreparingTabSwitchAt = 0L
  private var activeAutoOpenKey = ""
  private var activeAutoOpenStartedAt = 0L
  private var activeAutoOpenVerified = false
  private var isScanningSingleOrder = false
  private var openedByAutoClick = false
  private var activeAutoOpenDetailSignature = ""
  private var activeAutoOpenStablePolls = 0
  private val autoOpenLastAttemptAt = mutableMapOf<String, Long>()
  private val autoOpenAttempts = mutableMapOf<String, Int>()
  private val skippedOrderIds = mutableMapOf<String, Long>()
  private val preparingCardQueue = mutableListOf<PreparingCard>()
  private val readinessSince = mutableMapOf<String, Long>()
  private val readinessAlerts = mutableMapOf<String, Runnable>()
  private val detailVerifyRunnable = Runnable { verifyOpenedOrderDetail() }
  private val detailWatchdogRunnable = Runnable { handleOpenedOrderWatchdog() }
  private var pendingAutoReturnOrderId = ""
  private var pendingAutoReturnPlatformOrderId = ""
  private var pendingAutoReturnPlatform = ""
  private var pendingAutoReturnStartedAt = 0L
  private var pendingAutoReturnPrintNotRequired = false
  private var pendingManualAcceptMode = false
  private var pendingManualCapturePrint = false
  private var pendingManualCapturePrintResult: Boolean? = null
  private var autoReturnCloseAttemptAt = 0L
  private var autoReturnListSignature = ""
  private var autoReturnListStablePolls = 0
  private var autoReturnBackFallbackAttempted = false
  private var skippedUberOrderId = ""
  private val skippedUberReturnRunnable = Runnable { returnFromSkippedUberOrder() }
  private val expectedItemCounts = mutableMapOf<String, Int>()
  private var expectedCountWarningOrderId = ""
  private val autoReturnPollRunnable = Runnable { pollForSuccessfulAutoPrint() }
  private val safeAutoReturnRunnable = Runnable { returnOnceToPreparingListAfterPrint() }
  private val safeReturnBackFallbackRunnable = Runnable { performSingleSafeBackFallback() }
  private val periodicDeliveryInspectionRunnable = Runnable { inspectDeliveryScreenPeriodically() }

 private fun platformForPackage(packageName: String): String? {
   val normalized = packageName.lowercase(Locale.ROOT)
   return when {
     normalized.contains("foodpanda") -> "foodpanda"
     normalized.contains("uber") || normalized.contains("ubercab") -> "uber"
     else -> null
   }
 }

  private fun normalizeOrderCode(orderId: String): String =
    orderId.trim().replace(Regex("[#•·\\s]"), "").uppercase(Locale.ROOT).replace('O', '0')

  private fun platformForRoot(root: AccessibilityNodeInfo): String? {
    val packageName = root.packageName?.toString().orEmpty().trim()
    if (packageName.isBlank() || packageName.equals(applicationContext.packageName, true)) return null
    platformForPackage(packageName)?.let {
      lastMerchantPlatform = it
      return it
    }
    val lines = mutableListOf<ScreenLine>()
    collect(root, lines, 0)
    val text = lines.joinToString(" ") { it.text }
    if (!MERCHANT_WINDOW_CUE_PATTERN.containsMatchIn(text)) return null
    val inferred = when {
      Regex("food\\s*panda|delivery\\s*hero", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "foodpanda"
      Regex("uber(?:\\s*eats)?|ubereats", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "uber"
      else -> lastMerchantPlatform.takeIf { it in setOf("uber", "foodpanda") }
    } ?: return null
    lastMerchantPlatform = inferred
    return inferred
  }

  private fun isFloatingDeliveryPackage(packageName: String): Boolean {
    val normalized = packageName.trim().lowercase(Locale.ROOT)
    val ownPackage = applicationContext.packageName.lowercase(Locale.ROOT)
    return normalized.isNotBlank() && normalized != ownPackage &&
      (normalized.contains("uber") || normalized.contains("foodpanda") || normalized.contains("deliveryhero"))
  }

 private fun deliveryWindowRoot(): AccessibilityNodeInfo? {
   val visibleWindows = runCatching { windows }.getOrDefault(emptyList())
   var selectedRoot: AccessibilityNodeInfo? = null
    var selectedScore = Int.MIN_VALUE
   for (window in visibleWindows) {
     val root = runCatching { window.root }.getOrNull()
     val focused = runCatching { window.isFocused }.getOrDefault(false)
      val windowType = runCatching { window.type }.getOrDefault(AccessibilityWindowInfo.TYPE_APPLICATION)
     runCatching { window.recycle() }
     if (root == null) continue
      if (windowType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY || platformForRoot(root) == null) {
       runCatching { root.recycle() }
       continue
     }
      val packageKnown = platformForPackage(root.packageName?.toString().orEmpty()) != null
      val score = (if (focused) 100 else 0) + (if (packageKnown) 20 else 0)
      if (selectedRoot == null || score > selectedScore) {
       selectedRoot?.let { runCatching { it.recycle() } }
       selectedRoot = root
        selectedScore = score
     } else {
       runCatching { root.recycle() }
     }
   }
    val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
    if (activeRoot != null) {
      if (platformForRoot(activeRoot) != null && selectedScore < 100) {
        selectedRoot?.let { runCatching { it.recycle() } }
        selectedRoot = activeRoot
      } else runCatching { activeRoot.recycle() }
    }
   return selectedRoot
 }

  override fun onServiceConnected() {
    super.onServiceConnected()
    activeService = this
    loadCompletedDetailOrderIds()
    runCatching {
      serviceInfo = serviceInfo.apply {
        packageNames = emptyArray()
        eventTypes = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
          AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or AccessibilityEvent.TYPE_VIEW_SCROLLED
        notificationTimeout = 0
      }
    }.onFailure { Log.w(TAG, "Could not apply delivery accessibility filters", it) }
    handler.removeCallbacks(periodicDeliveryInspectionRunnable)
    handler.postDelayed(periodicDeliveryInspectionRunnable, PERIODIC_DELIVERY_SCAN_INTERVAL_MS)
    refreshSmartReprintOverlay()
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    val packageName = event?.packageName?.toString() ?: run { refreshSmartReprintOverlay(); return }
    if (packageName !in allowedPackages) { refreshSmartReprintOverlay(); return }
    refreshSmartReprintOverlay()
    val now = android.os.SystemClock.elapsedRealtime()
    if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
      lastDeliveryContentEventUptime = android.os.SystemClock.uptimeMillis()
      observeDetailListTransition(packageName)
    }
    val isUserInteraction = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
      event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED || event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
    if (isUserInteraction && now >= automatedInteractionSuppressUntil) {
      val interactionPause = if (packageName == "com.ubercab.eats.merchant") 0L else MANUAL_INTERACTION_PAUSE_MS
      manualOperationPauseUntil = now + interactionPause
      handler.removeCallbacks(captureRunnable)
      capturePending.set(true)
      handler.postDelayed(captureRunnable, interactionPause)
      return
    }
    lastDeliveryScreenPackage = packageName
    lastDeliveryScreenEventAt = now
    if (notificationTestQueued.compareAndSet(true, false)) {
      handler.removeCallbacks(notificationTestTimeout)
      startNotificationTestTask()
    }
    // Keep the explicit 800 ms notification-collapse delay; window events must not shorten it.
    if (manualCaptureQueued.get()) return
    val platform = if (packageName == "com.ubercab.eats.merchant") "uber" else "foodpanda"
    if (!LocalStore(applicationContext).deliveryPlatformEnabled(platform) && !manualCaptureActive && !manualCaptureQueued.get()) { handler.removeCallbacks(captureRunnable); resetScan(); return }
    if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
    val captureDelay = if (platform == "uber" && isAutoAcceptEnabled()) INITIAL_UBER_CAPTURE_DELAY_MS else 500L
    scheduleCapture(captureDelay)
  }

  private fun inspectDeliveryScreenPeriodically() {
    if (activeService !== this) return
    refreshSmartReprintOverlay()
    try {
      val root = deliveryWindowRoot()
      if (root != null) {
        try {
          val platform = platformForRoot(root)
          if (platform != null && LocalStore(applicationContext).deliveryPlatformEnabled(platform) &&
            (isAutoOpenDeliveryDetailsEnabled() || (platform == "uber" && isAutoAcceptEnabled()))) {
            val lines = mutableListOf<ScreenLine>()
            collect(root, lines, 0)
            val text = lines.joinToString(" ") { it.text }
            val historical = HISTORICAL_LIST_PATTERN.containsMatchIn(text)
            val preparing = PREPARING_LIST_PATTERN.containsMatchIn(text)
            if (!historical && (preparing || pendingAutoReturnPlatformOrderId.isNotBlank())) {
              scheduleCapture(if (platform == "uber") UBER_DETAIL_TRIGGER_DELAY_MS else AUTO_OPEN_DETAIL_VERIFY_DELAY_MS)
            }
          }
        } finally {
          runCatching { root.recycle() }
        }
      }
    } catch (error: Exception) {
      Log.w(TAG, "Periodic delivery order inspection failed safely", error)
    } finally {
      if (activeService === this) handler.postDelayed(periodicDeliveryInspectionRunnable, periodicScanInterval())
    }
  }

  private fun scheduleCapture(minimumDelayMs: Long) {
    if (!capturePending.compareAndSet(false, true)) return
    val now = android.os.SystemClock.elapsedRealtime()
    val manualWait = (manualOperationPauseUntil - now).coerceAtLeast(0L)
    val transitionWait = (captureNotBeforeAt - now).coerceAtLeast(0L)
    handler.postDelayed(captureRunnable, maxOf(minimumDelayMs, manualWait, transitionWait))
  }

  private fun isAutoAcceptEnabled(): Boolean = runCatching {
    LocalStore(applicationContext).engineerConfig().optBoolean("autoAcceptOrders", true)
  }.getOrDefault(false)

  private fun isAutoOpenDeliveryDetailsEnabled(): Boolean = runCatching {
    LocalStore(applicationContext).engineerConfig().optBoolean("autoOpenDeliveryOrderDetails", true)
  }.getOrDefault(false)

  private fun periodicScanInterval(): Long =
    if (lastDeliveryScreenPackage == "com.ubercab.eats.merchant") UBER_PERIODIC_SCAN_INTERVAL_MS else PERIODIC_DELIVERY_SCAN_INTERVAL_MS

  private fun hasUberAutoAcceptMarker(lines: List<ScreenLine>): Boolean {
    val topLeftBand = (resources.displayMetrics.density * UBER_AUTO_ACCEPT_MARKER_BAND_DP).toInt()
    val leftHalf = (screenWidthPx() * UBER_AUTO_ACCEPT_MARKER_LEFT_RATIO).toInt()
    return lines.any { line ->
      line.top in 0..topLeftBand && line.left in 0..leftHalf && UBER_AUTO_ACCEPT_MARKER_PATTERN.containsMatchIn(line.text)
    }
  }

  private fun hasUberBottomAction(lines: List<ScreenLine>, pattern: Regex): Boolean = lines.any { line ->
    line.top >= (screenHeightPx() * UBER_BOTTOM_ACTION_TOP_RATIO).toInt() && pattern.containsMatchIn(line.text.trim())
  }

  private fun isUberAutomaticCaptureFlow(lines: List<ScreenLine>): Boolean =
    activeAutoOpenKey.substringBefore('|') == "uber" || hasUberAutoAcceptMarker(lines)

  private fun isUberManualAcceptedDetail(lines: List<ScreenLine>): Boolean =
    !isUberAutomaticCaptureFlow(lines) && hasUberBottomAction(lines, UBER_READY_BUTTON_PATTERN) &&
      !hasUberBottomAction(lines, UBER_ACCEPT_BUTTON_PATTERN)

  private fun scanSessionTimeout(platform: String): Long =
    if (platform == "uber") UBER_SCAN_SESSION_TIMEOUT_MS else SCAN_SESSION_TIMEOUT_MS

  private fun detailOpenWatchdogTimeout(platform: String): Long =
    if (platform == "uber") UBER_DETAIL_OPEN_WATCHDOG_MS else DETAIL_OPEN_WATCHDOG_MS

  private fun autoOpenRetryInterval(platform: String): Long =
    if (platform == "uber") UBER_AUTO_OPEN_RETRY_INTERVAL_MS else AUTO_OPEN_RETRY_INTERVAL_MS

  private fun detailVerifyPollInterval(platform: String): Long =
    if (platform == "uber") UBER_DETAIL_VERIFY_POLL_MS else DETAIL_VERIFY_POLL_MS

  private fun clickOpenVerifyTimeout(platform: String): Long =
    if (platform == "uber") UBER_CLICK_OPEN_VERIFY_TIMEOUT_MS else CLICK_OPEN_VERIFY_TIMEOUT_MS

  private fun autoPrintPollInterval(platform: String): Long =
    if (platform == "uber") UBER_AUTO_PRINT_POLL_INTERVAL_MS else AUTO_PRINT_POLL_INTERVAL_MS

  private fun autoPrintStatusTimeout(platform: String): Long =
    if (platform == "uber") UBER_AUTO_PRINT_STATUS_TIMEOUT_MS else AUTO_PRINT_STATUS_TIMEOUT_MS

  private fun autoReturnAfterPrintDelay(platform: String): Long =
    if (platform == "uber") UBER_AUTO_RETURN_AFTER_PRINT_DELAY_MS else AUTO_RETURN_AFTER_PRINT_DELAY_MS

  private fun automaticCaptureReturnDelay(platform: String): Long =
    if (platform == "uber") UBER_AUTO_CAPTURE_RETURN_DELAY_MS else autoReturnAfterPrintDelay(platform)

  private fun autoReturnRetryDelay(platform: String): Long =
    if (platform == "uber") UBER_AUTO_RETURN_RETRY_DELAY_MS else AUTO_RETURN_RETRY_DELAY_MS

  private fun autoReturnListSettle(platform: String): Long =
    if (platform == "uber") UBER_LIST_RETURN_SETTLE_MS else AUTO_RETURN_LIST_SETTLE_MS

  private fun listIdlePollInterval(platform: String): Long =
    if (platform == "uber") UBER_LIST_IDLE_POLL_INTERVAL_MS else LIST_IDLE_POLL_DELAY_MS

  private fun listScrollRenderDelay(platform: String): Long =
    if (platform == "uber") UBER_LIST_SCROLL_RENDER_DELAY_MS else LIST_SCROLL_RENDER_DELAY_MS

  private fun printedOrderKey(platform: String, orderId: String): String =
    "${platform.lowercase(Locale.ROOT)}|${normalizeOrderCode(orderId)}"

  private fun isAutoAcceptPreparingList(platform: String, root: AccessibilityNodeInfo, lines: List<ScreenLine>, visibleText: String): Boolean {
    if (platform !in setOf("uber", "foodpanda") || !LocalStore(applicationContext).deliveryPlatformEnabled(platform)) return false
    if (HISTORICAL_LIST_PATTERN.containsMatchIn(visibleText) || !PREPARING_LIST_PATTERN.containsMatchIn(visibleText)) return false
    val ids = findPreparingOrderIds(platform, lines)
    val strictCards = findPreparingCards(root, platform)
    if ((ids.isEmpty() || ids.none { findOrderCardBounds(root, it) != null }) && strictCards.isEmpty()) return false
    val hasDetailRows = lines.any { ORDER_ITEM_PREFIX_PATTERN.matches(it.text.trim()) || ORDER_ITEM_SUFFIX_PATTERN.matches(it.text.trim()) }
    return !hasDetailRows || ids.size > 1 || strictCards.isNotEmpty()
  }

  override fun onInterrupt() {
    removeSmartReprintOverlay()
    handler.removeCallbacks(captureRunnable)
    handler.removeCallbacks(skippedUberReturnRunnable)
    handler.removeCallbacks(notificationTestTimeout)
    handler.removeCallbacks(autoReturnPollRunnable)
    handler.removeCallbacks(safeAutoReturnRunnable)
    handler.removeCallbacks(periodicDeliveryInspectionRunnable)
    handler.removeCallbacks(detailVerifyRunnable)
    handler.removeCallbacks(detailWatchdogRunnable)
    readinessAlerts.values.forEach { handler.removeCallbacks(it) }
    readinessAlerts.clear()
    capturePending.set(false)
    manualCaptureQueued.set(false)
    notificationTestQueued.set(false)
    manualCaptureActive = false
    resetScan()
    resetPreparingListState()
  }

  override fun onDestroy() {
    removeSmartReprintOverlay()
    handler.removeCallbacks(captureRunnable)
    handler.removeCallbacks(skippedUberReturnRunnable)
    handler.removeCallbacks(notificationTestTimeout)
    handler.removeCallbacks(autoReturnPollRunnable)
    handler.removeCallbacks(safeAutoReturnRunnable)
    handler.removeCallbacks(periodicDeliveryInspectionRunnable)
    handler.removeCallbacks(detailVerifyRunnable)
    handler.removeCallbacks(detailWatchdogRunnable)
    readinessAlerts.values.forEach { handler.removeCallbacks(it) }
    readinessAlerts.clear()
    capturePending.set(false)
    manualCaptureQueued.set(false)
    notificationTestQueued.set(false)
    manualCaptureActive = false
    resetScan()
    resetPreparingListState()
    if (activeService === this) activeService = null
    super.onDestroy()
  }

  private fun showSmartReprintOverlay() {
    if (smartReprintOverlay != null) return
    runCatching {
      val density = resources.displayMetrics.density
      val screenWidth = resources.displayMetrics.widthPixels
      val screenHeight = resources.displayMetrics.heightPixels
      val margin = (8 * density).toInt()
      val buttonWidth = (96 * density).toInt()
      val buttonHeight = (36 * density).toInt()
      val prefs = getSharedPreferences("delivery_order_overlay", Context.MODE_PRIVATE)
      val windowManager = getSystemService(WindowManager::class.java)
      fun actionButton(label: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = label
        contentDescription = label
        isAllCaps = false
        textSize = 12f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        minWidth = 0
        minHeight = 0
        setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
        background = GradientDrawable().apply {
          shape = GradientDrawable.RECTANGLE
          cornerRadius = 20 * density
          setColor(color)
        }
      }
      val buttons = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(actionButton("重掃此單", Color.rgb(28, 105, 80), ::performScanPrintAction),
          LinearLayout.LayoutParams(buttonWidth, buttonHeight).apply { bottomMargin = (4 * density).toInt() })
        addView(actionButton("補印上單", Color.rgb(66, 83, 111), ::performLatestOrderReprint),
          LinearLayout.LayoutParams(buttonWidth, buttonHeight))
      }
      val params = WindowManager.LayoutParams(
        buttonWidth,
        buttonHeight * 2 + (4 * density).toInt(),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
      ).apply {
        gravity = Gravity.TOP or Gravity.RIGHT
        x = prefs.getInt("x", margin).coerceIn(margin, (screenWidth - buttonWidth - margin).coerceAtLeast(margin))
        y = prefs.getInt("y", (screenHeight * 0.52f - 40 * density).toInt())
          .coerceIn(margin, (screenHeight - buttonHeight * 2 - (8 * density).toInt()).coerceAtLeast(margin))
      }
      fun bindDrag(button: Button, action: () -> Unit) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        button.setOnTouchListener { _, event ->
          when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
              downX = event.rawX
              downY = event.rawY
              startX = params.x
              startY = params.y
              dragging = false
              true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
              val dx = event.rawX - downX
              val dy = event.rawY - downY
              if (!dragging && kotlin.math.hypot(dx.toDouble(), dy.toDouble()) > 10.0) dragging = true
              if (dragging) {
                val width = buttons.width.takeIf { it > 0 } ?: buttonWidth
                val height = buttons.height.takeIf { it > 0 } ?: buttonHeight * 2
                params.x = (startX - dx.toInt()).coerceIn(margin, (screenWidth - width - margin).coerceAtLeast(margin))
                params.y = (startY + dy.toInt()).coerceIn(margin, (screenHeight - height - margin).coerceAtLeast(margin))
                runCatching { windowManager.updateViewLayout(buttons, params) }
              }
              true
            }
            android.view.MotionEvent.ACTION_UP -> {
              if (!dragging) handler.post { action() } else {
                prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
              }
              dragging = false
              true
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
              if (dragging) prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
              dragging = false
              true
            }
            else -> true
          }
        }
      }
      buttons.getChildAt(0).let { if (it is Button) bindDrag(it, ::performScanPrintAction) }
      buttons.getChildAt(1).let { if (it is Button) bindDrag(it, ::performLatestOrderReprint) }
      windowManager.addView(buttons, params)
      smartReprintOverlay = buttons
    }.onFailure { Log.w(TAG, "Could not show the accessibility delivery buttons", it) }
  }

  private fun removeSmartReprintOverlay() {
    val button = smartReprintOverlay ?: return
    smartReprintOverlay = null
    runCatching { getSystemService(WindowManager::class.java).removeView(button) }
      .onFailure { Log.w(TAG, "Could not remove the accessibility reprint button", it) }
  }

  private fun refreshSmartReprintOverlay() {
    val root = runCatching { rootInActiveWindow }.getOrNull()
    val foregroundPackage = try { root?.packageName?.toString().orEmpty() } finally { root?.let { runCatching { it.recycle() } } }
    if (isFloatingDeliveryPackage(foregroundPackage)) showSmartReprintOverlay() else removeSmartReprintOverlay()
  }

  private fun activeUberWindowRoot(): AccessibilityNodeInfo? {
    val visibleWindows = runCatching { windows }.getOrDefault(emptyList())
    for (window in visibleWindows) {
      val active = runCatching { window.isActive }.getOrDefault(false)
      val root = runCatching { window.root }.getOrNull()
      runCatching { window.recycle() }
      if (!active || root == null) {
        root?.let { runCatching { it.recycle() } }
        continue
      }
      if (root.packageName?.toString() == "com.ubercab.eats.merchant") return root
      runCatching { root.recycle() }
    }
    return null
  }

 private fun activeMerchantWindowRoot(): AccessibilityNodeInfo? {
    return deliveryWindowRoot()
  }

  private fun performScanPrintAction() {
    val root = activeMerchantWindowRoot()
    if (root == null) {
      Toast.makeText(applicationContext, "請先切換至 Uber Eats 或 foodpanda 商家訂單畫面。", Toast.LENGTH_LONG).show()
      return
    }
    try {
      val platform = platformForRoot(root)
      if (platform == null) {
        Toast.makeText(applicationContext, "目前前景不是支援的外送商家 App。", Toast.LENGTH_LONG).show()
        return
      }
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      lines.sortWith(compareBy<ScreenLine> { it.top }.thenBy { it.left })
      if (platform == "uber") lines.removeAll { isUberCaptureNoise(it.text) }
      val visibleText = lines.joinToString("\n") { it.text }
 val cards = findPreparingCards(root, platform)
      val possibleOrderId = findOrderId(platform, lines)
      val isOrderDetail = possibleOrderId != null && (hasAnyDetailCaptureTrigger(lines) || hasReadableOrderItem(lines))
      val isRescannableList = (PREPARING_LIST_PATTERN.containsMatchIn(visibleText) || NEW_ORDER_TAB_PATTERN.containsMatchIn(visibleText)) &&
        !HISTORICAL_LIST_PATTERN.containsMatchIn(visibleText) && !isOrderDetail
      if (isRescannableList) {
        val targetCard = cards.firstOrNull()
        if (targetCard == null) {
          Toast.makeText(applicationContext, "目前準備中列表沒有可見訂單卡片。", Toast.LENGTH_SHORT).show()
          return
        }
        val key = stableCardKey(targetCard)
        loadCompletedDetailOrderIds()
        completedDetailOrderIds.remove(key)
        persistCompletedDetailOrderIds()
        autoBackedOrderIds.remove(key)
        if (lastProcessedPlatform == platform && lastProcessedOrderCode == normalizeOrderCode(targetCard.orderId)) {
          lastProcessedOrderCode = ""
          lastProcessedPlatform = ""
          lastProcessedAt = 0L
        }
        printedOrderIds.remove(key)
        skippedOrderIds.remove(key)
        autoOpenAttempts.remove(key)
        autoOpenLastAttemptAt.remove(key)
        recentAutomaticClicks.remove(key)
        readinessSince.remove(key)
        readinessAlerts.remove(key)?.let { handler.removeCallbacks(it) }
        captureNotBeforeAt = 0L
        listStableAfterAt = 0L
        manualOperationPauseUntil = 0L
        resetScan()
        resetPreparingListState()
        manualRescanTargetKey = key
        scanPrintMode = true
        capturePending.set(true)
        handler.removeCallbacks(captureRunnable)
        handler.post(captureRunnable)
        val platformName = if (platform == "uber") "Uber Eats" else "foodpanda"
        Toast.makeText(applicationContext, "開始強制重掃 $platformName 目前準備中列表。", Toast.LENGTH_SHORT).show()
        return
      }
      if (platform == "uber" && hasUberBottomAction(lines, UBER_ACCEPT_BUTTON_PATTERN)) {
        Toast.makeText(applicationContext, "訂單尚未接受，為避免誤印，未執行列印。", Toast.LENGTH_LONG).show()
        return
      }
      if (!isOrderDetail) {
        Toast.makeText(applicationContext, "請先開啟 Uber Eats 或 foodpanda 的訂單列表或明細。", Toast.LENGTH_LONG).show()
        return
      }
      val orderId = possibleOrderId ?: return
      val orderKey = printedOrderKey(platform, orderId)
      loadCompletedDetailOrderIds()
      completedDetailOrderIds.remove(orderKey)
      persistCompletedDetailOrderIds()
      autoBackedOrderIds.remove(orderKey)
      manualRescanTargetKey = orderKey
      printedOrderIds.remove(orderKey)
      skippedOrderIds.remove(orderKey)
      autoOpenAttempts.remove(orderKey)
      autoOpenLastAttemptAt.remove(orderKey)
      recentAutomaticClicks.remove(orderKey)
      resetPreparingListState()
      resetScan()
      scanPrintMode = false
      manualCaptureActive = true
      manualCaptureKeepDetail = false
      activeScanOrderId = orderId
      activeScanPlatform = platform
      scanStartedAt = android.os.SystemClock.uptimeMillis()
      capturePending.set(true)
      handler.removeCallbacks(captureRunnable)
      handler.post(captureRunnable)
      Toast.makeText(applicationContext, "正在強制讀取目前 ${if (platform == "uber") "Uber Eats" else "foodpanda"} 明細並送印…", Toast.LENGTH_SHORT).show()
    } catch (error: Exception) {
      Log.w(TAG, "Scan-and-print action failed safely", error)
      manualCaptureActive = false
      manualCaptureKeepDetail = false
      Toast.makeText(applicationContext, "目前畫面擷取失敗，請確認 Uber 訂單明細。", Toast.LENGTH_LONG).show()
    } finally {
      runCatching { root.recycle() }
    }
  }

  private fun performLatestOrderReprint() {
    val store = LocalStore(applicationContext)
    val claimed = store.claimLatestPrintedDeliverySnapshot()
    if (claimed == null) {
      Toast.makeText(applicationContext, "找不到可補印的最後一筆已列印外送訂單。", Toast.LENGTH_LONG).show()
      return
    }
    val claimId = claimed.optString("reprintClaimId")
    val orderId = claimed.optString("orderId")
    val order = store.order(orderId) ?: JSONObject(claimed.toString())
    order.put("id", "")
      .put("orderId", "")
      .put("source", claimed.optString("platform"))
      .put("platformOrderId", claimed.optString("platformOrderId"))
      .put("serviceMode", "delivery")
      .put("items", JSONArray(claimed.optJSONArray("items")?.toString() ?: "[]"))
      .put("total", claimed.optDouble("total", order.optDouble("total", 0.0)))
      .put("amountAvailable", claimed.optBoolean("amountAvailable", order.optBoolean("amountAvailable", true)))
      .put("note", claimed.optString("note", order.optString("note")))
      .put("cutleryRequired", claimed.optBoolean("cutleryRequired", order.optBoolean("cutleryRequired", false)))
      .put("createdAt", claimed.optString("lastPrintedAt", claimed.optString("capturedAt", order.optString("createdAt"))))
      .put("reprintFlag", true)
      .put("historicalReprint", true)
    val queued = dispatchNativeDeliveryPrint(order, 1) { success, message ->
      if (success) {
        store.recordPrintedDeliveryOrder(order)
        markPrintedOrder(claimed.optString("platform"), claimed.optString("platformOrderId"))
      }
      store.releaseLatestPrintedDeliverySnapshotClaim(claimId)
      handler.post {
        Toast.makeText(applicationContext, if (success) "補印上單：資料已寫入印表機傳輸通道。" else "補印上單失敗：$message", Toast.LENGTH_LONG).show()
      }
    }
    if (!queued) {
      store.releaseLatestPrintedDeliverySnapshotClaim(claimId)
      Toast.makeText(applicationContext, "補印上單未能啟動原生列印佇列，請檢查印表機設定。", Toast.LENGTH_LONG).show()
    }
  }

  private fun dispatchNativeDeliveryPrint(order: JSONObject, receiptCopies: Int?, completion: (Boolean, String) -> Unit): Boolean {
    val store = LocalStore(applicationContext)
    val config = store.engineerConfig()
    val printerSettings = config.optJSONObject("printer") ?: JSONObject()
    val storeName = store.settings().optString("storeName", "橘點門市")
    return NativeDeliveryPrintDispatcher.print(applicationContext, order, printerSettings, storeName, receiptCopies, completion)
  }

  private fun captureCurrentOrder() {
    if (!capturePending.compareAndSet(true, false)) return
    if (manualCaptureQueued.compareAndSet(true, false)) manualCaptureActive = true
    val manual = manualCaptureActive
    val root = deliveryWindowRoot()
    if (root == null) {
      if (manual) finishManualCapture("請先開啟外送平台的訂單明細，再按補打印。")
      resetScan()
      return
    }
    try {
      val platform = platformForRoot(root)
      if (platform == null) {
        if (manual) finishManualCapture("請回到 Uber Eats 或 foodpanda 訂單明細畫面後再補印。")
        resetScan(); return
      }
      if (!manual && !scanPrintMode && !LocalStore(applicationContext).deliveryPlatformEnabled(platform)) { resetScan(); return }
      if (activeScanOrderId.isNotBlank() && android.os.SystemClock.uptimeMillis() - scanLastTouchedAt > scanSessionTimeout(platform)) {
        val keepManualCapture = manualCaptureActive
        resetScan()
        manualCaptureActive = keepManualCapture
      }
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      lines.sortWith(compareBy<ScreenLine> { it.top }.thenBy { it.left })
      if (platform == "uber") lines.removeAll { isUberCaptureNoise(it.text) }
      if (lines.isEmpty()) {
        if (manual) finishManualCapture("目前畫面沒有可讀取的訂單內容，請打開訂單明細後重試。")
        resetScan(); return
      }
      val visibleText = lines.joinToString("\n") { it.text }
      if (platform == "uber" && isAwaitingUberManualAcceptance(lines, visibleText)) {
        if (manual) finishManualCapture("Uber 訂單尚待店員按下接受，尚未擷取；改由歷史訂單補印。")
        resetScan()
        return
      }
      val automaticUberFlow = platform == "uber" && isUberAutomaticCaptureFlow(lines)
      val manualAcceptedUberDetail = platform == "uber" && isUberManualAcceptedDetail(lines)
      if (!manual && !scanPrintMode && platform == "uber" && !automaticUberFlow && !manualAcceptedUberDetail) {
        resetScan()
        return
      }
      if (!manual && automaticUberFlow && hasUberBottomAction(lines, UBER_ACCEPT_BUTTON_PATTERN)) {
        resetScan()
        return
      }
      val screenSignature = pageSignature(lines)
      val screenNow = android.os.SystemClock.uptimeMillis()
      if (screenSignature != observedScreenSignature) {
        observedScreenSignature = screenSignature
        val recentContentEvent = lastDeliveryContentEventUptime.takeIf { screenNow - it in 0L..10_000L }
        observedScreenSinceAt = recentContentEvent ?: screenNow
      }
      val observedOrderIdForDwell = findOrderId(platform, lines)
      val hasDetailTrigger = hasAnyDetailCaptureTrigger(lines)
      val visiblePreparingCards = if (platform == "uber" || scanPrintMode) findPreparingCards(root, platform).isNotEmpty() else false
      val isUberOrderDetail = platform == "uber" && observedOrderIdForDwell != null && hasDetailTrigger &&
        !(PREPARING_LIST_PATTERN.containsMatchIn(visibleText) && visiblePreparingCards)
      if (isUberOrderDetail) {
        isScanningSingleOrder = true
        if (activeAutoOpenKey.startsWith("uber|")) openedByAutoClick = true
        else if (manualAcceptedUberDetail) openedByAutoClick = false
      }
      val requiredScreenDwell = when {
        activeAutoOpenVerified -> 0L
        isUberOrderDetail || manual || activeAutoOpenKey.isNotBlank() -> UBER_DETAIL_TRIGGER_DELAY_MS
        platform == "uber" && isAutoAcceptEnabled() -> MIN_SCREEN_DWELL_MS
        else -> 0L
      }
      val stableSince = maxOf(observedScreenSinceAt, lastDeliveryContentEventUptime.takeIf { screenNow - it in 0L..10_000L } ?: 0L)
      val screenDwellRemaining = requiredScreenDwell - (screenNow - stableSince)
      if (screenDwellRemaining > 0L) {
        capturePending.set(true)
        handler.postDelayed(captureRunnable, screenDwellRemaining)
        return
      }
      if (!manual && activeAutoOpenVerified && !hasDetailTrigger) {
        capturePending.set(true)
        handler.postDelayed(captureRunnable, detailVerifyPollInterval(platform))
        return
      }
      if (activeAutoOpenKey.isNotBlank() && !activeAutoOpenVerified) {
        resetScan()
        return
      }
      if (!manual || scanPrintMode) {
        val historicalTab = HISTORICAL_LIST_PATTERN.containsMatchIn(visibleText)
        val preparingTab = PREPARING_LIST_PATTERN.containsMatchIn(visibleText)
        val preparingIds = findPreparingOrderIds(platform, lines)
        val readyTabVisible = platform == "uber" && READY_TAB_PATTERN.containsMatchIn(visibleText)
        val readyTabActive = platform == "uber" && (isReadyTabSelected(root) || (readyTabVisible && preparingIds.isEmpty()))
        if (readyTabActive || historicalTab) { resetScan(); return }
        val manualPreparingList = scanPrintMode && visiblePreparingCards &&
          !hasAnyDetailCaptureTrigger(lines) && !hasReadableOrderItem(lines)
        if (preparingTab && !historicalTab && (manualPreparingList || isAutoAcceptPreparingList(platform, root, lines, visibleText))) {
          if (manualPreparingList || platform == "uber" || isAutoOpenDeliveryDetailsEnabled()) handlePreparingOrderList(root, platform, lines)
          else resetScan()
          return
        }
      }
      if (isNonOrderScreen(visibleText)) {
        if (manual) finishManualCapture("抓到文字：${rawTextSnippet(lines)}")
        resetScan(); return
      }
      val observedOrderId = findOrderId(platform, lines)
      val orderId = observedOrderId ?: activeScanOrderId.ifBlank {
        activeListOrderId.takeIf { activeAutoOpenKey.substringBefore('|') == platform && it.isNotBlank() }.orEmpty()
      }
      if (orderId.isBlank()) {
        if (manual) finishManualCapture("未讀取到有效外送訂單編號，為避免錯單，未送出列印。")
        resetScan()
        return
      }
      if (activeScanOrderId != orderId || activeScanPlatform != platform) {
        val keepManualCapture = manualCaptureActive
        resetScan()
        manualCaptureActive = keepManualCapture
        activeScanOrderId = orderId
        activeScanPlatform = platform
        scanStartedAt = android.os.SystemClock.uptimeMillis()
      }
      if (platform != "uber") {
        val expectedCountKey = orderId.uppercase(Locale.ROOT)
        if (expectedCountKey !in expectedItemCounts) {
          findExpectedItemCount(lines, orderId)?.let { expectedItemCounts[expectedCountKey] = it }
        }
      }
      scanLastTouchedAt = android.os.SystemClock.uptimeMillis()

      val signature = pageSignature(lines)
      if (platform == "uber") {
        if (signature == lastPageSignature) scanNoProgressCount++ else {
          scanNoProgressCount = 0
          mergeVisiblePage(lines)
          scanPageCount++
        }
        lastPageSignature = signature
      } else {
        if (signature == lastPageSignature) scanNoProgressCount++ else scanNoProgressCount = 0
        lastPageSignature = signature
        mergeVisiblePage(lines)
        scanPageCount++
      }

      val detailStartedAt = if (activeAutoOpenKey.substringBefore('|') == platform && activeAutoOpenStartedAt > 0L)
        activeAutoOpenStartedAt else scanStartedAt
      val detailTimeoutMs = detailContentTimeout(platform)
      if (detailStartedAt > 0L && android.os.SystemClock.uptimeMillis() - detailStartedAt >= detailTimeoutMs) {
        if (platform == "uber") {
          val timedOutCandidate = parse(platform, scanLines, allowEstimatedTotal = true)
          if (timedOutCandidate != null && timedOutCandidate.items.length() > 0 &&
            totalItemUnits(timedOutCandidate.items) > 0 && !hasUberBottomAction(scanLines, UBER_ACCEPT_BUTTON_PATTERN)) {
            timedOutCandidate.json.put("detailCaptureTimedOut", true)
            Log.w(TAG, "Uber order $orderId reached the ${detailTimeoutMs}ms read limit; dispatching readable product rows captured so far")
            persistCompleteOrder(platform, timedOutCandidate, scanLines, manual || scanPrintMode)
          } else {
            Log.w(TAG, "Uber order $orderId reached the ${detailTimeoutMs}ms read limit without readable product rows; cooling down this card")
            skipUberOrderAndReturn(root, orderId)
          }
          resetScan()
          return
        }
        val candidate = parse(platform, scanLines, allowEstimatedTotal = true)
        if (candidate != null) {
          candidate.json.put("detailCaptureTimedOut", true)
          Log.w(TAG, "Order $orderId reached the ${detailTimeoutMs / 1000}-second detail limit; printing the product rows parsed so far")
          persistCompleteOrder(platform, candidate, scanLines, manual || scanPrintMode)
        } else {
          Log.w(TAG, "Order $orderId reached the ${detailTimeoutMs / 1000}-second detail limit without readable product rows; refusing to fabricate a print")
          if (manual) finishManualCapture("明細等待逾時，尚無可辨識商品，未產生假單。")
          if (platform != "uber" || automaticUberFlow) {
            automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
            if (!closeOrderDetailWithX(root)) performGlobalAction(GLOBAL_ACTION_BACK)
            if (activeAutoOpenKey.isNotBlank()) releaseAutoOpenAttempt(UBER_LIST_RETURN_SETTLE_MS)
          }
        }
        resetScan()
        return
      }

      val candidate = parse(platform, scanLines)
      val expectedCount = if (platform == "uber") 0 else expectedItemCounts[orderId.uppercase(Locale.ROOT)] ?: 0
      val capturedCount = candidate?.let { totalItemUnits(it.items) } ?: 0
      if (platform == "uber" && candidate != null && candidate.orderId.isNotBlank() &&
        candidate.items.length() > 0 && capturedCount > 0 && candidate.amountAvailable &&
        hasGrandTotal(scanLines) && !hasUberBottomAction(scanLines, UBER_ACCEPT_BUTTON_PATTERN)) {
        Log.i(TAG, "Uber order ${orderId.takeLast(5)} has readable product rows and a grand total; immediately dispatching the merged active-window snapshot")
        persistCompleteOrder(platform, candidate, scanLines, manual || scanPrintMode)
        resetScan()
        return
      }

      if (hasGrandTotal(scanLines)) {
        if (candidate != null) {
          if (platform == "uber") {
            Log.i(TAG, "Uber order ${orderId.takeLast(5)} snapshot has ${capturedCount} product units; awaiting valid total or product rows")
          } else if (expectedCount > 0) {
            Log.i(TAG, "Order ${orderId.takeLast(5)} contains $capturedCount/$expectedCount expected items; scrolling for remaining rows")
          } else {
            Log.i(TAG, "Order ${orderId.takeLast(5)} has no readable expected item count; continuing to the scroll limit before any print")
          }
        }
        Log.w(TAG, "Order ${orderId.takeLast(4)} shows a summary but has no readable product rows yet; checking for more rows")
      }

      if (scanPageCount >= MAX_SCROLL_PAGES) {
        Toast.makeText(applicationContext, "單號 ${orderId.takeLast(5)}：已達掃描安全上限，無法確認明細完整，暫不列印。", Toast.LENGTH_LONG).show()
        Log.w(TAG, "Order $orderId exceeded the scroll safety limit before the end of details could be confirmed")
        resetScan()
        return
      }
      if (scanNoProgressCount >= MAX_NO_PROGRESS_PAGES) {
        finishAtScrollLimit(platform, orderId, allowEstimatedTotal = false)
        return
      }
      if (platform == "uber") {
        if (performUberDetailSwipeUp(root)) {
          capturePending.set(true)
          handler.postDelayed(captureRunnable, UBER_DETAIL_SCROLL_DELAY_MS)
        } else {
          finishAtScrollLimit(platform, orderId, allowEstimatedTotal = true)
        }
      } else {
        verticalScrollTargetFound = false
        if (performVerticalScrollForward(root)) {
          capturePending.set(true)
          handler.postDelayed(captureRunnable, SCROLL_RENDER_DELAY_MS)
        } else {
          finishAtScrollLimit(platform, orderId, allowEstimatedTotal = verticalScrollTargetFound)
        }
      }
    } catch (error: Exception) {
      Log.w(TAG, "Delivery order capture rejected safely", error)
      if (manual) finishManualCapture("補印擷取失敗，請確認目前畫面為完整訂單明細。")
      resetScan()
    } finally {
      runCatching { root.recycle() }
    }
  }

  private fun finishAtScrollLimit(platform: String, orderId: String, allowEstimatedTotal: Boolean) {
    val candidate = parse(platform, scanLines, allowEstimatedTotal)
    if (candidate != null) {
      val capturedCount = totalItemUnits(candidate.items)
      val stableBottomWithTotal = scanNoProgressCount >= MAX_NO_PROGRESS_PAGES && hasGrandTotal(scanLines)
      val expectedCount = if (platform == "uber") 0 else expectedItemCounts[orderId.uppercase(Locale.ROOT)] ?: 0
      if (platform == "uber" &&
        (capturedCount <= 0 || hasUberBottomAction(scanLines, UBER_ACCEPT_BUTTON_PATTERN))) {
        Log.w(TAG, "Uber order $orderId did not expose readable product rows or still shows an Accept action at the scan boundary")
      } else if (expectedCount > 0 && capturedCount < expectedCount && !stableBottomWithTotal) {
        if (expectedCountWarningOrderId != orderId) {
          expectedCountWarningOrderId = orderId
          Toast.makeText(applicationContext, "單號 ${orderId.takeLast(5)}：畫面顯示 $expectedCount 件商品，目前讀到 $capturedCount 件，資料未完整，暫不列印。", Toast.LENGTH_LONG).show()
        }
        Log.w(TAG, "Order $orderId could not reach its expected item count ($capturedCount/$expectedCount); refusing to print an incomplete order")
      } else {
        persistCompleteOrder(platform, candidate, scanLines, manualCaptureActive || scanPrintMode)
      }
    } else {
      val rawSnippet = rawTextSnippet(scanLines)
      if (manualCaptureActive) finishManualCapture("抓到文字：$rawSnippet")
      else showNoProductsToast(scanLines)
      Log.w(TAG, "Order ${orderId.takeLast(4)} reached the end of its scrollable list without readable product rows")
    }
    resetScan()
  }

  private fun totalItemUnits(items: JSONArray): Int = (0 until items.length()).sumOf { index ->
    items.optJSONObject(index)?.optInt("quantity", 0)?.coerceAtLeast(0) ?: 0
  }

  private fun markPrintedOrder(platform: String, orderId: String) {
    val key = printedOrderKey(platform, orderId)
    printedOrderIds.add(key)
    readinessAlerts.remove(key)?.let { handler.removeCallbacks(it) }
    readinessSince.remove(key)
  }

  private fun unmarkPrintedOrder(platform: String, orderId: String) {
    printedOrderIds.remove(printedOrderKey(platform, orderId))
  }

  private fun completedDetailKey(platform: String, orderId: String): String = printedOrderKey(platform, orderId)

  private fun loadCompletedDetailOrderIds() {
    if (completedDetailOrderIdsLoaded) return
    completedDetailOrderIdsLoaded = true
    val now = System.currentTimeMillis()
    val saved = runCatching {
      JSONObject(applicationContext.getSharedPreferences(DELIVERY_COMPLETED_DETAILS_PREFS, Context.MODE_PRIVATE)
        .getString(DELIVERY_COMPLETED_DETAILS_KEY, "{}") ?: "{}")
    }.getOrDefault(JSONObject())
    val keys = saved.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val timestamp = saved.optLong(key, 0L)
      val separator = key.indexOf('|')
      val normalizedKey = if (separator > 0) {
        "${key.substring(0, separator).lowercase(Locale.ROOT)}|${normalizeOrderCode(key.substring(separator + 1))}"
      } else key
      if (timestamp in (now - COMPLETED_DETAIL_RETENTION_MS)..now) completedDetailOrderIds[normalizedKey] = timestamp
    }
    persistCompletedDetailOrderIds()
  }

  private fun persistCompletedDetailOrderIds() {
    val saved = JSONObject()
    completedDetailOrderIds.forEach { (key, timestamp) -> saved.put(key, timestamp) }
    val committed = applicationContext.getSharedPreferences(DELIVERY_COMPLETED_DETAILS_PREFS, Context.MODE_PRIVATE).edit()
      .putString(DELIVERY_COMPLETED_DETAILS_KEY, saved.toString()).commit()
    if (!committed) Log.e(TAG, "Could not synchronously persist completed delivery-order blacklist")
  }

  private fun pruneCompletedDetailOrderIds() {
    loadCompletedDetailOrderIds()
    val now = System.currentTimeMillis()
    val previousSize = completedDetailOrderIds.size
    completedDetailOrderIds.entries.removeAll { (_, timestamp) -> timestamp < now - COMPLETED_DETAIL_RETENTION_MS || timestamp > now }
    if (completedDetailOrderIds.size != previousSize) persistCompletedDetailOrderIds()
  }

  private fun isCompletedDetailOrder(platform: String, orderId: String): Boolean {
    pruneCompletedDetailOrderIds()
    return completedDetailOrderIds.containsKey(completedDetailKey(platform, orderId))
  }

  private fun markCompletedDetailOrder(platform: String, orderId: String) {
    if (orderId.isBlank()) return
    loadCompletedDetailOrderIds()
    val normalizedCode = normalizeOrderCode(orderId)
    val key = completedDetailKey(platform, normalizedCode)
    completedDetailOrderIds[key] = System.currentTimeMillis()
    lastProcessedOrderCode = normalizedCode
    lastProcessedPlatform = platform.lowercase(Locale.ROOT)
    lastProcessedAt = android.os.SystemClock.elapsedRealtime()
    if (manualRescanTargetKey == key) manualRescanTargetKey = ""
    pruneCompletedDetailOrderIds()
    persistCompletedDetailOrderIds()
  }

  private fun unmarkCompletedDetailOrder(platform: String, orderId: String) {
    if (orderId.isBlank()) return
    loadCompletedDetailOrderIds()
    completedDetailOrderIds.remove(completedDetailKey(platform, normalizeOrderCode(orderId)))
    persistCompletedDetailOrderIds()
  }

  private fun observeDetailListTransition(packageName: String) {
    val root = deliveryWindowRoot() ?: return
    try {
      val platform = platformForRoot(root) ?: return
      val eventPlatform = platformForPackage(packageName)
      if (eventPlatform != null && eventPlatform != platform) return
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      val text = lines.joinToString(" ") { it.text }
      val hasListTabs = NEW_ORDER_TAB_PATTERN.containsMatchIn(text) && PREPARING_TAB_PATTERN.containsMatchIn(text) && READY_TAB_PATTERN.containsMatchIn(text)
      val isDetail = !hasListTabs && SAFE_DETAIL_PAGE_PATTERN.containsMatchIn(text)
      if (isDetail) {
        observedOrderDetail = true
        observedDetailPlatform = platform
        observedDetailOrderCode = findOrderId(platform, lines)?.let(::normalizeOrderCode).orEmpty()
      } else if (observedOrderDetail && platform == observedDetailPlatform &&
        (hasListTabs || PREPARING_LIST_PATTERN.containsMatchIn(text)) && findPreparingCards(root, platform).isNotEmpty()) {
        val now = android.os.SystemClock.elapsedRealtime()
        listStableAfterAt = maxOf(listStableAfterAt, now + LIST_STABILITY_WAIT_MS)
        if (observedDetailOrderCode.isNotBlank()) {
          lastProcessedOrderCode = observedDetailOrderCode
          lastProcessedPlatform = platform
          lastProcessedAt = now
        }
        observedOrderDetail = false
        observedDetailPlatform = ""
        observedDetailOrderCode = ""
      }
    } catch (error: Exception) {
      Log.d(TAG, "Could not observe detail/list transition", error)
    } finally {
      runCatching { root.recycle() }
    }
  }

  private fun isUberOrderSkipped(orderId: String, now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
    val key = printedOrderKey("uber", orderId)
    val until = skippedOrderIds[key] ?: return false
    if (now >= until) {
      skippedOrderIds.remove(key)
      return false
    }
    return true
  }

  private fun skipUberOrderAndReturn(root: AccessibilityNodeInfo, orderId: String) {
    val id = orderId.trim().uppercase(Locale.ROOT)
    if (id.isNotBlank()) skippedOrderIds["uber|$id"] = android.os.SystemClock.elapsedRealtime() + UBER_SKIPPED_COOLDOWN_MS
    readinessAlerts.remove("uber|$id")?.let { handler.removeCallbacks(it) }
    readinessSince.remove("uber|$id")
    if (openedByAutoClick) {
      skippedUberOrderId = id
      handler.removeCallbacks(skippedUberReturnRunnable)
      handler.postDelayed(skippedUberReturnRunnable, UBER_AUTO_RETURN_AFTER_PRINT_DELAY_MS)
    } else {
      isScanningSingleOrder = false
      Log.i(TAG, "Keeping manually opened Uber detail $id on screen after timeout")
    }
  }

  private fun tapUberTopLeftCloseFallback(): Boolean {
    if (android.os.Build.VERSION.SDK_INT < 24) return false
    val width = screenWidthPx()
    val height = screenHeightPx()
    if (width < 2 || height < 2) return false
    val x = width * 0.10f
    val y = height * 0.075f
    if (x >= width * 0.25f || y >= height * 0.20f) return false
    val path = Path().apply { moveTo(x, y) }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, 100L))
      .build()
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
  }

  private fun returnFromSkippedUberOrder() {
    if (skippedUberOrderId.isBlank()) return
    val root = activeUberWindowRoot()
    if (root == null) {
      releaseAutoOpenAttempt(UBER_LIST_IDLE_POLL_INTERVAL_MS)
      skippedUberOrderId = ""
      return
    }
    try {
      automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
      if (!closeOrderDetailWithX(root) && !tapUberTopLeftCloseFallback()) performGlobalAction(GLOBAL_ACTION_BACK)
    } finally {
      runCatching { root.recycle() }
      skippedUberOrderId = ""
      releaseAutoOpenAttempt(UBER_LIST_IDLE_POLL_INTERVAL_MS)
    }
  }

  private fun persistCompleteOrder(platform: String, candidate: Parsed, lines: List<ScreenLine>, forceReprint: Boolean = false) {
    val rawNodes = JSONArray()
    val shouldForceReprint = forceReprint || candidate.historicalReprint
    val historicalReprint = shouldForceReprint || candidate.historicalReprint
    if (historicalReprint) {
      val now = android.os.SystemClock.elapsedRealtime()
      if (!shouldForceReprint && candidate.orderId == lastHistoricalPrintOrderId && now - lastHistoricalPrintAt < HISTORICAL_REPRINT_COOLDOWN_MS) {
        resetScan()
        return
      }
      lastHistoricalPrintOrderId = candidate.orderId
      lastHistoricalPrintAt = now
      candidate.json.put("rawAccessibilityNodes", rawNodes)
        .put("historicalReprint", true).put("reprintFlag", true)
      val submitted = startManualCapturePrintTask(platform, candidate, keepDetailOnCompletion = false)
      if (submitted) {
        Toast.makeText(applicationContext, if (shouldForceReprint) "抓到 ${candidate.items.length()} 項商品，正在列印..." else "偵測到已完成歷史訂單，正在補印...", Toast.LENGTH_LONG).show()
        manualCaptureActive = false
        manualCaptureQueued.set(false)
      } else {
        if (shouldForceReprint) finishManualCapture("已讀取 ${candidate.items.length()} 項商品，但原生列印任務未能啟動。")
        else Log.e(TAG, "Could not start historical delivery reprint task for ${candidate.orderId}")
      }
      return
    }
    val store = LocalStore(applicationContext)
    val autoPrintEnabled = platform != "uber" || store.engineerConfig().optBoolean("autoPrint", true) || scanPrintMode
    val saved = store.recordDeliveryCapture(platform, candidate.orderId, candidate.json, rawNodes, shouldForceReprint)
      ?: run {
        if (shouldForceReprint) finishManualCapture("訂單內容未能通過完整性檢查，未送出補印。")
        return
      }
    if (!shouldForceReprint && !candidate.historicalReprint && autoPrintEnabled) {
      markCompletedDetailOrder(platform, candidate.orderId)
      if (platform == "uber") markPrintedOrder(platform, candidate.orderId)
      if (!startAutomaticCapturePrintTask(platform, saved, candidate)) {
        unmarkCompletedDetailOrder(platform, candidate.orderId)
        if (platform == "uber") unmarkPrintedOrder(platform, candidate.orderId)
        runCatching { store.markDeliverySnapshotPrintFailed(saved.optString("id")) }
          .onFailure { Log.w(TAG, "Could not mark failed delivery print for ${candidate.orderId}", it) }
      }
    }
    val automatic = saved.optBoolean("autoAccept", true)
    var outgoing = saved
      if (automatic && !shouldForceReprint && !candidate.historicalReprint) {
      val invoiceOrder = if (saved.optBoolean("amountAvailable", false) && saved.optDouble("total", 0.0) > 0.0)
        EInvoiceService.issueIfEnabled(applicationContext, saved) else saved
      if (invoiceOrder.has("invoiceStatus")) {
        store.saveInvoiceResult(invoiceOrder)
        outgoing = invoiceOrder
      }
    }
    if (store.operationMode() == "dual") LanPosSync.enqueueIncomingOrder(applicationContext, outgoing)
    if (!shouldForceReprint) OrangePOSServerService.announceDeliveryOrder(applicationContext, platform, saved.optDouble("total"))
    if (shouldForceReprint) finishManualCapture("✅ 已送出補印：單號 #${candidate.orderId}")
    if (!shouldForceReprint) {
      pendingManualAcceptMode = false
      pendingAutoReturnPlatformOrderId = candidate.orderId
      pendingAutoReturnPlatform = platform
      pendingAutoReturnOrderId = saved.optString("id")
      pendingAutoReturnStartedAt = android.os.SystemClock.elapsedRealtime()
      pendingAutoReturnPrintNotRequired = platform == "uber" && !autoPrintEnabled
      autoReturnCloseAttemptAt = 0L
      autoReturnListSignature = ""
      autoReturnListStablePolls = 0
      autoReturnBackFallbackAttempted = false
      handler.removeCallbacks(autoReturnPollRunnable)
      if (autoPrintEnabled) handler.postDelayed(autoReturnPollRunnable, autoPrintPollInterval(platform))
      else {
        val shouldRelease = openedByAutoClick
        if (shouldRelease) releaseAutoOpenAttempt(autoReturnListSettle(platform)) else clearPendingAutoReturn()
      }
    }
    Log.i(TAG, "Verified $platform delivery order ${candidate.orderId.takeLast(4)} from $scanPageCount page(s), saved as ${saved.optString("id")}${if (shouldForceReprint) " (manual reprint)" else ""}")
  }

  private fun finishManualCapture(message: String) {
    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
    manualCaptureActive = false
    manualCaptureQueued.set(false)
  }

  private fun startManualCapturePrintTask(platform: String, candidate: Parsed, keepDetailOnCompletion: Boolean = false): Boolean {
    return try {
      val orderJson = JSONObject(candidate.json.toString())
        .put("id", "")
        .put("platform", platform)
        .put("source", platform)
        .put("serviceMode", "delivery")
        .put("createdAt", java.time.Instant.now().toString())
        .put("reprintFlag", true)
        .put("historicalReprint", true)
      pendingAutoReturnPlatformOrderId = candidate.orderId
      pendingAutoReturnPlatform = platform
      pendingAutoReturnOrderId = ""
      pendingAutoReturnStartedAt = android.os.SystemClock.elapsedRealtime()
      pendingManualAcceptMode = keepDetailOnCompletion
      pendingManualCapturePrint = true
      pendingManualCapturePrintResult = null
      autoReturnCloseAttemptAt = 0L
      autoReturnListSignature = ""
      autoReturnListStablePolls = 0
      autoReturnBackFallbackAttempted = false
      handler.removeCallbacks(autoReturnPollRunnable)
      markCompletedDetailOrder(platform, candidate.orderId)
      val queued = dispatchNativeDeliveryPrint(orderJson, 1) { success, message ->
        if (success) LocalStore(applicationContext).recordPrintedDeliveryOrder(orderJson)
        else unmarkCompletedDetailOrder(platform, candidate.orderId)
        notifyManualCapturePrintResult(applicationContext, platform, candidate.orderId, success)
        if (!success) Log.e(TAG, "Native direct reprint failed for ${candidate.orderId}: $message")
      }
      if (!queued) {
        unmarkCompletedDetailOrder(platform, candidate.orderId)
        clearPendingAutoReturn()
        return false
      }
      handler.postDelayed(autoReturnPollRunnable, autoPrintPollInterval(platform))
      true
    } catch (error: Exception) {
      clearPendingAutoReturn()
      Log.e(TAG, "Could not start direct printing for a manually captured delivery order", error)
      false
    }
  }

  private fun handleManualCapturePrintResult(platform: String, platformOrderId: String, success: Boolean) {
    if (!pendingManualCapturePrint || platform != pendingAutoReturnPlatform ||
      !platformOrderId.trim().equals(pendingAutoReturnPlatformOrderId.trim(), ignoreCase = true) ||
      pendingManualCapturePrintResult != null) return
    pendingManualCapturePrintResult = success
    if (success) {
      markPrintedOrder(platform, platformOrderId)
      markCompletedDetailOrder(platform, platformOrderId)
    } else {
      unmarkCompletedDetailOrder(platform, platformOrderId)
      if (platform == "uber" && openedByAutoClick &&
        (autoOpenAttempts[printedOrderKey("uber", platformOrderId)] ?: 0) >= UBER_MAX_AUTO_OPEN_ATTEMPTS) {
        skippedOrderIds[printedOrderKey("uber", platformOrderId)] = android.os.SystemClock.elapsedRealtime() + UBER_SKIPPED_COOLDOWN_MS
      }
    }
    if (!success) Log.w(TAG, "Manual print failed for $platformOrderId; the detail screen will remain open")
    handler.removeCallbacks(autoReturnPollRunnable)
    if (success) scheduleSingleSafeReturn(platform, platformOrderId) else clearPendingAutoReturn()
  }

  private fun startAutomaticCapturePrintTask(platform: String, saved: JSONObject, candidate: Parsed): Boolean {
    return try {
      val orderJson = JSONObject(saved.toString())
        .put("platform", platform)
        .put("platformOrderId", saved.optString("platformOrderId").ifBlank { candidate.orderId })
        .put("nativePrintPending", true)
      val queued = dispatchNativeDeliveryPrint(orderJson, if (platform == "uber") 1 else null) { success, message ->
        val store = LocalStore(applicationContext)
        if (success) store.markDeliverySnapshotPrintSubmitted(saved.optString("id"))
        else {
          store.markDeliverySnapshotPrintFailed(saved.optString("id"))
          unmarkCompletedDetailOrder(platform, candidate.orderId)
        }
        notifyDeliveryNativePrintCompleted(applicationContext, platform, candidate.orderId, success)
        if (!success) Log.e(TAG, "Native direct print failed for ${candidate.orderId}: $message")
      }
      queued
    } catch (error: Exception) {
      Log.e(TAG, "Could not start native printing for saved delivery order ${candidate.orderId}", error)
      false
    }
  }

  private fun startNotificationTestTask() {
    try {
      HeadlessJsTaskService.acquireWakeLockNow(applicationContext)
      startService(Intent(applicationContext, NotificationReprintTaskService::class.java)
        .setAction(NotificationReprintReceiver.ACTION_TEST_DELIVERY)
        .putExtra(NotificationReprintReceiver.EXTRA_TASK_ACTION, NotificationReprintReceiver.ACTION_TEST_DELIVERY))
    } catch (error: Exception) {
      Log.e(TAG, "Could not start the notification delivery test", error)
      Toast.makeText(applicationContext, "外送測試單未能啟動，請重試。", Toast.LENGTH_LONG).show()
    }
  }

  private fun findPreparingOrderIds(platform: String, lines: List<ScreenLine>): List<String> {
    if (platform !in setOf("uber", "foodpanda")) return emptyList()
    val ids = linkedSetOf<String>()
    val bullet = Regex("[•·]\\s*([A-Z0-9]{4,6})\\b", RegexOption.IGNORE_CASE)
    val hash = Regex("#\\s*([A-Z0-9]{4,6})\\b", RegexOption.IGNORE_CASE)
    val leadingCardId = Regex("^\\s*([A-Z0-9]{4,6})\\s*(?:[•·]|$)", RegexOption.IGNORE_CASE)
    val top = (lines.minOfOrNull { it.top } ?: 0) + STANDALONE_ID_TOP_BAND_PX
    lines.forEach { line ->
      (bullet.find(line.text) ?: hash.find(line.text))?.groupValues?.getOrNull(1)
        ?.uppercase(Locale.ROOT)?.let(ids::add)
      leadingCardId.find(line.text)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT)?.let(ids::add)
      val standalone = line.text.trim().uppercase(Locale.ROOT)
      if (line.top <= top && standalone.matches(Regex("[A-Z0-9]{4,6}")) && standalone !in RESERVED_TOP_LABELS) ids.add(standalone)
    }
    return ids.toList()
  }

  private fun findExpectedItemCount(lines: List<ScreenLine>, orderId: String): Int? {
    val target = orderId.uppercase(Locale.ROOT)
    val idLine = lines.firstOrNull { Regex("\\b${Regex.escape(target)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(it.text) } ?: return null
    fun countIn(text: String): Int? = ITEM_COUNT_PATTERN.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..99 }
    countIn(idLine.text)?.let { return it }
    return lines.asSequence()
      .filter { kotlin.math.abs(it.top - idLine.top) <= ITEM_COUNT_NEARBY_PX }
      .mapNotNull { countIn(it.text) }
      .firstOrNull()
  }

  private fun extractPreparingCountFromText(text: String): Int {
    val match = PREPARING_COUNT_PATTERN.find(text) ?: return 0
    return match.groupValues.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
  }

  private fun hasGreenNewOrderWake(text: String): Boolean = GREEN_NEW_ORDER_PATTERN.containsMatchIn(text) ||
    text.lineSequence().any { it.trim().equals("新", ignoreCase = true) }

  private fun extractPreparingTabCount(lines: List<ScreenLine>): Int {
    lines.forEachIndexed { index, line ->
      if (!PREPARING_TAB_PATTERN.containsMatchIn(line.text)) return@forEachIndexed
      val inline = extractPreparingCountFromText(line.text)
      if (inline > 0) return inline
      val adjacent = lines.asSequence().filter { kotlin.math.abs(it.top - line.top) <= TAB_COUNT_NEARBY_PX }
        .mapNotNull { it.text.trim().toIntOrNull() }.firstOrNull { it in 1..99 }
      if (adjacent != null) return adjacent
      val explicit = (index + 1 until minOf(lines.size, index + 4)).asSequence()
        .mapNotNull { lines[it].text.trim().toIntOrNull() }.firstOrNull { it in 1..99 }
      if (explicit != null) return explicit
    }
    return 0
  }

  private fun findTopTabTextNode(node: AccessibilityNodeInfo, pattern: Regex, depth: Int = 0): AccessibilityNodeInfo? {
    if (depth > 24) return null
    val text = node.text?.toString().orEmpty()
    val description = node.contentDescription?.toString().orEmpty()
    val rect = Rect()
    node.getBoundsInScreen(rect)
    val topLimit = (resources.displayMetrics.density * TAB_TOP_BAND_DP).toInt()
    if ((pattern.containsMatchIn(text) || pattern.containsMatchIn(description)) && rect.top in 0..topLimit && rect.width() > 0 && rect.height() > 0) {
      return AccessibilityNodeInfo.obtain(node)
    }
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      val match = try { findTopTabTextNode(child, pattern, depth + 1) } finally { runCatching { child.recycle() } }
      if (match != null) return match
    }
    return null
  }

  private fun isReadyTabSelected(root: AccessibilityNodeInfo): Boolean {
    val tab = findTopTabTextNode(root, READY_TAB_PATTERN) ?: return false
    var current: AccessibilityNodeInfo? = tab
    try {
      repeat(4) {
        val node = current ?: return@repeat
        if (node.isSelected || node.isChecked || node.contentDescription?.toString()?.contains("selected", true) == true) return true
        val parent = runCatching { node.parent }.getOrNull()
        if (node !== tab) runCatching { node.recycle() }
        current = parent
      }
      return false
    } finally {
      current?.let { if (it !== tab) runCatching { it.recycle() } }
      runCatching { tab.recycle() }
    }
  }

  private fun performTextNodeClick(root: AccessibilityNodeInfo, pattern: Regex): Boolean {
    val match = findTopTabTextNode(root, pattern) ?: return false
    var current: AccessibilityNodeInfo? = match
    var fallbackBounds: Rect? = null
    try {
      repeat(7) {
        val node = current ?: return@repeat
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0 && rect.top in 0..(resources.displayMetrics.density * TAB_TOP_BAND_DP).toInt()) {
          fallbackBounds = Rect(rect)
          automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
          if (node.isClickable && runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) return true
        }
        val parent = runCatching { node.parent }.getOrNull()
        if (node !== match) runCatching { node.recycle() }
        current = parent
      }
    } finally {
      current?.let { if (it !== match) runCatching { it.recycle() } }
      runCatching { match.recycle() }
    }
    if (android.os.Build.VERSION.SDK_INT < 24) return false
    val rect = fallbackBounds ?: return false
    val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
    val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 80L)).build()
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
  }

  private fun findUnprintedSnapshot(platform: String, platformOrderId: String): JSONObject? {
    val target = platformOrderId.trim().uppercase(Locale.ROOT)
    if (target.isBlank()) return null
    val snapshots = runCatching { LocalStore(applicationContext).deliverySnapshots() }.getOrNull() ?: return null
    for (index in 0 until snapshots.length()) {
      val snapshot = snapshots.optJSONObject(index) ?: continue
      if (snapshot.optString("platform").equals(platform, true) &&
        snapshot.optString("platformOrderId").trim().uppercase(Locale.ROOT) == target) return snapshot
    }
    return null
  }

  private fun findSnapshotForCard(card: PreparingCard): JSONObject? {
    val snapshots = runCatching { LocalStore(applicationContext).deliverySnapshots() }.getOrNull() ?: return null
    for (index in 0 until snapshots.length()) {
      val snapshot = snapshots.optJSONObject(index) ?: continue
      val snapshotPlatform = snapshot.optString("platform").ifBlank { "uber" }
      if (snapshotPlatform.equals(card.platform, true) &&
        normalizeOrderCode(snapshot.optString("platformOrderId")) == normalizeOrderCode(card.orderId)) return snapshot
    }
    return null
  }

  private fun stableCardKey(card: PreparingCard): String {
    return printedOrderKey(card.platform, card.orderId)
  }

  private fun snapshotPrintedRecently(snapshot: JSONObject?): Boolean {
    if (snapshot?.optBoolean("printSubmitted", false) != true) return false
    val printedAt = snapshot.optLong("lastPrintedAtEpochMs", 0L).takeIf { it > 0L }
      ?: snapshot.optLong("capturedAtEpochMs", 0L).takeIf { it > 0L }
      ?: runCatching { java.time.Instant.parse(snapshot.optString("printSubmittedAt")).toEpochMilli() }.getOrDefault(0L)
    return printedAt <= 0L || System.currentTimeMillis() - printedAt in 0..PRINT_DEDUPE_WINDOW_MS
  }

  private fun collectCardTexts(node: AccessibilityNodeInfo, output: MutableList<CardText>, depth: Int = 0) {
    if (depth > 20 || output.size >= 300) return
    val text = node.text?.toString()?.trim().orEmpty()
    val description = node.contentDescription?.toString()?.trim().orEmpty()
    val value = text.ifBlank { description }
    if (value.isNotBlank()) {
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      output += CardText(value.replace('\n', ' ').take(300), bounds)
    }
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      try { collectCardTexts(child, output, depth + 1) } finally { runCatching { child.recycle() } }
    }
  }

  private fun findPreparingCards(root: AccessibilityNodeInfo, platform: String): List<PreparingCard> {
    val cards = linkedMapOf<String, PreparingCard>()
    val idPattern = Regex("(?<![A-Z0-9])[A-Z0-9]{4,6}(?![A-Z0-9])", RegexOption.IGNORE_CASE)
    fun visit(node: AccessibilityNodeInfo, depth: Int) {
      if (depth > 24 || cards.size >= 80) return
      val ownText = node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty()
      val orderId = idPattern.find(ownText)?.value?.uppercase(Locale.ROOT)
      if (orderId != null && orderId !in RESERVED_TOP_LABELS) {
        val idBounds = Rect()
        node.getBoundsInScreen(idBounds)
        if (idBounds.width() > 1 && idBounds.height() > 1) {
          var parent: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
          var selected: PreparingCard? = null
          try {
            for (attempt in 0 until 9) {
              val current = parent ?: break
              val bounds = Rect()
              current.getBoundsInScreen(bounds)
              val boundedCard = bounds.width() in 1..(screenWidthPx() * 0.98f).toInt() &&
                bounds.height() in 1..(screenHeightPx() * 0.45f).toInt()
              if (boundedCard) {
                val texts = mutableListOf<CardText>()
                collectCardTexts(current, texts)
                val combined = texts.joinToString(" ") { it.text }
                val hasSameId = idPattern.findAll(combined).any { it.value.equals(orderId, true) }
                val hasPreparing = if (platform == "uber") UBER_GREY_PREPARING_PATTERN.containsMatchIn(combined)
                  else PREPARING_READY_PATTERN.containsMatchIn(combined)
                val greenCard = GREEN_NEW_ORDER_PATTERN.containsMatchIn(combined)
                if (hasSameId && hasPreparing && !greenCard && bounds.intersect(0, 0, screenWidthPx(), screenHeightPx())) {
                  selected = PreparingCard(platform, orderId, Rect(idBounds), Rect(bounds))
                  break
                }
              }
              val next = runCatching { current.parent }.getOrNull()
              if (current !== node) runCatching { current.recycle() }
              parent = next
            }
          } finally {
            parent?.let { if (it !== node) runCatching { it.recycle() } }
          }
          selected?.let { cards.putIfAbsent(it.orderId, it) }
        }
      }
      for (index in 0 until node.childCount) {
        val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
        try { visit(child, depth + 1) } finally { runCatching { child.recycle() } }
      }
    }
    visit(root, 0)
    return cards.values.sortedBy { it.idBounds.top }
  }

  private fun findPendingGreenCardPositions(root: AccessibilityNodeInfo, platform: String): List<Pair<String, Int>> {
    if (platform != "uber") return emptyList()
    val cards = linkedMapOf<String, Int>()
    val idPattern = Regex("(?<![A-Z0-9])[A-Z0-9]{4,6}(?![A-Z0-9])", RegexOption.IGNORE_CASE)
    fun visit(node: AccessibilityNodeInfo, depth: Int) {
      if (depth > 24 || cards.size >= 80) return
      val ownText = node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty()
      val orderId = idPattern.find(ownText)?.value?.uppercase(Locale.ROOT)
      if (orderId != null && orderId !in RESERVED_TOP_LABELS) {
        val idBounds = Rect()
        node.getBoundsInScreen(idBounds)
        if (idBounds.width() > 1 && idBounds.height() > 1) {
          var parent: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
          try {
            for (attempt in 0 until 9) {
              val current = parent ?: break
              val bounds = Rect()
              current.getBoundsInScreen(bounds)
              val boundedCard = bounds.width() in 1..(screenWidthPx() * 0.98f).toInt() &&
                bounds.height() in 1..(screenHeightPx() * 0.45f).toInt()
              if (boundedCard) {
                val texts = mutableListOf<CardText>()
                collectCardTexts(current, texts)
                val combined = texts.joinToString(" ") { it.text }
                val hasSameId = idPattern.findAll(combined).any { it.value.equals(orderId, true) }
                if (hasSameId && GREEN_NEW_ORDER_PATTERN.containsMatchIn(combined) &&
                  bounds.intersect(0, 0, screenWidthPx(), screenHeightPx())) {
                  cards.putIfAbsent(orderId, bounds.top)
                  break
                }
              }
              val next = runCatching { current.parent }.getOrNull()
              if (current !== node) runCatching { current.recycle() }
              parent = next
            }
          } finally {
            parent?.let { if (it !== node) runCatching { it.recycle() } }
          }
        }
      }
      for (index in 0 until node.childCount) {
        val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
        try { visit(child, depth + 1) } finally { runCatching { child.recycle() } }
      }
    }
    visit(root, 0)
    return cards.entries.map { it.key to it.value }.sortedBy { it.second }
  }

  private fun updatePreparingCardAlerts(cards: List<PreparingCard>, now: Long) {
    cards.forEach { card ->
      val key = stableCardKey(card)
      val snapshot = findSnapshotForCard(card)
      if (snapshotPrintedRecently(snapshot) || key in readinessAlerts) return@forEach
      val startedAt = readinessSince.getOrPut(key) { now }
      val wait = (READINESS_ALERT_DELAY_MS - (now - startedAt)).coerceAtLeast(0L)
      if (key !in readinessAlerts) {
        val runnable = Runnable {
          readinessAlerts.remove(key)
          val currentSnapshot = findSnapshotForCard(card)
          if (snapshotPrintedRecently(currentSnapshot)) {
            readinessSince.remove(key)
          } else if (android.os.SystemClock.uptimeMillis() - (readinessSince[key] ?: Long.MAX_VALUE) >= READINESS_ALERT_DELAY_MS) {
            announceUnprintedDeliveryOrder()
            readinessSince.remove(key)
            readinessAlerts[key] = Runnable { }
          }
        }
        readinessAlerts[key] = runnable
        handler.postDelayed(runnable, wait)
      }
    }
  }

  private fun announceUnprintedDeliveryOrder() {
    OrangePOSServerService.announceUnprintedDeliveryOrder(applicationContext)
  }

  private fun performPreparingCardTap(root: AccessibilityNodeInfo, card: PreparingCard): Boolean {
    if (android.os.Build.VERSION.SDK_INT < 24) return false
    val bounds = card.cardBounds
    if (bounds.width() < 2 || bounds.height() < 2) return false
    val safeX = bounds.left + bounds.width() * 0.25f
    val safeY = bounds.centerY().toFloat()
    if (safeX >= screenWidthPx() * AUTO_OPEN_MAX_SCREEN_X_RATIO || safeY !in 1f..(screenHeightPx() - 1).toFloat()) return false
    val path = Path().apply { moveTo(safeX, safeY) }
    val gesture = GestureDescription.Builder().addStroke(
      GestureDescription.StrokeDescription(path, 0L, ORDER_CARD_TAP_DURATION_MS),
    ).build()
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
  }

  private fun hasAnyDetailCaptureTrigger(lines: List<ScreenLine>): Boolean {
    val quantityOnly = Regex("""^\s*\d+\s*[xX×]\s*$""", RegexOption.IGNORE_CASE)
    val amount = Regex("""(?:NT\s*)?\$\s*[0-9]""", RegexOption.IGNORE_CASE)
    val subtotal = Regex("小計|訂單小計|subtotal|sub\\s*total", RegexOption.IGNORE_CASE)
    return lines.asSequence().map { it.text.trim() }
      .filter { it.isNotBlank() && !isDeliveryUiNoise(it) && !isUberCaptureNoise(it) }
      .any { text ->
        ORDER_ITEM_PREFIX_PATTERN.matches(text) ||
          ORDER_ITEM_SUFFIX_PATTERN.matches(text) || quantityOnly.matches(text) ||
          GRAND_TOTAL_PATTERN.containsMatchIn(text) || subtotal.containsMatchIn(text) || amount.containsMatchIn(text)
      }
  }

  private fun findExpectedItemCountInDetail(lines: List<ScreenLine>, orderId: String): Int? {
    findExpectedItemCount(lines, orderId)?.let { return it }
    return lines.asSequence().map { it.text.trim() }
      .filter { it.isNotBlank() && !isDeliveryUiNoise(it) && !isUberCaptureNoise(it) }
      .mapNotNull { ITEM_COUNT_PATTERN.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
      .firstOrNull { it in 1..99 }
  }

  private fun hasReadableOrderItem(lines: List<ScreenLine>): Boolean {
    val quantityOnly = Regex("""^\s*\d+\s*[xX×]\s*$""", RegexOption.IGNORE_CASE)
    val itemLine = Regex("""^\s*\d+\s*[xX×]\s*.+$""", RegexOption.IGNORE_CASE)
    val itemLineSuffix = Regex("""^\s*.+\s*[xX×]\s*\d+\s*$""", RegexOption.IGNORE_CASE)
    return lines.withIndex().any { (index, line) ->
      val text = line.text.trim()
      itemLine.matches(text) || itemLineSuffix.matches(text) ||
        (quantityOnly.matches(text) && lines.getOrNull(index + 1)?.text?.trim()?.let { next ->
          next.isNotBlank() && !isMoneyOnlyLine(next) && !isDeliveryCountMetadata(next) && !isDeliveryUiNoise(next)
        } == true)
    }
  }

  private fun isAutoOpenOrderDetailSurface(lines: List<ScreenLine>, orderId: String): Boolean {
    val visible = lines.joinToString(" ") { it.text }
    if (!Regex("(?<![A-Z0-9])${Regex.escape(orderId)}(?![A-Z0-9])", RegexOption.IGNORE_CASE).containsMatchIn(visible)) return false
    val explicitDetailControl = lines.any { line ->
      val text = line.text.trim()
      text.equals("接受", true) || text.equals("accept", true) || text.contains("準備時間") ||
        text.contains("調整訂單") || text.contains("老顧客") || text.contains("order details", true)
    }
    return explicitDetailControl || hasAnyDetailCaptureTrigger(lines)
  }

  private fun hasUberDetailOnlySignal(lines: List<ScreenLine>): Boolean =
    hasGrandTotal(lines) || hasUberBottomAction(lines, UBER_READY_BUTTON_PATTERN) ||
      lines.any { line ->
        val text = line.text.trim()
        text.contains("準備時間") || text.contains("調整訂單") || text.contains("order details", true)
      }

  private fun isAwaitingUberManualAcceptance(lines: List<ScreenLine>, visibleText: String): Boolean {
    val acceptActionVisible = lines.any { line ->
      val text = line.text.trim()
      (text.equals("接受", true) || text.equals("accept", true)) && line.top >= screenHeightPx() * 0.62f
    }
    val preAcceptDetailVisible = lines.any { line ->
      line.text.contains("準備時間") || line.text.contains("調整訂單")
    }
    return acceptActionVisible || (hasGreenNewOrderWake(visibleText) && preAcceptDetailVisible)
  }

  private fun verifyOpenedOrderDetail() {
    if (activeAutoOpenKey.isBlank() || activeAutoOpenVerified) return
    val platform = activeAutoOpenKey.substringBefore('|')
    val root = if (platform == "uber") activeUberWindowRoot() else deliveryWindowRoot() ?: return
    if (root == null) return
    try {
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      lines.removeAll { isUberCaptureNoise(it.text) }
      val visible = lines.joinToString(" ") { it.text }
      val activeOrderId = activeAutoOpenKey.substringAfter('|').substringBefore('|')
      val stillOnPreparingCard = findPreparingCards(root, activeAutoOpenKey.substringBefore('|')).any { it.orderId.equals(activeOrderId, true) }
      val idSeen = Regex("(?<![A-Z0-9])${Regex.escape(activeOrderId)}(?![A-Z0-9])", RegexOption.IGNORE_CASE).containsMatchIn(visible)
      val signature = pageSignature(lines)
      if (signature.isNotBlank() && signature == activeAutoOpenDetailSignature) {
        activeAutoOpenStablePolls++
      } else {
        activeAutoOpenDetailSignature = signature
        activeAutoOpenStablePolls = 0
      }
      val hasReadableItem = hasReadableOrderItem(lines)
      val hasDetailTrigger = hasAnyDetailCaptureTrigger(lines)
      if (platform != "uber") {
        findExpectedItemCountInDetail(lines, activeOrderId)?.let { expectedItemCounts[activeOrderId.uppercase(Locale.ROOT)] = it }
      }
      val loading = hasLoadingIndicator(root)
      val detailSurface = (isAutoOpenOrderDetailSurface(lines, activeOrderId) &&
        (platform != "uber" || !stillOnPreparingCard || hasUberDetailOnlySignal(lines))) || (idSeen && loading)
      val stillOnPreparingList = stillOnPreparingCard && !detailSurface
      if (activeAutoOpenKey.substringBefore('|') == "uber" && isAwaitingUberManualAcceptance(lines, visible)) {
        automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
        if (!closeOrderDetailWithX(root)) performGlobalAction(GLOBAL_ACTION_BACK)
        releaseAutoOpenAttempt(UBER_LIST_RETURN_SETTLE_MS)
      } else if (idSeen && !stillOnPreparingList && detailSurface &&
        (activeAutoOpenKey.substringBefore('|') != "uber" || hasDetailTrigger) &&
        (activeAutoOpenKey.substringBefore('|') == "uber" || (!loading && hasReadableItem && activeAutoOpenStablePolls >= DETAIL_STABLE_POLL_COUNT))) {
        activeAutoOpenVerified = true
        handler.removeCallbacks(detailWatchdogRunnable)
        handler.removeCallbacks(captureRunnable)
        capturePending.set(true)
        handler.postDelayed(captureRunnable, 0L)
      } else {
        val elapsed = android.os.SystemClock.uptimeMillis() - activeAutoOpenStartedAt
        val maxWait = if (stillOnPreparingList) detailOpenWatchdogTimeout(platform) else detailContentTimeout(platform)
        if (elapsed < maxWait) handler.postDelayed(detailVerifyRunnable, detailVerifyPollInterval(platform))
      }
    } catch (error: Exception) {
      Log.w(TAG, "Could not verify opened Uber order details", error)
    } finally {
      runCatching { root.recycle() }
    }
  }

  private fun forceCaptureTimedOutOrderDetail(platform: String, orderId: String): Boolean {
    val root = (if (platform == "uber") activeUberWindowRoot() else deliveryWindowRoot()) ?: return false
    try {
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      lines.sortWith(compareBy<ScreenLine> { it.top }.thenBy { it.left })
      if (platform == "uber") lines.removeAll { isUberCaptureNoise(it.text) }
      if (lines.isEmpty() || (platform == "uber" &&
          (isAwaitingUberManualAcceptance(lines, lines.joinToString(" ") { it.text }) ||
            hasUberBottomAction(lines, UBER_ACCEPT_BUTTON_PATTERN)))) return false
      val visibleOrderId = findOrderId(platform, lines)
      if (!visibleOrderId.isNullOrBlank() && !visibleOrderId.equals(orderId, true)) return false
      if (activeScanOrderId != orderId || activeScanPlatform != platform) {
        resetScan()
        activeScanOrderId = orderId
        activeScanPlatform = platform
        scanStartedAt = android.os.SystemClock.uptimeMillis()
      }
      if (platform != "uber") findExpectedItemCountInDetail(lines, orderId)?.let { expectedItemCounts[orderId.uppercase(Locale.ROOT)] = it }
      mergeVisiblePage(lines)
      val candidate = parse(platform, scanLines, allowEstimatedTotal = true) ?: return false
      if (platform == "uber" && (candidate.items.length() == 0 || totalItemUnits(candidate.items) <= 0)) return false
      candidate.json.put("detailCaptureTimedOut", true)
      Log.w(TAG, "Order $orderId reached the detail watchdog; dispatching the readable items captured before return")
      persistCompleteOrder(platform, candidate, scanLines, forceReprint = false)
      resetScan()
      return true
    } catch (error: Exception) {
      Log.w(TAG, "Could not parse the last visible page at the detail timeout", error)
      return false
    } finally {
      runCatching { root.recycle() }
    }
  }

  private fun detailContentTimeout(platform: String): Long =
    if (platform == "uber") UBER_DETAIL_CONTENT_LOAD_TIMEOUT_MS else DETAIL_CONTENT_LOAD_TIMEOUT_MS

  private fun handleOpenedOrderWatchdog() {
    if (activeAutoOpenKey.isBlank() || activeAutoOpenVerified) return
    val now = android.os.SystemClock.elapsedRealtime()
    val manualWait = (manualOperationPauseUntil - now).coerceAtLeast(0L)
    if (manualWait > 0L) {
      handler.postDelayed(detailWatchdogRunnable, manualWait)
      return
    }

    val platform = activeAutoOpenKey.substringBefore('|')
    val orderId = activeAutoOpenKey.substringAfter('|').substringBefore('|')
    val root = if (platform == "uber") activeUberWindowRoot() else deliveryWindowRoot()
    var isStillOnList = false
    var detailVisibleOrTransitioning = false
    if (root != null) {
      try {
        val lines = mutableListOf<ScreenLine>()
        collect(root, lines, 0)
        val visible = lines.joinToString(" ") { it.text }
        val idSeen = Regex("(?<![A-Z0-9])${Regex.escape(orderId)}(?![A-Z0-9])", RegexOption.IGNORE_CASE)
          .containsMatchIn(visible)
        val cardVisible = findPreparingCards(root, platform).any { it.orderId.equals(orderId, true) }
        val loading = idSeen && hasLoadingIndicator(root)
        val detailSurface = (isAutoOpenOrderDetailSurface(lines, orderId) &&
          (platform != "uber" || !cardVisible || hasUberDetailOnlySignal(lines))) || loading
        isStillOnList = cardVisible && !detailSurface
        detailVisibleOrTransitioning = detailSurface || (idSeen && !cardVisible)
      } finally {
        runCatching { root.recycle() }
      }
    }

    val elapsed = android.os.SystemClock.uptimeMillis() - activeAutoOpenStartedAt
    val maxWait = if (isStillOnList || !detailVisibleOrTransitioning) detailOpenWatchdogTimeout(platform) else detailContentTimeout(platform)
    if (elapsed < maxWait) {
      handler.postDelayed(detailWatchdogRunnable, maxOf(detailVerifyPollInterval(platform), maxWait - elapsed))
      return
    }

    if (platform == "uber") {
      val key = "uber|${orderId.uppercase(Locale.ROOT)}"
      if (detailVisibleOrTransitioning) {
        if (elapsed >= detailContentTimeout(platform) && forceCaptureTimedOutOrderDetail(platform, orderId)) return
        val activeRoot = activeUberWindowRoot()
        if (activeRoot != null) {
          try { skipUberOrderAndReturn(activeRoot, orderId) } finally { runCatching { activeRoot.recycle() } }
        } else {
          skippedOrderIds[key] = android.os.SystemClock.elapsedRealtime() + UBER_SKIPPED_COOLDOWN_MS
          releaseAutoOpenAttempt(UBER_LIST_IDLE_POLL_INTERVAL_MS)
        }
      } else if ((autoOpenAttempts[key] ?: 0) >= UBER_MAX_AUTO_OPEN_ATTEMPTS) {
        skippedOrderIds[key] = android.os.SystemClock.elapsedRealtime() + UBER_SKIPPED_COOLDOWN_MS
        releaseAutoOpenAttempt(UBER_LIST_IDLE_POLL_INTERVAL_MS)
      } else {
        releaseAutoOpenAttempt(autoOpenRetryInterval(platform))
      }
      return
    }

    if (detailVisibleOrTransitioning && elapsed >= detailContentTimeout(platform) && forceCaptureTimedOutOrderDetail(platform, orderId)) return

    // Do not leave the merchant app when a tap merely selected the list card.
    if (detailVisibleOrTransitioning) {
      automatedInteractionSuppressUntil = now + AUTO_INTERACTION_SUPPRESSION_MS
      if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
        handler.postDelayed(detailWatchdogRunnable, autoReturnRetryDelay(platform))
        return
      }
      releaseAutoOpenAttempt(autoReturnListSettle(platform))
    } else {
      releaseAutoOpenAttempt(autoOpenRetryInterval(platform))
    }
  }

  private fun releaseAutoOpenAttempt(retryDelayMs: Long) {
    handler.removeCallbacks(detailVerifyRunnable)
    handler.removeCallbacks(detailWatchdogRunnable)
    clearPendingAutoReturn()
    activeListOrderId = ""
    activeAutoOpenKey = ""
    activeAutoOpenStartedAt = 0L
    activeAutoOpenVerified = false
    activeAutoOpenDetailSignature = ""
    activeAutoOpenStablePolls = 0
    preparingListLastSignature = ""
    preparingListIdleSignature = ""
    preparingListNoProgressCount = 0
    returningPreparingListToTop = false
    handler.removeCallbacks(captureRunnable)
    capturePending.set(false)
    captureNotBeforeAt = android.os.SystemClock.elapsedRealtime() + retryDelayMs
    scheduleCapture(retryDelayMs)
  }

  private fun beginAutoOpen(root: AccessibilityNodeInfo, card: PreparingCard, now: Long): Boolean {
    val key = stableCardKey(card)
    val attempts = autoOpenAttempts[key] ?: 0
    if (card.platform == "uber" && attempts >= UBER_MAX_AUTO_OPEN_ATTEMPTS) {
      skippedOrderIds[key] = android.os.SystemClock.elapsedRealtime() + UBER_SKIPPED_COOLDOWN_MS
      return false
    }
    recentAutomaticClicks.entries.removeAll { (_, clickedAt) -> now < clickedAt || now - clickedAt > AUTO_CLICK_HISTORY_MS }
    val lastClickAt = recentAutomaticClicks[key]
    if (lastClickAt != null && now - lastClickAt < AUTO_CLICK_DEDUPE_MS) return false
    if (now - (autoOpenLastAttemptAt[key] ?: 0L) < autoOpenRetryInterval(card.platform)) return false
    autoOpenLastAttemptAt[key] = now
    if (card.platform == "uber") autoOpenAttempts[key] = attempts + 1
    if (!performPreparingCardTap(root, card)) {
      if (card.platform == "uber" && attempts + 1 >= UBER_MAX_AUTO_OPEN_ATTEMPTS) {
        skippedOrderIds[key] = android.os.SystemClock.elapsedRealtime() + UBER_SKIPPED_COOLDOWN_MS
      }
      return false
    }
    recentAutomaticClicks[key] = now
    activeAutoOpenKey = key
    activeAutoOpenStartedAt = android.os.SystemClock.uptimeMillis()
    activeAutoOpenVerified = false
    activeAutoOpenDetailSignature = ""
    activeAutoOpenStablePolls = 0
    activeListOrderId = card.orderId
    isScanningSingleOrder = true
    openedByAutoClick = true
    pendingAutoReturnPlatformOrderId = card.orderId
    pendingAutoReturnOrderId = ""
    pendingAutoReturnPlatform = card.platform
    pendingAutoReturnStartedAt = now
    handler.removeCallbacks(detailVerifyRunnable)
    handler.removeCallbacks(detailWatchdogRunnable)
    handler.postDelayed(detailVerifyRunnable, if (card.platform == "uber") UBER_DETAIL_TRIGGER_DELAY_MS else AUTO_OPEN_DETAIL_VERIFY_DELAY_MS)
    handler.postDelayed(detailWatchdogRunnable, detailOpenWatchdogTimeout(card.platform))
    return true
  }

  private fun handlePreparingOrderList(root: AccessibilityNodeInfo, platform: String, lines: List<ScreenLine>): Boolean {
    if (platform !in setOf("uber", "foodpanda")) return false
    val now = android.os.SystemClock.elapsedRealtime()
    val signature = pageSignature(lines)

    if (pendingAutoReturnPlatformOrderId.isNotBlank()) {
      if (pendingAutoReturnPrintNotRequired) {
        handler.removeCallbacks(autoReturnPollRunnable)
        val shouldRelease = openedByAutoClick
        clearPendingAutoReturn()
        if (shouldRelease) releaseAutoOpenAttempt(autoReturnListSettle(platform))
        return true
      }
      if (pendingManualCapturePrint) {
        handler.removeCallbacks(autoReturnPollRunnable)
        if (pendingManualCapturePrintResult == null) handler.postDelayed(autoReturnPollRunnable, autoPrintPollInterval(platform))
        else if (pendingManualCapturePrintResult == true) scheduleSingleSafeReturn(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        else clearPendingAutoReturn()
        return true
      }
      val snapshot = findUnprintedSnapshot(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
      if (snapshot != null) {
        pendingAutoReturnOrderId = snapshot.optString("orderId", pendingAutoReturnOrderId)
        if (snapshot.optBoolean("printSubmitted", false)) {
          markPrintedOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
          markCompletedDetailOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
          handler.removeCallbacks(autoReturnPollRunnable)
          scheduleSingleSafeReturn(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        } else if (snapshot.optBoolean("printDispatchFailed", false)) {
          val shouldRelease = openedByAutoClick
          clearPendingAutoReturn()
          if (shouldRelease) releaseAutoOpenAttempt(autoReturnListSettle(platform))
        } else {
          handler.removeCallbacks(autoReturnPollRunnable)
          handler.postDelayed(autoReturnPollRunnable, autoPrintPollInterval(platform))
        }
        return true
      }
      val clickVerifyWait = clickOpenVerifyTimeout(platform) - (now - pendingAutoReturnStartedAt)
      if (clickVerifyWait > 0L) {
        scheduleCapture(minOf(clickVerifyWait, listScrollRenderDelay(platform)))
        return true
      }
      clearPendingAutoReturn()
      activeAutoOpenKey = ""
      activeAutoOpenStartedAt = 0L
      activeAutoOpenVerified = false
    }

    val listStabilityWait = if (manualRescanTargetKey.isBlank()) (listStableAfterAt - now).coerceAtLeast(0L) else 0L
    if (listStabilityWait > 0L) {
      scheduleCapture(listStabilityWait)
      return true
    }
    if (now >= listStableAfterAt) listStableAfterAt = 0L

    if (platform == "uber" && isScanningSingleOrder && pendingAutoReturnPlatformOrderId.isBlank()) {
      isScanningSingleOrder = false
      openedByAutoClick = false
      resetScan()
    }

    if (returningPreparingListToTop && platform == "uber") {
      returningPreparingListToTop = false
      preparingListNoProgressCount = 0
    }
    if (returningPreparingListToTop) {
      if (performVerticalScrollBackward(root)) {
        preparingListLastSignature = signature
        scheduleCapture(listScrollRenderDelay(platform))
      } else {
        returningPreparingListToTop = false
        preparingListTopSignature = signature
        preparingListIdleSignature = signature
        preparingListNoProgressCount = 0
        scheduleCapture(listIdlePollInterval(platform))
      }
      return true
    }

    if (preparingListIdleSignature.isNotBlank() && signature == preparingListIdleSignature) {
      scheduleCapture(listIdlePollInterval(platform))
      return true
    }
    if (signature != preparingListIdleSignature) preparingListIdleSignature = ""

    val visibleCards = findPreparingCards(root, platform)
    updatePreparingCardAlerts(visibleCards, android.os.SystemClock.uptimeMillis())
    val store = LocalStore(applicationContext)
    skippedOrderIds.entries.removeAll { now >= it.value }
    if (manualRescanTargetKey.isNotBlank() && visibleCards.none { stableCardKey(it) == manualRescanTargetKey }) {
      manualRescanTargetKey = ""
    }
    preparingCardQueue.clear()
    preparingCardQueue.addAll(visibleCards.filter { card ->
      val cardKey = stableCardKey(card)
      val manualRescanTarget = manualRescanTargetKey.isNotBlank() && cardKey == manualRescanTargetKey
      val recentProcessed = lastProcessedPlatform == card.platform &&
        lastProcessedOrderCode == normalizeOrderCode(card.orderId)
      (!manualRescanTargetKey.isNotBlank() || manualRescanTarget) &&
        (scanPrintMode || card.platform != "uber" || !isUberOrderSkipped(card.orderId, now)) && cardKey !in printedOrderIds &&
        (manualRescanTarget || (!isCompletedDetailOrder(card.platform, card.orderId) && !recentProcessed)) &&
        (scanPrintMode || !store.isDeliveryCaptureKnown(card.platform, card.orderId) ||
          store.hasRetryableDeliveryCapture(card.platform, card.orderId))
    })
    if (scanPrintMode && preparingCardQueue.isEmpty()) {
      scanPrintMode = false
      manualRescanTargetKey = ""
    }
    val manualWait = (manualOperationPauseUntil - now).coerceAtLeast(0L)
    if (manualWait > 0L) {
      scheduleCapture(manualWait)
      return true
    }
    val canOpen = (scanPrintMode || platform == "uber" || isAutoOpenDeliveryDetailsEnabled()) &&
      now >= manualOperationPauseUntil && activeAutoOpenKey.isBlank()
    if (canOpen) {
      val retryableCards = preparingCardQueue.filter { scanPrintMode || !snapshotPrintedRecently(findSnapshotForCard(it)) }
      val firstCard = retryableCards.firstOrNull { card ->
        now - (autoOpenLastAttemptAt[stableCardKey(card)] ?: 0L) >= autoOpenRetryInterval(platform)
      }
      if (firstCard != null) {
        if (platform != "uber") {
          findExpectedItemCount(lines, firstCard.orderId)?.let { expectedItemCounts[firstCard.orderId] = it }
            ?: expectedItemCounts.remove(firstCard.orderId)
        }
        expectedCountWarningOrderId = ""
        if (beginAutoOpen(root, firstCard, now)) {
          handler.removeCallbacks(autoReturnPollRunnable)
          return true
        }
        scheduleCapture(autoOpenRetryInterval(platform))
        return true
      }
      if (platform == "uber" && retryableCards.isNotEmpty()) {
        val nextRetryWait = retryableCards.minOf { card ->
          (autoOpenRetryInterval(platform) - (now - (autoOpenLastAttemptAt[stableCardKey(card)] ?: 0L))).coerceAtLeast(1L)
        }
        scheduleCapture(minOf(nextRetryWait, UBER_LIST_IDLE_POLL_INTERVAL_MS))
        return true
      }
    }

    if (platform == "uber") {
      preparingListLastSignature = signature
      preparingListIdleSignature = signature
      scheduleCapture(UBER_LIST_IDLE_POLL_INTERVAL_MS)
      return true
    }

    if (signature == preparingListLastSignature) preparingListNoProgressCount++ else preparingListNoProgressCount = 0
    preparingListLastSignature = signature
    val shouldReturnToTop = preparingListNoProgressCount >= MAX_LIST_NO_PROGRESS_PAGES
    if (shouldReturnToTop || !performVerticalScrollForward(root)) {
      returningPreparingListToTop = true
      preparingListNoProgressCount = 0
      if (performVerticalScrollBackward(root)) {
        scheduleCapture(listScrollRenderDelay(platform))
      } else {
        returningPreparingListToTop = false
        preparingListTopSignature = signature
        preparingListIdleSignature = signature
        scheduleCapture(listIdlePollInterval(platform))
      }
    } else {
      scheduleCapture(listScrollRenderDelay(platform))
    }
    return true
  }

  private fun pollForSuccessfulAutoPrint() {
    if (pendingAutoReturnPlatformOrderId.isBlank() || pendingAutoReturnPlatform !in setOf("uber", "foodpanda")) return
    if (pendingManualCapturePrint) {
      if (pendingManualCapturePrintResult != null) {
        if (pendingManualCapturePrintResult == true) {
          markPrintedOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
          markCompletedDetailOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
          scheduleSingleSafeReturn(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        } else {
          clearPendingAutoReturn()
        }
        return
      }
      val elapsed = android.os.SystemClock.elapsedRealtime() - pendingAutoReturnStartedAt
      if (elapsed >= autoPrintStatusTimeout(pendingAutoReturnPlatform)) {
        Log.w(TAG, "Manual delivery print result was not reported before timeout for $pendingAutoReturnPlatformOrderId")
        clearPendingAutoReturn()
      } else {
        handler.postDelayed(autoReturnPollRunnable, autoPrintPollInterval(pendingAutoReturnPlatform))
      }
      return
    }
    if (pendingManualAcceptMode) {
      val snapshot = findUnprintedSnapshot(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
      if (snapshot?.optBoolean("printSubmitted", false) == true) {
        markPrintedOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        markCompletedDetailOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        scheduleSingleSafeReturn(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        return
      }
      val elapsed = android.os.SystemClock.elapsedRealtime() - pendingAutoReturnStartedAt
      if (snapshot?.optBoolean("printDispatchFailed", false) == true || elapsed >= autoPrintStatusTimeout(pendingAutoReturnPlatform)) {
        val shouldRelease = openedByAutoClick
        val platformToRelease = pendingAutoReturnPlatform
        if (shouldRelease) releaseAutoOpenAttempt(autoReturnListSettle(platformToRelease)) else clearPendingAutoReturn()
        return
      }
      handler.postDelayed(autoReturnPollRunnable, autoPrintPollInterval(pendingAutoReturnPlatform))
      return
    }
    val snapshot = findUnprintedSnapshot(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
    if (snapshot != null) {
      pendingAutoReturnOrderId = snapshot.optString("orderId", pendingAutoReturnOrderId)
      if (snapshot.optBoolean("printSubmitted", false)) {
        markPrintedOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        markCompletedDetailOrder(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        scheduleSingleSafeReturn(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
        return
      }
      if (snapshot.optBoolean("printDispatchFailed", false)) {
        val shouldRelease = openedByAutoClick
        val platformToRelease = pendingAutoReturnPlatform
        if (shouldRelease) releaseAutoOpenAttempt(autoReturnListSettle(platformToRelease)) else clearPendingAutoReturn()
        return
      }
    }
    if (android.os.SystemClock.elapsedRealtime() - pendingAutoReturnStartedAt >= autoPrintStatusTimeout(pendingAutoReturnPlatform)) {
      val shouldRelease = openedByAutoClick
      val platformToRelease = pendingAutoReturnPlatform
      if (shouldRelease) releaseAutoOpenAttempt(autoReturnListSettle(platformToRelease)) else clearPendingAutoReturn()
      return
    }
    handler.postDelayed(autoReturnPollRunnable, autoPrintPollInterval(pendingAutoReturnPlatform))
  }

  private fun scheduleSingleSafeReturn(platform: String, orderId: String) {
    val key = printedOrderKey(platform, orderId)
    if (key in autoBackedOrderIds || safeReturnScheduledOrderKey == key) return
    safeReturnScheduledOrderKey = key
    handler.removeCallbacks(autoReturnPollRunnable)
    handler.postDelayed(safeAutoReturnRunnable, SAFE_AUTO_RETURN_DELAY_MS)
  }

  private fun clickRecognizedTopLeftBack(root: AccessibilityNodeInfo): Boolean {
    val maxLeft = (resources.displayMetrics.widthPixels * 0.20f).toInt()
    val maxTop = (resources.displayMetrics.heightPixels * 0.15f).toInt()

    fun visit(node: AccessibilityNodeInfo): Boolean {
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      val inTopLeft = bounds.left <= maxLeft && bounds.top <= maxTop && bounds.right > 0 && bounds.bottom > 0
      if (inTopLeft) {
        val description = node.contentDescription?.toString().orEmpty()
        val label = listOfNotNull(node.text?.toString(), description).joinToString(" ")
        val isImageButton = node.className?.toString()?.contains("ImageButton", ignoreCase = true) == true
        if (BACK_BUTTON_PATTERN.containsMatchIn(label) || isImageButton) {
          var candidate: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
          var depth = 0
          while (candidate != null && depth < 6) {
            val current = candidate
            val parent = runCatching { current.parent }.getOrNull()
            val clicked = runCatching { current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
              .getOrDefault(false)
            current.recycle()
            if (clicked) {
              parent?.recycle()
              automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
              return true
            }
            candidate = parent
            depth++
          }
          candidate?.recycle()
          if (bounds.width() > 0 && bounds.height() > 0) {
            val path = Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }
            val gesture = GestureDescription.Builder()
              .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
              .build()
            if (dispatchGesture(gesture, null, null)) {
              automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
              return true
            }
          }
        }
      }
      for (index in 0 until node.childCount) {
        val child = node.getChild(index) ?: continue
        val clicked = try { visit(child) } finally { runCatching { child.recycle() } }
        if (clicked) return true
      }
      return false
    }

    return visit(root)
  }

  private fun returnOnceToPreparingListAfterPrint() {
    val platform = pendingAutoReturnPlatform
    val orderId = pendingAutoReturnPlatformOrderId
    if (platform !in setOf("uber", "foodpanda") || orderId.isBlank()) return
    val key = printedOrderKey(platform, orderId)
    if (key in autoBackedOrderIds) {
      clearPendingAutoReturn()
      return
    }
    val root = activeMerchantWindowRoot()
    if (root == null) {
      releaseAutoOpenAttempt(autoReturnListSettle(platform))
      return
    }
    try {
      if (platformForRoot(root) != platform) {
        releaseAutoOpenAttempt(autoReturnListSettle(platform))
        return
      }
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      val hasNewOrdersTab = lines.any { NEW_ORDER_TAB_PATTERN.containsMatchIn(it.text) }
      val hasPreparingTab = lines.any { PREPARING_TAB_PATTERN.containsMatchIn(it.text) }
      val hasReadyTab = lines.any { READY_TAB_PATTERN.containsMatchIn(it.text) }
      if (hasNewOrdersTab && hasPreparingTab && hasReadyTab) {
        Log.i(TAG, "Canceled single safe back for $platform $orderId because delivery list tabs are visible")
        releaseAutoOpenAttempt(autoReturnListSettle(platform))
        return
      }
      val isOrderDetail = lines.any { SAFE_DETAIL_PAGE_PATTERN.containsMatchIn(it.text) }
      if (!isOrderDetail) {
        Log.w(TAG, "Canceled single safe back for $platform $orderId because detail-page markers were absent")
        releaseAutoOpenAttempt(autoReturnListSettle(platform))
        return
      }
      val visibleOrderId = findOrderId(platform, lines)
      if (visibleOrderId != null && normalizeOrderCode(visibleOrderId) != normalizeOrderCode(orderId)) {
        Log.w(TAG, "Canceled single safe back because visible order $visibleOrderId did not match $orderId")
        releaseAutoOpenAttempt(autoReturnListSettle(platform))
        return
      }
      autoBackedOrderIds.add(key)
      automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
      listStableAfterAt = android.os.SystemClock.elapsedRealtime() + LIST_STABILITY_WAIT_MS
      if (clickRecognizedTopLeftBack(root)) {
        pendingBackFallbackOrderKey = key
        pendingBackFallbackPlatform = platform
        handler.removeCallbacks(safeReturnBackFallbackRunnable)
        handler.postDelayed(safeReturnBackFallbackRunnable, SAFE_BACK_FALLBACK_VERIFY_MS)
        return
      }
      if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
        Log.w(TAG, "The one allowed system-back action failed for $platform $orderId; it will not be retried")
      }
      releaseAutoOpenAttempt(autoReturnListSettle(platform))
    } finally {
      runCatching { root.recycle() }
    }
  }

  private fun performSingleSafeBackFallback() {
    val key = pendingBackFallbackOrderKey
    val platform = pendingBackFallbackPlatform
    if (key.isBlank() || platform !in setOf("uber", "foodpanda") || key !in autoBackedOrderIds) return
    pendingBackFallbackOrderKey = ""
    pendingBackFallbackPlatform = ""
    val root = activeMerchantWindowRoot()
    if (root == null) {
      if (pendingAutoReturnPlatform == platform) releaseAutoOpenAttempt(autoReturnListSettle(platform))
      return
    }
    try {
      if (platformForRoot(root) != platform) return
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      val text = lines.joinToString(" ") { it.text }
      val hasListTabs = NEW_ORDER_TAB_PATTERN.containsMatchIn(text) &&
        PREPARING_TAB_PATTERN.containsMatchIn(text) && READY_TAB_PATTERN.containsMatchIn(text)
      val stillDetail = !hasListTabs && SAFE_DETAIL_PAGE_PATTERN.containsMatchIn(text)
      if (!stillDetail) {
        Log.i(TAG, "Skipped the single back fallback for $key because the screen left order details")
        return
      }
      val orderId = key.substringAfter('|')
      val visibleOrderId = findOrderId(platform, lines)
      if (visibleOrderId != null && normalizeOrderCode(visibleOrderId) != normalizeOrderCode(orderId)) {
        Log.w(TAG, "Skipped the single back fallback because visible order $visibleOrderId did not match $orderId")
        return
      }
      automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
      if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
        Log.w(TAG, "The one delayed system-back action failed for $key; it will not be retried")
      }
    } finally {
      runCatching { root.recycle() }
      if (pendingAutoReturnPlatform == platform) releaseAutoOpenAttempt(autoReturnListSettle(platform))
    }
  }

  private fun clearPendingAutoReturn() {
    if (pendingAutoReturnPlatformOrderId.isNotBlank()) expectedItemCounts.remove(pendingAutoReturnPlatformOrderId)
    if (expectedCountWarningOrderId == pendingAutoReturnPlatformOrderId) expectedCountWarningOrderId = ""
    isScanningSingleOrder = false
    openedByAutoClick = false
    pendingManualAcceptMode = false
    pendingAutoReturnOrderId = ""
    pendingAutoReturnPlatformOrderId = ""
    pendingAutoReturnPlatform = ""
    pendingAutoReturnStartedAt = 0L
    pendingAutoReturnPrintNotRequired = false
    pendingManualCapturePrint = false
    pendingManualCapturePrintResult = null
    autoReturnCloseAttemptAt = 0L
    autoReturnListSignature = ""
    autoReturnListStablePolls = 0
    autoReturnBackFallbackAttempted = false
    handler.removeCallbacks(autoReturnPollRunnable)
    handler.removeCallbacks(safeAutoReturnRunnable)
    handler.removeCallbacks(safeReturnBackFallbackRunnable)
    safeReturnScheduledOrderKey = ""
    pendingBackFallbackOrderKey = ""
    pendingBackFallbackPlatform = ""
  }

  private fun resetPreparingListState() {
    clearPendingAutoReturn()
    activeAutoOpenKey = ""
    activeAutoOpenStartedAt = 0L
    activeAutoOpenVerified = false
    activeAutoOpenDetailSignature = ""
    activeAutoOpenStablePolls = 0
    preparingCardQueue.clear()
    activeListOrderId = ""
    preparingListTopSignature = ""
    preparingListLastSignature = ""
    preparingListIdleSignature = ""
    preparingListNoProgressCount = 0
    returningPreparingListToTop = false
    lastPreparingTabSwitchAt = 0L
    recentAutomaticClicks.clear()
    expectedItemCounts.clear()
    expectedCountWarningOrderId = ""
    manualOperationPauseUntil = 0L
    automatedInteractionSuppressUntil = 0L
    captureNotBeforeAt = 0L
    observedScreenSignature = ""
    observedScreenSinceAt = 0L
    observedOrderDetail = false
    observedDetailPlatform = ""
    observedDetailOrderCode = ""
  }

  private fun resetScan() {
    capturePending.set(false)
    manualCaptureQueued.set(false)
    manualCaptureActive = false
    scanLines.clear()
    activeScanOrderId = ""
    activeScanPlatform = ""
    scanPageCount = 0
    scanNoProgressCount = 0
    scanStartedAt = 0L
    lastPageSignature = ""
    scanLastTouchedAt = 0L
    verticalScrollTargetFound = false
  }

  private fun findOrderId(platform: String, lines: List<ScreenLine>): String? {
    val searchableLines = if (platform == "uber") lines.filterNot { isUberCaptureNoise(it.text) } else lines
    val hashPattern = if (platform == "uber") Regex("#\\s*([A-Z0-9]{5})\\b", RegexOption.IGNORE_CASE) else Regex("#\\s*([0-9]{4,6})\\b")
    val bulletPattern = if (platform == "uber") Regex("[•·]\\s*([A-Z0-9]{5})\\b", RegexOption.IGNORE_CASE)
      else Regex("[•·]\\s*([A-Z0-9]{4,6})\\b", RegexOption.IGNORE_CASE)
    val standaloneIdPattern = if (platform == "uber") Regex("[A-Z0-9]{5}") else Regex("[A-Z0-9]{4,6}")
    for (line in searchableLines) {
      bulletPattern.find(line.text)?.groupValues?.getOrNull(1)?.let { return it.uppercase(Locale.ROOT) }
    }
    val combined = searchableLines.joinToString("\n") { it.text }
    bulletPattern.find(combined)?.groupValues?.getOrNull(1)?.let { return it.uppercase(Locale.ROOT) }
    hashPattern.find(combined)?.groupValues?.getOrNull(1)?.let { return it.uppercase(Locale.ROOT) }
    val topLimit = (searchableLines.minOfOrNull { it.top } ?: return null) + STANDALONE_ID_TOP_BAND_PX
    return searchableLines.asSequence().filter { it.top <= topLimit }
      .map { it.text.trim().uppercase(Locale.ROOT) }
      .firstOrNull { standaloneIdPattern.matches(it) && it !in RESERVED_TOP_LABELS }
  }

  private fun rawTextSnippet(lines: List<ScreenLine>): String {
    val headerPattern = Regex("[•·]\\s*[A-Z0-9]{4,6}\\b", RegexOption.IGNORE_CASE)
    val headerRows = lines.filter { headerPattern.containsMatchIn(it.text) }.map { it.top }
    val privateLabel = Regex("(?:顧客|客人|customer)\\s*[:：]", RegexOption.IGNORE_CASE)
    val safeText = lines.filterNot { line ->
      privateLabel.containsMatchIn(line.text) || headerPattern.containsMatchIn(line.text) ||
        headerRows.any { kotlin.math.abs(it - line.top) <= 24 }
    }
    return safeText.joinToString(" ") { it.text.trim() }.replace(Regex("\\s+"), " ").take(40)
      .ifBlank { "（畫面沒有可讀文字）" }
  }

  private fun detectCutleryRequirement(text: String): Boolean {
    val negative = Regex("(?:🍴\\s*(?:否|不)|(?:不要|不需要|不附)\\s*餐具|(?:餐具|cutlery|utensil)[\\s\\S]{0,32}?(?:否|不要|不需要|不附|no\\b|without))", RegexOption.IGNORE_CASE)
    if (negative.containsMatchIn(text)) return false
    val positive = Regex("(?:🍴\\s*(?:是|要)|(?:要|需要|附)\\s*餐具|(?:餐具|cutlery|utensil)[\\s\\S]{0,32}?(?:是|要|需要|附|yes\\b|with))", RegexOption.IGNORE_CASE)
    return positive.containsMatchIn(text)
  }

  private fun isMoneyOnlyLine(text: String): Boolean =
    Regex("""^(?:(?:NT|TWD)\s*)?\$\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?$|^(?:NT|TWD)\s*\$?\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?$""", RegexOption.IGNORE_CASE)
      .matches(text.trim())

  private fun isDeliveryCountMetadata(text: String): Boolean =
    Regex("""^[0-9][0-9,]*\s*(?:筆\s*訂單|orders?\b|訂單數)$""", RegexOption.IGNORE_CASE).matches(text.trim())

  private fun showNoProductsToast(lines: List<ScreenLine>) {
    Toast.makeText(applicationContext, "抓到文字：${rawTextSnippet(lines)}", Toast.LENGTH_LONG).show()
  }

  private fun hasGrandTotal(lines: List<ScreenLine>): Boolean = GRAND_TOTAL_PATTERN.containsMatchIn(lines.joinToString("\n") { it.text })

  private fun pageSignature(lines: List<ScreenLine>): String = lines.joinToString("\u001e") {
    "${it.left}|${it.text.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")}"
  }

  /** Merge viewport pages by their longest overlapping ordered run, ignoring y because scrolling moves rows. */
  private fun mergeVisiblePage(page: List<ScreenLine>) {
    if (scanLines.isEmpty()) { scanLines.addAll(page); return }
    val oldKeys = scanLines.map(::lineKey)
    val newKeys = page.map(::lineKey)
    val maxOverlap = minOf(oldKeys.size, newKeys.size, MAX_PAGE_OVERLAP)
    for (length in maxOverlap downTo 1) {
      val oldTail = oldKeys.takeLast(length)
      val start = (0..(newKeys.size - length)).firstOrNull { newKeys.subList(it, it + length) == oldTail } ?: continue
      scanLines.addAll(page.take(start))
      scanLines.addAll(page.drop(start + length))
      if (scanLines.size > MAX_SCAN_LINES) scanLines.subList(MAX_SCAN_LINES, scanLines.size).clear()
      return
    }
    scanLines.addAll(page)
    if (scanLines.size > MAX_SCAN_LINES) scanLines.subList(MAX_SCAN_LINES, scanLines.size).clear()
  }

  private fun lineKey(line: ScreenLine): String = "${line.left}|${line.text.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")}"

  private fun findMatchingOrderNode(node: AccessibilityNodeInfo, orderId: String, depth: Int = 0): AccessibilityNodeInfo? {
    if (depth > 24) return null
    val idPattern = Regex("\\b${Regex.escape(orderId)}\\b", RegexOption.IGNORE_CASE)
    val text = node.text?.toString().orEmpty()
    val description = node.contentDescription?.toString().orEmpty()
    if (idPattern.containsMatchIn(text) || idPattern.containsMatchIn(description)) return AccessibilityNodeInfo.obtain(node)
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      val match = try { findMatchingOrderNode(child, orderId, depth + 1) } finally { runCatching { child.recycle() } }
      if (match != null) return match
    }
    return null
  }

  private fun findOrderCardBounds(root: AccessibilityNodeInfo, orderId: String): Rect? {
    val match = findMatchingOrderNode(root, orderId) ?: return null
    var current: AccessibilityNodeInfo? = match
    var targetBounds: Rect? = null
    try {
      repeat(9) {
        val active = current ?: return@repeat
        val rect = Rect()
        active.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
          if (rect.width() <= screenWidthPx() * 0.98f && rect.height() <= screenHeightPx() * 0.8f) targetBounds = Rect(rect)
          if (active.isClickable) {
            if (rect.width() <= screenWidthPx() * 0.98f && rect.height() <= screenHeightPx() * 0.8f) return Rect(rect)
          }
        }
        val parent = runCatching { active.parent }.getOrNull()
        if (active !== match) runCatching { active.recycle() }
        current = parent
      }
      return targetBounds
    } finally {
      current?.let { if (it !== match) runCatching { it.recycle() } }
      runCatching { match.recycle() }
    }
  }

  private fun performOrderCardClick(root: AccessibilityNodeInfo, orderId: String, platform: String): Boolean {
    val candidate = findPreparingCards(root, platform).firstOrNull { it.orderId.equals(orderId, true) } ?: return false
    return performPreparingCardTap(root, candidate)
  }

  private fun screenWidthPx(): Int = resources.displayMetrics.widthPixels
  private fun screenHeightPx(): Int = resources.displayMetrics.heightPixels

  /** Scroll the deepest recognized vertical list first; avoid horizontal carousels and unrelated controls. */
  private fun performVerticalScrollForward(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
    if (depth > 24) return false
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      val didScroll = try { performVerticalScrollForward(child, depth + 1) } finally { runCatching { child.recycle() } }
      if (didScroll) return true
    }
    if (!node.isScrollable) return false
    val className = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
    if (className.contains("horizontal")) return false
    val verticalList = node.collectionInfo != null || listOf("scrollview", "recyclerview", "listview", "webview", "vertical").any(className::contains)
    if (!verticalList) return false
    verticalScrollTargetFound = true
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }.getOrDefault(false)
  }

  /** Swipe upward through roughly 65% of the Uber order-detail viewport, then let the caller verify the new page. */
  private fun performUberDetailSwipeUp(root: AccessibilityNodeInfo): Boolean {
    if (android.os.Build.VERSION.SDK_INT < 24 || root.packageName == null) return false
    val width = screenWidthPx()
    val height = screenHeightPx()
    if (width < 2 || height < 2) return false
    val x = width * 0.52f
    val startY = height * 0.84f
    val endY = height * 0.19f
    if (endY >= startY) return false
    val path = Path().apply {
      moveTo(x, startY)
      lineTo(x, endY)
    }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, 320L))
      .build()
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
  }

  private fun closeOrderDetailWithX(root: AccessibilityNodeInfo): Boolean {
    val closePattern = Regex("^(?:x|×|✕|✖|close|dismiss|關閉|關閉訂單)$", RegexOption.IGNORE_CASE)
    fun findCloseNode(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
      if (depth > 24) return null
      val label = listOf(node.text?.toString(), node.contentDescription?.toString())
        .filterNotNull().joinToString(" ").trim()
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      val leftTopClose = bounds.width() > 0 && bounds.height() > 0 && bounds.centerX() <= screenWidthPx() * 0.20f &&
        bounds.centerY() <= screenHeightPx() * 0.15f
      if (label.isNotBlank() && closePattern.matches(label) && leftTopClose) return AccessibilityNodeInfo.obtain(node)
      for (index in 0 until node.childCount) {
        val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
        val found = try { findCloseNode(child, depth + 1) } finally { runCatching { child.recycle() } }
        if (found != null) return found
      }
      return null
    }

    val closeNode = findCloseNode(root)
    if (closeNode != null) {
      try {
        val bounds = Rect()
        closeNode.getBoundsInScreen(bounds)
        val x = bounds.centerX().toFloat()
        val y = bounds.centerY().toFloat()
        if (bounds.width() > 0 && bounds.height() > 0 && x <= screenWidthPx() * 0.20f && y <= screenHeightPx() * 0.15f) {
          val path = Path().apply { moveTo(x, y) }
          val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 100L)).build()
          automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
          if (runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)) return true
        }
      } finally {
        runCatching { closeNode.recycle() }
      }
    }

    if (android.os.Build.VERSION.SDK_INT < 24) return false
    val x = screenWidthPx() * 0.10f
    val y = screenHeightPx() * 0.075f
    val path = Path().apply { moveTo(x, y) }
    val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 100L)).build()
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
  }

  private fun performVerticalScrollBackward(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
    if (depth > 24) return false
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      val didScroll = try { performVerticalScrollBackward(child, depth + 1) } finally { runCatching { child.recycle() } }
      if (didScroll) return true
    }
    if (!node.isScrollable) return false
    val className = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
    if (className.contains("horizontal")) return false
    val verticalList = node.collectionInfo != null || listOf("scrollview", "recyclerview", "listview", "webview", "vertical").any(className::contains)
    if (!verticalList) return false
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) }.getOrDefault(false)
  }

  private fun collect(node: AccessibilityNodeInfo, output: MutableList<ScreenLine>, depth: Int) {
    if (depth > 24 || output.size >= MAX_NODES) return
    val text = node.text?.toString()?.trim().orEmpty()
    val description = node.contentDescription?.toString()?.trim().orEmpty()
    val rect = android.graphics.Rect()
    node.getBoundsInScreen(rect)
    val value = if (text.isNotBlank()) text else description
    if (value.isNotBlank()) output += ScreenLine(value.replace('\n', ' ').take(10000), rect.left, rect.top)
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      try { collect(child, output, depth + 1) } finally { runCatching { child.recycle() } }
    }
  }

  private fun hasLoadingIndicator(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
    if (depth > 24) return false
    val className = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
    val label = listOf(node.text?.toString(), node.contentDescription?.toString())
      .filterNotNull().joinToString(" ").lowercase(Locale.ROOT)
    val loadingLabel = listOf("loading", "載入中", "正在載入", "讀取中", "請稍候", "please wait")
      .any { label.contains(it) }
    if (node.isVisibleToUser && (className.endsWith("progressbar") || loadingLabel)) return true
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      val found = try { hasLoadingIndicator(child, depth + 1) } finally { runCatching { child.recycle() } }
      if (found) return true
    }
    return false
  }

  private data class Parsed(
    val orderId: String,
    val total: Double,
    val items: JSONArray,
    val json: JSONObject,
    val totalEstimated: Boolean,
    val amountAvailable: Boolean,
    val historicalReprint: Boolean,
  )

  private fun parse(platform: String, lines: List<ScreenLine>, allowEstimatedTotal: Boolean = false): Parsed? {
    val combined = lines.joinToString("\n") { it.text }
    val orderId = findOrderId(platform, lines) ?: activeScanOrderId
    if (orderId.isBlank()) return null
    if (platform == "uber" && !orderId.uppercase(Locale.ROOT).matches(Regex("[A-Z0-9]{5}"))) return null
    if (isNonOrderScreen(combined)) return null
    val historicalReprint = HISTORICAL_STATUS_PATTERN.containsMatchIn(combined)
    val cutleryRequired = detectCutleryRequirement(combined)

    val feeTerms = listOf("小計", "總計", "合計", "應收", "total", "subtotal", "delivery fee", "service fee", "platform fee", "運費", "服務費", "平台費", "折扣", "discount", "tax")
    val itemPrefix = Regex("""^\s*(\d+)\s*[xX×]\s*(.+?)\s*$""", RegexOption.IGNORE_CASE)
    val itemSuffix = Regex("""^\s*(.+?)\s*[xX×]\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    val quantityOnly = Regex("""^\s*(\d+)\s*[xX×]\s*$""", RegexOption.IGNORE_CASE)
    val trailingItemPrice = Regex("""\s+(?:NT\s*)?\$\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?\s*$""", RegexOption.IGNORE_CASE)
    val items = JSONArray()
    var lastItem: JSONObject? = null
    var lastItemContentTop: Int? = null
    var pendingModifierGroup: String? = null
    var noteParts = mutableListOf<String>()
    var awaitingNoteText = false
    var awaitingNoteGroup = ""
    var splitQuantityPending: Int? = null
    var splitQuantityPendingTop: Int? = null

    fun appendItem(quantity: Int, name: String, left: Int, top: Int): Boolean {
      val normalizedName = name.replace(trailingItemPrice, "").trim()
      if (quantity <= 0 || normalizedName.isBlank() || normalizedName.length > 120 || isDeliveryUiNoise(normalizedName) ||
        (platform == "uber" && isUberDetailUiNoise(normalizedName))) return false
      val item = JSONObject().put("id", "delivery-${items.length()}").put("productId", "delivery-${items.length()}")
        .put("name", normalizedName).put("quantity", quantity).put("unitPrice", 0).put("price", 0)
        .put("customizations", JSONArray()).put("choices", JSONArray()).put("modifiers", JSONArray())
      items.put(item)
      lastItem = item
      lastItemContentTop = top
      pendingModifierGroup = null
      awaitingNoteText = false
      awaitingNoteGroup = ""
      return true
    }

    fun appendModifier(group: String, name: String, line: ScreenLine) {
      val item = lastItem ?: return
      val normalizedGroup = group.trim()
      val normalizedName = name.trim()
      if (normalizedName.isBlank()) return
      val customizations = item.getJSONArray("customizations")
      if ((0 until customizations.length()).any { index ->
          val existing = customizations.optJSONObject(index) ?: return@any false
          existing.optString("group") == normalizedGroup && existing.optString("name") == normalizedName
        }) return
      val customization = JSONObject().put("group", normalizedGroup).put("groupId", "delivery-modifier")
        .put("name", normalizedName).put("optionId", "delivery-${customizations.length()}").put("price", 0).put("quantity", 1)
      customizations.put(customization)
      item.getJSONArray("choices").put(JSONObject(customization.toString()))
      item.getJSONArray("modifiers").put(JSONObject().put("group", normalizedGroup).put("name", normalizedName)
        .put("left", line.left).put("top", line.top))
      lastItemContentTop = line.top
    }

    lines.forEach { line ->
      val normalized = line.text.trim()
      val lower = normalized.lowercase(Locale.ROOT)
      if (normalized.isBlank()) return@forEach
      if (isDeliveryUiNoise(normalized) || (platform == "uber" && (isUberCaptureNoise(normalized) || isUberDetailUiNoise(normalized)))) {
        splitQuantityPending = null
        splitQuantityPendingTop = null
        pendingModifierGroup = null
        awaitingNoteText = false
        awaitingNoteGroup = ""
        return@forEach
      }
      val split = quantityOnly.matchEntire(normalized)
      if (split != null) {
        splitQuantityPending = split.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
        splitQuantityPendingTop = line.top
        return@forEach
      }
      if (splitQuantityPending != null) {
        val pendingTop = splitQuantityPendingTop
        if (pendingTop == null || kotlin.math.abs(line.top - pendingTop) > SPLIT_ITEM_VERTICAL_GAP_MAX_PX) {
          splitQuantityPending = null
          splitQuantityPendingTop = null
        }
      }
      if (splitQuantityPending != null) {
        if (isMoneyOnlyLine(normalized) || isDeliveryCountMetadata(normalized)) return@forEach
        val isStructuralText = feeTerms.any { lower.contains(it) } ||
          listOf("備註", "note", "special request", "餐具", "cutlery", "utensil", "🍴").any { lower.contains(it) }
        if (!isStructuralText && !normalized.matches(Regex("[#•·\\d\\s.,:/-]+"))) {
          appendItem(splitQuantityPending!!, normalized, line.left, line.top)
          splitQuantityPending = null
          splitQuantityPendingTop = null
          return@forEach
        }
        splitQuantityPending = null
        splitQuantityPendingTop = null
      }
      val mentionsCutlery = listOf("餐具", "cutlery", "utensil", "🍴").any { lower.contains(it) }
      if (mentionsCutlery) return@forEach
      val noteMatch = Regex("(?:客人備註|顧客備註|備註|special\\s*request|note)\\s*[:：]?\\s*(.*)", RegexOption.IGNORE_CASE).find(normalized)
      if (noteMatch != null) {
        val inlineNote = noteMatch.groupValues.getOrNull(1).orEmpty().trim()
        val orderLevelNote = ORDER_LEVEL_NOTE_PATTERN.containsMatchIn(normalized) || lastItem == null
        awaitingNoteGroup = if (orderLevelNote) "訂單備註" else "商品備註"
        if (inlineNote.isNotBlank()) {
          if (orderLevelNote) noteParts += inlineNote else appendModifier("商品備註", inlineNote, line)
        }
        awaitingNoteText = true
        pendingModifierGroup = null
        return@forEach
      }
      if (awaitingNoteText) {
        val beginsNextItem = itemPrefix.matches(normalized) || itemSuffix.matches(normalized) || quantityOnly.matches(normalized)
        val beginsNewSection = isModifierGroupHeader(normalized) || lower.contains("商品明細") || lower.contains("order details")
        if (!beginsNextItem && !beginsNewSection && normalized.isNotBlank() && !feeTerms.any { lower.contains(it) } &&
          !Regex("(?:NT\\s*)?\\$\\s*[0-9]", RegexOption.IGNORE_CASE).containsMatchIn(normalized)) {
          if (awaitingNoteGroup == "商品備註" && lastItem != null) appendModifier("商品備註", normalized, line)
          else noteParts += normalized
          pendingModifierGroup = null
          return@forEach
        }
        awaitingNoteText = false
        awaitingNoteGroup = ""
      }
      if (feeTerms.any { lower.contains(it) }) return@forEach
      val prefix = itemPrefix.matchEntire(normalized)
      val suffix = itemSuffix.matchEntire(normalized)
      if (prefix != null || suffix != null) {
        val match = prefix ?: suffix!!
        val quantity = (if (prefix != null) match.groupValues[1] else match.groupValues[2]).toIntOrNull() ?: return@forEach
        val name = (if (prefix != null) match.groupValues[2] else match.groupValues[1]).trim()
        appendItem(quantity, name, line.left, line.top)
        return@forEach
      }
      val quotedNote = extractQuotedDeliveryNote(normalized)
      if (!quotedNote.isNullOrBlank()) {
        if (lastItem != null && !ORDER_LEVEL_NOTE_PATTERN.containsMatchIn(normalized)) appendModifier("商品備註", quotedNote, line)
        else noteParts += quotedNote
        awaitingNoteText = false
        awaitingNoteGroup = ""
        pendingModifierGroup = null
        return@forEach
      }
      if (lastItem != null && isModifierGroupHeader(normalized)) {
        pendingModifierGroup = normalized.trim().removeSuffix("：").removeSuffix(":")
        return@forEach
      }
      if (lastItem != null && pendingModifierGroup != null) {
        if (isMoneyOnlyLine(normalized) || isDeliveryCountMetadata(normalized)) return@forEach
        appendModifier(pendingModifierGroup!!, normalized, line)
        return@forEach
      }
      val isNearbyStandaloneUberNote = platform == "uber" && lastItem != null &&
        lastItemContentTop?.let { line.top >= it && line.top - it <= ITEM_COUNT_NEARBY_PX } == true &&
        normalized.length <= 1500 && !ITEM_COUNT_PATTERN.containsMatchIn(normalized) &&
        !ORDER_LEVEL_NOTE_PATTERN.containsMatchIn(normalized) && !isMoneyOnlyLine(normalized) &&
        !isDeliveryCountMetadata(normalized) && !feeTerms.any { lower.contains(it) } &&
        !Regex("(?:NT\\s*)?\\$\\s*[0-9]", RegexOption.IGNORE_CASE).containsMatchIn(normalized) &&
        !itemPrefix.matches(normalized) && !itemSuffix.matches(normalized) && !quantityOnly.matches(normalized) &&
        !isModifierGroupHeader(normalized) && !normalized.matches(Regex("[#•·\\d\\s.,:/-]+"))
      if (lastItem != null && (looksLikeModifier(normalized) || isNearbyStandaloneUberNote)) {
        val labelValue = normalized.split(Regex("[:：]"), limit = 2)
        if (isNearbyStandaloneUberNote && !looksLikeModifier(normalized)) appendModifier("商品備註", normalized, line)
        else if (labelValue.size == 2) appendModifier(labelValue[0], labelValue[1], line)
        else appendModifier("", normalized, line)
      }
    }
    if (items.length() == 0) return null

    val displayedTotal = extractBottomAmount(lines, allowSubtotalFallback = platform != "uber")
    val amountAvailable = displayedTotal != null
    val total = displayedTotal ?: 0.0
    val totalEstimated = !amountAvailable
    val notes = noteParts.distinct().joinToString("；")
    if (notes.length > MAX_DELIVERY_NOTE_CHARS) {
      Log.w(TAG, "Order ${orderId.takeLast(5)} note text exceeded the safe capture limit; refusing to silently truncate it")
      return null
    }
    val json = JSONObject().put("platform", platform).put("platformOrderId", orderId).put("items", items)
      .put("total", total).put("totalEstimated", totalEstimated).put("amountAvailable", amountAvailable)
      .put("cutleryRequired", cutleryRequired)
      .put("note", notes).put("historicalReprint", historicalReprint).put("reprintFlag", historicalReprint)
    return Parsed(orderId, total, items, json, totalEstimated, amountAvailable, historicalReprint)
  }

  /** Prefer the last visible grand-total row; subtotal fallback is caller-controlled. */
  private fun extractBottomAmount(lines: List<ScreenLine>, allowSubtotalFallback: Boolean = true): Double? {
    val grandTotal = Regex("訂單總額|訂單金額|總計|應收|order\\s*total|(?<!sub)\\btotal\\b", RegexOption.IGNORE_CASE)
    val subtotal = Regex("訂單小計|小計|sub\\s*total|\\bsubtotal\\b", RegexOption.IGNORE_CASE)
    val amount = Regex("(?:NT\\s*)?\\$?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)", RegexOption.IGNORE_CASE)

    fun findRows(labelPattern: Regex): List<Pair<Int, Double>> {
      val rows = mutableListOf<Pair<Int, Double>>()
      lines.forEachIndexed { index, line ->
        val match = labelPattern.find(line.text) ?: return@forEachIndexed
        val inline = amount.find(line.text.substring(match.range.last + 1))?.groupValues?.getOrNull(1)
          ?.replace(",", "")?.toDoubleOrNull()
        if (inline != null) {
          rows += index to inline
          return@forEachIndexed
        }
        val nearby = ((index - 8).coerceAtLeast(0)..(index + 8).coerceAtMost(lines.lastIndex))
          .filter { it != index && kotlin.math.abs(lines[it].top - line.top) <= 120 }
          .filter { candidateIndex ->
            val candidateText = lines[candidateIndex].text.trim()
            !grandTotal.containsMatchIn(candidateText) && !subtotal.containsMatchIn(candidateText) &&
              (candidateText.contains('$') || candidateText.matches(Regex("(?:NT\\s*)?\\$?\\s*[0-9][0-9,]*(?:\\.[0-9]{1,2})?", RegexOption.IGNORE_CASE)))
          }
          .mapNotNull { candidateIndex ->
            val parsed = amount.find(lines[candidateIndex].text)?.groupValues?.getOrNull(1)
              ?.replace(",", "")?.toDoubleOrNull() ?: return@mapNotNull null
            Triple(candidateIndex, kotlin.math.abs(lines[candidateIndex].top - line.top), parsed)
          }
          .minWithOrNull(compareBy<Triple<Int, Int, Double>> { it.second }.thenBy { kotlin.math.abs(it.first - index) })
        nearby?.let { rows += index to it.third }
      }
      return rows
    }

    val total = findRows(grandTotal).lastOrNull()?.second
    return total ?: if (allowSubtotalFallback) findRows(subtotal).lastOrNull()?.second else null
  }

  private fun isNonOrderScreen(text: String): Boolean {
    val normalized = text.lowercase(Locale.ROOT)
    return listOf("登入", "sign in", "password", "dashboard", "沒有新訂單", "no new orders").any { normalized.contains(it) }
  }

  private fun isDeliveryUiNoise(text: String): Boolean =
    Regex("未接受|您並未接受此訂單|不會獲得這筆訂單的費用|過去曾訂購|取得協助|get\\s+help|help\\s+center|評分期限已過|取餐後|(?:外送員|配送員).{0,12}(?:評分|評價)|\\d+\\s*筆\\s*訂單|rate\\s+(?:your\\s+)?(?:courier|delivery)|leave\\s+(?:a\\s+)?rating|how\\s+was\\s+(?:your\\s+)?order", RegexOption.IGNORE_CASE)
      .containsMatchIn(text.trim())

  private fun isUberCourierMapNoise(text: String): Boolean =
    Regex("外送員|配送員|外送夥伴|騎手|司機|courier|delivery\\s*partner|\\brider\\b|\\bdriver\\b|地圖|導航|google\\s*maps?|\\bmap(?:\\s*view)?\\b|預計.{0,8}(?:抵達|到達|送達)|(?:抵達|到達)時間|\\beta\\b|\\b[0-9]+\\s*(?:min|mins|minutes?)\\s*(?:away|left)\\b", RegexOption.IGNORE_CASE)
      .containsMatchIn(text.trim())

  private fun isUberCaptureNoise(text: String): Boolean = isUberCourierMapNoise(text) ||
    Regex("通知|提醒|公告|notification|announcement|internet\\s+(?:connection|warning)|網路(?:提醒|警告|異常)|連線提醒", RegexOption.IGNORE_CASE)
      .containsMatchIn(text.trim())

  private fun isUberDetailUiNoise(text: String): Boolean =
    Regex("調整訂單|已備妥|已備好|準備中|備餐中|mark\\s+as\\s+ready|\\bready\\b|\\bpreparing\\b", RegexOption.IGNORE_CASE)
      .containsMatchIn(text.trim())

  private fun isModifierGroupHeader(text: String): Boolean {
    val normalized = text.trim().removeSuffix("：").removeSuffix(":")
    return normalized.length <= 40 && Regex("(?:選項|選擇|口味|甜度|冰塊|冰度|辣度|醬料|配料|加料|加購|份量|大小|溫度)$")
      .containsMatchIn(normalized)
  }

  private fun extractQuotedDeliveryNote(text: String): String? {
    val start = text.indexOfFirst { it == '「' || it == '『' || it == '“' || it == '"' }
    if (start < 0 || start + 1 >= text.length) return null
    val closing = when (text[start]) { '「' -> '」'; '『' -> '』'; '“' -> '”'; else -> '"' }
    val content = text.substring(start + 1).substringBefore(closing).trim()
    return content.takeIf { it.isNotBlank() }?.take(1500)
  }

  private fun looksLikeModifier(text: String): Boolean {
    val lower = text.lowercase(Locale.ROOT)
    return !Regex("(?:^|\\s)\\d+\\s*[x×]").containsMatchIn(text) &&
      !Regex("(?:NT\\s*\\$|\\$)\\s*[0-9]").containsMatchIn(text) &&
      listOf("備註", "note", "客製", "辣", "甜", "糖", "冰", "加", "少", "不要", "餐具", "cutlery", "sauce", "without").any { lower.contains(it) }
  }

  companion object {
    @Volatile private var activeService: DeliveryOrderAccessibilityService? = null
    @Volatile private var lastDeliveryScreenPackage: String = ""
    @Volatile private var lastDeliveryScreenEventAt: Long = 0L

    fun isDeliveryScreenRecent(): Boolean {
      val lastEvent = lastDeliveryScreenEventAt
      return activeService != null && lastDeliveryScreenPackage in setOf("com.ubercab.eats.merchant", "com.global.foodpanda.vendor") &&
        lastEvent > 0L && android.os.SystemClock.elapsedRealtime() - lastEvent <= 15_000L
    }

    fun notifyManualCapturePrintResult(context: Context, platform: String, platformOrderId: String, success: Boolean): Boolean {
      val service = activeService ?: return false
      if (service.applicationContext.packageName != context.applicationContext.packageName ||
        platform !in setOf("uber", "foodpanda") || platformOrderId.isBlank()) return false
      service.handler.post { service.handleManualCapturePrintResult(platform, platformOrderId, success) }
      return true
    }

    fun notifyDeliveryNativePrintCompleted(context: Context, platform: String, platformOrderId: String, success: Boolean): Boolean {
      val service = activeService ?: return false
      if (service.applicationContext.packageName != context.applicationContext.packageName ||
        platform !in setOf("uber", "foodpanda") || platformOrderId.isBlank()) return false
      service.handler.post {
        if (success) {
          service.markPrintedOrder(platform, platformOrderId)
          service.markCompletedDetailOrder(platform, platformOrderId)
        }
        else {
          service.unmarkCompletedDetailOrder(platform, platformOrderId)
          if (platform == "uber") service.unmarkPrintedOrder(platform, platformOrderId)
        }
        if (service.pendingAutoReturnPlatform == platform &&
          service.pendingAutoReturnPlatformOrderId.equals(platformOrderId, ignoreCase = true) &&
          !service.pendingManualCapturePrint) {
          service.handler.removeCallbacks(service.autoReturnPollRunnable)
          if (success) {
            service.scheduleSingleSafeReturn(platform, platformOrderId)
          } else {
            val shouldRelease = service.openedByAutoClick
            service.clearPendingAutoReturn()
            if (shouldRelease) service.releaseAutoOpenAttempt(service.autoReturnListSettle(platform))
          }
        }
      }
      return true
    }

    fun requestManualCapture(context: Context): Boolean {
      val service = activeService ?: return false
      if (service.applicationContext.packageName != context.applicationContext.packageName) return false
      if (service.manualCaptureActive || service.manualCaptureQueued.get()) return true
      service.handler.removeCallbacks(service.captureRunnable)
      service.resetScan()
      service.expectedItemCounts.clear()
      service.expectedCountWarningOrderId = ""
      if (!service.manualCaptureQueued.compareAndSet(false, true)) return false
      service.capturePending.set(true)
      service.handler.postDelayed(service.captureRunnable, NOTIFICATION_CAPTURE_DELAY_MS)
      return true
    }

    fun requestNotificationTest(context: Context): Boolean {
      val service = activeService ?: return false
      if (service.applicationContext.packageName != context.applicationContext.packageName) return false
      if (!service.notificationTestQueued.compareAndSet(false, true)) return false
      service.handler.removeCallbacks(service.notificationTestTimeout)
      service.handler.postDelayed(service.notificationTestTimeout, NOTIFICATION_TEST_RETURN_TIMEOUT_MS)
      return true
    }

    private const val TAG = "OrangePOSDeliveryCapture"
    private const val MAX_NODES = 1500
    private const val SPLIT_ITEM_VERTICAL_GAP_MAX_PX = 44
    private const val MAX_SCROLL_PAGES = 30
    private const val MAX_NO_PROGRESS_PAGES = 2
    private const val MAX_SCAN_LINES = 12000
    private const val MAX_DELIVERY_NOTE_CHARS = 20_000
    private const val MAX_PAGE_OVERLAP = 24
    private const val MIN_SCREEN_DWELL_MS = 200L
    private const val SCROLL_RENDER_DELAY_MS = 2000L
    private const val NOTIFICATION_CAPTURE_DELAY_MS = 800L
    private const val SCAN_SESSION_TIMEOUT_MS = 15000L
    private const val STANDALONE_ID_TOP_BAND_PX = 260
    private const val NOTIFICATION_TEST_RETURN_TIMEOUT_MS = 5000L
    private const val HISTORICAL_REPRINT_COOLDOWN_MS = 24L * 60 * 60 * 1000
    private const val AUTO_ACCEPT_DETAIL_DELAY_MS = 2000L
    private const val AUTO_ACCEPT_WAKE_DELAY_MS = 2000L
    private const val PERIODIC_DELIVERY_SCAN_INTERVAL_MS = 800L
    private const val MANUAL_INTERACTION_PAUSE_MS = 5000L
    private const val AUTO_INTERACTION_SUPPRESSION_MS = 1500L
    private const val AUTO_CLICK_DEDUPE_MS = 1500L
    private const val AUTO_CLICK_HISTORY_MS = 60_000L
    private const val CLICK_OPEN_VERIFY_TIMEOUT_MS = 2500L
    private const val AUTO_PRINT_POLL_INTERVAL_MS = 500L
    private const val AUTO_PRINT_STATUS_TIMEOUT_MS = 90_000L
    private const val SAFE_AUTO_RETURN_DELAY_MS = 1200L
    private const val LIST_STABILITY_WAIT_MS = 2500L
    private const val SAFE_BACK_FALLBACK_VERIFY_MS = 800L
    private const val COMPLETED_DETAIL_RETENTION_MS = 12L * 60 * 60 * 1000
    private const val DELIVERY_COMPLETED_DETAILS_PREFS = "delivery_completed_details"
    private const val DELIVERY_COMPLETED_DETAILS_KEY = "completed_detail_order_ids_v1"
    private const val AUTO_RETURN_AFTER_PRINT_DELAY_MS = 500L
    private const val AUTO_RETURN_RETRY_DELAY_MS = 500L
    private const val AUTO_RETURN_LIST_SETTLE_MS = 2000L
    private const val INITIAL_UBER_CAPTURE_DELAY_MS = 200L
    private const val UBER_DETAIL_TRIGGER_DELAY_MS = 200L
    private const val UBER_DETAIL_SCROLL_DELAY_MS = 500L
    private const val UBER_LIST_RETURN_SETTLE_MS = 200L
    private const val UBER_X_CLOSE_VERIFY_MS = 1000L
    private const val UBER_BACK_VERIFY_TIMEOUT_MS = 2000L
    private const val AUTO_OPEN_DETAIL_VERIFY_DELAY_MS = 2000L
    private const val DETAIL_VERIFY_POLL_MS = 500L
    private const val DETAIL_STABLE_POLL_COUNT = 2
    private const val DETAIL_OPEN_WATCHDOG_MS = 8_000L
    private const val DETAIL_CONTENT_LOAD_TIMEOUT_MS = 120_000L
    private const val UBER_DETAIL_CONTENT_LOAD_TIMEOUT_MS = 4500L
    private const val UBER_DETAIL_OPEN_WATCHDOG_MS = 500L
    private const val UBER_SCAN_SESSION_TIMEOUT_MS = 3500L
    private const val UBER_PERIODIC_SCAN_INTERVAL_MS = 400L
    private const val UBER_AUTO_OPEN_RETRY_INTERVAL_MS = 500L
    private const val UBER_SKIPPED_COOLDOWN_MS = 8000L
    private const val UBER_MAX_AUTO_OPEN_ATTEMPTS = 3
    private const val UBER_DETAIL_VERIFY_POLL_MS = 200L
    private const val UBER_CLICK_OPEN_VERIFY_TIMEOUT_MS = 3500L
    private const val UBER_AUTO_PRINT_POLL_INTERVAL_MS = 200L
    private const val UBER_AUTO_PRINT_STATUS_TIMEOUT_MS = 12_000L
    private const val UBER_AUTO_RETURN_AFTER_PRINT_DELAY_MS = 200L
    private const val UBER_AUTO_CAPTURE_RETURN_DELAY_MS = 700L
    private const val UBER_AUTO_RETURN_RETRY_DELAY_MS = 200L
    private const val UBER_LIST_SCROLL_RENDER_DELAY_MS = 400L
    private const val UBER_LIST_IDLE_POLL_INTERVAL_MS = 400L
    private const val UBER_AUTO_ACCEPT_MARKER_BAND_DP = 420
    private const val UBER_AUTO_ACCEPT_MARKER_LEFT_RATIO = 0.55f
    private const val UBER_BOTTOM_ACTION_TOP_RATIO = 0.62f
    private const val AUTO_OPEN_RETRY_INTERVAL_MS = 15_000L
    private const val READINESS_ALERT_DELAY_MS = 20_000L
    private const val CUSTOMER_NAME_NEARBY_PX = 110
    private const val AUTO_OPEN_MAX_SCREEN_X_RATIO = 0.65f
    private const val LIST_SCROLL_RENDER_DELAY_MS = 800L
    private const val LIST_IDLE_POLL_DELAY_MS = 800L
    private const val MAX_LIST_NO_PROGRESS_PAGES = 2
    private const val PRINT_DEDUPE_WINDOW_MS = 24L * 60 * 60 * 1000
    private const val ITEM_COUNT_NEARBY_PX = 110
    private const val TAB_COUNT_NEARBY_PX = 70
    private const val TAB_TOP_BAND_DP = 420
    private const val TAB_SWITCH_COOLDOWN_MS = 5000L
    private const val ORDER_CARD_TAP_DURATION_MS = 80L
    private val RESERVED_TOP_LABELS = setOf("TOTAL", "ORDER", "READY", "PAID", "CLOSE", "PICKU")
    private val GRAND_TOTAL_PATTERN = Regex("訂單總額|訂單金額|總計|應收|order\\s*total|(?<!sub)\\btotal\\b", RegexOption.IGNORE_CASE)
    private val HISTORICAL_STATUS_PATTERN = Regex("已完成|已送達|已取餐|\\bcompleted\\b|\\bdelivered\\b|\\bpicked\\s*up\\b", RegexOption.IGNORE_CASE)
    private val HISTORICAL_LIST_PATTERN = Regex("已完成|已送達|已取餐|歷史訂單|歷史紀錄|\\bhistory\\b|\\bcompleted\\b|\\bdelivered\\b", RegexOption.IGNORE_CASE)
    private val SAFE_DETAIL_PAGE_PATTERN = Regex("調整訂單|標記為已備妥|已備妥|小計|總計|subtotal|order\\s*total", RegexOption.IGNORE_CASE)
    private val MERCHANT_WINDOW_CUE_PATTERN = Regex("準備中|備餐中|已備妥|自動接受|自動接單|調整訂單|新訂單|\\bpreparing\\b|\\bready\\b|auto\\s*[- ]?accept|order\\s*details?", RegexOption.IGNORE_CASE)
    private val BACK_BUTTON_PATTERN = Regex("關閉|close|[✕×]|返回|上一頁|上一页|navigate\\s+up|\\bback\\b", RegexOption.IGNORE_CASE)
    private val NEW_ORDER_TAB_PATTERN = Regex("新訂單|\\bnew\\s*orders?\\b", RegexOption.IGNORE_CASE)
    private val PREPARING_LIST_PATTERN = Regex("準備中|備餐中|\\bpreparing\\b", RegexOption.IGNORE_CASE)
    private val PREPARING_TAB_PATTERN = Regex("準備中|備餐中|\\bpreparing\\b", RegexOption.IGNORE_CASE)
    private val READY_TAB_PATTERN = Regex("已備妥|\\bready\\b", RegexOption.IGNORE_CASE)
    private val PREPARING_READY_PATTERN = Regex("即將\\s*(?:備妥|備好|完成)|預計\\s*(?:備妥|備好)|備妥時間|\\bready\\s*soon\\b", RegexOption.IGNORE_CASE)
    private val UBER_UPCOMING_READY_PATTERN = Regex("即將\\s*備妥", RegexOption.IGNORE_CASE)
    private val UBER_GREY_PREPARING_PATTERN = Regex("即將\\s*(?:備妥|備好)|準備中|備餐中|\\bpreparing\\b", RegexOption.IGNORE_CASE)
    private val UBER_AUTO_ACCEPT_MARKER_PATTERN = Regex("自動接受|自動接單|auto\\s*[- ]?accept(?:ance|ing)?", RegexOption.IGNORE_CASE)
    private val UBER_ACCEPT_BUTTON_PATTERN = Regex("^(?:接受(?:訂單)?|接單|accept(?:\\s+order)?)$", RegexOption.IGNORE_CASE)
    private val UBER_READY_BUTTON_PATTERN = Regex("^(?:已備妥|已備好|mark\\s+as\\s+ready|ready)$", RegexOption.IGNORE_CASE)
    private val GREEN_NEW_ORDER_PATTERN = Regex("(?:\\d+\\s*)?個新訂單|新訂單|請在[\\s\\S]{0,40}?分鐘內接受|^\\s*新\\s*$", RegexOption.IGNORE_CASE)
    private val PREPARING_COUNT_PATTERN = Regex("(?:準備中|備餐中|preparing)\\s*[（(]?\\s*(\\d{1,2})\\s*[）)]?", RegexOption.IGNORE_CASE)
    private val ITEM_COUNT_PATTERN = Regex("(\\d{1,3})\\s*(?:件\\s*(?:商品|品項|個商品)|items?\\b)", RegexOption.IGNORE_CASE)
    private val ORDER_LEVEL_NOTE_PATTERN = Regex("整單備註|訂單備註|整筆備註|order\\s*(?:level\\s*)?note|order\\s*special\\s*request", RegexOption.IGNORE_CASE)
    private val ORDER_ITEM_PREFIX_PATTERN = Regex("^\\s*\\d+\\s*[xX×]\\s*.+$")
    private val ORDER_ITEM_SUFFIX_PATTERN = Regex("^\\s*.+\\s*[xX×]\\s*\\d+\\s*$")
  }
}
