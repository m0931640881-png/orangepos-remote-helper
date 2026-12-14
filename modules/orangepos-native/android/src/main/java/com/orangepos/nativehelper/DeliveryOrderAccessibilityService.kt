package com.orangepos.nativehelper

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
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
        eventTypes = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        notificationTimeout = 0
      }
    }.onFailure { Log.w(TAG, "Could not apply delivery accessibility filters", it) }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    val packageName = event?.packageName?.toString() ?: return
    if (packageName !in allowedPackages) return
    lastDeliveryScreenPackage = packageName
    lastDeliveryScreenEventAt = android.os.SystemClock.elapsedRealtime()
    if (notificationTestQueued.compareAndSet(true, false)) {
      handler.removeCallbacks(notificationTestTimeout)
      startNotificationTestTask()
    }
    // Keep the explicit 800 ms notification-collapse delay; window events must not shorten it.
    if (manualCaptureQueued.get()) return
    val platform = if (packageName == "com.ubercab.eats.merchant") "uber" else "foodpanda"
    if (!LocalStore(applicationContext).deliveryPlatformEnabled(platform) && !manualCaptureActive && !manualCaptureQueued.get()) { handler.removeCallbacks(captureRunnable); resetScan(); return }
    if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
    handler.removeCallbacks(captureRunnable)
    capturePending.set(true)
    handler.postDelayed(captureRunnable, 500)
  }

  override fun onInterrupt() {
    handler.removeCallbacks(captureRunnable)
    handler.removeCallbacks(notificationTestTimeout)
    capturePending.set(false)
    manualCaptureQueued.set(false)
    notificationTestQueued.set(false)
    manualCaptureActive = false
    resetScan()
  }

  override fun onDestroy() {
    handler.removeCallbacks(captureRunnable)
    handler.removeCallbacks(notificationTestTimeout)
    capturePending.set(false)
    manualCaptureQueued.set(false)
    notificationTestQueued.set(false)
    manualCaptureActive = false
    resetScan()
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
      if (isNonOrderScreen(visibleText)) {
        if (manual) finishManualCapture("抓到文字：${rawTextSnippet(lines)}")
        resetScan(); return
      }
      val observedOrderId = findOrderId(platform, lines)
      val orderId = observedOrderId ?: activeScanOrderId.ifBlank { "CAPTURE-${System.currentTimeMillis()}" }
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
          persistCompleteOrder(platform, candidate, scanLines, manualCaptureActive)
          resetScan()
          return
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
      persistCompleteOrder(platform, candidate, scanLines, manualCaptureActive)
    } else {
      val rawSnippet = rawTextSnippet(scanLines)
      if (manualCaptureActive) finishManualCapture("抓到文字：$rawSnippet")
      else showNoProductsToast(scanLines)
      Log.w(TAG, "Order ${orderId.takeLast(4)} reached the end of its scrollable list without readable product rows")
    }
    resetScan()
  }

  private fun persistCompleteOrder(platform: String, candidate: Parsed, lines: List<ScreenLine>, forceReprint: Boolean = false) {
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
    if (store.operationMode() == "dual" && !SafSync.writeIncomingOrder(applicationContext, outgoing)) {
      Log.e(TAG, "Captured delivery order ${saved.optString("id")} could not be written to the shared folder")
      if (forceReprint) finishManualCapture("補印資料無法寫入主機共用資料夾，請檢查雙機連線。")
      return
    }
    if (!forceReprint) OrangePOSServerService.announceDeliveryOrder(applicationContext, platform, saved.optDouble("total"))
    if (forceReprint) finishManualCapture("✅ 已送出補印：單號 #${candidate.orderId}")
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
    return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }.getOrDefault(false)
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
    private val RESERVED_TOP_LABELS = setOf("TOTAL", "ORDER", "READY", "PAID", "CLOSE", "PICKU")
    private val GRAND_TOTAL_PATTERN = Regex("訂單總額|訂單金額|總計|應收|order\\s*total|(?<!sub)\\btotal\\b", RegexOption.IGNORE_CASE)
    private val HISTORICAL_STATUS_PATTERN = Regex("已完成|已送達|已取餐|\\bcompleted\\b|\\bdelivered\\b|\\bpicked\\s*up\\b", RegexOption.IGNORE_CASE)
  }
}
