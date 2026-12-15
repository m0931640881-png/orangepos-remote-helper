package com.orangepos.nativehelper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.facebook.react.HeadlessJsTaskService
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Reads the two supported merchant applications and scrolls only their vertical order lists. */
class DeliveryOrderAccessibilityService : AccessibilityService() {
  private data class ScreenLine(val text: String, val left: Int, val top: Int)
  private data class PreparingCard(val platform: String, val orderId: String, val customerName: String, val idBounds: Rect)
  private data class CardText(val text: String, val bounds: Rect)
  private val handler = Handler(Looper.getMainLooper())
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
  private var manualFallbackDispatched = false
  private var scanPageCount = 0
  private var scanNoProgressCount = 0
  private var lastPageSignature = ""
  private var scanLastTouchedAt = 0L
  private var verticalScrollTargetFound = false
  private var lastHistoricalPrintOrderId = ""
  private var lastHistoricalPrintAt = 0L
  private var manualOperationPauseUntil = 0L
  private var automatedInteractionSuppressUntil = 0L
  private var captureNotBeforeAt = 0L
  private var activeListOrderId = ""
  private val recentAutomaticClicks = mutableMapOf<String, Long>()
  private var preparingListTopSignature = ""
  private var preparingListLastSignature = ""
  private var preparingListIdleSignature = ""
  private var preparingListNoProgressCount = 0
  private var returningPreparingListToTop = false
  private var lastPreparingTabSwitchAt = 0L
  private var activeAutoOpenKey = ""
  private var activeAutoOpenCustomer = ""
  private var activeAutoOpenStartedAt = 0L
  private var activeAutoOpenVerified = false
  private val autoOpenAttempts = mutableMapOf<String, Int>()
  private val autoOpenLastAttemptAt = mutableMapOf<String, Long>()
  private val preparingCardQueue = mutableListOf<PreparingCard>()
  private val readinessSince = mutableMapOf<String, Long>()
  private val readinessAlerts = mutableMapOf<String, Runnable>()
  private val detailVerifyRunnable = Runnable { verifyOpenedOrderDetail() }
  private val detailWatchdogRunnable = Runnable { handleOpenedOrderWatchdog() }
  private var pendingAutoReturnOrderId = ""
  private var pendingAutoReturnPlatformOrderId = ""
  private var pendingAutoReturnPlatform = ""
  private var pendingAutoReturnStartedAt = 0L
  private val expectedItemCounts = mutableMapOf<String, Int>()
  private var expectedCountWarningOrderId = ""
  private val autoReturnPollRunnable = Runnable { pollForSuccessfulAutoPrint() }
  private val autoReturnBackRunnable = Runnable { returnToPreparingListAfterPrint() }
  private val periodicDeliveryInspectionRunnable = Runnable { inspectDeliveryScreenPeriodically() }

  private fun platformForPackage(packageName: String): String? {
    val normalized = packageName.lowercase(Locale.ROOT)
    return when {
      normalized.contains("foodpanda") -> "foodpanda"
      normalized.contains("uber") || normalized.contains("ubercab") -> "uber"
      else -> null
    }
  }

