# OrangePOS Android native module

This is an Expo Modules API v2 local module for Expo SDK 58. Expo autolinking discovers it from `modules/orangepos-native`; Android implementation and bundled static pages are under `android/src/main`.

## Required project integration

The local module is discovered from `modules/orangepos-native`. The root `app.config.ts` already includes the plugin after `expo-build-properties`:

```ts
"./plugins/with-orangepos-native"
```

Then run Android prebuild/build. Expo build properties set Android `minSdkVersion 30`; the plugin enables local cleartext HTTP and service/network/boot permissions. The module manifest merges the server service, boot receiver, and picker activity. Do not use Expo Go: build a native Android development or production app. Expo autolinking resolves this module from the local modules directory.

## JavaScript API

Import from `modules/orangepos-native`:

- `startServer()` / `stopServer()`
- `getPendingOrders()` / `getOrderHistory()`
- `acceptOrder(id)` / `rejectOrder(id, blockPhone)` / `setOrderStatus(id, status)`
- `pickSharedFolder()` / `testSharedFolder()`
- `saveEngineerConfig(config)` / `getEngineerConfig()`

Engineer configuration, including `cloudflareToken`, `publicUrl`, and the granted `folderUri`, is returned only by the native engineer methods and is persisted in app-private SharedPreferences; there is no engineer HTTP endpoint. A cloudflared/tunnel executable is not included or fabricated. Saving a token/hostname does not itself start a tunnel; a separately supplied, compatible Android executable and lifecycle integration are required.

## Local service and APIs

The foreground service binds a bounded HTTP server to `0.0.0.0:8080` and shows `橘點遠端接單助手運行中`. A boot/package-replaced receiver starts it. CORS allows `GET`, `POST`, and `OPTIONS`. Fixed bundled pages are served from APK assets: `/` uses `index.html` copied from `web/customer.html`, `/hq-orangepos` uses `web/hq-orangepos.html`, and `/hq-monitor.html` uses `web/hq-monitor.html`. All three APK page assets are synchronized from those project sources.

Implemented routes:

- `GET /api/ping`, `GET /api/menu`, `GET /api/order-status?id=…`, `GET /api/captcha?deviceId=…`
- `POST /api/orders`
- HQ login: `POST /api/hq/login`; then bearer-token-protected `GET /api/hq/config`, `GET|POST /api/hq/menu`, and `POST /api/hq/settings`
- bearer-token-protected `GET /api/orders`, `POST /api/orders/{id}/accept`, `POST /api/orders/{id}/reject`, and `POST /api/orders/{id}/reject-block`

HQ password is read from app-private configuration; three failed logins lock HQ login for 30 minutes. Order creation validates `09########` phone numbers, duplicate pending/preparing phone/device orders, rejected-number blacklist, server-stored four-digit one-use challenge (five-minute expiry), the locally saved menu and selected options, maximum order amount (default NT$1,500), and maximum item units (default 15). Orders, menu, settings, challenge records, login state and engineer config use local app-private SharedPreferences/JSON only. Order status polling returns both `{ order }` and top-level `id`/`status` for compatibility.

The SAF picker initially suggests `Download/OrangePOS` and persists the user-granted directory tree. Only after staff acceptance, the service writes `incoming_orders/order_<id>.json`. It checks `menu_sync.json` every three seconds without deleting the POS source file. It scans `ready_orders/ready_<id>.json` every two seconds and deletes a ready notification after applying it. SAF uses document-provider APIs and fixed filenames/strict ID checks rather than arbitrary filesystem paths. SAF operations remain unavailable until a folder has been selected and granted.

## Virtual printer capture to persistent delivery orders (stage 2.5)

After a TCP 9100 or Bluetooth SPP job is decoded, only ESC/POS text parses that identify exactly one supported platform (`Uber Eats` or `foodpanda`), an explicit positive total, and line amounts that add exactly to the total are eligible for automatic booking. OCR-only output and incomplete/ambiguous parses remain available as the latest capture for review; they are not booked or auto-printed. The platform marker is receipt text, not cryptographic source authentication, so a sender able to submit arbitrary printer bytes can spoof it.

