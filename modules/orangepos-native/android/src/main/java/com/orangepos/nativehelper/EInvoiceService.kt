package com.orangepos.nativehelper

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Provider calls are one-shot. Any ambiguous transport/response result is persisted as unknown and is never retried automatically. */
internal object EInvoiceService {
  private const val TAG = "OrangePOSInvoice"
  private const val PREFS = "orangepos_remote_helper"
  private const val LEDGER = "invoice_issue_ledger"
  private const val AUTO_SYNC_INTERVAL_MILLIS = 24L * 60L * 60L * 1000L
  private const val LOW_TRACK_SYNC_INTERVAL_MILLIS = 60L * 60L * 1000L
  private var automaticCheckScheduled = false

  private fun configForEnvironment(config: JSONObject, env: String): JSONObject {
    val active = JSONObject(config.toString())
    if (env == "test") {
      listOf(
        "ecpayMerchantId" to "testEcpayMerchantId", "ecpayHashKey" to "testEcpayHashKey", "ecpayHashIV" to "testEcpayHashIV",
        "amegoSellerTaxId" to "testAmegoSellerTaxId", "amegoAppKey" to "testAmegoAppKey", "mofQrAesKey" to "testMofQrAesKey",
        "invoicePrefix" to "testInvoicePrefix", "invoiceNextNumber" to "testInvoiceNextNumber",
      ).forEach { (activeKey, testKey) -> active.put(activeKey, config.optString(testKey, "")) }
      active.put("invoiceRemaining", config.optInt("testInvoiceRemaining", -1))
    }
    active.put("invoiceEnvironment", env)
    return active
  }

  private fun isPlatformManagedDelivery(order: JSONObject, record: JSONObject? = null): Boolean {
    val serviceMode = order.optString("serviceMode").ifBlank { record?.optString("serviceMode").orEmpty() }
    if (serviceMode != "delivery") return false
    val sources = listOf("source", "sourceType", "sourceLabel").flatMap { key ->
      listOf(order.optString(key), record?.optString(key).orEmpty())
    }.filter { it.isNotBlank() }
    return sources.any { value ->
      val normalized = value.trim().lowercase(java.util.Locale.ROOT)
      normalized in setOf("uber", "ubereats", "uber_eats", "foodpanda", "food_panda", "deliveryhero") ||
        Regex("uber\\s*eats|ubereats|food\\s*panda|foodpanda|delivery\\s*hero", RegexOption.IGNORE_CASE).containsMatchIn(value)
    }
  }

