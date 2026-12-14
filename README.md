# 橘點遠端接單助手（OrangePOS Remote Helper）

這是獨立的 Expo／React Native Android 專案，供 Android POS 主機在店內執行。程式沒有雲端資料庫依賴。顧客訂單、菜單及門市設定由本機服務保存；雙機模式下新訂單自動寫入共享資料夾，單機模式下訂單留在本機看板供店員處理。App 不會因為傳輸成功就宣稱已實際印出紙本。

## 本機開發

需要 Node.js 22、pnpm 9 及 Android SDK。安裝套件後產生 Android 原生專案，再執行 Expo 或 Gradle：

```bash
pnpm install
pnpm prebuild:android
pnpm android
# 或
pnpm build:apk
```

Expo 本機模組位於 `modules/orangepos-native`；Android 設定外掛位於 `plugins/`。產生的 `android/` 目錄不納入原始碼管理，可用 `pnpm prebuild:android` 重新建立。

## 功能檔案

店員看板及工程師首次開通／隱藏面板在單頁 `app/index.tsx`，以 React state 切換。顧客點餐頁、總部菜單管理頁及多分店監控頁分別位於 `web/customer.html`、`web/hq-orangepos.html`、`web/hq-monitor.html`。Android 本機 API、前景服務、開機接收器及共享資料夾存取由 Expo 原生模組提供。

`/api/ping` 提供門市狀態，`/api/menu` 提供菜單，`/api/orders` 接收訂單，`/api/order-status` 回報製作狀態。總部頁使用 `/api/hq/*` 管理設定及菜單。API 使用本機 JSON／Android 儲存空間，不連接遠端資料庫。本機 `/api/orders` POST 依來源 IP 每分鐘最多接受 3 筆，超限回傳 `ip_rate_limit_exceeded`。

## APK 工作流程

`.github/workflows/build-apk.yml` 在 push 事件中只會對包含 `[build-apk]` 的 commit 執行 Release APK 編譯，也可從 GitHub Actions 手動啟動。工作流程使用 Cloudflare 官方最新 source tag，以 Go+cgo 與 Android NDK 編譯 Android ARM64 執行檔，而非把一般 Linux release binary 直接改名後打包；會比對 APK 中執行檔與建置檔的 SHA-256。APK 僅建置 ARM64，Release variant 使用專案預設 debug keystore 簽署；正式發佈需改用店家持有且妥善備份的簽章金鑰。