Eligible jobs are synchronously committed to app-private `orders`, `delivery_snapshots`, and the 24-hour dedupe map in one SharedPreferences editor transaction before a Headless JS task is started. Dedupe uses platform + platform order number; if the number is absent, it uses a SHA-256 fingerprint of platform, total, items, and notes. Consequently, two legitimate identical orders without platform numbers inside 24 hours may be conflated. A durable dispatch claim prevents concurrent/restarted automatic whole-order sends. A claim still pending after five minutes is recorded as unknown/failed and is not automatically resent.

Headless JS reuses the existing receipt and TSPL label formatter/transport. Automatic delivery receipts require the dedicated delivery printer to be enabled; they do not silently fall back to the kitchen printer. When automatic invoicing is enabled, the existing invoice ledger is serialized and prevents a second provider call for the same internal order. Proof printing requires issued invoice data and the dedicated invoice printer; the app's foreground invoice poller and Headless path share one durable print claim. Incomplete official QR/seller data blocks proof printing. Existing receipt and TSPL layout code is unchanged.

Raw Bluetooth/USB/TCP transport has no paper-ejection acknowledgement. A successful write means only that bytes were handed to the transport, not that paper printed. A partial write, process death, or failure to save the result can leave an unknown physical outcome; automatic whole-order resend is intentionally avoided, and an operator must inspect paper before manually reprinting. This is an at-most-once bias, not an exactly-once print guarantee. The foreground order list polls every three seconds while active.

## Bluetooth SPP receipt receiver

The native foreground receiver accepts Bluetooth Classic RFCOMM/SPP jobs, retries its server socket after disconnects, filters the requested status queries, and stores the most recent parsed receipt locally. The parser recognizes common ESC/POS `GS v 0` and `ESC *` raster forms and runs bundled offline Chinese ML Kit OCR; text decoding tries UTF-8, Big5, and GBK. Order number, total, item, and note extraction uses conservative text patterns and is format-dependent; it is not guaranteed to parse every POS receipt accurately. See the stage 2.5 flow above for the narrow auto-booking and auto-print eligibility gates.

The service can select only `TM-m30-ORANGE`, `Star Micronics`, or `CK710-UWB-ORANGE`. On Android 12+, Bluetooth Connect/Advertise runtime permissions are required. The 300-second discoverability request opens Android's own confirmation UI; the app cannot silently enable discoverability or confirm the user's choice from this request. Virtual ready replies are not real paper, cover, or fault readings. TypeScript/Kotlin compilation does not prove pairing, model compatibility, receipt decoding accuracy, or real-device behavior; those require target tablet testing.

## Limits and safety notes

- Product marked `timePrice` is rejected at order creation because the menu schema does not specify a server-verifiable time-price calculation.
- The server is intentionally a simple single-device LAN service, not a public hardened reverse proxy. Do not expose port 8080 directly to the Internet; use a properly provisioned tunnel/reverse proxy only after supplying a compatible binary and reviewing access controls. HQ writes and order-management routes require a locally issued bearer token; customer menu/status/order routes are public by design.
- The HQ monitor uses browser `localStorage` for its branch list and requires that browser to be able to reach each branch URL.
- The service uses Android's `specialUse` foreground-service type for a persistent local POS server. Check current Android/Play distribution declarations and notification permission behavior for the intended target SDK/device policy.

## Foreground notification shortcuts

The foreground service keeps a persistent notification with native actions for the latest saved delivery snapshot reprint, a simulated eight-item delivery test, and opening the helper. Android 13+ requests `POST_NOTIFICATIONS` when the helper starts. The test order is generated only in JavaScript memory and is never accepted, saved into order history, counted as sales, or sent to invoice issuance. Manual reprint reads an existing delivery snapshot and invokes the existing receipt/TSPL generators; it does not update ordinary order status or sales.

Virtual printer capture dispatch is separate from those notification actions: the receiver persists the verified order first, then starts `OrangePOSBackgroundReprint` through `NotificationReprintTaskService` without opening the helper UI. This path has software compile coverage but has not been validated on a target tablet or physical printer. Actual paper output, Android background restrictions, cold boot/service recovery, printer compatibility, and partial-write behavior require device testing. Validation for this stage was `pnpm typecheck`, `./gradlew --no-daemon :app:compileDebugKotlin`, and `git diff --check`; no APK assemble/package task was run.
