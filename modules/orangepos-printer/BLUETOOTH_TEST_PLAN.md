# Bluetooth Classic SPP 列印測試計畫

## 範圍與執行方式

原生單元測試使用 fake callback／scheduler 驗證 Kotlin policy，不要求藍牙權限、配對硬體或等待真實時間。從專案根目錄執行：

```bash
cd android
./gradlew :orangepos-printer:testDebugUnitTest --console=plain
```

測試類別：`modules/orangepos-printer/android/src/test/java/com/orangepos/printer/BluetoothReliabilityPolicyTest.kt`。policy 與 Android 模組共用，測試並非比對 Kotlin 原始碼字串。

## 自動化 JVM 單元案例

| ID | 行為 | 自動驗證內容 |
|---|---|---|
| BT-U01 | 安全 RFCOMM 成功 | 只呼叫 secure connector，不進入後續 fallback，也不等待重試 |
| BT-U02 | 非安全 RFCOMM 成功 | secure 失敗後呼叫 insecure；成功即停止，不呼叫反射通道 |
| BT-U03 | 反射 RFCOMM 成功 | 順序為 secure → insecure → reflection；第三種成功即停止 |
| BT-U04 | 失敗 socket 收尾 | 每次失敗觸發 close hook；最後成功的候選連線不被關閉 |
| BT-U05 | 全部方法都失敗 | 每輪三種策略依序嘗試，共最多 3 輪／9 次；輪間只等待兩次且各 800ms；最後拋出明確錯誤 |
| BT-U06 | 長資料分包 | 600 bytes 分為 256、256、88 bytes；重組 bytes 與輸入完全相同；每包 flush 並等待 20ms |
| BT-U07 | 部分寫入失敗 | 寫入錯誤直接往上拋出，該 payload 不由分包器自動重送 |
| BT-U08 | 心跳時序及內容 | 每次排程等待值為 30,000ms；每次送出精確 `10 04 01` 三 bytes 狀態查詢 |
| BT-U09 | 心跳停止 | 連線在排程等待中結束時不再送查詢，迴圈退出 |

重試的 800ms 與心跳 30 秒皆使用 fake pause/wait 記錄參數，不讓測試真睡眠。這驗證排程策略；不等同於 Android OS、藍牙堆疊或印表機對實際時鐘的整合驗證。

## Android／實機端到端驗收矩陣

以下項目需要自訂 Android build 及至少一台已配對的 Bluetooth Classic SPP ESC/POS 印表機。Expo Go 不包含本專案原生模組。測試時應記錄 Android 版本、平板型號、印表機型號／韌體、配對狀態、連線方式及結果；不要以 API 回報 bytes written 代表已出紙。

| ID | 前置／操作 | 通過條件 | 執行層級 |
|---|---|---|---|
| BT-E01 | 已配對且開機的 SPP 印表機；列印測試收據 | 權限允許、資料送出、收據實際完整出紙；確認切紙／走紙正常 | Android + 實機 |
| BT-E02 | 清除配對或關閉印表機藍牙；觸發列印 | 最終顯示連線錯誤，三策略／三輪後退出，不凍結 UI；恢復設備後可再次連線 | Android + 實機 |
| BT-E03 | 若測試設備可分別拒絕安全／非安全 RFCOMM，透過受控測試夾具使前一策略失敗 | 日誌中的 connector 呼叫順序與 secure → insecure → reflection 一致；成功策略後不再嘗試後續策略 | Android + 假／可控設備 |
| BT-E04 | 先以測試替身驗證三種 RFCOMM connector 均失敗，再檢查資源狀態 | 每個建立過的失敗 socket 都關閉；最大重試後無殘留 socket；實機層不以強制干擾生產設備替代 fake 測試 | Android instrumentation / fake |
| BT-E05 | 傳送大於 1 KiB、包含繁體中文及多個品項的長單 | 實際紙面末段完整、無亂序／缺字；記錄傳輸錯誤及是否可能已部分出紙 | Android + 實機 |
| BT-E06 | ESC/POS 印表機連線並靜置至少 65 秒；於約 30 秒與 60 秒時間點觀察 | 原生記錄顯示每 30 秒寫入 `10 04 01`；紙上沒有新增可見字元／額外單據；設備未因閒置失聯 | Android + 實機 |
| BT-E07 | 心跳等待期間切換/關閉連線或執行模組 teardown | 心跳 job 停止，socket 關閉；不再對舊 socket 寫入 | Android instrumentation + 實機抽測 |
| BT-E08 | 以指定 Bluetooth SPP 目標印一張長單，故意在中途斷電或斷線 | 操作端收到明確失敗；同一訂單不可自動重送；只允許使用者明確手動補印並提示可能重複出紙 | Android + 實機 |
| BT-E09 | TSPL 模式列印後觀察連線／時間超過 30 秒 | TSPL 工作結束後連線關閉，不執行 ESC/POS 心跳 | Android + 實機 |
| BT-E10 | Android 背景切換、螢幕熄滅、系統回收 process，再檢查連線 | 如 process 被回收，承認心跳中止；回到前景後下一次列印可重新連線。此模組不是 system foreground service，不要求強制停止後仍保活 | Android + 實機 |

## 已知界線

- JVM 測試驗證策略協調器，不會建立真實 `BluetoothSocket`，無法證明某台印表機支援安全／非安全 RFCOMM 或反射通道。
- `10 04 01` 是 ESC/POS 即時狀態查詢命令；某些機型／韌體可能不支援或回應不同。即使不含列印文字，也必須驗證不吐紙、不干擾長單，否則應由設備設定停用心跳或調整策略。
- SPP 通道通常不能確認紙張、切刀或實際出紙狀態。傳輸成功只能表示資料已交給 socket 寫入流程。
- Android 強制停止 app 或回收 process 時，這個 CoroutineScope 會停止；測試不承諾 app process 結束後仍有系統級背景保活。
- 任何機型實測結果須依 Android 版本、印表機韌體、紙寬及 ESC/POS 字碼設定分別記錄。