  @Synchronized
  fun issueIfEnabled(context: Context, order: JSONObject): JSONObject {
    if (isPlatformManagedDelivery(order)) {
      return JSONObject(order.toString()).put("invoiceStatus", "skipped_platform_managed").apply { remove("invoiceError") }
    }
    if (order.optBoolean("reprintFlag") || order.optBoolean("historicalReprint") || order.optBoolean("isHistoricalOrder")) {
      return JSONObject(order.toString()).put("invoiceStatus", "skipped_historical_reprint")
        .put("invoiceError", "歷史補印不會開立新電子發票。")
    }
    if (order.optString("paymentStatus") != "paid" || !order.optBoolean("paid") || order.optString("paymentOrigin") != "local_checkout") return JSONObject(order.toString())
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val store = LocalStore(context)
    val config = store.engineerConfig()
    if (!config.optBoolean("invoiceModuleEnabled", true) || !config.optBoolean("eInvoiceModuleEnabled", false)) return JSONObject(order.toString())
    val provider = config.optString("invoiceProvider", "amego")
    val env = config.optString("invoiceEnvironment", "test")
    val activeConfig = configForEnvironment(config, env)
    val ledger = readLedger(prefs)
    val id = order.optString("id")
    val attempt = order.optInt("invoiceIssueAttempt", 0)
    val previous = ledger.optJSONObject(id)
    if (previous != null) {
      val priorStatus = previous.optString("status", "unknown")
      val priorAttempt = previous.optInt("attempt", 0)
      val confirmedSafeRetry = priorStatus == "voided" || priorStatus == "rejected"
      if (!confirmedSafeRetry || attempt <= priorAttempt) {
        val priorInvoice = previous.optJSONObject("invoice")
        val result = JSONObject(order.toString()).put("invoiceStatus", priorStatus).put("invoiceError", previous.optString("message", ""))
        if (priorInvoice != null) result.put("invoice", priorInvoice).put("invoiceNumber", priorInvoice.optString("invoiceNumber"))
        return result
      }
    }
    val credsOk = if (provider == "ecpay") listOf("ecpayMerchantId", "ecpayHashKey", "ecpayHashIV").all { activeConfig.optString(it).isNotBlank() }
      else listOf("amegoSellerTaxId", "amegoAppKey").all { activeConfig.optString(it).isNotBlank() }
    if (!credsOk) return JSONObject(order.toString()).put("invoiceStatus", "disabled").put("invoiceError", "電子發票憑證未完整設定；未呼叫供應商。")
    val deliveryOrder = order.optString("serviceMode") == "delivery"
    val amountAvailable = order.optBoolean("amountAvailable", !order.optBoolean("totalEstimated", false))
    if (deliveryOrder && (!amountAvailable || order.optDouble("total", 0.0) <= 0.0)) {
      return JSONObject(order.toString()).put("invoiceStatus", "skipped").put("invoiceError", "外送畫面未提供可用總額，未開立電子發票。")
    }
    if (order.optDouble("total", 0.0) <= 0 || order.optJSONArray("items")?.length() == 0) return ledgerResult(order, ledger, id, "rejected", "訂單沒有有效品項或金額。", null, prefs)
    ledger.put(id, JSONObject().put("status", "processing").put("attempt", attempt).put("startedAt", Instant.now().toString()).put("provider", provider).put("environment", env)
      .put("source", order.optString("source")).put("sourceType", order.optString("sourceType")).put("sourceLabel", order.optString("sourceLabel")).put("serviceMode", order.optString("serviceMode")))
    if (!prefs.edit().putString(LEDGER, ledger.toString()).commit()) {
      return JSONObject(order.toString()).put("invoiceStatus", "unknown").put("invoiceError", "開票前無法持久化安全交易紀錄，未呼叫服務商；請先作廢重開付款後再處理。")
        .put("invoiceIssueAttempt", attempt)
    }
    return try {
      val response = if (provider == "ecpay") issueEcpay(order, activeConfig, env) else issueAmego(order, activeConfig)
      val invoice = JSONObject(response.toString()).put("provider", provider).put("issuedAt", response.optString("issuedAt", Instant.now().toString()))
      val remaining = response.optInt("remainingInvoiceCount", -1)
      val remainingKey = if (env == "test") "testInvoiceRemaining" else "invoiceRemaining"
      if (remaining >= 0) {
        invoice.put("remainingInvoiceCount", remaining)
        config.put(remainingKey, remaining)
      } else {
        invoice.remove("remainingInvoiceCount")
        config.put(remainingKey, -1)
      }
      val invoiceNumber = invoice.optString("invoiceNumber")
      require(invoiceNumber.matches(Regex("[A-Z]{2}\\d{8}"))) { "服務商已回覆成功，但發票號碼格式不完整；結果列為 unknown，請先向服務商查詢，不得重送。" }
      val numberMatch = Regex("^([A-Za-z]{2})(\\d+)$").matchEntire(invoiceNumber)
      if (numberMatch != null) {
        val prefixKey = if (env == "test") "testInvoicePrefix" else "invoicePrefix"
        val nextNumberKey = if (env == "test") "testInvoiceNextNumber" else "invoiceNextNumber"
        config.put(prefixKey, numberMatch.groupValues[1].uppercase(java.util.Locale.ROOT))
        config.put(nextNumberKey, (numberMatch.groupValues[2].toLongOrNull()?.plus(1L) ?: 0L).toString().takeIf { it != "0" } ?: numberMatch.groupValues[2])
      }
      if (remaining >= 0 || numberMatch != null) store.saveEngineerConfig(config)
      ledger.put(id, JSONObject().put("status", "issued").put("attempt", attempt).put("provider", provider).put("environment", env).put("invoice", invoice).put("issuedAt", Instant.now().toString())
        .put("source", order.optString("source")).put("sourceType", order.optString("sourceType")).put("sourceLabel", order.optString("sourceLabel")).put("serviceMode", order.optString("serviceMode")))
      if (!prefs.edit().putString(LEDGER, ledger.toString()).commit()) throw IllegalStateException("服務商可能已開票，但本機無法持久化發票 ledger；結果列為 unknown，禁止重送。")
      scheduleReadOnlyCheck(context, force = true)
      JSONObject(order.toString()).put("invoiceStatus", "issued").put("invoice", invoice).put("invoiceNumber", invoiceNumber).put("invoiceIssueAttempt", attempt)
    } catch (e: ProviderRejected) {
      ledger.put(id, JSONObject().put("status", "rejected").put("attempt", attempt).put("provider", provider).put("environment", env).put("message", e.message ?: "服務商拒絕").put("updatedAt", Instant.now().toString()))
      prefs.edit().putString(LEDGER, ledger.toString()).commit()
      JSONObject(order.toString()).put("invoiceStatus", "rejected").put("invoiceError", e.message ?: "服務商拒絕").put("invoiceIssueAttempt", attempt)
    } catch (e: Exception) {
      ledger.put(id, JSONObject().put("status", "unknown").put("attempt", attempt).put("provider", provider).put("environment", env).put("message", "開票結果不明；請先向服務商查詢，不得盲目重送。 ${e.message ?: ""}").put("updatedAt", Instant.now().toString()))
      prefs.edit().putString(LEDGER, ledger.toString()).commit()
      JSONObject(order.toString()).put("invoiceStatus", "unknown").put("invoiceError", "開票結果不明；請先向服務商查詢，不得盲目重送。 ${e.message ?: ""}").put("invoiceIssueAttempt", attempt)
    }
  }

  @Synchronized
  fun voidIfIssued(context: Context, order: JSONObject, reason: String): JSONObject {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val config = LocalStore(context).engineerConfig()
    val ledger = readLedger(prefs); val id = order.optString("id"); val record = ledger.optJSONObject(id)
    if (isPlatformManagedDelivery(order, record)) {
      return JSONObject().put("ok", true).put("invoiceStatus", "skipped_platform_managed")
    }
    val resolvedRecord = record
      ?: run {
        val invoiceNumber = order.optString("invoiceNumber", order.optJSONObject("invoice")?.optString("invoiceNumber", "") ?: "")
        val status = order.optString("invoiceStatus")
        return if (invoiceNumber.isBlank() && status !in setOf("issued", "processing", "unknown", "voiding", "void_unknown")) {
          JSONObject().put("ok", true).put("invoiceStatus", if (status == "rejected") "rejected" else "not_issued")
        } else JSONObject().put("ok", false).put("invoiceStatus", "unknown").put("error", "訂單可能已有服務商發票，但本機缺少安全 ledger 紀錄；為避免誤重開或重開票，請先向服務商查詢。")
      }
    if (resolvedRecord.optString("status") == "voided") return JSONObject().put("ok", true).put("invoiceStatus", "voided")
    if (resolvedRecord.optString("status") == "rejected") return JSONObject().put("ok", true).put("invoiceStatus", "rejected")
    if (!config.optBoolean("invoiceModuleEnabled", true) || !config.optBoolean("eInvoiceModuleEnabled", false)) {
      return JSONObject().put("ok", false).put("invoiceStatus", "module_disabled").put("error", "電子發票模組未開通；未呼叫供應商作廢 API。")
    }
    if (resolvedRecord.optString("status") != "issued") return JSONObject().put("ok", false).put("invoiceStatus", resolvedRecord.optString("status")).put("error", "發票不是已確認開立狀態，不呼叫作廢 API")
    val invoice = resolvedRecord.optJSONObject("invoice") ?: return JSONObject().put("ok", false).put("error", "invoice_record_missing")
    resolvedRecord.put("status", "voiding")
    if (!prefs.edit().putString(LEDGER, ledger.toString()).commit()) {
      return JSONObject().put("ok", false).put("invoiceStatus", "issued").put("error", "作廢前無法持久化安全交易紀錄，未呼叫服務商；付款維持已收款。")
    }
    return try {
      val provider = resolvedRecord.optString("provider", config.optString("invoiceProvider", "amego"))
      val env = resolvedRecord.optString("environment", config.optString("invoiceEnvironment", "test"))
      val activeConfig = configForEnvironment(config, env)
      if (provider == "ecpay") voidEcpay(invoice, activeConfig, env, reason)
      else voidAmego(invoice, activeConfig, reason)
      resolvedRecord.put("status", "voided").put("voidedAt", Instant.now().toString())
      if (!prefs.edit().putString(LEDGER, ledger.toString()).commit()) {
        return JSONObject().put("ok", false).put("invoiceStatus", "void_unknown").put("error", "服務商可能已確認作廢，但本機無法保存結果；付款維持已收款，請先向服務商查詢。")
      }
      JSONObject().put("ok", true).put("invoiceStatus", "voided")
    } catch (e: Exception) {
      resolvedRecord.put("status", "void_unknown").put("message", "作廢結果不明；請先向服務商查詢，不得盲目重送。 ${e.message ?: ""}")
      prefs.edit().putString(LEDGER, ledger.toString()).commit()
      JSONObject().put("ok", false).put("invoiceStatus", "void_unknown").put("error", resolvedRecord.optString("message"))
    }
  }

