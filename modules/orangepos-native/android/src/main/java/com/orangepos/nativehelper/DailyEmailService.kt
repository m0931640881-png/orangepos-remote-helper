package com.orangepos.nativehelper

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.Socket
import java.time.LocalDate
import java.time.LocalTime
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal object DailyEmailService {
  fun sendIfDue(context: Context, now: LocalTime = LocalTime.now(java.time.ZoneId.of("Asia/Taipei"))): Boolean {
    val store = LocalStore(context)
    val config = store.engineerConfig()
    if (!config.optBoolean("reconciliationModuleEnabled", true)) return false
    val recipient = config.optString("bossEmail").trim()
    val sendTime = config.optString("closingSendTime").trim()
    val host = normalizeSmtpHost(config.optString("smtpHost", "smtp.gmail.com"))
    val user = config.optString("smtpUser").trim()
    val password = config.optString("smtpPassword")
    val port = config.optInt("smtpPort", 465).coerceIn(1, 65535)
    val useTls = config.optBoolean("smtpUseTls", true)
    if (recipient.isBlank() || host.isBlank() || user.isBlank() || password.isBlank() || !recipient.contains('@')) return false
    val rawBcc = config.optString("hqBackupEmail").trim()
    val bcc = rawBcc.takeIf { it.matches(Regex("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$")) && !it.equals(recipient, ignoreCase = true) }
    if (rawBcc.isNotBlank() && bcc == null) Log.w("OrangePOSMail", "HQ BCC address is invalid or duplicates the report recipient; no BCC envelope recipient will be used.")
    if (bcc == null) Log.i("OrangePOSMail", "No valid HQ BCC address is configured; the owner report is sent without an HQ copy.")
    val scheduled = runCatching { LocalTime.parse(sendTime) }.getOrNull() ?: return false
    if (now.isBefore(scheduled)) return false
    val today = LocalDate.now(java.time.ZoneId.of("Asia/Taipei")).toString()
    val prefs = context.getSharedPreferences("orangepos_remote_helper", Context.MODE_PRIVATE)
    if (prefs.getString("daily_email_sent_date", "") == today) return false
    val body = store.dailySalesCsv()
    if (body.isBlank()) return false
    val machineCode = store.licenseStatus().optString("machineCode", "----")
    val storeName = config.optString("storeName").trim().ifBlank { config.optString("storeId", "store") }
    smtpSend(host, port, user, password, recipient, bcc, today, body, useTls, storeName, machineCode)
    prefs.edit().putString("daily_email_sent_date", today).commit()
    return true
  }

  private fun normalizeSmtpHost(value: String): String {
    val input = value.trim()
    val host = input.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "").trimEnd('/').lowercase(java.util.Locale.ROOT)
    return if (host in setOf("", "gmail.com", "www.gmail.com", "smtp.gmail.com")) "smtp.gmail.com" else input
  }

  private fun encodeSubject(value: String): String {
    val chunks = mutableListOf<String>()
    val current = StringBuilder()
    var index = 0
    while (index < value.length) {
      val codePoint = value.codePointAt(index)
      val piece = String(Character.toChars(codePoint))
      if (current.isNotEmpty() && (current.toString() + piece).toByteArray(Charsets.UTF_8).size > 42) {
        chunks += current.toString(); current.clear()
      }
      current.append(piece); index += Character.charCount(codePoint)
    }
    if (current.isNotEmpty()) chunks += current.toString()
    return chunks.joinToString("\r\n ") { "=?UTF-8?B?${Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)}?=" }
  }

  private fun smtpSend(host: String, port: Int, user: String, password: String, recipient: String, bcc: String?, date: String, csv: String, useTls: Boolean, storeName: String, machineCode: String) {
    var socket: Socket = if (useTls && port == 465) (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(host, port) else Socket(host, port)
    socket.soTimeout = 15000
    if (socket is SSLSocket) socket.startHandshake()
    var reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
    var writer = socket.getOutputStream().bufferedWriter(Charsets.US_ASCII)
    fun response(expected: Int) {
      var code = -1
      do {
        val line = reader.readLine() ?: throw IllegalStateException("SMTP connection closed")
        if (line.length < 3) throw IllegalStateException("SMTP malformed response")
        code = line.substring(0, 3).toIntOrNull() ?: -1
        if (code != expected) throw IllegalStateException("SMTP error $line")
      } while (line.length > 3 && line[3] == '-')
    }
    fun command(value: String, expected: Int) { writer.write(value); writer.write("\r\n"); writer.flush(); response(expected) }
    try {
      response(220); command("EHLO orangepos.local", 250)
      if (useTls && port != 465) {
        command("STARTTLS", 220)
        socket = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, port, true) as SSLSocket
        (socket as SSLSocket).startHandshake()
        reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII); writer = socket.getOutputStream().bufferedWriter(Charsets.US_ASCII)
        command("EHLO orangepos.local", 250)
      }
      command("AUTH LOGIN", 334); command(Base64.encodeToString(user.toByteArray(), Base64.NO_WRAP), 334); command(Base64.encodeToString(password.toByteArray(), Base64.NO_WRAP), 235)
      command("MAIL FROM:<$user>", 250); command("RCPT TO:<$recipient>", 250); bcc?.let { command("RCPT TO:<$it>", 250) }; command("DATA", 354)
      val boundary = "orange-${System.currentTimeMillis()}"
      val subject = "[${storeName.replace(Regex("[\\r\\n\\u0000-\\u001f]"), " ").take(80)} - ${machineCode.take(16)}] OrangePOS daily sales report $date"
      val encodedSubject = encodeSubject(subject)
      val message = buildString {
        append("From: <$user>\r\nTo: <$recipient>\r\nSubject: $encodedSubject\r\nMIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=\"$boundary\"\r\n\r\n")
        append("--$boundary\r\nContent-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n")
        append(Base64.encodeToString("附件為今日訂單摘要 CSV。".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)).append("\r\n")
        append("--$boundary\r\nContent-Type: text/csv; charset=UTF-8; name=\"OrangePOS-$date.csv\"\r\nContent-Disposition: attachment; filename=\"OrangePOS-$date.csv\"\r\nContent-Transfer-Encoding: base64\r\n\r\n")
        append(Base64.encodeToString(csv.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)).append("\r\n--$boundary--\r\n")
      }.replace("\n.", "\n..")
      writer.write(message); writer.write("\r\n.\r\n"); writer.flush(); response(250); command("QUIT", 221)
    } finally { runCatching { socket.close() } }
  }
}
