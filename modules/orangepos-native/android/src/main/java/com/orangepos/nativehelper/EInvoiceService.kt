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
  private const val AMEGO_TEST_TAX_ID = "12345678"
  private const val AMEGO_TEST_APP_KEY = "sHeq7t8G1wiQvhAuIM27"
  private const val ECPAY_TEST_MERCHANT_ID = "2000132"
  private const val ECPAY_TEST_HASH_KEY = "ejCk326UnaZWKisg"
  private const val ECPAY_TEST_HASH_IV = "q9jcZX8Ib9LM8wYk"

  @Synchronized
  fun issueIfEnabled(context: Context, order: JSONObject): JSONObject {
    if (order.optBoolean("reprintFlag") || order.optBoolean("historicalReprint") || order.optBoolean("isHistoricalOrder")) {
      return JSONObject(order.toString()).put("invoiceStatus", "skipped_historical_reprint")
        .put("invoiceError", "歷史補印不會開立新電子發票。")
    }
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val store = LocalStore(context)
    val config = store.engineerConfig()
    if (!store.isHqModuleAllowed("invoice")) return JSONObject(order.toString()).put("invoiceStatus", "blocked_hq_module")
      .put("invoiceError", "總部尚未放行電子發票模組；未呼叫供應商。")
    if (!config.optBoolean("invoiceModuleEnabled", true) || !config.optBoolean("invoiceAutoIssue", false)) return JSONObject(order.toString())
    val provider = config.optString("invoiceProvider", "amego")
    val env = config.optString("invoiceEnvironment", "test")
    val ledger = readLedger(prefs)
    val id = order.optString("id")
    val previous = ledger.optJSONObject(id)
    if (previous != null) {
      return JSONObject(order.toString()).put("invoiceStatus", previous.optString("status", "unknown"))
        .put("invoiceError", previous.optString("message", ""))
        .put("invoice", previous.optJSONObject("invoice") ?: JSONObject.NULL)
    }
    val credsOk = if (env == "test") provider in setOf("amego", "ecpay")
      else if (provider == "ecpay") listOf("ecpayMerchantId", "ecpayHashKey", "ecpayHashIV", "ecpaySellerTaxId").all { config.optString(it).isNotBlank() }
      else listOf("amegoSellerTaxId", "amegoAppKey").all { config.optString(it).isNotBlank() }
    if (!credsOk) return JSONObject(order.toString()).put("invoiceStatus", "disabled").put("invoiceError", "電子發票憑證未完整設定；未呼叫供應商。")
    val deliveryOrder = order.optString("serviceMode") == "delivery"
    val amountAvailable = order.optBoolean("amountAvailable", !order.optBoolean("totalEstimated", false))
    if (deliveryOrder && (!amountAvailable || order.optBoolean("totalEstimated", false) || order.optDouble("total", 0.0) <= 0.0)) {
      return JSONObject(order.toString()).put("invoiceStatus", "skipped").put("invoiceError", "外送畫面未提供可用總額，未開立電子發票。")
    }
    if (deliveryOrder && order.optBoolean("autoCaptureEligible")) {
      val items = order.optJSONArray("items") ?: return JSONObject(order.toString()).put("invoiceStatus", "skipped").put("invoiceError", "外送明細不完整，未開立電子發票。")
      var itemsTotal = 0.0
      for (index in 0 until items.length()) {
        val item = items.optJSONObject(index) ?: return JSONObject(order.toString()).put("invoiceStatus", "skipped").put("invoiceError", "外送品項格式不完整，未開立電子發票。")
        val quantity = item.optInt("quantity", 0)
        val unitPrice = item.optDouble("unitPrice", Double.NaN)
        if (quantity !in 1..99 || !unitPrice.isFinite() || unitPrice < 0.0) return JSONObject(order.toString()).put("invoiceStatus", "skipped").put("invoiceError", "外送品項金額不完整，未開立電子發票。")
        itemsTotal += quantity * unitPrice
      }
      if (kotlin.math.abs(itemsTotal - order.optDouble("total", 0.0)) > 0.01) return JSONObject(order.toString()).put("invoiceStatus", "skipped").put("invoiceError", "外送品項合計與訂單總額不符，未開立電子發票。")
    }
    if (order.optDouble("total", 0.0) <= 0 || order.optJSONArray("items")?.length() == 0) return ledgerResult(order, ledger, id, "rejected", "訂單沒有有效品項或金額。", null, prefs)
    ledger.put(id, JSONObject().put("status", "processing").put("startedAt", Instant.now().toString()).put("provider", provider))
    if (!prefs.edit().putString(LEDGER, ledger.toString()).commit()) {
      return JSONObject(order.toString()).put("invoiceStatus", "unknown").put("invoiceError", "本機無法持久保存開票鎖；未呼叫服務商。")
    }
    return try {
      val providerConfig = credentialsFor(config, provider, env)
      val response = if (provider == "ecpay") issueEcpay(order, providerConfig, env) else issueAmego(order, providerConfig)
      val invoice = JSONObject(response.toString()).put("provider", provider).put("issuedAt", response.optString("issuedAt", Instant.now().toString()))
      val sellerTaxId = response.optString("sellerTaxId").ifBlank { providerConfig.optString(if (provider == "ecpay") "ecpaySellerTaxId" else "amegoSellerTaxId") }
      invoice.put("sellerTaxId", sellerTaxId)
        .put("storeName", config.optString("storeName", "橘點門市"))
        .put("sellerAddress", config.optString("invoiceSellerAddress"))
        .put("totalAmount", order.optDouble("total", 0.0))
        .put("taxAmount", Math.round(order.optDouble("total", 0.0) * 5.0 / 105.0))
        .put("salesAmount", order.optDouble("total", 0.0) - Math.round(order.optDouble("total", 0.0) * 5.0 / 105.0))
        .put("items", JSONArray(order.optJSONArray("items")?.toString() ?: "[]"))
      val hasOfficialQr = invoice.optString("leftQrString").isNotBlank() && invoice.optString("rightQrString").isNotBlank()
      val printDataComplete = hasOfficialQr && sellerTaxId.matches(Regex("\\d{8}")) && config.optString("invoiceSellerAddress").isNotBlank() && invoice.optString("invoiceNumber").isNotBlank() && invoice.optString("randomCode").isNotBlank()
      invoice.put("invoicePrintStatus", if (printDataComplete) "pending" else "blocked_missing_qr")
      if (!printDataComplete) invoice.put("invoicePrintError", if (provider == "ecpay") "ECPay Issue 未回傳正式雙 QR 列印資料；未送印。需使用供應商核准的 POS 列印資料/API。" else "AMEGO 未回傳完整證明聯 QR／賣方統編；未送印。")
      val envSuffix = if (env == "production") "Production" else "Test"
      val remaining = response.optInt("remainingInvoiceCount", config.optInt("invoice${envSuffix}Remaining", -1))
      if (remaining >= 0) {
        invoice.put("remainingInvoiceCount", remaining)
        config.put("invoice${envSuffix}Remaining", remaining).put("invoiceRemaining", remaining)
      }
      val invoiceNumber = invoice.optString("invoiceNumber")
      val numberMatch = Regex("^([A-Za-z]{2})(\\d+)$").matchEntire(invoiceNumber)
      if (numberMatch != null) {
        val prefix = numberMatch.groupValues[1].uppercase(java.util.Locale.ROOT)
        val nextNumber = (numberMatch.groupValues[2].toLongOrNull()?.plus(1L) ?: 0L).toString().takeIf { it != "0" } ?: numberMatch.groupValues[2]
        config.put("invoice${envSuffix}Prefix", prefix).put("invoice${envSuffix}NextNumber", nextNumber)
          .put("invoicePrefix", prefix).put("invoiceNextNumber", nextNumber)
      }
      if (remaining >= 0 || numberMatch != null) store.saveEngineerConfig(config)
      ledger.put(id, JSONObject().put("status", "issued").put("provider", provider).put("invoice", invoice).put("issuedAt", Instant.now().toString()))
      if (!prefs.edit().putString(LEDGER, ledger.toString()).commit()) {
        val unknown = JSONObject(order.toString()).put("invoiceStatus", "unknown").put("invoiceError", "服務商回覆成功但本機 ledger 寫入失敗；請先向服務商查詢，不得重送。")
        ledger.put(id, JSONObject().put("status", "unknown").put("provider", provider).put("message", unknown.optString("invoiceError")).put("updatedAt", Instant.now().toString()))
        prefs.edit().putString(LEDGER, ledger.toString()).commit()
        return unknown
      }
      JSONObject(order.toString()).put("invoiceStatus", "issued").put("invoice", invoice)
        .put("invoicePrintStatus", invoice.optString("invoicePrintStatus"))
        .put("invoicePrintError", invoice.optString("invoicePrintError"))
    } catch (e: ProviderRejected) {
      ledger.put(id, JSONObject().put("status", "rejected").put("provider", provider).put("message", e.message ?: "服務商拒絕").put("updatedAt", Instant.now().toString()))
      prefs.edit().putString(LEDGER, ledger.toString()).commit()
      JSONObject(order.toString()).put("invoiceStatus", "rejected").put("invoiceError", e.message ?: "服務商拒絕")
    } catch (e: Exception) {
      ledger.put(id, JSONObject().put("status", "unknown").put("provider", provider).put("message", "開票結果不明；請先向服務商查詢，不得盲目重送。 ${e.message ?: ""}").put("updatedAt", Instant.now().toString()))
      prefs.edit().putString(LEDGER, ledger.toString()).commit()
      JSONObject(order.toString()).put("invoiceStatus", "unknown").put("invoiceError", "開票結果不明；請先向服務商查詢，不得盲目重送。")
    }
  }

  fun voidIfIssued(context: Context, order: JSONObject, reason: String): JSONObject {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val config = LocalStore(context).engineerConfig()
    val ledger = readLedger(prefs); val id = order.optString("id"); val record = ledger.optJSONObject(id) ?: return JSONObject().put("ok", true).put("invoiceStatus", "not_issued")
    if (record.optString("status") == "voided") return JSONObject().put("ok", true).put("invoiceStatus", "voided")
    if (record.optString("status") != "issued") return JSONObject().put("ok", false).put("invoiceStatus", record.optString("status")).put("error", "發票不是已確認開立狀態，不呼叫作廢 API")
    val invoice = record.optJSONObject("invoice") ?: return JSONObject().put("ok", false).put("error", "invoice_record_missing")
    record.put("status", "voiding"); prefs.edit().putString(LEDGER, ledger.toString()).commit()
    return try {
      val provider = record.optString("provider", config.optString("invoiceProvider", "amego"))
      val env = config.optString("invoiceEnvironment", "test")
      val providerConfig = credentialsFor(config, provider, env)
      if (provider == "ecpay") voidEcpay(invoice, providerConfig, env, reason)
      else voidAmego(invoice, providerConfig, reason)
      record.put("status", "voided").put("voidedAt", Instant.now().toString()); prefs.edit().putString(LEDGER, ledger.toString()).commit()
      JSONObject().put("ok", true).put("invoiceStatus", "voided")
    } catch (e: Exception) {
      record.put("status", "void_unknown").put("message", "作廢結果不明；請先向服務商查詢，不得盲目重送。 ${e.message ?: ""}")
      prefs.edit().putString(LEDGER, ledger.toString()).commit()
      JSONObject().put("ok", false).put("invoiceStatus", "void_unknown").put("error", record.optString("message"))
    }
  }

  fun quotaWarnings(context: Context): JSONObject {
    val config = LocalStore(context).engineerConfig()
    val remaining = config.optInt("invoiceRemaining", -1)
    val month = java.time.LocalDate.now(ZoneId.of("Asia/Taipei")).monthValue
    val day = java.time.LocalDate.now(ZoneId.of("Asia/Taipei")).dayOfMonth
    val biMonthEnd = month % 2 == 0 && day in 25..30
    return JSONObject().put("remaining", remaining).put("lowStock", remaining in 0..49).put("periodChangeReminder", biMonthEnd)
      .put("amegoUrl", "https://www.amego.tw/").put("ecpayUrl", "https://vendor.ecpay.com.tw/")
  }

  private fun readLedger(prefs: android.content.SharedPreferences) = try { JSONObject(prefs.getString(LEDGER, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
  private fun credentialsFor(config: JSONObject, provider: String, env: String): JSONObject {
    val result = JSONObject(config.toString())
    if (env != "test") return result
    if (provider == "ecpay") return result.put("ecpayMerchantId", ECPAY_TEST_MERCHANT_ID)
      .put("ecpayHashKey", ECPAY_TEST_HASH_KEY).put("ecpayHashIV", ECPAY_TEST_HASH_IV)
    return result.put("amegoSellerTaxId", AMEGO_TEST_TAX_ID).put("amegoAppKey", AMEGO_TEST_APP_KEY)
  }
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
    val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: throw IllegalStateException("empty_provider_response")
    if (status !in 200..299) throw IllegalStateException("provider_http_$status")
    return JSONObject(text)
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
    val items = JSONArray(); val sourceItems = order.optJSONArray("items") ?: JSONArray()
    if (order.optString("serviceMode") == "delivery") {
      items.put(JSONObject().put("ItemSeq", 1).put("ItemName", "外送平台訂單總額").put("ItemCount", 1).put("ItemWord", "式")
        .put("ItemPrice", amount).put("ItemTaxType", "1").put("ItemAmount", amount).put("ItemRemark", order.optString("platformOrderId")))
    } else {
      for (i in 0 until sourceItems.length()) { val item = sourceItems.optJSONObject(i) ?: continue; val qty = item.optInt("quantity", 1); val price = item.optDouble("unitPrice", 0.0)
        val mods = item.optJSONArray("customizations") ?: JSONArray(); val name = buildString { append(item.optString("name")); if (mods.length() > 0) append("（").append((0 until mods.length()).mapNotNull { mods.optJSONObject(it)?.optString("name") }.joinToString("、")).append("）") }
        items.put(JSONObject().put("ItemSeq", i + 1).put("ItemName", name.take(500)).put("ItemCount", qty).put("ItemWord", "份").put("ItemPrice", price).put("ItemTaxType", "1").put("ItemAmount", (price * qty).toInt()).put("ItemRemark", ""))
      }
    }
    val carrier = order.optString("carrierId").uppercase()
    val data = JSONObject().put("MerchantID", c.optString("ecpayMerchantId")).put("RelateNumber", "POS" + order.optString("id").filter { it.isLetterOrDigit() }.take(37))
      .put("CustomerIdentifier", "").put("CustomerName", "消費者").put("CustomerEmail", order.optString("customerEmail", order.optString("email", ""))).put("Print", "0").put("Donation", "0")
      .put("CarrierType", if (carrier.isNotBlank()) "3" else "").put("CarrierNum", carrier).put("TaxType", "1").put("SalesAmount", amount).put("InvType", "07").put("vat", "1").put("Items", items)
    val url = if (env == "production") "https://einvoice.ecpay.com.tw/B2CInvoice/Issue" else "https://einvoice-stage.ecpay.com.tw/B2CInvoice/Issue"
    val outer = JSONObject().put("MerchantID", c.optString("ecpayMerchantId")).put("RqHeader", JSONObject().put("Timestamp", System.currentTimeMillis() / 1000)).put("Data", encEcpay(data, c))
    val response = post(url, outer.toString(), "application/json"); if (response.optInt("TransCode") != 1) throw ProviderRejected(response.optString("TransMsg", "ECPay transport rejected"))
    val result = decodeEcpay(response.optString("Data"), c); if (result.optInt("RtnCode") != 1) throw ProviderRejected(result.optString("RtnMsg", "ECPay rejected"))
    return JSONObject().put("invoiceNumber", result.optString("InvoiceNo")).put("issuedAt", result.optString("InvoiceDate")).put("randomCode", result.optString("RandomNumber"))
      .put("barcodeString", result.optString("Barcode", result.optString("PosBarCode")))
      .put("leftQrString", result.optString("QRCode_Left", result.optString("QRCodeLeft")))
      .put("rightQrString", result.optString("QRCode_Right", result.optString("QRCodeRight")))
      .put("sellerTaxId", result.optString("SellerIdentifier"))
      .put("remainingInvoiceCount", result.optInt("RemainingAllowance", -1))
  }
  private fun issueAmego(order: JSONObject, c: JSONObject): JSONObject {
    val seller = c.optString("amegoSellerTaxId"); require(seller.matches(Regex("\\d{8}"))) { "AMEGO 統一編號須為 8 位數" }
    val amount=order.optDouble("total").toInt(); require(amount>0 && amount.toDouble()==order.optDouble("total")) { "發票金額必須為正整數" }
    val items = JSONArray(); val input = order.optJSONArray("items") ?: JSONArray()
    if (order.optString("serviceMode") == "delivery") {
      items.put(JSONObject().put("Description", "外送平台訂單總額").put("Quantity", 1).put("Unit", "式")
        .put("UnitPrice", amount).put("Amount", amount).put("Remark", order.optString("platformOrderId")))
    } else {
      for (i in 0 until input.length()) { val item=input.optJSONObject(i) ?: continue; val qty=item.optInt("quantity",1); val price=item.optDouble("unitPrice",0.0); val mods=item.optJSONArray("customizations") ?: JSONArray()
        val name=buildString { append(item.optString("name")); if(mods.length()>0) append("（").append((0 until mods.length()).mapNotNull{mods.optJSONObject(it)?.optString("name")}.joinToString("、")).append("）") }
        items.put(JSONObject().put("Description",name.take(256)).put("Quantity",qty).put("Unit","份").put("UnitPrice",price).put("Amount",price*qty).put("Remark",""))
      }
    }
    val carrier=order.optString("carrierId").uppercase()
    val data=JSONObject().put("OrderId",("POS"+order.optString("id").filter{it.isLetterOrDigit()}).take(40)).put("BuyerIdentifier","0000000000").put("BuyerName","消費者")
      .put("CarrierType",if(carrier.isNotBlank()) "3J0002" else "").put("CarrierId1",carrier).put("CarrierId2",carrier).put("NPOBAN","")
      .put("ProductItem",items).put("SalesAmount",amount).put("FreeTaxSalesAmount",0).put("ZeroTaxSalesAmount",0).put("TaxType",1).put("TaxRate",0.05).put("TaxAmount",0).put("TotalAmount",amount).put("DetailVat",1).put("DetailAmountRound",1)
    val stamp=(System.currentTimeMillis()/1000).toString(); val raw=data.toString(); val sign=MessageDigest.getInstance("MD5").digest((raw+stamp+c.optString("amegoAppKey").trim()).toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
    val form="invoice=${URLEncoder.encode(seller,"UTF-8")}&data=${URLEncoder.encode(raw,"UTF-8")}&time=$stamp&sign=$sign"
    val response=post("https://invoice-api.amego.tw/json/f0401",form,"application/x-www-form-urlencoded")
    if(response.optInt("code",response.optJSONObject("data")?.optInt("code",-1) ?: -1)!=0) throw ProviderRejected(response.optString("message",response.optString("msg","AMEGO rejected")))
    val nested=response.optJSONObject("data") ?: response
    return JSONObject().put("invoiceNumber",nested.optString("invoice_number")).put("issuedAt",nested.optString("invoice_time")).put("randomCode",nested.optString("random_number"))
      .put("barcodeString",nested.optString("barcode")).put("leftQrString",nested.optString("qrcode_left")).put("rightQrString",nested.optString("qrcode_right")).put("remainingInvoiceCount",nested.optInt("remaining_invoice_count",-1))
  }
  private fun voidEcpay(invoice: JSONObject,c: JSONObject,env:String,reason:String) {
    val date=invoice.optString("issuedAt").take(10); val data=JSONObject().put("MerchantID",c.optString("ecpayMerchantId")).put("InvoiceNo",invoice.optString("invoiceNumber")).put("InvoiceDate",date).put("Reason",reason.take(20))
    val url=(if(env=="production")"https://einvoice.ecpay.com.tw/B2CInvoice/Issue" else "https://einvoice-stage.ecpay.com.tw/B2CInvoice/Issue").replace("/Issue","/Invalid")
    val outer=JSONObject().put("MerchantID",c.optString("ecpayMerchantId")).put("RqHeader",JSONObject().put("Timestamp",System.currentTimeMillis()/1000)).put("Data",encEcpay(data,c)); val response=post(url,outer.toString(),"application/json")
    if(response.optInt("TransCode")!=1) throw IllegalStateException("ECPay void outcome unknown"); val result=decodeEcpay(response.optString("Data"),c); if(result.optInt("RtnCode")!=1) throw ProviderRejected(result.optString("RtnMsg","ECPay void rejected"))
  }
  private fun voidAmego(invoice:JSONObject,c:JSONObject,reason:String) {
    val raw=JSONArray().put(JSONObject().put("CancelInvoiceNumber",invoice.optString("invoiceNumber")).put("CancelReason",reason.take(20))).toString(); val stamp=(System.currentTimeMillis()/1000).toString()
    val sign=MessageDigest.getInstance("MD5").digest((raw+stamp+c.optString("amegoAppKey").trim()).toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
    val form="invoice=${URLEncoder.encode(c.optString("amegoSellerTaxId"),"UTF-8")}&data=${URLEncoder.encode(raw,"UTF-8")}&time=$stamp&sign=$sign"
    val response=post("https://invoice-api.amego.tw/json/f0501",form,"application/x-www-form-urlencoded"); if(response.optInt("code",response.optJSONObject("data")?.optInt("code",-1) ?: -1)!=0) throw ProviderRejected(response.optString("message","AMEGO void rejected"))
  }
}