  private fun deliveryWindowRoot(): AccessibilityNodeInfo? {
    val visibleWindows = runCatching { windows }.getOrDefault(emptyList())
    var selectedRoot: AccessibilityNodeInfo? = null
    var selectedFocused = false
    for (window in visibleWindows) {
      val root = runCatching { window.root }.getOrNull()
      val focused = runCatching { window.isFocused }.getOrDefault(false)
      runCatching { window.recycle() }
      if (root == null) continue
      val packageName = root.packageName?.toString().orEmpty()
      if (platformForPackage(packageName) == null) {
        runCatching { root.recycle() }
        continue
      }
      if (selectedRoot == null || (focused && !selectedFocused)) {
        selectedRoot?.let { runCatching { it.recycle() } }
        selectedRoot = root
        selectedFocused = focused
      } else {
        runCatching { root.recycle() }
      }
    }
    return selectedRoot
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    activeService = this
    runCatching {
      serviceInfo = serviceInfo.apply {
        packageNames = allowedPackages.toTypedArray()
        eventTypes = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
          AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or AccessibilityEvent.TYPE_VIEW_SCROLLED
        notificationTimeout = 0
      }
    }.onFailure { Log.w(TAG, "Could not apply delivery accessibility filters", it) }
    handler.removeCallbacks(periodicDeliveryInspectionRunnable)
    handler.postDelayed(periodicDeliveryInspectionRunnable, PERIODIC_DELIVERY_SCAN_INTERVAL_MS)
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    val packageName = event?.packageName?.toString() ?: return
    if (packageName !in allowedPackages) return
    val now = android.os.SystemClock.elapsedRealtime()
    val isUserInteraction = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
      event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED || event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
    if (isUserInteraction && now >= automatedInteractionSuppressUntil) {
      manualOperationPauseUntil = now + MANUAL_INTERACTION_PAUSE_MS
      handler.removeCallbacks(captureRunnable)
      handler.removeCallbacks(autoReturnBackRunnable)
      capturePending.set(true)
      handler.postDelayed(captureRunnable, MANUAL_INTERACTION_PAUSE_MS)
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
    val eventText = event.text?.joinToString(" ").orEmpty() + " " + event.contentDescription?.toString().orEmpty()
    val wakeNow = platform == "uber" && isAutoAcceptEnabled() &&
      (hasGreenNewOrderWake(eventText) || (PREPARING_LIST_PATTERN.containsMatchIn(eventText) && extractPreparingCountFromText(eventText) > 0))
    val captureDelay = if (wakeNow) AUTO_ACCEPT_WAKE_DELAY_MS else if (platform == "uber" && isAutoAcceptEnabled()) AUTO_ACCEPT_DETAIL_DELAY_MS else 500L
    scheduleCapture(captureDelay)
  }

  private fun inspectDeliveryScreenPeriodically() {
    if (activeService !== this) return
    try {
      val root = deliveryWindowRoot()
      if (root != null) {
        try {
          val platform = platformForPackage(root.packageName?.toString().orEmpty())
          if (platform != null && LocalStore(applicationContext).deliveryPlatformEnabled(platform) &&
            (isAutoOpenDeliveryDetailsEnabled() || (platform == "uber" && isAutoAcceptEnabled()))) {
            val lines = mutableListOf<ScreenLine>()
            collect(root, lines, 0)
            val text = lines.joinToString(" ") { it.text }
            val historical = HISTORICAL_LIST_PATTERN.containsMatchIn(text)
            val preparing = PREPARING_LIST_PATTERN.containsMatchIn(text)
            val wake = platform == "uber" && (hasGreenNewOrderWake(text) || extractPreparingTabCount(lines) > 0)
            if (!historical && (preparing || wake || pendingAutoReturnPlatformOrderId.isNotBlank())) {
              scheduleCapture(if (wake) AUTO_ACCEPT_WAKE_DELAY_MS else AUTO_OPEN_DETAIL_VERIFY_DELAY_MS)
            }
          }
        } finally {
          runCatching { root.recycle() }
        }
      }
    } catch (error: Exception) {
      Log.w(TAG, "Periodic delivery order inspection failed safely", error)
    } finally {
      if (activeService === this) handler.postDelayed(periodicDeliveryInspectionRunnable, PERIODIC_DELIVERY_SCAN_INTERVAL_MS)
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
    handler.removeCallbacks(captureRunnable)
    handler.removeCallbacks(notificationTestTimeout)
    handler.removeCallbacks(autoReturnPollRunnable)
    handler.removeCallbacks(autoReturnBackRunnable)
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
    handler.removeCallbacks(captureRunnable)
    handler.removeCallbacks(notificationTestTimeout)
    handler.removeCallbacks(autoReturnPollRunnable)
    handler.removeCallbacks(autoReturnBackRunnable)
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
      val pkg = root.packageName?.toString() ?: ""
      val platform = platformForPackage(pkg)
      if (platform == null) {
        if (manual) finishManualCapture("請回到 Uber Eats 或 foodpanda 訂單明細畫面後再補印。")
        resetScan(); return
      }
      if (!manual && !LocalStore(applicationContext).deliveryPlatformEnabled(platform)) { resetScan(); return }
      if (activeScanOrderId.isNotBlank() && android.os.SystemClock.uptimeMillis() - scanLastTouchedAt > SCAN_SESSION_TIMEOUT_MS) {
        val keepManualCapture = manualCaptureActive
        resetScan()
        manualCaptureActive = keepManualCapture
      }
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      lines.sortWith(compareBy<ScreenLine> { it.top }.thenBy { it.left })
      if (lines.isEmpty()) {
        if (manual) finishManualCapture("目前畫面沒有可讀取的訂單內容，請打開訂單明細後重試。")
        resetScan(); return
      }
      val visibleText = lines.joinToString("\n") { it.text }
      if (activeAutoOpenKey.isNotBlank() && !activeAutoOpenVerified) {
        resetScan()
        return
      }
      if (!manual) {
        val now = android.os.SystemClock.elapsedRealtime()
        val historicalTab = HISTORICAL_LIST_PATTERN.containsMatchIn(visibleText)
        val preparingTab = PREPARING_LIST_PATTERN.containsMatchIn(visibleText)
        val preparingCount = extractPreparingTabCount(lines)
        val greenWake = platform == "uber" && hasGreenNewOrderWake(visibleText)
        val preparingIds = findPreparingOrderIds(platform, lines)
        val readyTabVisible = platform == "uber" && READY_TAB_PATTERN.containsMatchIn(visibleText)
        val readyTabActive = platform == "uber" && (isReadyTabSelected(root) || (readyTabVisible && preparingIds.isEmpty()))
        if (platform == "uber" && isAutoAcceptEnabled() && (greenWake || preparingCount > 0) && readyTabVisible) {
          if (now - lastPreparingTabSwitchAt >= TAB_SWITCH_COOLDOWN_MS) {
            if (performTextNodeClick(root, PREPARING_TAB_PATTERN)) {
              lastPreparingTabSwitchAt = now
              resetScan()
              scheduleCapture(AUTO_ACCEPT_WAKE_DELAY_MS)
            } else {
              scheduleCapture(PERIODIC_DELIVERY_SCAN_INTERVAL_MS)
            }
          }
          return
        }
        if (readyTabActive || historicalTab) { resetScan(); return }
        if (preparingTab && !historicalTab && isAutoAcceptPreparingList(platform, root, lines, visibleText)) {
          if (isAutoOpenDeliveryDetailsEnabled()) handlePreparingOrderList(root, platform, lines)
          else resetScan()
          return
        }
        if (activeAutoOpenKey.isNotBlank() && activeAutoOpenKey.substringBefore('|') == platform &&
          pendingAutoReturnPlatformOrderId.isNotBlank()) {
          scheduleCapture(AUTO_OPEN_DETAIL_VERIFY_DELAY_MS)
          return
        }
      }
      if (isNonOrderScreen(visibleText)) {
        if (manual) finishManualCapture("抓到文字：${rawTextSnippet(lines)}")
        resetScan(); return
      }
      val observedOrderId = findOrderId(platform, lines)
      val orderId = observedOrderId ?: activeScanOrderId.ifBlank {
        activeListOrderId.takeIf { activeAutoOpenKey.substringBefore('|') == platform && it.isNotBlank() } ?: "CAPTURE-${System.currentTimeMillis()}"
      }
      if (activeScanOrderId != orderId || activeScanPlatform != platform) {
        val keepManualCapture = manualCaptureActive
        resetScan()
        manualCaptureActive = keepManualCapture
        activeScanOrderId = orderId
        activeScanPlatform = platform
      }
      scanLastTouchedAt = android.os.SystemClock.uptimeMillis()

      val signature = pageSignature(lines)
      if (signature == lastPageSignature) scanNoProgressCount++ else scanNoProgressCount = 0
      lastPageSignature = signature
      mergeVisiblePage(lines)
      scanPageCount++

      if (hasGrandTotal(scanLines)) {
        val candidate = parse(platform, scanLines)
        if (candidate != null) {
          val expectedCount = expectedItemCounts[orderId.uppercase(Locale.ROOT)] ?: 0
          val capturedCount = totalItemUnits(candidate.items)
          if (capturedCount >= expectedCount) {
            persistCompleteOrder(platform, candidate, scanLines, manualCaptureActive)
            resetScan()
            return
          }
          Log.i(TAG, "Order ${orderId.takeLast(5)} contains $capturedCount/$expectedCount expected items; scrolling for remaining rows")
        }
        Log.w(TAG, "Order ${orderId.takeLast(4)} shows a summary but has no readable product rows yet; checking for more rows")
      }

      if (scanPageCount >= MAX_SCROLL_PAGES) {
        finishAtScrollLimit(platform, orderId, allowEstimatedTotal = false)
        return
      }
      if (scanNoProgressCount >= MAX_NO_PROGRESS_PAGES) {
        finishAtScrollLimit(platform, orderId, allowEstimatedTotal = false)
        return
      }
      verticalScrollTargetFound = false
      if (performVerticalScrollForward(root)) {
        capturePending.set(true)
        handler.postDelayed(captureRunnable, SCROLL_RENDER_DELAY_MS)
      } else {
        finishAtScrollLimit(platform, orderId, allowEstimatedTotal = verticalScrollTargetFound)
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
      val expectedCount = expectedItemCounts[orderId.uppercase(Locale.ROOT)] ?: 0
      val capturedCount = totalItemUnits(candidate.items)
      if (capturedCount >= expectedCount) {
        persistCompleteOrder(platform, candidate, scanLines, manualCaptureActive)
      } else if (expectedCount > 0 && expectedCountWarningOrderId != orderId) {
        expectedCountWarningOrderId = orderId
        Toast.makeText(applicationContext, "單號 ${orderId.takeLast(5)}：畫面顯示 $expectedCount 件商品，目前讀到 $capturedCount 件，暫不送印。", Toast.LENGTH_LONG).show()
        Log.w(TAG, "Order $orderId could not reach its expected item count ($capturedCount/$expectedCount); preserving the order for another scan")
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

  private fun persistCompleteOrder(platform: String, candidate: Parsed, lines: List<ScreenLine>, forceReprint: Boolean = false) {
    if (activeAutoOpenVerified && candidate.orderId.equals(activeListOrderId, true) && activeAutoOpenCustomer.isNotBlank()) {
      candidate.json.put("customerName", activeAutoOpenCustomer)
    }
    val rawNodes = JSONArray()
    lines.forEach { line -> rawNodes.put(JSONObject().put("text", line.text.take(500)).put("left", line.left).put("top", line.top)) }
    val historicalReprint = forceReprint || candidate.historicalReprint
    if (historicalReprint) {
      val now = android.os.SystemClock.elapsedRealtime()
      if (!forceReprint && candidate.orderId == lastHistoricalPrintOrderId && now - lastHistoricalPrintAt < HISTORICAL_REPRINT_COOLDOWN_MS) {
        resetScan()
        return
      }
      lastHistoricalPrintOrderId = candidate.orderId
      lastHistoricalPrintAt = now
      candidate.json.put("rawAccessibilityNodes", rawNodes)
        .put("historicalReprint", true).put("reprintFlag", true)
      val submitted = startManualCapturePrintTask(platform, candidate)
      if (submitted) {
        Toast.makeText(applicationContext, if (forceReprint) "抓到 ${candidate.items.length()} 項商品，正在列印..." else "偵測到已完成歷史訂單，正在補印...", Toast.LENGTH_LONG).show()
        manualCaptureActive = false
        manualCaptureQueued.set(false)
      } else {
        if (forceReprint) finishManualCapture("已讀取 ${candidate.items.length()} 項商品，但列印任務未能啟動，改補印最後一單。")
        else Log.e(TAG, "Could not start historical delivery reprint task for ${candidate.orderId}")
      }
      return
    }
    val store = LocalStore(applicationContext)
    val saved = store.recordDeliveryCapture(platform, candidate.orderId, candidate.json, rawNodes, forceReprint)
      ?: run {
        if (forceReprint) finishManualCapture("訂單內容未能通過完整性檢查，未送出補印。")
        return
      }
    if (!forceReprint && !candidate.historicalReprint && !startAutomaticCapturePrintTask(platform, saved, candidate)) {
      runCatching { store.markDeliverySnapshotPrintFailed(saved.optString("id")) }
        .onFailure { Log.w(TAG, "Could not mark failed delivery print for ${candidate.orderId}", it) }
    }
    val automatic = saved.optBoolean("autoAccept", true)
    var outgoing = saved
      if (automatic && !forceReprint && !candidate.historicalReprint) {
      val invoiceOrder = if (saved.optBoolean("amountAvailable", false) && saved.optDouble("total", 0.0) > 0.0)
        EInvoiceService.issueIfEnabled(applicationContext, saved) else saved
      if (invoiceOrder.has("invoiceStatus")) {
        store.saveInvoiceResult(invoiceOrder)
        outgoing = invoiceOrder
      }
    }
    if (store.operationMode() == "dual") LanPosSync.enqueueIncomingOrder(applicationContext, outgoing)
    if (!forceReprint) OrangePOSServerService.announceDeliveryOrder(applicationContext, platform, saved.optDouble("total"))
    if (forceReprint) finishManualCapture("✅ 已送出補印：單號 #${candidate.orderId}")
    if (!forceReprint && automatic && pendingAutoReturnPlatform == platform && pendingAutoReturnPlatformOrderId.equals(candidate.orderId, true)) {
      pendingAutoReturnOrderId = saved.optString("id")
      pendingAutoReturnStartedAt = android.os.SystemClock.elapsedRealtime()
      handler.removeCallbacks(autoReturnPollRunnable)
      handler.postDelayed(autoReturnPollRunnable, AUTO_PRINT_POLL_INTERVAL_MS)
    }
    Log.i(TAG, "Verified $platform delivery order ${candidate.orderId.takeLast(4)} from $scanPageCount page(s), saved as ${saved.optString("id")}${if (forceReprint) " (manual reprint)" else ""}")
  }

  private fun finishManualCapture(message: String, fallbackToHistory: Boolean = true) {
    val shouldFallback = fallbackToHistory && !manualFallbackDispatched && (manualCaptureActive || manualCaptureQueued.get())
    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
    manualCaptureActive = false
    manualCaptureQueued.set(false)
    if (shouldFallback) {
      manualFallbackDispatched = true
      NotificationReprintReceiver().onReceive(
        applicationContext,
        Intent(applicationContext, NotificationReprintReceiver::class.java)
          .setAction(NotificationReprintReceiver.ACTION_REPRINT_LAST),
      )
    }
  }

  private fun startManualCapturePrintTask(platform: String, candidate: Parsed): Boolean {
    return try {
      val orderJson = JSONObject(candidate.json.toString()).put("platform", platform).toString()
      HeadlessJsTaskService.acquireWakeLockNow(applicationContext)
      startService(Intent(applicationContext, NotificationReprintTaskService::class.java)
        .setAction(NotificationReprintReceiver.ACTION_PRINT_CAPTURE)
        .putExtra(NotificationReprintReceiver.EXTRA_TASK_ACTION, NotificationReprintReceiver.ACTION_PRINT_CAPTURE)
        .putExtra(NotificationReprintReceiver.EXTRA_ORDER_JSON, orderJson))
      true
    } catch (error: Exception) {
      Log.e(TAG, "Could not start direct printing for a manually captured delivery order", error)
      false
    }
  }

  private fun startAutomaticCapturePrintTask(platform: String, saved: JSONObject, candidate: Parsed): Boolean {
    return try {
      val orderJson = JSONObject(saved.toString())
        .put("platform", platform)
        .put("platformOrderId", saved.optString("platformOrderId").ifBlank { candidate.orderId })
        .put("customerName", saved.optString("customerName").ifBlank { candidate.json.optString("customerName") })
        .put("nativePrintPending", true)
        .toString()
      HeadlessJsTaskService.acquireWakeLockNow(applicationContext)
      val started = startService(Intent(applicationContext, NotificationReprintTaskService::class.java)
        .setAction(NotificationReprintReceiver.ACTION_PRINT_CAPTURE)
        .putExtra(NotificationReprintReceiver.EXTRA_TASK_ACTION, NotificationReprintReceiver.ACTION_PRINT_CAPTURE)
        .putExtra(NotificationReprintReceiver.EXTRA_ORDER_JSON, orderJson))
      started != null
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
    val leadingCardId = Regex("^\\s*([A-Z0-9]{5})\\s*(?:[•·]|$)", RegexOption.IGNORE_CASE)
    val top = (lines.minOfOrNull { it.top } ?: 0) + STANDALONE_ID_TOP_BAND_PX
    lines.forEach { line ->
      (bullet.find(line.text) ?: hash.find(line.text))?.groupValues?.getOrNull(1)
        ?.uppercase(Locale.ROOT)?.let(ids::add)
      leadingCardId.find(line.text)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT)?.let(ids::add)
      val standalone = line.text.trim().uppercase(Locale.ROOT)
      if (line.top <= top && standalone.matches(Regex("[A-Z0-9]{5}")) && standalone !in RESERVED_TOP_LABELS) ids.add(standalone)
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
        snapshot.optString("platformOrderId").trim().equals(card.orderId, true)) return snapshot
    }
    return null
  }

  private fun stableCardKey(card: PreparingCard): String {
    val savedName = findSnapshotForCard(card)?.optString("customerName").orEmpty().trim()
    val name = savedName.ifBlank { card.customerName }.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
    return "${card.platform.lowercase(Locale.ROOT)}|${card.orderId.uppercase(Locale.ROOT)}|$name"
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

  private fun customerNameFromCard(texts: List<CardText>, orderId: String, idTop: Int): String {
    val id = Regex.escape(orderId)
    val paired = listOf(
      Regex("^\\s*(.+?)\\s*[•·#]\\s*$id\\b", RegexOption.IGNORE_CASE),
      Regex("^\\s*$id\\s*[•·]\\s*(.+?)\\s*$", RegexOption.IGNORE_CASE),
      Regex("(?:顧客|客人|customer)\\s*[:：]\\s*(.+)", RegexOption.IGNORE_CASE),
    )
    for (item in texts) {
      if (kotlin.math.abs(item.bounds.centerY() - idTop) > CUSTOMER_NAME_NEARBY_PX * 2) continue
      for (pattern in paired) {
        val match = pattern.find(item.text) ?: continue
        val value = match.groupValues.getOrNull(1)?.trim().orEmpty()
        if (isPlausibleCustomerName(value, orderId)) return value.take(80)
      }
    }
    return texts.asSequence()
      .filter { kotlin.math.abs(it.bounds.centerY() - idTop) <= CUSTOMER_NAME_NEARBY_PX }
      .sortedBy { kotlin.math.abs(it.bounds.centerY() - idTop) }
      .map { it.text.trim() }
      .firstOrNull { isPlausibleCustomerName(it, orderId) }
      .orEmpty()
  }

  private fun isPlausibleCustomerName(value: String, orderId: String): Boolean {
    val name = value.trim().removePrefix("•").removePrefix("·").trim()
    if (name.isBlank() || name.length > 80 || name.equals(orderId, true)) return false
    if (Regex("[A-Z0-9]{5}", RegexOption.IGNORE_CASE).containsMatchIn(name) || GREEN_NEW_ORDER_PATTERN.containsMatchIn(name)) return false
    if (PREPARING_READY_PATTERN.containsMatchIn(name) || READY_TAB_PATTERN.containsMatchIn(name)) return false
    if (Regex("^(?:準備中|備餐中|即將備妥|訂單|訂單詳情|外送|取餐|已備妥|接受|完成|取消|\\d+(?:\\s*(?:件|項|x|×|分鐘))?)$", RegexOption.IGNORE_CASE).matches(name)) return false
    if (Regex("^(?:NT\\s*)?\\$?\\s*[0-9][0-9,.]*$", RegexOption.IGNORE_CASE).matches(name)) return false
    return name.any { it.isLetterOrDigit() || it.code >= 0x4E00 }
  }

  private fun findPreparingCards(root: AccessibilityNodeInfo, platform: String): List<PreparingCard> {
    val cards = linkedMapOf<String, PreparingCard>()
    val idPattern = Regex("(?<![A-Z0-9])[A-Z0-9]{5}(?![A-Z0-9])", RegexOption.IGNORE_CASE)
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
                val hasPreparing = PREPARING_READY_PATTERN.containsMatchIn(combined)
                val greenCard = GREEN_NEW_ORDER_PATTERN.containsMatchIn(combined)
                if (hasSameId && hasPreparing && !greenCard) {
                  val customer = customerNameFromCard(texts, orderId, idBounds.centerY())
                  if (customer.isNotBlank() && bounds.intersect(0, 0, screenWidthPx(), screenHeightPx())) {
                    val candidate = PreparingCard(platform, orderId, customer, Rect(idBounds))
                    selected = candidate
                    break
                  }
                }
              }
              val next = runCatching { current.parent }.getOrNull()
              if (current !== node) runCatching { current.recycle() }
              parent = next
            }
          } finally {
            parent?.let { if (it !== node) runCatching { it.recycle() } }
          }
          selected?.let { cards.putIfAbsent("${it.orderId}|${it.customerName}", it) }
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

  private fun performPreparingCardTap(card: PreparingCard): Boolean {
    if (android.os.Build.VERSION.SDK_INT < 24) return false
    val bounds = card.idBounds
    val visibleRight = minOf(bounds.right, (screenWidthPx() * AUTO_OPEN_MAX_SCREEN_X_RATIO).toInt())
    if (bounds.width() < 2 || bounds.height() < 2 || bounds.left !in 0 until visibleRight || visibleRight - bounds.left < 2) return false
    val safeX = minOf(bounds.left + maxOf(4, bounds.width() / 5), visibleRight - 1).toFloat()
    val safeY = bounds.exactCenterY()
    if (safeX >= screenWidthPx() * AUTO_OPEN_MAX_SCREEN_X_RATIO || safeY !in 1f..(screenHeightPx() - 1).toFloat()) return false
    val path = Path().apply { moveTo(safeX, safeY) }
    val gesture = GestureDescription.Builder().addStroke(
      GestureDescription.StrokeDescription(path, 0L, ORDER_CARD_TAP_DURATION_MS),
    ).build()
    automatedInteractionSuppressUntil = android.os.SystemClock.elapsedRealtime() + AUTO_INTERACTION_SUPPRESSION_MS
    return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
  }

  private fun verifyOpenedOrderDetail() {
    if (activeAutoOpenKey.isBlank() || activeAutoOpenVerified) return
    val root = deliveryWindowRoot() ?: return
    try {
      val lines = mutableListOf<ScreenLine>()
      collect(root, lines, 0)
      val visible = lines.joinToString(" ") { it.text }
      val activeOrderId = activeAutoOpenKey.substringAfter('|').substringBefore('|')
      val stillOnPreparingCard = findPreparingCards(root, activeAutoOpenKey.substringBefore('|')).any { it.orderId.equals(activeOrderId, true) }
      val idSeen = Regex("(?<![A-Z0-9])${Regex.escape(activeAutoOpenKey.substringAfter('|').substringBefore('|'))}(?![A-Z0-9])", RegexOption.IGNORE_CASE).containsMatchIn(visible)
      val nameSeen = activeAutoOpenCustomer.isNotBlank() && visible.contains(activeAutoOpenCustomer, true)
      if ((idSeen || nameSeen) && !hasGreenNewOrderWake(visible) && !stillOnPreparingCard) {
        activeAutoOpenVerified = true
        handler.removeCallbacks(detailWatchdogRunnable)
        handler.removeCallbacks(captureRunnable)
        capturePending.set(true)
        handler.postDelayed(captureRunnable, 0L)
      } else if (android.os.SystemClock.uptimeMillis() - activeAutoOpenStartedAt < DETAIL_OPEN_WATCHDOG_MS) {
        handler.postDelayed(detailVerifyRunnable, DETAIL_VERIFY_POLL_MS)
      }
    } catch (error: Exception) {
      Log.w(TAG, "Could not verify opened Uber order details", error)
    } finally {
      runCatching { root.recycle() }
    }
  }

  private fun handleOpenedOrderWatchdog() {
    if (activeAutoOpenKey.isBlank() || activeAutoOpenVerified) return
    val now = android.os.SystemClock.elapsedRealtime()
    val manualWait = (manualOperationPauseUntil - now).coerceAtLeast(0L)
    if (manualWait > 0L) {
      handler.postDelayed(detailWatchdogRunnable, manualWait)
      return
    }
    if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
      handler.postDelayed(detailWatchdogRunnable, AUTO_RETURN_RETRY_DELAY_MS)
      return
    }
    handler.removeCallbacks(detailVerifyRunnable)
    pendingAutoReturnPlatformOrderId = ""
    pendingAutoReturnPlatform = ""
    pendingAutoReturnOrderId = ""
    activeListOrderId = ""
    activeAutoOpenKey = ""
    activeAutoOpenCustomer = ""
    activeAutoOpenStartedAt = 0L
    activeAutoOpenVerified = false
    handler.removeCallbacks(captureRunnable)
    capturePending.set(true)
    captureNotBeforeAt = android.os.SystemClock.elapsedRealtime() + AUTO_RETURN_LIST_SETTLE_MS
    handler.postDelayed(captureRunnable, AUTO_RETURN_LIST_SETTLE_MS)
  }

  private fun beginAutoOpen(root: AccessibilityNodeInfo, card: PreparingCard, now: Long): Boolean {
    val key = stableCardKey(card)
    val attempts = autoOpenAttempts[key] ?: 0
    if (attempts >= AUTO_OPEN_MAX_ATTEMPTS) return false
    if (now - (autoOpenLastAttemptAt[key] ?: 0L) < AUTO_OPEN_RETRY_INTERVAL_MS) return false
    autoOpenAttempts[key] = attempts + 1
    autoOpenLastAttemptAt[key] = now
    if (!performPreparingCardTap(card)) return false
    activeAutoOpenKey = key
    activeAutoOpenCustomer = findSnapshotForCard(card)?.optString("customerName").orEmpty().ifBlank { card.customerName }
    activeAutoOpenStartedAt = android.os.SystemClock.uptimeMillis()
    activeAutoOpenVerified = false
    activeListOrderId = card.orderId
    pendingAutoReturnPlatformOrderId = card.orderId
    pendingAutoReturnOrderId = ""
    pendingAutoReturnPlatform = card.platform
    pendingAutoReturnStartedAt = now
    handler.removeCallbacks(detailVerifyRunnable)
    handler.removeCallbacks(detailWatchdogRunnable)
    handler.postDelayed(detailVerifyRunnable, AUTO_OPEN_DETAIL_VERIFY_DELAY_MS)
    handler.postDelayed(detailWatchdogRunnable, DETAIL_OPEN_WATCHDOG_MS)
    return true
  }

  private fun handlePreparingOrderList(root: AccessibilityNodeInfo, platform: String, lines: List<ScreenLine>): Boolean {
    if (platform !in setOf("uber", "foodpanda")) return false
    val now = android.os.SystemClock.elapsedRealtime()
    val signature = pageSignature(lines)

    if (pendingAutoReturnPlatformOrderId.isNotBlank()) {
      val snapshot = findUnprintedSnapshot(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
      if (snapshot != null) {
        pendingAutoReturnOrderId = snapshot.optString("orderId", pendingAutoReturnOrderId)
        if (snapshot.optBoolean("printSubmitted", false)) {
          handler.removeCallbacks(autoReturnPollRunnable)
          handler.removeCallbacks(autoReturnBackRunnable)
          handler.postDelayed(autoReturnBackRunnable, AUTO_RETURN_AFTER_PRINT_DELAY_MS)
        } else {
          handler.removeCallbacks(autoReturnPollRunnable)
          handler.postDelayed(autoReturnPollRunnable, AUTO_PRINT_POLL_INTERVAL_MS)
        }
        return true
      }
      val clickVerifyWait = CLICK_OPEN_VERIFY_TIMEOUT_MS - (now - pendingAutoReturnStartedAt)
      if (clickVerifyWait > 0L) {
        scheduleCapture(minOf(clickVerifyWait, LIST_SCROLL_RENDER_DELAY_MS))
        return true
      }
      clearPendingAutoReturn()
      activeAutoOpenKey = ""
      activeAutoOpenCustomer = ""
      activeAutoOpenStartedAt = 0L
      activeAutoOpenVerified = false
    }

    if (returningPreparingListToTop) {
      if (performVerticalScrollBackward(root)) {
        preparingListLastSignature = signature
        scheduleCapture(LIST_SCROLL_RENDER_DELAY_MS)
      } else {
        returningPreparingListToTop = false
        preparingListTopSignature = signature
        preparingListIdleSignature = signature
        preparingListNoProgressCount = 0
        scheduleCapture(LIST_IDLE_POLL_DELAY_MS)
      }
      return true
    }

    if (preparingListIdleSignature.isNotBlank() && signature == preparingListIdleSignature) {
      scheduleCapture(LIST_IDLE_POLL_DELAY_MS)
      return true
    }
    if (signature != preparingListIdleSignature) preparingListIdleSignature = ""

    val visibleCards = findPreparingCards(root, platform)
    updatePreparingCardAlerts(visibleCards, android.os.SystemClock.uptimeMillis())
    val store = LocalStore(applicationContext)
    preparingCardQueue.clear()
    preparingCardQueue.addAll(visibleCards.filter { card ->
      val savedName = findSnapshotForCard(card)?.optString("customerName").orEmpty().trim()
      val customerName = savedName.ifBlank { card.customerName }
      !store.isDeliveryCaptureKnown(card.platform, card.orderId, customerName)
    })
    val canOpen = isAutoOpenDeliveryDetailsEnabled() && now >= manualOperationPauseUntil && activeAutoOpenKey.isBlank()
    if (canOpen) for (card in preparingCardQueue) {
      val key = stableCardKey(card)
      val snapshot = findSnapshotForCard(card)
      if (snapshotPrintedRecently(snapshot)) continue
      if ((autoOpenAttempts[key] ?: 0) >= AUTO_OPEN_MAX_ATTEMPTS) continue
      val previousClick = autoOpenLastAttemptAt[key] ?: 0L
      if (now - previousClick < AUTO_OPEN_RETRY_INTERVAL_MS) continue
      findExpectedItemCount(lines, card.orderId)?.let { expectedItemCounts[card.orderId] = it }
        ?: expectedItemCounts.remove(card.orderId)
      expectedCountWarningOrderId = ""
      if (beginAutoOpen(root, card, now)) {
        handler.removeCallbacks(autoReturnPollRunnable)
        scheduleCapture(AUTO_OPEN_DETAIL_VERIFY_DELAY_MS)
        return true
      }
    }

    if (signature == preparingListLastSignature) preparingListNoProgressCount++ else preparingListNoProgressCount = 0
    preparingListLastSignature = signature
    val shouldReturnToTop = preparingListNoProgressCount >= MAX_LIST_NO_PROGRESS_PAGES
    if (shouldReturnToTop || !performVerticalScrollForward(root)) {
      returningPreparingListToTop = true
      preparingListNoProgressCount = 0
      if (performVerticalScrollBackward(root)) {
        scheduleCapture(LIST_SCROLL_RENDER_DELAY_MS)
      } else {
        returningPreparingListToTop = false
        preparingListTopSignature = signature
        preparingListIdleSignature = signature
        scheduleCapture(LIST_IDLE_POLL_DELAY_MS)
      }
    } else {
      scheduleCapture(LIST_SCROLL_RENDER_DELAY_MS)
    }
    return true
  }

  private fun pollForSuccessfulAutoPrint() {
    if (pendingAutoReturnPlatformOrderId.isBlank() || pendingAutoReturnPlatform !in setOf("uber", "foodpanda")) return
    val snapshot = findUnprintedSnapshot(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
    if (snapshot != null) {
      pendingAutoReturnOrderId = snapshot.optString("orderId", pendingAutoReturnOrderId)
      if (snapshot.optBoolean("printSubmitted", false)) {
        handler.removeCallbacks(autoReturnBackRunnable)
        handler.postDelayed(autoReturnBackRunnable, AUTO_RETURN_AFTER_PRINT_DELAY_MS)
        return
      }
    }
    handler.postDelayed(autoReturnPollRunnable, AUTO_PRINT_POLL_INTERVAL_MS)
  }

  private fun returnToPreparingListAfterPrint() {
    if (pendingAutoReturnPlatformOrderId.isBlank() || pendingAutoReturnPlatform !in setOf("uber", "foodpanda")) return
    val snapshot = findUnprintedSnapshot(pendingAutoReturnPlatform, pendingAutoReturnPlatformOrderId)
    if (snapshot?.optBoolean("printSubmitted", false) != true) {
      handler.postDelayed(autoReturnPollRunnable, AUTO_PRINT_POLL_INTERVAL_MS)
      return
    }
    val now = android.os.SystemClock.elapsedRealtime()
    val manualWait = (manualOperationPauseUntil - now).coerceAtLeast(0L)
    if (manualWait > 0L) {
      handler.postDelayed(autoReturnBackRunnable, manualWait)
      return
    }
    automatedInteractionSuppressUntil = now + AUTO_INTERACTION_SUPPRESSION_MS
    if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
      handler.postDelayed(autoReturnBackRunnable, AUTO_RETURN_RETRY_DELAY_MS)
      return
    }
    clearPendingAutoReturn()
    activeListOrderId = ""
    preparingListLastSignature = ""
    preparingListIdleSignature = ""
    preparingListNoProgressCount = 0
    returningPreparingListToTop = false
    captureNotBeforeAt = android.os.SystemClock.elapsedRealtime() + AUTO_RETURN_LIST_SETTLE_MS
    handler.removeCallbacks(captureRunnable)
    capturePending.set(true)
    handler.postDelayed(captureRunnable, AUTO_RETURN_LIST_SETTLE_MS)
  }

  private fun clearPendingAutoReturn() {
    if (pendingAutoReturnPlatformOrderId.isNotBlank()) expectedItemCounts.remove(pendingAutoReturnPlatformOrderId)
    if (expectedCountWarningOrderId == pendingAutoReturnPlatformOrderId) expectedCountWarningOrderId = ""
    pendingAutoReturnOrderId = ""
    pendingAutoReturnPlatformOrderId = ""
    pendingAutoReturnPlatform = ""
    pendingAutoReturnStartedAt = 0L
    handler.removeCallbacks(autoReturnPollRunnable)
    handler.removeCallbacks(autoReturnBackRunnable)
  }

  private fun resetPreparingListState() {
    clearPendingAutoReturn()
    activeAutoOpenKey = ""
    activeAutoOpenCustomer = ""
    activeAutoOpenStartedAt = 0L
    activeAutoOpenVerified = false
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
    lastPageSignature = ""
    scanLastTouchedAt = 0L
    verticalScrollTargetFound = false
  }

  private fun findOrderId(platform: String, lines: List<ScreenLine>): String? {
    val hashPattern = if (platform == "uber") Regex("#\\s*([A-Z0-9]{4,6})\\b", RegexOption.IGNORE_CASE) else Regex("#\\s*([0-9]{4,6})\\b")
    val bulletPattern = Regex("[•·]\\s*([A-Z0-9]{4,6})\\b", RegexOption.IGNORE_CASE)
    for (line in lines) {
      bulletPattern.find(line.text)?.groupValues?.getOrNull(1)?.let { return it.uppercase(Locale.ROOT) }
    }
    val combined = lines.joinToString("\n") { it.text }
    bulletPattern.find(combined)?.groupValues?.getOrNull(1)?.let { return it.uppercase(Locale.ROOT) }
    hashPattern.find(combined)?.groupValues?.getOrNull(1)?.let { return it.uppercase(Locale.ROOT) }
    val topLimit = (lines.minOfOrNull { it.top } ?: return null) + STANDALONE_ID_TOP_BAND_PX
    return lines.asSequence().filter { it.top <= topLimit }
      .map { it.text.trim().uppercase(Locale.ROOT) }
      .firstOrNull { it.matches(Regex("[A-Z0-9]{5}")) && it !in RESERVED_TOP_LABELS }
  }

  private fun findCustomerName(lines: List<ScreenLine>): String {
    val customerAndId = Regex("^\\s*(.+?)\\s*[•·]\\s*[A-Z0-9]{4,6}\\b", RegexOption.IGNORE_CASE)
    val sameRowText = mutableListOf<String>()
    var rowTop = Int.MIN_VALUE
    var rowLines = mutableListOf<String>()
    lines.forEach { line ->
      if (rowLines.isNotEmpty() && kotlin.math.abs(line.top - rowTop) > 14) {
        sameRowText += rowLines.joinToString(" ")
        rowLines = mutableListOf()
      }
      if (rowLines.isEmpty()) rowTop = line.top
      rowLines += line.text
    }
    if (rowLines.isNotEmpty()) sameRowText += rowLines.joinToString(" ")
    for (text in lines.map { it.text } + sameRowText) {
      val match = customerAndId.find(text) ?: continue
      val name = match.groupValues.getOrNull(1).orEmpty().trim()
        .replace(Regex("^(?:顧客|客人|customer)\\s*[:：]\\s*", RegexOption.IGNORE_CASE), "")
      if (name.isNotBlank() && name.length <= 80) return name
    }
    return ""
  }

  private fun rawTextSnippet(lines: List<ScreenLine>): String =
    lines.joinToString(" ") { it.text.trim() }.replace(Regex("\\s+"), " ").take(40).ifBlank { "（畫面沒有可讀文字）" }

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
    return performPreparingCardTap(candidate)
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
    if (value.isNotBlank()) output += ScreenLine(value.replace('\n', ' ').take(500), rect.left, rect.top)
    for (index in 0 until node.childCount) {
      val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
      try { collect(child, output, depth + 1) } finally { runCatching { child.recycle() } }
    }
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
    val orderId = findOrderId(platform, lines) ?: activeScanOrderId.ifBlank { "CAPTURE-${System.currentTimeMillis()}" }
    if (isNonOrderScreen(combined)) return null
    val customerName = findCustomerName(lines)
    val historicalReprint = HISTORICAL_STATUS_PATTERN.containsMatchIn(combined)
    val cutleryRequired = detectCutleryRequirement(combined)

    val feeTerms = listOf("小計", "總計", "合計", "應收", "total", "subtotal", "delivery fee", "service fee", "platform fee", "運費", "服務費", "平台費", "折扣", "discount", "tax")
    val itemPrefix = Regex("""^\s*(\d+)\s*[xX×]\s*(.+?)\s*$""", RegexOption.IGNORE_CASE)
    val itemSuffix = Regex("""^\s*(.+?)\s*[xX×]\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    val quantityOnly = Regex("""^\s*(\d+)\s*[xX×]\s*$""", RegexOption.IGNORE_CASE)
    val trailingItemPrice = Regex("""\s+(?:NT\s*)?\$\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?\s*$""", RegexOption.IGNORE_CASE)
    val items = JSONArray()
    var lastItem: JSONObject? = null
    var noteParts = mutableListOf<String>()
    var awaitingNoteText = false
    var splitQuantityPending: Int? = null

    fun appendItem(quantity: Int, name: String, left: Int): Boolean {
      val normalizedName = name.replace(trailingItemPrice, "").trim()
      if (quantity <= 0 || normalizedName.isBlank() || normalizedName.length > 120) return false
      val item = JSONObject().put("id", "delivery-${items.length()}").put("productId", "delivery-${items.length()}")
        .put("name", normalizedName).put("quantity", quantity).put("unitPrice", 0).put("price", 0)
        .put("customizations", JSONArray()).put("choices", JSONArray()).put("modifiers", JSONArray())
      items.put(item)
      lastItem = item
      return true
    }

    lines.forEach { line ->
      val normalized = line.text.trim()
      val lower = normalized.lowercase(Locale.ROOT)
      if (normalized.isBlank()) return@forEach
      val split = quantityOnly.matchEntire(normalized)
      if (split != null) {
        splitQuantityPending = split.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
        return@forEach
      }
      if (splitQuantityPending != null) {
        if (isMoneyOnlyLine(normalized) || isDeliveryCountMetadata(normalized)) return@forEach
        val isStructuralText = feeTerms.any { lower.contains(it) } ||
          listOf("備註", "note", "special request", "餐具", "cutlery", "utensil", "🍴").any { lower.contains(it) }
        if (!isStructuralText && !normalized.matches(Regex("[#•·\\d\\s.,:/-]+"))) {
          appendItem(splitQuantityPending!!, normalized, line.left)
          splitQuantityPending = null
          return@forEach
        }
      }
      val mentionsCutlery = listOf("餐具", "cutlery", "utensil", "🍴").any { lower.contains(it) }
      if (mentionsCutlery) return@forEach
      val noteMatch = Regex("(?:客人備註|顧客備註|備註|special\\s*request|note)\\s*[:：]?\\s*(.*)", RegexOption.IGNORE_CASE).find(normalized)
      if (noteMatch != null) {
        val inlineNote = noteMatch.groupValues.getOrNull(1).orEmpty().trim()
        if (inlineNote.isNotBlank()) noteParts += inlineNote
        awaitingNoteText = inlineNote.isBlank()
        return@forEach
      }
      if (awaitingNoteText) {
        awaitingNoteText = false
        if (normalized.isNotBlank() && !feeTerms.any { lower.contains(it) } &&
          !Regex("(?:NT\\s*)?\\$\\s*[0-9]", RegexOption.IGNORE_CASE).containsMatchIn(normalized)) {
          noteParts += normalized
          return@forEach
        }
      }
      if (feeTerms.any { lower.contains(it) }) return@forEach
      val prefix = itemPrefix.matchEntire(normalized)
      val suffix = itemSuffix.matchEntire(normalized)
      if (prefix != null || suffix != null) {
        val match = prefix ?: suffix!!
        val quantity = (if (prefix != null) match.groupValues[1] else match.groupValues[2]).toIntOrNull() ?: return@forEach
        val name = (if (prefix != null) match.groupValues[2] else match.groupValues[1]).trim()
        appendItem(quantity, name, line.left)
        return@forEach
      }
      if (lastItem != null && looksLikeModifier(normalized)) {
        val modifier = JSONObject().put("name", normalized.take(100)).put("left", line.left).put("top", line.top)
        lastItem!!.getJSONArray("modifiers").put(modifier)
        lastItem!!.getJSONArray("customizations").put(JSONObject().put("group", "客製化").put("groupId", "delivery-modifier")
          .put("name", normalized.take(100)).put("optionId", "delivery-${lastItem!!.getJSONArray("customizations").length()}").put("price", 0).put("quantity", 1))
        lastItem!!.getJSONArray("choices").put(JSONObject(lastItem!!.getJSONArray("customizations").getJSONObject(lastItem!!.getJSONArray("customizations").length() - 1).toString()))
      }
    }
    if (items.length() == 0) return null

    val displayedTotal = extractBottomAmount(lines)
    val amountAvailable = displayedTotal != null
    val total = displayedTotal ?: 0.0
    val totalEstimated = !amountAvailable
    val notes = noteParts.distinct().joinToString("；").take(500)
    val json = JSONObject().put("platform", platform).put("platformOrderId", orderId).put("items", items)
      .put("total", total).put("totalEstimated", totalEstimated).put("amountAvailable", amountAvailable)
      .put("customerName", customerName).put("cutleryRequired", cutleryRequired)
      .put("note", notes).put("historicalReprint", historicalReprint).put("reprintFlag", historicalReprint)
      .put("capturedText", combined.take(8000))
    return Parsed(orderId, total, items, json, totalEstimated, amountAvailable, historicalReprint)
  }

  /** Prefer the last visible grand-total row; only use subtotal when no total row is exposed. */
  private fun extractBottomAmount(lines: List<ScreenLine>): Double? {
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

    return findRows(grandTotal).lastOrNull()?.second ?: findRows(subtotal).lastOrNull()?.second
  }

  private fun isNonOrderScreen(text: String): Boolean {
    val normalized = text.lowercase(Locale.ROOT)
    return listOf("登入", "sign in", "password", "dashboard", "沒有新訂單", "no new orders").any { normalized.contains(it) }
  }

  private fun looksLikeModifier(text: String): Boolean {
    val lower = text.lowercase(Locale.ROOT)
    return text.length <= 120 && !Regex("(?:^|\\s)\\d+\\s*[x×]").containsMatchIn(text) &&
      !Regex("(?:NT\\s*\\$|\\$)\\s*[0-9]").containsMatchIn(text) &&
      listOf("備註", "note", "辣", "甜", "冰", "加", "少", "不要", "餐具", "cutlery", "sauce", "without").any { lower.contains(it) }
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

    fun requestManualCapture(context: Context): Boolean {
      val service = activeService ?: return false
      if (service.applicationContext.packageName != context.applicationContext.packageName) return false
      if (service.manualCaptureActive || service.manualCaptureQueued.get()) return true
      service.handler.removeCallbacks(service.captureRunnable)
      service.resetScan()
      service.expectedItemCounts.clear()
      service.expectedCountWarningOrderId = ""
      service.manualFallbackDispatched = false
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
    private const val MAX_SCROLL_PAGES = 30
    private const val MAX_NO_PROGRESS_PAGES = 2
    private const val MAX_SCAN_LINES = 12000
    private const val MAX_PAGE_OVERLAP = 24
    private const val SCROLL_RENDER_DELAY_MS = 400L
    private const val NOTIFICATION_CAPTURE_DELAY_MS = 800L
    private const val SCAN_SESSION_TIMEOUT_MS = 15000L
    private const val STANDALONE_ID_TOP_BAND_PX = 260
    private const val NOTIFICATION_TEST_RETURN_TIMEOUT_MS = 5000L
    private const val HISTORICAL_REPRINT_COOLDOWN_MS = 24L * 60 * 60 * 1000
    private const val AUTO_ACCEPT_DETAIL_DELAY_MS = 700L
    private const val AUTO_ACCEPT_WAKE_DELAY_MS = 600L
    private const val PERIODIC_DELIVERY_SCAN_INTERVAL_MS = 1500L
    private const val MANUAL_INTERACTION_PAUSE_MS = 5000L
    private const val AUTO_INTERACTION_SUPPRESSION_MS = 1500L
    private const val AUTO_CLICK_DEDUPE_MS = 15_000L
    private const val AUTO_CLICK_HISTORY_MS = 60_000L
    private const val CLICK_OPEN_VERIFY_TIMEOUT_MS = 2500L
    private const val AUTO_PRINT_POLL_INTERVAL_MS = 500L
    private const val AUTO_RETURN_AFTER_PRINT_DELAY_MS = 500L
    private const val AUTO_RETURN_RETRY_DELAY_MS = 500L
    private const val AUTO_RETURN_LIST_SETTLE_MS = 800L
    private const val AUTO_OPEN_DETAIL_VERIFY_DELAY_MS = 600L
    private const val DETAIL_VERIFY_POLL_MS = 300L
    private const val DETAIL_OPEN_WATCHDOG_MS = 8000L
    private const val AUTO_OPEN_MAX_ATTEMPTS = 3
    private const val AUTO_OPEN_RETRY_INTERVAL_MS = 15_000L
    private const val READINESS_ALERT_DELAY_MS = 20_000L
    private const val CUSTOMER_NAME_NEARBY_PX = 110
    private const val AUTO_OPEN_MAX_SCREEN_X_RATIO = 0.65f
    private const val LIST_SCROLL_RENDER_DELAY_MS = 550L
    private const val LIST_IDLE_POLL_DELAY_MS = 2500L
    private const val MAX_LIST_NO_PROGRESS_PAGES = 2
    private const val PRINT_DEDUPE_WINDOW_MS = 24L * 60 * 60 * 1000
    private const val ITEM_COUNT_NEARBY_PX = 110
    private const val TAB_COUNT_NEARBY_PX = 70
    private const val TAB_TOP_BAND_DP = 420
    private const val TAB_SWITCH_COOLDOWN_MS = 5000L
    private const val ORDER_CARD_SAFE_X_OFFSET_PX = 60
    private const val ORDER_CARD_TAP_DURATION_MS = 80L
    private val RESERVED_TOP_LABELS = setOf("TOTAL", "ORDER", "READY", "PAID", "CLOSE", "PICKU")
    private val GRAND_TOTAL_PATTERN = Regex("訂單總額|訂單金額|總計|應收|order\\s*total|(?<!sub)\\btotal\\b", RegexOption.IGNORE_CASE)
    private val HISTORICAL_STATUS_PATTERN = Regex("已完成|已送達|已取餐|\\bcompleted\\b|\\bdelivered\\b|\\bpicked\\s*up\\b", RegexOption.IGNORE_CASE)
    private val HISTORICAL_LIST_PATTERN = Regex("已完成|已送達|已取餐|歷史訂單|歷史紀錄|\\bhistory\\b|\\bcompleted\\b|\\bdelivered\\b", RegexOption.IGNORE_CASE)
    private val PREPARING_LIST_PATTERN = Regex("準備中|備餐中|\\bpreparing\\b", RegexOption.IGNORE_CASE)
    private val PREPARING_TAB_PATTERN = Regex("準備中|備餐中|\\bpreparing\\b", RegexOption.IGNORE_CASE)
    private val READY_TAB_PATTERN = Regex("已備妥|\\bready\\b", RegexOption.IGNORE_CASE)
    private val PREPARING_READY_PATTERN = Regex("即將備妥")
    private val GREEN_NEW_ORDER_PATTERN = Regex("(?:\\d+\\s*)?個新訂單|新訂單|請在[\\s\\S]{0,40}?分鐘內接受|^\\s*新\\s*$", RegexOption.IGNORE_CASE)
    private val PREPARING_COUNT_PATTERN = Regex("(?:準備中|備餐中|preparing)\\s*[（(]?\\s*(\\d{1,2})\\s*[）)]?", RegexOption.IGNORE_CASE)
    private val ITEM_COUNT_PATTERN = Regex("(\\d{1,3})\\s*(?:件\\s*(?:商品|品項|個商品)|items?\\b)", RegexOption.IGNORE_CASE)
    private val ORDER_ITEM_PREFIX_PATTERN = Regex("^\\s*\\d+\\s*[xX×]\\s*.+$")
    private val ORDER_ITEM_SUFFIX_PATTERN = Regex("^\\s*.+\\s*[xX×]\\s*\\d+\\s*$")
  }
}