  @Synchronized
  fun syncProvider(context: Context): JSONObject {
    val store = LocalStore(context)
    val config = store.engineerConfig()
    val provider = config.optString("invoiceProvider", "amego")
    val env = config.optString("invoiceEnvironment", "test")
    val activeConfig = configForEnvironment(config, env)
    val checkedAt = Instant.now().toString()
    val result = try {
      when (provider) {
        "amego" -> syncAmegoTracks(activeConfig, checkedAt)
        "ecpay" -> verifyEcpayInvoicePrint(context, activeConfig, env, checkedAt)
        else -> JSONObject().put("ok", false).put("status", "not_configured").put("message", "未知的電子發票服務商設定。")
      }
    } catch (error: Exception) {
      JSONObject().put("ok", false).put("status", "failed")
        .put("message", "唯讀連線／字軌查詢失敗：${error.message ?: "供應商回應錯誤"}")
    }

    val statusPrefix = invoiceStatusPrefix(provider, env)
    config.put("${statusPrefix}InvoiceConnectionStatus", result.optString("status", "failed"))
      .put("${statusPrefix}InvoiceConnectionMessage", result.optString("message", ""))
      .put("${statusPrefix}InvoiceConnectionAt", checkedAt)
      .put("${statusPrefix}InvoiceCheckPeriod", currentTaipeiPeriodKey())
      .put("${statusPrefix}InvoiceAutoNumberingStatus", result.optString("autoNumberingStatus", "not_verified"))
      .put("${statusPrefix}InvoiceTrackCount", result.optInt("trackCount", 0))
    if (provider == "amego" && result.optBoolean("ok")) {
      config.put("${statusPrefix}InvoiceTrackSyncedAt", checkedAt)
      val remainingKey = if (env == "test") "testInvoiceRemaining" else "invoiceRemaining"
      val prefixKey = if (env == "test") "testInvoicePrefix" else "invoicePrefix"
      val nextNumberKey = if (env == "test") "testInvoiceNextNumber" else "invoiceNextNumber"
      val tracks = result.optJSONArray("tracks") ?: JSONArray()
      val activeTracks = (0 until tracks.length()).mapNotNull { tracks.optJSONObject(it) }
        .filter { it.optBoolean("automatic") && it.optInt("status") == 1 && it.optBoolean("validRange") }
      if (activeTracks.size == 1) {
        val track = activeTracks.single()
        config.put(prefixKey, track.optString("code"))
          .put(remainingKey, track.optInt("remaining", -1))
        if (track.optString("nextNumber").isNotBlank()) config.put(nextNumberKey, track.optString("nextNumber"))
      } else {
        // Do not retain a stale quantity when there is no unique active automatic track.
        config.put(remainingKey, -1)
      }
    }
    val saved = runCatching { store.saveEngineerConfig(config); true }.getOrElse { false }
    result.put("provider", provider).put("environment", env).put("checkedAt", checkedAt).put("settingsSaved", saved)
    if (!saved) result.put("message", result.optString("message") + "；本機狀態保存失敗，請重新整理後再查。")
    return result
  }

  /** Starts best-effort read-only checks off the caller thread; checkout never waits for a sync. */
  @Synchronized
  private fun scheduleReadOnlyCheck(context: Context, force: Boolean = false) {
    if (automaticCheckScheduled) return
    val appContext = context.applicationContext
    val config = runCatching { LocalStore(appContext).engineerConfig() }.getOrNull() ?: return
    if (!config.optBoolean("invoiceModuleEnabled", true) || !config.optBoolean("eInvoiceModuleEnabled", false)) return

    val provider = config.optString("invoiceProvider", "amego")
    if (provider !in setOf("amego", "ecpay")) return
    val env = config.optString("invoiceEnvironment", "test")
    val statusPrefix = invoiceStatusPrefix(provider, env)
    val currentPeriod = currentTaipeiPeriodKey()
    val priorPeriod = config.optString("${statusPrefix}InvoiceCheckPeriod")
    val checkedAt = runCatching { Instant.parse(config.optString("${statusPrefix}InvoiceConnectionAt")) }.getOrNull()
    val remaining = config.optInt(if (env == "test") "testInvoiceRemaining" else "invoiceRemaining", -1)
    val lastCheckAge = checkedAt?.let { (System.currentTimeMillis() - it.toEpochMilli()).coerceAtLeast(0L) }
    val checkIsDue = force || priorPeriod != currentPeriod || checkedAt == null ||
      (lastCheckAge ?: Long.MAX_VALUE) >= AUTO_SYNC_INTERVAL_MILLIS ||
      (remaining in 0..50 && (lastCheckAge ?: Long.MAX_VALUE) >= LOW_TRACK_SYNC_INTERVAL_MILLIS)
    if (!checkIsDue) return

    automaticCheckScheduled = true
    val worker = Thread({
      try {
        // Settings may have changed since the foreground/issue event queued this work.
        val latest = LocalStore(appContext).engineerConfig()
        if (latest.optBoolean("invoiceModuleEnabled", true) && latest.optBoolean("eInvoiceModuleEnabled", false)) {
          syncProvider(appContext)
        }
      } catch (error: Exception) {
        Log.w(TAG, "Background read-only invoice check failed", error)
      } finally {
        synchronized(EInvoiceService) { automaticCheckScheduled = false }
      }
    }, "invoice-readonly-check").apply { isDaemon = true }
    try {
      worker.start()
    } catch (error: Exception) {
      automaticCheckScheduled = false
      Log.w(TAG, "Could not schedule background read-only invoice check", error)
    }
  }

