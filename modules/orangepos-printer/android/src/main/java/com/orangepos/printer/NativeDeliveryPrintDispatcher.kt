package com.orangepos.printer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.Charset
import kotlin.math.ceil
import kotlin.math.max

/** Runs delivery formatting and printer I/O entirely in Kotlin, without the React Native bridge. */
object NativeDeliveryPrintDispatcher {
  private const val TAG = "OrangePOSNativePrint"
  private const val WAKE_LOCK_TAG = "OrangePOS:DeliveryPrint"
  private const val WAKE_LOCK_TIMEOUT_MS = 30_000L
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())
  private val big5: Charset = Charset.forName("Big5")

  /**
   * Enqueue one configured delivery print on an IO coroutine. `receiptCopies == null` respects the
   * stored profile copy count; an explicit value is clamped exactly like the JS formatter path.
   * The callback reports transport writes only, not confirmed paper output.
   */
  @JvmStatic
  fun print(
    context: Context,
    order: JSONObject,
    printerSettings: JSONObject,
    storeName: String,
    receiptCopies: Int? = null,
    completion: (success: Boolean, message: String) -> Unit,
  ): Boolean {
    val appContext = context.applicationContext
    val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
      ?: return false
    val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
      setReferenceCounted(false)
    }
    return try {
      wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
      scope.launch {
        val result = runCatching {
          printConfigured(appContext, order, printerSettings, storeName, receiptCopies)
        }
        try {
          wakeLock.release()
        } catch (_: Exception) {
          // The timed wake lock may already have expired.
        }
        val success = result.isSuccess
        val message = result.fold(
          onSuccess = { "資料已寫入印表機傳輸通道；不代表印表機已實際出紙。" },
          onFailure = { it.message ?: "原生列印傳輸失敗。" },
        )
        result.exceptionOrNull()?.let { Log.e(TAG, "Native delivery print failed", it) }
        mainHandler.post { completion(success, message) }
      }
      true
    } catch (error: Exception) {
      try { wakeLock.release() } catch (_: Exception) { }
      Log.e(TAG, "Could not enqueue native delivery print", error)
      false
    }
  }

  private suspend fun printConfigured(
    context: Context,
    orderJson: JSONObject,
    settings: JSONObject,
    storeName: String,
    receiptCopies: Int?,
  ) {
    val order = DeliveryOrderData.fromJson(orderJson)
    val profilesValue = settings.opt("profiles")
    val profilesPresent = profilesValue != null && profilesValue !== JSONObject.NULL
    if (profilesPresent) {
      val profiles = settings.optJSONArray("profiles") ?: JSONArray()
      val enabled = (0 until profiles.length()).mapNotNull { profiles.optJSONObject(it) }
        .filter { it.optBoolean("enabled", false) && it.optString("purpose") in setOf("receipt", "label", "both") }
      if (enabled.isEmpty()) throw IllegalStateException("尚未啟用任何印表機設定；訂單未送出列印。")
      for (profile in enabled) {
        val purpose = profile.optString("purpose")
        if (purpose == "receipt" || purpose == "both") {
          printReceipt(context, order, settings, profile, storeName, receiptCopies)
        }
        if (purpose == "label" || purpose == "both") {
          printLabels(context, order, profile, storeName)
        }
      }
      return
    }

    if (receiptCopies != 0) printLegacyReceipt(context, order, settings, storeName, receiptCopies)
    if (settings.optJSONObject("labelPrinter")?.optBoolean("enabled", false) == true) {
      printLegacyLabels(context, order, settings.optJSONObject("labelPrinter")!!, storeName)
    }
  }

  private suspend fun printReceipt(
    context: Context,
    order: DeliveryOrderData,
    root: JSONObject,
    profile: JSONObject,
    storeName: String,
    receiptCopiesOverride: Int?,
  ) {
    val copies = (receiptCopiesOverride ?: profile.optInt("copies", root.optInt("copies", 1))).coerceIn(0, 5)
    if (copies == 0) return
    val receiptSettings = DeliveryReceiptSettings(
      paperWidth = profile.optInt("paperWidth", root.optInt("paperWidth", 80)),
      receiptHeader = profile.optString("receiptHeader", root.optString("receiptHeader")),
      receiptFooter = profile.optString("receiptFooter", root.optString("receiptFooter")),
    )
    val body = DeliveryOrderFormatter.receiptText(order, receiptSettings, storeName).toByteArray(big5)
    val payloads = mutableListOf<ByteArray>()
    repeat(copies) {
      payloads += body
      if (profile.optBoolean("autoCut", root.optBoolean("autoCut", true))) {
        payloads += "\n\u001d\u0056\u0000".toByteArray(big5)
      }
    }
    NativePrinterTransport.sendSequence(
      context, targetFor(profile, root), payloads, SystemClock.elapsedRealtime() + 10_000L,
    )
  }

  private suspend fun printLegacyReceipt(
    context: Context,
    order: DeliveryOrderData,
    settings: JSONObject,
    storeName: String,
    receiptCopiesOverride: Int?,
  ) {
    val copies = (receiptCopiesOverride ?: settings.optInt("copies", 1)).coerceIn(0, 5)
    if (copies == 0) return
    val receiptSettings = DeliveryReceiptSettings(
      paperWidth = settings.optInt("paperWidth", 80),
      receiptHeader = settings.optString("receiptHeader"),
      receiptFooter = settings.optString("receiptFooter"),
    )
    val body = DeliveryOrderFormatter.receiptText(order, receiptSettings, storeName).toByteArray(big5)
    val payloads = mutableListOf<ByteArray>()
    repeat(copies) {
      payloads += body
      if (settings.optBoolean("autoCut", true)) payloads += "\n\u001d\u0056\u0000".toByteArray(big5)
    }
    NativePrinterTransport.sendSequence(
      context, targetFor(settings, settings), payloads, SystemClock.elapsedRealtime() + 10_000L,
    )
  }

  private suspend fun printLabels(context: Context, order: DeliveryOrderData, profile: JSONObject, storeName: String) {
    val width = profile.optInt("labelWidthMm", 40)
    val height = profile.optInt("labelHeightMm", 30)
    sendLabels(context, order, profile, profile, storeName, width, height)
  }

  private suspend fun printLegacyLabels(context: Context, order: DeliveryOrderData, label: JSONObject, storeName: String) {
    sendLabels(context, order, label, label, storeName, label.optInt("widthMm", 40), label.optInt("heightMm", 30))
  }

  private suspend fun sendLabels(
    context: Context,
    order: DeliveryOrderData,
    targetSettings: JSONObject,
    rootSettings: JSONObject,
    storeName: String,
    widthMm: Int,
    heightMm: Int,
  ) {
    val eligible = DeliveryOrderFormatter.eligibleLabelItems(order)
    val totalQuantity = eligible.sumOf { max(0.0, it.quantity) }
    if (totalQuantity <= 0.0) return
    val totalForSequence = ceil(totalQuantity).toInt()
    val labelSettings = DeliveryLabelSettings(widthMm = widthMm, heightMm = heightMm)
    val payloads = mutableListOf<ByteArray>()
    var sequence = 0
    for (item in eligible) {
      val count = ceil(max(0.0, item.quantity)).toInt()
      repeat(count) {
        sequence++
        payloads += DeliveryOrderFormatter.labelText(order, item, sequence, totalForSequence, labelSettings, storeName).toByteArray(big5)
      }
    }
    if (payloads.isNotEmpty()) {
      NativePrinterTransport.sendSequence(
        context, targetFor(targetSettings, rootSettings), payloads, SystemClock.elapsedRealtime() + 10_000L,
      )
    }
  }

  private fun targetFor(settings: JSONObject, fallback: JSONObject): Map<String, Any> {
    val connection = settings.optString("connection", fallback.optString("connection")).trim()
    val target = mutableMapOf<String, Any>("connection" to connection)
    when (connection) {
      "network" -> {
        val host = settings.optString("host", fallback.optString("host")).trim()
        if (host.isBlank()) throw IllegalArgumentException("缺少印表機 IP。")
        target["host"] = host
        target["port"] = settings.optInt("port", fallback.optInt("port", 9100))
      }
      "bluetooth-spp" -> {
        val address = settings.optString("bluetoothAddress", fallback.optString("bluetoothAddress")).trim()
        if (address.isBlank()) throw IllegalArgumentException("請先選擇已配對藍牙設備。")
        target["address"] = address
      }
      "usb" -> {
        val deviceId = settings.optString("usbDeviceId", fallback.optString("usbDeviceId")).trim()
        if (deviceId.isBlank()) throw IllegalArgumentException("請先選擇 USB 設備。")
        target["deviceId"] = deviceId
      }
      else -> throw IllegalArgumentException("不支援的傳輸方式：$connection")
    }
    return target
  }
}