依賴套件需維持 Expo SDK 58 相容版本（`expo-modules-core` 為 `~58.2.1`）；舊的 `3.0.30` 內含 Kotlin 2.1.20 Gradle plugin，會與 Gradle 9.4.1 的 Kotlin metadata 衝突。不要單純降級 Gradle：Android Gradle Plugin 9.2 要求 Gradle 9.4.1。參考 [Expo 的 Kotlin／Gradle 衝突調查](https://github.com/expo/expo/issues/49550)、[SDK 58 發佈說明](https://expo.dev/changelog/sdk-58)及 [AGP 9.2 相容性表](https://developer.android.com/build/releases/agp-9-2-0-release-notes)。

Cloudflare [下載文件](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/downloads/) 未將 Android 列為一般支援平台；本專案另以 Android NDK/cgo 編譯並核對 ELF 使用 `/system/bin/linker64`，再由 App 的 native library 目錄啟動 Quick Tunnel。這與通用 Linux binary 不同，但仍不等於 Cloudflare 對任意 Android/POS 的相容性保證，特定裝置、網路與長時間背景行為必須實機測試。

## USB 備份與換機還原

工程師面板可用 Android SAF 選擇 USB 隨身碟資料夾，授權 URI 會持續保存。匯出檔名為 `orangepos_helper_backup.json`，含 Tunnel Token、公開網址、店名、接單設定、營業時間、黑名單、訂單上限與最新本機菜單。Token 以明文保存在備份檔，請妥善保管 USB。

一鍵還原會匯入上述設定與菜單。Android SAF 的 USB 與 POS 資料夾授權不會隨備份移轉；換機後需在新機重新授權 `Download/OrangePOS/`。訂單歷史不包含在工程師備份中。

## POS JSON 對接格式

雙機模式下助手會讀取主機的 `menu_sync.json`，總部菜單編輯器儲存時也會將更新後的菜單寫回此檔並標記 `updatedBy: "helper"`；單機模式則寫入 App 本機菜單。頂層需有 `categories` 陣列；分類以 `id`／`name` 關聯商品的 `categoryId`／`category`。商品可位於分類的 `items`、`products`、`menuItems`，或頂層商品陣列，識別可用 `id`、`productId`、`code`，必要時以 `name` 回退。商品客製群組支援自身的 `customizations`／`options`／`optionGroups`，也支援頂層 `customizations`／`customizationGroups` 透過商品或分類的 `customizationIds`／`groupIds` 關聯；群組支援 `mode`、`min`、`max`、`choices`，選項可用 `price`／`extraPrice`／`addPrice`。以下為此專案總部頁匯出的菜單形狀：

```json
{
  "categories": [{
    "id": "cat-drink",
    "name": "飲料",
    "items": [{
      "id": "tea-001",
      "name": "紅茶",
      "price": 45,
      "soldOut": false,
      "timePrice": false,
      "options": [{
        "id": "sugar",
        "name": "甜度",
        "mode": "single",
        "min": 0,
        "max": 1,
        "choices": [{ "id": "half", "label": "半糖", "price": 0 }]
      }]
    }]
  }]
}
```

雙機模式收到訂單後會依設定寫入 POS 共享資料夾的 `incoming_orders/order_{id}_{timestamp}.json`，單機模式則保存在本機。訂單物件含 `id`／`orderId`、`orderType`（`REMOTE`、`DINE_IN` 或 `TAKEOUT`）、`source`、`sourceType`、`sourceLabel`、`status`、`phone`／`phoneNumber`、`deviceId`、`pickupTime`、`tableNumber`、`carrierId`、`items`、`total`／`amount`、`units`、`createdAt` 及 `updatedAt`。每個明細含 `id`、`productId`、`name`、`quantity`／`qty`、`unitPrice`／`price` 及 `customizations`／`choices`；客製項目含 `group`／`groupId`、`name`／`optionId`、`price` 與 `quantity`。自動接單啟用時狀態為 `preparing`，否則為待確認；此為資料交付，不代表印表機已實際出紙。

POS 可在 `ready_orders/ready_{id}.json` 放置 JSON 狀態檔；內容提供 `id` 或 `orderId` 即可，例如 `{ "id": "abc123" }`。助手每兩秒掃描 `ready_*.json`，成功更新本機訂單為 `ready` 後刪除狀態檔。顧客等餐頁每 4 秒查詢訂單狀態，訂單完成、取消或頁面進入背景時停止輪詢；頁面回到前景後才重新啟動。

## 裝置與安全設定

首次啟動需由授權工程師輸入開通密碼。後續在看板標題連點五次並再次驗證，可開啟隱藏工程師面板。總部管理密碼由部署環境的 Secret 設定提供，正式使用前應確認憑證與最小權限。

Android 11 的 POS 資料夾與 USB 備份授權由系統文件選擇器提供。總部支援 QR 需要工程師填入 Tunnel 公開網址。

## 驗證狀態

2026-12-14 通知快捷修正通過 `npx tsc --noEmit`、`:orangepos-native:compileReleaseKotlin`、Expo Android embed、`./gradlew assembleRelease --no-daemon`、APK 簽章、ZIP 完整性及 `zipalign -c -v 4` 檢查。合併 Manifest 含 `Theme.NoDisplay` 的 `QuickActionProxyActivity`、補印 Receiver 與 Headless Service，且沒有 `SYSTEM_ALERT_WINDOW`；Release 維持 `minifyEnabled false`、`shrinkResources false`。新版檔名為 `OrangePOS_Remote_Helper_QuickActionProxy_Release_20261214.apk`。建置前 18 份既有根目錄 APK 與 Gradle 預設輸出雜湊均未改變。

實體 Android 平板、通知列 Action、Android 13 權限彈窗、開機恢復、無障礙設定流程與實際印表機出紙尚未驗證。需在目標機種驗證 Quick Tunnel 長時間連線、背景限制、USB 授權、Bluetooth Classic SPP 配對，以及印表機型號的 Big5 字形、紙寬、切刀與實際出紙；此 APK 使用專案 debug keystore 簽章，非 Play Store／正式商用發佈簽章。

## 前景通知列快捷操作

通知列提供「補印最後一單」、「測試外送單」及「打開小助手」三個 Action。前兩個使用 `PendingIntent.getActivity` 指向 `exported=false`、`excludeFromRecents=true`、`Theme.NoDisplay` 的 `QuickActionProxyActivity`；代理 Activity 立即分派工作並 `finish()`，不開啟小助手主畫面。補印由獨立 Receiver 啟動 Headless JS Service，顯示「正在補印最後一單...」Toast，重用既有 JS 收據／TSPL 格式器與 `OrangePosPrinter.printBatch` 傳輸；它只領取有送印標記的非測試、非補印、未取消外送快照，並用短期原子鎖避免並行重複，絕不變更訂單、營業額或發票。測試快捷先排隊，待無障礙服務確認 Uber Eats／foodpanda 畫面恢復後才啟動既有八品項測試列印；既有抓單服務收到外送 App 前景事件時仍會依設定自動擷取並逐頁捲動訂單。測試資料不寫入正式訂單或銷售紀錄。「打開小助手」是唯一指向主畫面的 Action。工程師面板仍提供 Android 13 受限制設定導引。

軟體編譯與 APK 靜態檢查已通過；通知 Action 點擊後是否能在各 Android 廠牌上收起通知欄並立即返回外送 App、Headless JS 初始化、無障礙事件時序、USB 權限及實際紙本輸出仍須用目標平板驗證。背景政策可能延遲或限制服務；傳輸成功不代表印表機已實際出紙，編譯成功不能代替實機驗收。