  private fun currentTaipeiPeriodKey(): String {
    val today = java.time.LocalDate.now(ZoneId.of("Asia/Taipei"))
    return "${today.year}-${(today.monthValue - 1) / 2}"
  }

  private fun syncAmegoTracks(activeConfig: JSONObject, checkedAt: String): JSONObject {
    val seller = activeConfig.optString("amegoSellerTaxId").trim()
    val appKey = activeConfig.optString("amegoAppKey").trim()
    require(seller.matches(Regex("\\d{8}")) && appKey.isNotBlank()) { "AMEGO 統一編號或 App Key 未完整設定。" }
    val taipeiNow = java.time.LocalDate.now(ZoneId.of("Asia/Taipei"))
    val year = taipeiNow.year
    val period = (taipeiNow.monthValue - 1) / 2
    val data = JSONObject().put("Year", year).put("Period", period)
    val stamp = (System.currentTimeMillis() / 1000).toString()
    val raw = data.toString()
    val sign = MessageDigest.getInstance("MD5").digest((raw + stamp + appKey).toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it) }
    val form = "invoice=${URLEncoder.encode(seller, "UTF-8")}&data=${URLEncoder.encode(raw, "UTF-8")}&time=$stamp&sign=$sign"
    val response = post("https://invoice.amego.tw/json/track_all", form, "application/x-www-form-urlencoded")
    val code = response.optInt("code", -1)
    require(code == 0) { "AMEGO track_all 回覆 code=$code：${response.optString("msg", "查詢失敗")}" }

