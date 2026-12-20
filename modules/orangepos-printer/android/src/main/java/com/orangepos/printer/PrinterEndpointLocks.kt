package com.orangepos.printer

import kotlinx.coroutines.sync.Mutex
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** One process-wide queue per physical printer endpoint. */
object PrinterEndpointLocks {
  private val locks = ConcurrentHashMap<String, Mutex>()

  /** Canonical target key shared by Expo sends and direct native sends. */
  @JvmStatic
  fun keyForTarget(target: Map<String, Any>): String = when (target["connection"] as? String) {
    "network" -> {
      val host = target["host"] as? String ?: throw IllegalArgumentException("缺少印表機 IP。")
      val normalizedHost = host.trim().split(".").joinToString(".") {
        it.toIntOrNull()?.toString() ?: it.lowercase(Locale.ROOT)
      }
      "network:$normalizedHost:${(target["port"] as? Number)?.toInt() ?: 9100}"
    }
    "bluetooth-spp" -> {
      val address = target["address"] as? String ?: throw IllegalArgumentException("請先選擇已配對藍牙設備。")
      "bluetooth:${address.trim().replace('-', ':').uppercase(Locale.ROOT)}"
    }
    "usb" -> {
      val deviceName = target["deviceId"] as? String ?: throw IllegalArgumentException("請先選擇 USB 設備。")
      "usb:${deviceName.trim()}"
    }
    else -> throw IllegalArgumentException("不支援的傳輸方式：${target["connection"]}")
  }

  /** Retrieve the shared queue lock for a printer target. */
  @JvmStatic
  fun lockForTarget(target: Map<String, Any>): Mutex = lockForKey(keyForTarget(target))

  /** Retrieve the shared queue lock for an already canonicalized target key. */
  @JvmStatic
  fun lockForKey(key: String): Mutex = locks.computeIfAbsent(key) { Mutex() }
}
