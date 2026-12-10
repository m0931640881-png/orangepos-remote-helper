# 橘點遠端接單助手（OrangePOS Remote Helper）

這是獨立的 Expo／React Native Android 專案，供 Android POS 主機在店內執行。程式沒有雲端資料庫或店員帳號依賴。顧客訂單、菜單及門市設定由本機服務保存，主機系統只會在店員確認接單後收到訂單 JSON；App 不會自動列印。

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

店員看板及工程師首次開通／隱藏面板在 `app/(tabs)/index.tsx`。顧客點餐頁、總部菜單管理頁及多分店監控頁分別位於 `web/customer.html`、`web/hq-orangepos.html`、`web/hq-monitor.html`。Android 本機 API、前景服務、開機接收器及共享資料夾存取由 Expo 原生模組提供。

`/api/ping` 提供門市狀態，`/api/menu` 提供菜單，`/api/orders` 接收訂單，`/api/order-status` 回報製作狀態。總部頁使用 `/api/hq/*` 管理設定及菜單。API 使用本機 JSON／Android 儲存空間，不連接遠端資料庫。

## APK 工作流程

`.github/workflows/build-apk.yml` 在 push 事件中只會對包含 `[build-apk]` 的 commit 執行 Release APK 編譯，也可從 GitHub Actions 手動啟動。工作流程先完成 Expo Android prebuild，再下載 [Cloudflare 官方最新 Release](https://github.com/cloudflare/cloudflared/releases/latest) 的 `cloudflared-linux-arm64`，以 Release checksum 驗證後放入 `android/app/src/main/jniLibs/arm64-v8a/libcloudflared.so`。APK 僅建置 ARM64，Release variant 使用預設 debug keystore 簽署；正式發佈需改用店家持有的簽章金鑰。

依賴套件需維持 Expo SDK 58 相容版本（`expo-modules-core` 為 `~58.2.1`）；舊的 `3.0.30` 內含 Kotlin 2.1.20 Gradle plugin，會與 Gradle 9.4.1 的 Kotlin metadata 衝突。不要單純降級 Gradle：Android Gradle Plugin 9.2 要求 Gradle 9.4.1。參考 [Expo 的 Kotlin／Gradle 衝突調查](https://github.com/expo/expo/issues/49550)、[SDK 58 發佈說明](https://expo.dev/changelog/sdk-58)及 [AGP 9.2 相容性表](https://developer.android.com/build/releases/agp-9-2-0-release-notes)。

Cloudflare [下載文件](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/downloads/) 將該執行檔列為 Linux ARM64，未列 Android 為支援平台；相同的 ARM64 指令集不代表 Linux 執行檔相容 Android 的 linker 與系統函式庫。本實作只會嘗試從 APK 解出的 native library 目錄執行 `libcloudflared.so tunnel run --token <TOKEN>`，不代表已完成 Android 移植；能否在特定 Android 版本與 POS 機型運行，必須用實機測試。可用含 `[build-apk]` 的 commit 推送觸發，或手動啟動 Actions。

## USB 備份與換機還原

工程師面板可用 Android SAF 選擇 USB 隨身碟資料夾，授權 URI 會持續保存。匯出檔名為 `orangepos_helper_backup.json`，含 Tunnel Token、公開網址、店名、接單設定、營業時間、黑名單、訂單上限與最新本機菜單。Token 以明文保存在備份檔，請妥善保管 USB。

一鍵還原會匯入上述設定與菜單。Android SAF 的 USB 與 POS 資料夾授權不會隨備份移轉；換機後需在新機重新授權 `Download/OrangePOS/`。訂單歷史不包含在工程師備份中。

## POS JSON 對接格式

`menu_sync.json` 由助手讀取，不會回寫。頂層必須有 `categories` 陣列；分類使用 `id`、`name`、`items`，餐點使用 `id`、`name`、`price`、`soldOut`、`timePrice`、`options`。客製群組使用 `id`、`name`、`mode`、`min`、`max`、`choices`；選項使用 `id`、`label`、`price`。以下為此專案總部頁匯出的菜單形狀：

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

店員確認或重新送入後，助手才會寫 `incoming_orders/order_{id}.json`。訂單物件含 `id`、`status`、`phone`、`deviceId`、`pickupTime`、`items`、`total`、`amount`、`units`、`createdAt` 及 `updatedAt`。每個明細含 `id`、`productId`、`name`、`quantity`、`qty`、`unitPrice`、`price` 及 `customizations`；客製項目含 `group`、`name`、`price`。初次確認寫入的 `status` 為 `preparing`。同一訂單重送會覆寫同名檔案，不會自動列印。

POS 可在 `ready_orders/ready_{id}.json` 放置 JSON 狀態檔；內容提供 `id` 或 `orderId` 即可，例如 `{ "id": "abc123" }`。助手每兩秒掃描 `ready_*.json`，成功更新本機訂單為 `ready` 後刪除狀態檔。

## 裝置與安全設定

首次啟動需由工程師輸入開通密碼 `88996688`。後續在看板標題連點五次並再次驗證，可開啟隱藏工程師面板。總部後台預設密碼同為 `88996688`；正式使用前應依部署環境變更密碼與憑證。

Android 11 的 POS 資料夾與 USB 備份授權由系統文件選擇器提供。總部支援 QR 需要工程師填入 Tunnel 公開網址。

## 驗證狀態

已通過 `pnpm exec tsc --noEmit`、三份來源 HTML 與 APK 內嵌副本逐一比對及 JavaScript 語法檢查、Git whitespace 檢查和 `CI=1 pnpm exec expo prebuild --platform android --clean --no-install`。prebuild 產物確認 API 30、ARM64-only、legacy native library extraction 與 cloudflared strip exclusion。Cloudflare 最新官方資產的 SHA-256、AArch64 ELF 標頭及上游授權檔下載均已核對。

此 Sandbox 沒有 Android SDK，因此不在本機執行 Gradle APK 編譯；APK 建置與 cloudflared 封裝驗證由 GitHub Actions 處理。尚未實機驗證 Android 上的 Linux cloudflared，也需在目標 POS 測試 Android USB SAF 權限流程。