    val rawTracks = mutableListOf<JSONObject>()
    collectAmegoTracks(response.opt("data"), rawTracks)
    val tracks = JSONArray()
    rawTracks.forEach { source ->
      val category = source.optInt("category", 0)
      val status = source.optInt("status", 0)
      val startText = source.optString("start", "").trim()
      val endText = source.optString("end", "").trim()
      val start = startText.toLongOrNull()
      val end = endText.toLongOrNull()
      val isAutomatic = category == 1
      val rangeValid = start != null && end != null && start > 0 && end >= start
      val track = JSONObject().put("code", source.optString("code", "").uppercase(java.util.Locale.ROOT))
        .put("category", category).put("automatic", isAutomatic).put("status", status)
        .put("remark", source.optString("remark", "")).put("start", startText).put("end", endText)
        .put("validRange", rangeValid).put("totalBooklet", source.optInt("total_booklet", 0))
      if (isAutomatic && status == 1 && rangeValid) {
        val rawNowText = source.optString("now", "").trim()
        val currentAssigned = if (rawNowText.isBlank() || rawNowText == "null") start!! - 1L else rawNowText.toLongOrNull()
        if (currentAssigned != null && currentAssigned >= start!! - 1L && currentAssigned <= end!!) {
          val remaining = (end!! - currentAssigned).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
          val numberWidth = maxOf(8, startText.length, endText.length)
          val next = if (remaining > 0) (currentAssigned + 1L).toString().padStart(numberWidth, '0') else ""
          track.put("remaining", remaining).put("nextNumber", next)
        } else {
          track.put("validRange", false)
        }
      }
      tracks.put(track)
    }
    val activeCount = (0 until tracks.length()).count { index ->
      val track = tracks.optJSONObject(index)
      track != null && track.optBoolean("automatic") && track.optInt("status") == 1 && track.optBoolean("validRange")
    }
    val autoStatus = when (activeCount) { 1 -> "active"; in 2..Int.MAX_VALUE -> "multiple_active"; else -> "no_active" }
    val message = when (activeCount) {
      1 -> "AMEGO 唯讀連線成功，已同步本期唯一有效的自動配號字軌。"
      in 2..Int.MAX_VALUE -> "AMEGO 唯讀連線成功，但本期有多組有效自動配號字軌；未自行選擇，請於加值中心確認。"
      else -> "AMEGO API 連線成功，但本期查無有效自動配號字軌；請檢查期別與加值中心設定。"
    }
    return JSONObject().put("ok", true).put("status", "connected").put("connectionVerified", true)
      .put("autoNumberingStatus", autoStatus).put("message", message).put("tracks", tracks)
      .put("trackCount", rawTracks.size).put("activeAutomaticTrackCount", activeCount)
      .put("year", year).put("period", period).put("checkedAt", checkedAt)
  }

  private fun verifyEcpayInvoicePrint(context: Context, activeConfig: JSONObject, env: String, checkedAt: String): JSONObject {
    val merchantId = activeConfig.optString("ecpayMerchantId").trim()
    val hashKey = activeConfig.optString("ecpayHashKey")
    val hashIv = activeConfig.optString("ecpayHashIV")
    require(merchantId.isNotBlank() && hashKey.isNotBlank() && hashIv.isNotBlank()) { "ECPay 特店編號、HashKey 或 HashIV 未完整設定。" }
    val ledger = readLedger(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    val keys = ledger.keys()
    val candidates = mutableListOf<JSONObject>()
    while (keys.hasNext()) {
      val record = ledger.optJSONObject(keys.next()) ?: continue
      if (record.optString("status") == "issued" && record.optString("provider") == "ecpay" && record.optString("environment") == env) candidates.add(record)
    }
    val latest = candidates.sortedByDescending { it.optString("issuedAt") }.firstOrNull()
      ?: return JSONObject().put("ok", false).put("status", "unverified").put("connectionVerified", false)
        .put("autoNumberingStatus", "not_verified")
        .put("message", "尚無本機已確認的 ECPay 發票可供唯讀 InvoicePrint 驗證；未建立測試發票，連線狀態維持未驗證。")
    val invoice = latest.optJSONObject("invoice") ?: throw IllegalStateException("既有發票 ledger 缺少發票內容")
    val invoiceNumber = invoice.optString("invoiceNumber")
    val issuedAt = invoice.optString("issuedAt", latest.optString("issuedAt"))
    ecpayInvoicePrint(invoiceNumber, issuedAt, activeConfig, env)
    return JSONObject().put("ok", true).put("status", "connected").put("connectionVerified", true)
      .put("autoNumberingStatus", "not_verified").put("trackCount", 0)
      .put("message", "ECPay 官方 InvoicePrint 唯讀驗證成功；此操作不會開票。雲端配號狀態無安全唯讀 API 可驗證，請至 ECPay 後台確認。")
      .put("checkedAt", checkedAt)
  }

  private fun collectAmegoTracks(value: Any?, out: MutableList<JSONObject>) {
    when (value) {
      is JSONObject -> {
        if (value.optInt("layer", -1) == 3 && value.has("category") && value.has("start") && value.has("end")) {
          out.add(JSONObject(value.toString()))
          return
        }
        val keys = value.keys()
        while (keys.hasNext()) collectAmegoTracks(value.opt(keys.next()), out)
      }
      is JSONArray -> for (index in 0 until value.length()) collectAmegoTracks(value.opt(index), out)
    }
  }

  private fun invoiceStatusPrefix(provider: String, env: String): String = when {
    env == "test" && provider == "amego" -> "testAmego"
    env == "test" -> "testEcpay"
    provider == "amego" -> "amego"
    else -> "ecpay"
  }

  fun quotaWarnings(context: Context): JSONObject {
    val config = LocalStore(context).engineerConfig()
    val env = config.optString("invoiceEnvironment", "test")
    val provider = config.optString("invoiceProvider", "amego")
    val statusPrefix = invoiceStatusPrefix(provider, env)
    val remaining = if (env == "test") config.optInt("testInvoiceRemaining", -1) else config.optInt("invoiceRemaining", -1)
    val today = java.time.LocalDate.now(ZoneId.of("Asia/Taipei"))
    val month = today.monthValue
    val day = today.dayOfMonth
    val newOddPeriod = month % 2 == 1 && day in 1..7
    scheduleReadOnlyCheck(context)
    return JSONObject().put("remaining", remaining).put("lowStock", remaining in 0..50).put("periodChangeReminder", newOddPeriod)
      .put("provider", provider).put("environment", env)
      .put("connectionStatus", config.optString("${statusPrefix}InvoiceConnectionStatus", "not_checked"))
      .put("connectionMessage", config.optString("${statusPrefix}InvoiceConnectionMessage", "尚未執行唯讀連線／字軌查詢。"))
      .put("connectionCheckedAt", config.optString("${statusPrefix}InvoiceConnectionAt", ""))
      .put("autoNumberingStatus", config.optString("${statusPrefix}InvoiceAutoNumberingStatus", "not_verified"))
      .put("trackCount", config.optInt("${statusPrefix}InvoiceTrackCount", 0))
      .put("trackSyncedAt", config.optString("${statusPrefix}InvoiceTrackSyncedAt", ""))
      .put("amegoUrl", "https://www.amego.tw/").put("ecpayUrl", "https://vendor.ecpay.com.tw/")
  }

  private fun readLedger(prefs: android.content.SharedPreferences) = try { JSONObject(prefs.getString(LEDGER, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
  private fun ledgerResult(order: JSONObject, ledger: JSONObject, id: String, status: String, message: String, invoice: JSONObject?, prefs: android.content.SharedPreferences): JSONObject {
    ledger.put(id, JSONObject().put("status", status).put("message", message).put("updatedAt", Instant.now().toString()))
    prefs.edit().putString(LEDGER, ledger.toString()).commit()
    val result = JSONObject(order.toString()).put("invoiceStatus", status).put("invoiceError", message)
    if (invoice != null) result.put("invoice", invoice)
    return result
  }
  private class ProviderRejected(message: String) : Exception(message)
  private fun post(url: String, body: String, contentType: String): JSONObject {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.requestMethod = "POST"; connection.connectTimeout = 12000; connection.readTimeout = 20000
    connection.doOutput = true; connection.setRequestProperty("Content-Type", contentType)
    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
    val status = connection.responseCode
    val stream = if (status in 200..299) connection.inputStream else connection.errorStream
    val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.removePrefix("\uFEFF")?.trim()
      ?: throw IllegalStateException("服務商沒有回傳內容；請檢查網路或稍後再試。")
    if (status !in 200..299) {
      val formatHint = if (text.startsWith("{")) "" else "；回覆不是 JSON（可能是網站錯誤頁或維護頁）"
      throw IllegalStateException("服務商連線回覆 HTTP $status$formatHint；請稍後重試唯讀查詢。")
    }
    if (!text.startsWith("{")) {
      val kind = if (text.startsWith("<") || text.contains("<html", ignoreCase = true)) "HTML 網頁" else "非 JSON 文字"
      throw IllegalStateException("服務商回覆${kind}而不是 JSON；可能是網站錯誤頁或維護頁，請稍後再做唯讀查詢。")
    }
    return try {
      JSONObject(text)
    } catch (_: Exception) {
      throw IllegalStateException("服務商回覆不是有效 JSON；可能是網站錯誤頁或維護頁，請稍後再做唯讀查詢。")
    }
  }
  private fun encEcpay(data: JSONObject, c: JSONObject): String {
    val key = c.optString("ecpayHashKey").toByteArray(Charsets.UTF_8); val iv = c.optString("ecpayHashIV").toByteArray(Charsets.UTF_8)
    require(key.size == 16 && iv.size == 16) { "ECPay HashKey/HashIV 必須各為 16 UTF-8 bytes" }
    val plain = encodeURIComponent(data.toString()).toByteArray(Charsets.UTF_8)
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding"); cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    return Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP)
  }
  private fun decodeEcpay(text: String, c: JSONObject): JSONObject {
    val key = c.optString("ecpayHashKey").toByteArray(Charsets.UTF_8); val iv = c.optString("ecpayHashIV").toByteArray(Charsets.UTF_8)
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding"); cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    val decrypted = String(cipher.doFinal(Base64.decode(text, Base64.DEFAULT)), Charsets.UTF_8)
    return JSONObject(java.net.URLDecoder.decode(decrypted, "UTF-8"))
  }
  private fun encodeURIComponent(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%21", "!").replace("%27", "'").replace("%28", "(").replace("%29", ")").replace("%7E", "~")
  private fun issueEcpay(order: JSONObject, c: JSONObject, env: String): JSONObject {
    require(env == "test" || env == "production") { "請選擇測試或正式環境" }
    val amount = order.optDouble("total").toInt(); require(amount > 0 && amount.toDouble() == order.optDouble("total")) { "發票金額必須為正整數" }
    val items = JSONArray(); val sourceItems = order.optJSONArray("items") ?: JSONArray(); var itemAmountTotal = 0.0
    if (order.optString("serviceMode") == "delivery") {
      items.put(JSONObject().put("ItemSeq", 1).put("ItemName", "外送平台訂單總額").put("ItemCount", 1).put("ItemWord", "式")
        .put("ItemPrice", amount).put("ItemTaxType", "1").put("ItemAmount", amount).put("ItemRemark", order.optString("platformOrderId")))
      itemAmountTotal = amount.toDouble()
    } else {
      for (i in 0 until sourceItems.length()) { val item = sourceItems.optJSONObject(i) ?: continue; val qty = item.optInt("quantity", 1); val price = item.optDouble("unitPrice", 0.0)
        val mods = item.optJSONArray("customizations") ?: item.optJSONArray("choices") ?: JSONArray()
        val discount = (0 until mods.length()).sumOf { mods.optJSONObject(it)?.optDouble("price", 0.0) ?: 0.0 }
        val effectivePrice = price + discount
        require(qty in 1..99999999 && effectivePrice >= 0.0 && effectivePrice.isFinite()) { "ECPay 發票品項數量或單價無效。" }
        val lineAmount = effectivePrice * qty; itemAmountTotal += lineAmount
        val name = buildString { append(item.optString("name")); if (mods.length() > 0) append("（").append((0 until mods.length()).mapNotNull { mods.optJSONObject(it)?.optString("name") }.joinToString("、")).append("）") }
        items.put(JSONObject().put("ItemSeq", i + 1).put("ItemName", name.take(500)).put("ItemCount", qty).put("ItemWord", "份").put("ItemPrice", effectivePrice).put("ItemTaxType", "1").put("ItemAmount", lineAmount).put("ItemRemark", ""))
      }
    }
    require(kotlin.math.round(itemAmountTotal).toInt() == amount) { "ECPay 發票明細合計與應收金額不一致；未送出開票請求。" }
    val invoiceType = order.optString("invoiceType", "paper")
    val carrier = order.optString("carrierId").trim().uppercase(java.util.Locale.ROOT)
    val taxId = order.optString("buyerTaxId").filter { it.isDigit() }
    val donation = order.optString("donationCode").filter { it.isDigit() }
    val name = order.optString("buyerName").trim()
    val address = order.optString("buyerAddress").trim()
    val phone = order.optString("buyerPhone").filter { it.isDigit() }
    val email = order.optString("buyerEmail").trim()
    require(invoiceType in setOf("paper", "mobile_carrier", "company", "donation")) { "發票類型無效" }
    if (invoiceType == "mobile_carrier") require(carrier.matches(Regex("/[A-Z0-9.+-]{7}"))) { "手機載具需為 / 開頭共 8 碼" }
    if (invoiceType == "company") require(taxId.matches(Regex("[0-9]{8}"))) { "公司統一編號需為 8 碼" }
    if (invoiceType == "donation") require(donation.matches(Regex("[0-9]{3,7}"))) { "愛心碼需為 3 至 7 碼" }
    val print = if (invoiceType == "paper" || invoiceType == "company") "1" else "0"
    if (print == "1") {
      require(name.isNotBlank() && address.isNotBlank()) { "ECPay 紙本／統編發票需提供買方姓名與地址" }
      require(phone.isNotBlank() || email.isNotBlank()) { "ECPay 紙本／統編發票需提供電話或電子郵件" }
    }
    val attemptSuffix = order.optInt("invoiceIssueAttempt", 0).coerceAtLeast(0).let { if (it == 0) "" else "T${it.coerceAtMost(999_999_999)}" }
    val relateNumber = "POS" + order.optString("id").filter { it.isLetterOrDigit() }.take((47 - attemptSuffix.length).coerceAtLeast(0)) + attemptSuffix
    val data = JSONObject().put("MerchantID", c.optString("ecpayMerchantId")).put("RelateNumber", relateNumber)
      .put("CustomerIdentifier", if (invoiceType == "company") taxId else "")
      .put("CustomerName", if (invoiceType == "company" && name.isBlank()) taxId else name)
      .put("CustomerAddr", address).put("CustomerPhone", phone).put("CustomerEmail", email)
      .put("Print", print).put("Donation", if (invoiceType == "donation") "1" else "0")
      .put("LoveCode", if (invoiceType == "donation") donation else "")
      .put("CarrierType", if (invoiceType == "mobile_carrier") "3" else "")
      .put("CarrierNum", if (invoiceType == "mobile_carrier") carrier else "")
      .put("TaxType", "1").put("SalesAmount", amount).put("InvType", "07").put("vat", "1").put("Items", items)
    val url = if (env == "production") "https://einvoice.ecpay.com.tw/B2CInvoice/Issue" else "https://einvoice-stage.ecpay.com.tw/B2CInvoice/Issue"
    val outer = JSONObject().put("MerchantID", c.optString("ecpayMerchantId")).put("RqHeader", JSONObject().put("Timestamp", System.currentTimeMillis() / 1000)).put("Data", encEcpay(data, c))
    val response = post(url, outer.toString(), "application/json"); if (response.optInt("TransCode") != 1) throw ProviderRejected(response.optString("TransMsg", "ECPay transport rejected"))
    val result = decodeEcpay(response.optString("Data"), c); if (result.optInt("RtnCode") != 1) throw ProviderRejected(result.optString("RtnMsg", "ECPay rejected"))
    val invoiceNumber = result.optString("InvoiceNo")
    val issuedAt = result.optString("InvoiceDate")
    val invoice = JSONObject().put("invoiceNumber", invoiceNumber).put("issuedAt", issuedAt)
      .put("randomCode", result.optString("RandomNumber")).put("remainingInvoiceCount", result.optInt("RemainingAllowance", -1))
    if (print == "1") {
      try {
        val html = ecpayInvoicePrint(invoiceNumber, issuedAt, c, env)
        invoice.put("invoiceHtml", html)
      } catch (error: Exception) {
        // The invoice issuance is already confirmed. Preserve that state; printing can be retried via official InvoicePrint.
        invoice.put("printError", "發票已開立，但未取得 ECPay 官方 InvoiceHtml：${error.message ?: "列印資料取得失敗"}")
      }
    }
    return invoice.put("sellerTaxId", c.optString("ecpaySellerTaxId"))
  }

  private fun ecpayInvoicePrint(invoiceNumber: String, issuedAt: String, c: JSONObject, env: String): String {
    val date = issuedAt.take(10).replace('/', '-')
    require(invoiceNumber.matches(Regex("[A-Z]{2}\\d{8}")) && date.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
      "ECPay InvoicePrint 所需發票號碼或日期格式不正確。"
    }
    val data = JSONObject().put("MerchantID", c.optString("ecpayMerchantId"))
      .put("InvoiceNo", invoiceNumber).put("InvoiceDate", date).put("PrintStyle", "3")
    val url = if (env == "production") "https://einvoice.ecpay.com.tw/B2CInvoice/InvoicePrint" else "https://einvoice-stage.ecpay.com.tw/B2CInvoice/InvoicePrint"
    val outer = JSONObject().put("MerchantID", c.optString("ecpayMerchantId"))
      .put("RqHeader", JSONObject().put("Timestamp", System.currentTimeMillis() / 1000)).put("Data", encEcpay(data, c))
    val response = post(url, outer.toString(), "application/json")
    if (response.optInt("TransCode") != 1) throw IllegalStateException("ECPay InvoicePrint transport rejected: ${response.optString("TransMsg")}")
    val result = decodeEcpay(response.optString("Data"), c)
    if (result.optInt("RtnCode") != 1) throw ProviderRejected("ECPay InvoicePrint rejected: ${result.optString("RtnMsg")}")
    val invoiceHtml = result.optString("InvoiceHtml").trim()
    val uri = runCatching { java.net.URI(invoiceHtml) }.getOrNull()
    val host = uri?.host?.lowercase(java.util.Locale.ROOT).orEmpty()
    require(uri?.let { it.scheme.equals("https", true) &&
      (host == "ecpay.com.tw" || host.endsWith(".ecpay.com.tw")) &&
      (it.port == -1 || it.port == 443) } == true) {
      "ECPay InvoicePrint 未回傳官方 HTTPS InvoiceHtml 網址。"
    }
    return invoiceHtml
  }
  private fun issueAmego(order: JSONObject, c: JSONObject): JSONObject {
    val seller = c.optString("amegoSellerTaxId"); require(seller.matches(Regex("\\d{8}"))) { "AMEGO 統一編號須為 8 位數" }
    val amount=order.optDouble("total").toInt(); require(amount>0 && amount.toDouble()==order.optDouble("total")) { "發票金額必須為正整數" }
    val items = JSONArray(); val input = order.optJSONArray("items") ?: JSONArray(); var itemAmountTotal = 0.0
    if (order.optString("serviceMode") == "delivery") {
      items.put(JSONObject().put("Description", "外送平台訂單總額").put("Quantity", 1).put("Unit", "式")
        .put("UnitPrice", amount).put("Amount", amount).put("Remark", order.optString("platformOrderId")))
      itemAmountTotal = amount.toDouble()
    } else {
      for (i in 0 until input.length()) { val item=input.optJSONObject(i) ?: continue; val qty=item.optInt("quantity",1); val price=item.optDouble("unitPrice",0.0); val mods=item.optJSONArray("customizations") ?: JSONArray()
        val discount=(0 until mods.length()).sumOf { mods.optJSONObject(it)?.optDouble("price",0.0) ?: 0.0 }
        val effectivePrice=price+discount
        require(qty in 1..99999999 && effectivePrice >= 0.0 && effectivePrice.isFinite()) { "AMEGO 發票品項數量或單價無效。" }
        val lineAmount=effectivePrice*qty; itemAmountTotal+=lineAmount
        val name=buildString { append(item.optString("name")); if(mods.length()>0) append("（").append((0 until mods.length()).mapNotNull{mods.optJSONObject(it)?.optString("name")}.joinToString("、")).append("）") }
        items.put(JSONObject().put("Description",name.take(256)).put("Quantity",qty).put("Unit","份").put("UnitPrice",effectivePrice).put("Amount",lineAmount).put("Remark",""))
      }
    }
    require(kotlin.math.round(itemAmountTotal).toInt() == amount) { "AMEGO 發票明細合計與應收金額不一致；未送出開票請求。" }
    val invoiceType=order.optString("invoiceType","paper")
    val carrier=order.optString("carrierId").trim().uppercase(java.util.Locale.ROOT)
    val taxId=order.optString("buyerTaxId").filter{it.isDigit()}
    val donation=order.optString("donationCode").filter{it.isDigit()}
    val buyerName=order.optString("buyerName").trim()
    require(invoiceType in setOf("paper","mobile_carrier","company","donation")) { "發票類型無效" }
    if(invoiceType=="mobile_carrier") require(carrier.matches(Regex("/[A-Z0-9.+-]{7}"))) { "手機載具需為 / 開頭共 8 碼" }
    if(invoiceType=="company") require(taxId.matches(Regex("[0-9]{8}"))) { "公司統一編號需為 8 碼" }
    if(invoiceType=="donation") require(donation.matches(Regex("[0-9]{3,7}"))) { "愛心碼需為 3 至 7 碼" }
    val buyerIdentifier=if(invoiceType=="company") taxId else "0000000000"
    val taxAmount=if(invoiceType=="company") amount - kotlin.math.round(amount / 1.05).toInt() else 0
    val attemptSuffix=order.optInt("invoiceIssueAttempt",0).coerceAtLeast(0).let { if(it==0) "" else "T${it.coerceAtMost(999_999_999)}" }
    val amegoOrderId="POS"+order.optString("id").filter{it.isLetterOrDigit()}.take((37-attemptSuffix.length).coerceAtLeast(0))+attemptSuffix
    val data=JSONObject().put("OrderId",amegoOrderId).put("BuyerIdentifier",buyerIdentifier)
      .put("BuyerName",if(invoiceType=="company" && buyerName.isBlank()) taxId else buyerName.ifBlank { "消費者" })
      .put("CarrierType",if(invoiceType=="mobile_carrier") "3J0002" else "")
      .put("CarrierId1",if(invoiceType=="mobile_carrier") carrier else "").put("CarrierId2",if(invoiceType=="mobile_carrier") carrier else "")
      .put("NPOBAN",if(invoiceType=="donation") donation else "")
      .put("ProductItem",items).put("SalesAmount",amount-taxAmount).put("FreeTaxSalesAmount",0).put("ZeroTaxSalesAmount",0)
      .put("TaxType",1).put("TaxRate",0.05).put("TaxAmount",taxAmount).put("TotalAmount",amount).put("DetailVat",1).put("DetailAmountRound",1)
    val stamp=(System.currentTimeMillis()/1000).toString(); val raw=data.toString(); val sign=MessageDigest.getInstance("MD5").digest((raw+stamp+c.optString("amegoAppKey").trim()).toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
    val form="invoice=${URLEncoder.encode(seller,"UTF-8")}&data=${URLEncoder.encode(raw,"UTF-8")}&time=$stamp&sign=$sign"
    val response=post("https://invoice-api.amego.tw/json/f0401",form,"application/x-www-form-urlencoded")
    if(response.optInt("code",response.optJSONObject("data")?.optInt("code",-1) ?: -1)!=0) throw ProviderRejected(response.optString("message",response.optString("msg","AMEGO rejected")))
    val nested=response.optJSONObject("data") ?: response
    val issuedRaw=nested.optString("invoice_time")
    val issuedAt=issuedRaw.toLongOrNull()?.let { Instant.ofEpochSecond(it).toString() } ?: issuedRaw
    val invoiceNumber=nested.optString("invoice_number")
    require(invoiceNumber.matches(Regex("[A-Z]{2}\\d{8}"))) { "AMEGO 回應未提供有效 10 碼發票號碼；結果列為 unknown，請先向服務商查詢，不得重送。" }
    return JSONObject().put("invoiceNumber",invoiceNumber).put("issuedAt",issuedAt).put("randomCode",nested.optString("random_number"))
      .put("barcodeString",nested.optString("barcode")).put("leftQrString",nested.optString("qrcode_left")).put("rightQrString",nested.optString("qrcode_right"))
      .put("sellerTaxId", seller).put("buyerIdentifier", buyerIdentifier).put("totalAmount", amount).put("items", items)
      .put("remainingInvoiceCount",nested.optInt("remaining_invoice_count",-1))
  }
  private fun voidEcpay(invoice: JSONObject,c: JSONObject,env:String,reason:String) {
    val invoiceNumber=invoice.optString("invoiceNumber")
    require(invoiceNumber.matches(Regex("[A-Z]{2}\\d{8}"))) { "ECPay 發票號碼格式錯誤，停止作廢。" }
    val date=invoice.optString("issuedAt").take(10)
    require(date.matches(Regex("\\d{4}[-/]\\d{2}[-/]\\d{2}"))) { "ECPay InvoiceDate 格式不正確，停止作廢。" }
    val data=JSONObject().put("MerchantID",c.optString("ecpayMerchantId")).put("InvoiceNo",invoiceNumber).put("InvoiceDate",date).put("Reason",reason.take(20))
    val url=(if(env=="production")"https://einvoice.ecpay.com.tw/B2CInvoice/Issue" else "https://einvoice-stage.ecpay.com.tw/B2CInvoice/Issue").replace("/Issue","/Invalid")
    val outer=JSONObject().put("MerchantID",c.optString("ecpayMerchantId")).put("RqHeader",JSONObject().put("Timestamp",System.currentTimeMillis()/1000)).put("Data",encEcpay(data,c)); val response=post(url,outer.toString(),"application/json")
    if(response.optInt("TransCode")!=1) throw IllegalStateException("ECPay void outcome unknown"); val result=decodeEcpay(response.optString("Data"),c); if(result.optInt("RtnCode")!=1) throw ProviderRejected(result.optString("RtnMsg","ECPay void rejected"))
  }
  private fun voidAmego(invoice:JSONObject,c:JSONObject,reason:String) {
    val invoiceNumber=invoice.optString("invoiceNumber")
    require(invoiceNumber.matches(Regex("[A-Z]{2}\\d{8}"))) { "AMEGO 發票號碼格式錯誤，停止作廢。" }
    val raw=JSONArray().put(JSONObject().put("CancelInvoiceNumber",invoiceNumber).put("CancelReason",reason.take(20))).toString(); val stamp=(System.currentTimeMillis()/1000).toString()
    val sign=MessageDigest.getInstance("MD5").digest((raw+stamp+c.optString("amegoAppKey").trim()).toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
    val form="invoice=${URLEncoder.encode(c.optString("amegoSellerTaxId"),"UTF-8")}&data=${URLEncoder.encode(raw,"UTF-8")}&time=$stamp&sign=$sign"
    val response=post("https://invoice-api.amego.tw/json/f0501",form,"application/x-www-form-urlencoded"); if(response.optInt("code",response.optJSONObject("data")?.optInt("code",-1) ?: -1)!=0) throw ProviderRejected(response.optString("message","AMEGO void rejected"))
  }
}
