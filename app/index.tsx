import { useCallback, useEffect, useMemo, useRef, useState, type ComponentType } from "react";
import type { ErrorBoundaryProps } from "expo-router";
import {
  AppState,
  Alert,
  BackHandler,
  Image,
  Linking,
  Modal,
  Platform,
  PermissionsAndroid,
  Pressable,
  ScrollView,
  StatusBar,
  StyleSheet,
  Text,
  TextInput,
  View,
  type ScrollViewInstance,
} from "react-native";
import AsyncStorage from "@react-native-async-storage/async-storage";
import type { BluetoothPrinterBridgeStatus, DeliveryPrinterSettings, DeliveryReport, EngineerConfig, InvoicePrinterSettings, LabelPrinterSettings, LicenseStatus, LocalOperations, ModuleModes, OperationMode, PrinterProfile, PrinterSettings, RemoteOrder } from "@/lib/orangepos/native";
import { RouterErrorFallback } from "@/lib/GlobalErrorBoundary";
import { listPairedPrinters, printRawBatch, requestPrinterUsbPermission, scanNetworkPrinters, scanUsbPrinters, type PrinterDevice } from "@/lib/orangepos/printer";
import { labelText, printConfiguredOrder, printDailyOperationsReport, printOrder, printOrderLabels, printerTarget } from "@/lib/orangepos/printing";
import { summarizeTodayOrders, type DailyOperationsSummary } from "@/lib/orangepos/daily-report";
import { cacheOrderHistory } from "@/lib/orangepos/order-history-cache";
import { clearPendingPrintQueue, enqueueFailedPrint, readPendingPrintQueue, removeQueuedPrint, type PendingPrintEntry } from "@/lib/orangepos/print-queue";
import { emptyPrinterProfiles, migratePrinterProfiles } from "@/lib/orangepos/printer-profiles";
import { invoicePrintFailure, sendInvoiceProof } from "@/lib/orangepos/invoice-proof";
import { WebView } from "react-native-webview";
import { base64ToBytes, menuFromCsv, menuFromXlsx } from "@/lib/orangepos/menu-import";
import { MENU_CLOUD_SYNC_INTERVAL_MS, MENU_WORKER_URL, postMenuToWorker, readMenuTimestamp, readWorkerMenuResponse } from "@/lib/orangepos/menu-cloud-sync";

const ENGINEER_PASSWORD = String.fromCharCode(56, 56, 57, 57, 54, 54, 56, 56);
const SETUP_KEY = "orange-pos-engineer-setup-complete";
const ENGINEER_MODULES_KEY = "orange-pos-engineer-panel-modules-v1";
const ENGINEER_DIAGNOSTICS_VISIBLE_KEY = "orange-pos-engineer-diagnostics-visible-v1";
const ENGINEER_DIAGNOSTICS_CLEAR_AT_KEY = "orange-pos-engineer-diagnostics-clear-at-v1";
const ENGINEER_DIAGNOSTICS_BASELINE_KEY = "orange-pos-engineer-diagnostics-baseline-v1";
const ENGINEER_DIAGNOSTICS_HIDE_HEARTBEAT_KEY = "orange-pos-engineer-diagnostics-hide-heartbeat-v1";
const VIRTUAL_PRINT_EVENTS_KEY = "orange-pos-virtual-print-events-v1";
const VIRTUAL_PRINT_OUTCOMES_KEY = "orange-pos-virtual-print-outcomes-v1";
const VIRTUAL_PRINT_AUTO_RETRIES_KEY = "orange-pos-virtual-print-auto-retries-v1";
const DEFAULT_REDIRECT_SERVER_URL = "https://orangepos-tw.com";
const DEFAULT_STORE_ID = "store01";
const NativeWebView = WebView as unknown as ComponentType<any>;
type EngineerModuleKey = "single" | "dual" | "uber" | "foodpanda" | "printer" | "invoice" | "reconciliation" | "stealth";
type EngineerModuleSelection = Record<EngineerModuleKey, boolean>;
const DEFAULT_ENGINEER_MODULES: EngineerModuleSelection = { single: false, dual: true, uber: true, foodpanda: true, printer: true, invoice: true, reconciliation: true, stealth: true };
const ENGINEER_MODULE_CARDS: { key: EngineerModuleKey; label: string; detail: string }[] = [
  { key: "single", label: "單機掃碼", detail: "Port 8080／Tunnel" },
  { key: "dual", label: "雙機版（僅供橘點 POS 連線使用）", detail: "POS 共用資料夾" },
  { key: "uber", label: "Uber Eats", detail: "外送平台接單" },
  { key: "foodpanda", label: "foodpanda", detail: "外送平台接單" },
  { key: "printer", label: "出單機／標籤機", detail: "藍牙／網口／USB" },
  { key: "invoice", label: "電子發票", detail: "光貿／綠界與字軌" },
  { key: "reconciliation", label: "外送查帳與寄信", detail: "區間查帳／打烊寄信" },
  { key: "stealth", label: "深度隱形模式", detail: "桌面圖示／喚醒方式" },
];
const DEFAULT_LABEL_PRINTER: LabelPrinterSettings = { connection: "network", host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "", widthMm: 40, heightMm: 30, enabled: false };
const DEFAULT_PRINTER: PrinterSettings = { connection: "network", host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "", paperWidth: 80, autoCut: true, copies: 1, receiptHeader: "", receiptFooter: "謝謝光臨，歡迎再次蒞臨！", showReceiptCategoryHeadings: true, labelPrinter: DEFAULT_LABEL_PRINTER };
const DEFAULT_INVOICE_PRINTER: InvoicePrinterSettings = { enabled: false, connection: "network", host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "", paperWidth: 80 };
const DEFAULT_DELIVERY_PRINTER: DeliveryPrinterSettings = { enabled: false, shareInvoicePrinter: false, connection: "network", host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "" };

function deliveryOutputSettings(base: PrinterSettings, delivery?: DeliveryPrinterSettings, invoice?: InvoicePrinterSettings): PrinterSettings {
  if (!delivery?.enabled) return base;
  const target = delivery.shareInvoicePrinter ? invoice : delivery;
  if (!target || (delivery.shareInvoicePrinter && !invoice?.enabled)) throw new Error("外送共用電子發票印表機已勾選，但電子發票專用印表機尚未啟用。");
  return { ...base, connection: target.connection, host: target.host, port: target.port, bluetoothAddress: target.bluetoothAddress,
    usbDeviceId: target.usbDeviceId, printerName: target.printerName, paperWidth: "paperWidth" in target ? target.paperWidth : base.paperWidth };
}
const BLUETOOTH_BRIDGE_IDENTITIES = ["TM-m30-ORANGE", "XP-N160II"] as const;
type BluetoothBridgeIdentity = typeof BLUETOOTH_BRIDGE_IDENTITIES[number];
function supportedBluetoothIdentity(identity: string): BluetoothBridgeIdentity {
  return identity === "XP-N160II" ? "XP-N160II" : "TM-m30-ORANGE";
}

type QrCodeProps = { value: string; size: number; color: string; backgroundColor: string };

async function loadNativeBridge() {
  return (await import("@/lib/orangepos/native")).OrangePOSNative;
}

function errorText(error: unknown) {
  return error instanceof Error ? error.message : String(error ?? "未知錯誤");
}

async function publishLocalMenuToWorker(storeIdValue: string) {
  const storeId = storeIdValue.trim() || DEFAULT_STORE_ID;
  if (!/^[A-Za-z0-9_-]{1,80}$/.test(storeId)) throw new Error("分店代號格式不正確，無法同步菜單。");
  const native = await loadNativeBridge();
  const localState = JSON.parse(await native.getMenuEditorState()) as { ok?: boolean; menu?: Record<string, unknown> };
  if (localState.ok === false || !localState.menu) throw new Error("無法讀取本機菜單，雲端同步已略過。");
  return postMenuToWorker(storeId, localState.menu);
}

type VirtualPrintEvent = { id: string; orderId: string; kind: "auto" | "reprint"; at: number };
type VirtualPrintOutcome = { success: boolean; reason?: string; at: number; reprinted?: boolean };
type ExtendedEngineerConfig = EngineerConfig & { missedPrintVoiceEnabled?: boolean; missedPrintVoiceEventId?: string };

async function persistVirtualPrintOutcome(orderId: string, success: boolean, reason = "", kind: "auto" | "reprint" = "auto") {
  try {
    const now = Date.now();
    const [rawEvents, rawOutcomes] = await Promise.all([
      AsyncStorage.getItem(VIRTUAL_PRINT_EVENTS_KEY), AsyncStorage.getItem(VIRTUAL_PRINT_OUTCOMES_KEY),
    ]);
    const events = rawEvents ? JSON.parse(rawEvents) as VirtualPrintEvent[] : [];
    const outcomes = rawOutcomes ? JSON.parse(rawOutcomes) as Record<string, VirtualPrintOutcome> : {};
    outcomes[orderId] = { success, reason, at: now, reprinted: (kind === "reprint" && success) || outcomes[orderId]?.reprinted };
    if (success) {
      const id = kind === "auto" ? `auto:${orderId}` : `reprint:${orderId}:${now}`;
      if (!events.some((event) => event.id === id)) events.push({ id, orderId, kind, at: now });
    }
    await Promise.all([
      AsyncStorage.setItem(VIRTUAL_PRINT_EVENTS_KEY, JSON.stringify(events.slice(-5000))),
      AsyncStorage.setItem(VIRTUAL_PRINT_OUTCOMES_KEY, JSON.stringify(outcomes)),
    ]);
  } catch (error) { console.warn("Could not persist virtual-printer diagnostics", error); }
}

export function ErrorBoundary(props: ErrorBoundaryProps) {
  return <RouterErrorFallback {...props} />;
}

function money(value: number) {
  return new Intl.NumberFormat("zh-TW", { style: "currency", currency: "TWD", maximumFractionDigits: 0 }).format(value || 0);
}

function taipeiDate() {
  return new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Taipei", year: "numeric", month: "2-digit", day: "2-digit" }).format(new Date());
}

function orderNumber(id: string) {
  return id.slice(-3).toUpperCase();
}

function visibleOrderNumber(order: RemoteOrder) { return order.ticketNumber || (order.serviceMode === "delivery" ? order.platformOrderId || orderNumber(order.id) : orderNumber(order.id)); }

function engineerModuleSelectionFromConfig(config: EngineerConfig): EngineerModuleSelection {
  const modes = config.modes || { single: config.operationMode === "single", dual: config.operationMode !== "single", uber: false, foodpanda: false };
  const dual = modes.dual === true;
  return {
    single: modes.single === true && !dual,
    dual,
    uber: modes.uber === true,
    foodpanda: modes.foodpanda === true,
    printer: config.printerModuleEnabled !== false,
    invoice: config.invoiceModuleEnabled !== false,
    reconciliation: config.reconciliationModuleEnabled !== false,
    stealth: config.stealthModeEnabled === true,
  };
}

export default function HomeScreen() {
  const [showAssistant, setShowAssistant] = useState(true);
  const [showGeneralSettings, setShowGeneralSettings] = useState(false);
  const [autoAcceptOrders, setAutoAcceptOrders] = useState(true);
  const [batteryUnrestricted, setBatteryUnrestricted] = useState(false);
  const [bluetoothIdentity, setBluetoothIdentity] = useState("TM-m30-ORANGE");
  const [bluetoothBridgeStatus, setBluetoothBridgeStatus] = useState<BluetoothPrinterBridgeStatus>({ state: "stopped", deviceName: "TM-m30-ORANGE", actualBluetoothName: "", bluetoothEnabled: false, tcpEnabled: false, tcpPort: 0, localIp: "", sppListenerReady: false, tcpListenerReady: false, activeSppClients: 0, activeTcpClients: 0, activeConnectionCount: 0, error: "", receivedCount: 0, lastConnectionAt: 0, lastJobAt: 0, latestJob: null });
  const [bluetoothBridgeBusy, setBluetoothBridgeBusy] = useState(false);
  const [pendingPrintQueue, setPendingPrintQueue] = useState<PendingPrintEntry[]>([]);
  const [reprintQueueBusy, setReprintQueueBusy] = useState(false);
  const [ready, setReady] = useState(false);
  const [configured, setConfigured] = useState(false);
  const [config, setConfig] = useState<EngineerConfig>({ cloudflareToken: "", folderUri: "", storeName: "橘點門市", publicUrl: "", redirectServerUrl: DEFAULT_REDIRECT_SERVER_URL, storeId: DEFAULT_STORE_ID });
  const [licenseStatus, setLicenseStatus] = useState<LicenseStatus>({ machineCode: "", trialStartedAt: "", trialEndsAt: "", trialDaysRemaining: 0, licensed: false, valid: false });
  const [licenseFeedback, setLicenseFeedback] = useState("");
  const [licenseCode, setLicenseCode] = useState("");
  const [licenseBusy, setLicenseBusy] = useState(false);
  const [serverOnline, setServerOnline] = useState(false);
  const [orders, setOrders] = useState<RemoteOrder[]>([]);
  const [todayCount, setTodayCount] = useState(0);
  const [localOperations, setLocalOperations] = useState<LocalOperations>({ temporaryClosed: false, weeklyOpenDays: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], businessHours: { open: "09:00", close: "21:00" }, todaySalesAmount: 0 });
  const [operationsSaving, setOperationsSaving] = useState(false);
  const [operationsSavedHint, setOperationsSavedHint] = useState("");
  const [operationMode, setOperationMode] = useState<OperationMode>("dual");
  const [moduleModes, setModuleModes] = useState<ModuleModes>({ single: false, dual: true, uber: false, foodpanda: false });
  const [deliveryBigOrderThreshold, setDeliveryBigOrderThreshold] = useState("1000");
  const [printerSettings, setPrinterSettings] = useState<PrinterSettings>(DEFAULT_PRINTER);
  const [invoicePrinterSettings, setInvoicePrinterSettings] = useState<InvoicePrinterSettings>(DEFAULT_INVOICE_PRINTER);
  const [printerModuleEnabled, setPrinterModuleEnabled] = useState(true);
  const [notificationActionRequest, setNotificationActionRequest] = useState<{ action: string; nonce: string } | null>(null);
  const [ticketStartNumber, setTicketStartNumber] = useState("1");
  const [orderSoundEnabled, setOrderSoundEnabled] = useState(true);
  const [orderSound, setOrderSound] = useState<NonNullable<EngineerConfig["orderSound"]>>("voice1");
  const [uberCommissionRate, setUberCommissionRate] = useState("32");
  const [foodpandaCommissionRate, setFoodpandaCommissionRate] = useState("32");
  const [showDeliveryReport, setShowDeliveryReport] = useState(false);
  const [deliveryReportReturnToEngineer, setDeliveryReportReturnToEngineer] = useState(false);
  const [deliveryReportPlatform, setDeliveryReportPlatform] = useState<"all" | "uber" | "foodpanda">("all");
  const [deliveryReportFrom, setDeliveryReportFrom] = useState(taipeiDate());
  const [deliveryReportTo, setDeliveryReportTo] = useState(taipeiDate());
  const [deliveryReportSearch, setDeliveryReportSearch] = useState("");
  const [deliveryReport, setDeliveryReport] = useState<DeliveryReport | null>(null);
  const [deliveryReportBusy, setDeliveryReportBusy] = useState(false);
  const [dailyReportBusy, setDailyReportBusy] = useState(false);
  const [engineerModuleSelection, setEngineerModuleSelection] = useState<EngineerModuleSelection>(DEFAULT_ENGINEER_MODULES);
  const [engineerModuleSelectionLoaded, setEngineerModuleSelectionLoaded] = useState(false);
  const [printerDevices, setPrinterDevices] = useState<PrinterDevice[]>([]);
  const [printerStatus, setPrinterStatus] = useState("");
  const [printerBusy, setPrinterBusy] = useState(false);
  const [receiptDevices, setReceiptDevices] = useState<PrinterDevice[]>([]);
  const [labelDevices, setLabelDevices] = useState<PrinterDevice[]>([]);
  const [receiptPrinterStatus, setReceiptPrinterStatus] = useState("");
  const [labelPrinterStatus, setLabelPrinterStatus] = useState("");
  const [receiptPrinterBusy, setReceiptPrinterBusy] = useState(false);
  const [labelPrinterBusy, setLabelPrinterBusy] = useState(false);
  const [isPrintingLabel, setIsPrintingLabel] = useState(false);
  const [showEngineerAuth, setShowEngineerAuth] = useState(false);
  const [showMenuManager, setShowMenuManager] = useState(false);
  const [showEngineerPanel, setShowEngineerPanel] = useState(false);
  const [showSupportQr, setShowSupportQr] = useState(false);
  const [showHqQr, setShowHqQr] = useState(false);
  const [engineerPassword, setEngineerPassword] = useState("");
  const [cloudflareToken, setCloudflareToken] = useState("");
  const [publicUrl, setPublicUrl] = useState("");
  const [redirectServerUrl, setRedirectServerUrl] = useState(DEFAULT_REDIRECT_SERVER_URL);
  const [storeId, setStoreId] = useState(DEFAULT_STORE_ID);
  const [routingSettingsLoaded, setRoutingSettingsLoaded] = useState(false);
  const [tunnelReportStatus, setTunnelReportStatus] = useState("waiting_url");
  const [tunnelReportMessage, setTunnelReportMessage] = useState("尚未取得 Tunnel 公開網址");
  const [tunnelReconnectBusy, setTunnelReconnectBusy] = useState(false);
  const [folderUri, setFolderUri] = useState("");
  const [backupFolderUri, setBackupFolderUri] = useState("");
  const [storeName, setStoreName] = useState("橘點門市");
  const [folderTest, setFolderTest] = useState("");
  const [backupStatus, setBackupStatus] = useState("");
  const [busy, setBusy] = useState(false);
  const [startupStatus, setStartupStatus] = useState("畫面已就緒；原生服務將於 800ms 後安全初始化。");
  const [startupError, setStartupError] = useState(false);
  const [qrCodeComponent, setQrCodeComponent] = useState<ComponentType<QrCodeProps> | null>(null);
  const menuManagerWebView = useRef<any>(null);
  const menuImportBusy = useRef(false);
  const titleTaps = useRef(0);
  const titleTapTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const orderBaselineReady = useRef(false);
  const knownOrderIds = useRef(new Set<string>());
  const autoPrintedOrderIds = useRef(new Set<string>());
  const virtualAutoRetryAttemptedIds = useRef(new Set<string>());
  const virtualAutoRetryScheduledIds = useRef(new Set<string>());
  const virtualAutoRetryStateLoaded = useRef(false);
  const businessHoursFocusCount = useRef(0);
  const operationModeRef = useRef<OperationMode>(operationMode);
  const moduleModesRef = useRef<ModuleModes>(moduleModes);
  const autoAcceptOrdersRef = useRef(autoAcceptOrders);
  const labelPrintInProgress = useRef(false);
  const printerSettingsRef = useRef<PrinterSettings>(printerSettings);
  const invoicePrintBusyIds = useRef(new Set<string>());
  const queueAlertCountRef = useRef(0);
  const orderSoundEnabledRef = useRef(orderSoundEnabled);
  const orderSoundRef = useRef(orderSound);
  const storeNameRef = useRef(config.storeName);
  const pendingReminderAt = useRef(new Map<string, number>());
  const handledNotificationNonces = useRef(new Set<string>());
  const notificationPrintBusy = useRef(false);
  const printerModuleEnabledRef = useRef(printerModuleEnabled);
  operationModeRef.current = operationMode;
  moduleModesRef.current = moduleModes;
  autoAcceptOrdersRef.current = autoAcceptOrders;
  printerSettingsRef.current = printerSettings;
  printerModuleEnabledRef.current = printerModuleEnabled;
  orderSoundEnabledRef.current = orderSoundEnabled;
  orderSoundRef.current = orderSound;
  storeNameRef.current = config.storeName;


  const updateStartupStatus = useCallback((message: string, isError = false) => {
    setStartupStatus(message);
    setStartupError(isError);
  }, []);

  const reportFailure = useCallback((operation: string, error: unknown) => {
    const detail = errorText(error);
    console.warn(`OrangePOS ${operation} failed`, error);
    updateStartupStatus(`${operation}失敗：${detail}`, true);
    return detail;
  }, [updateStartupStatus]);

  const keepForReprint = useCallback(async (order: RemoteOrder, printer: PrinterSettings, store: string, reason: string) => {
    if (!printerModuleEnabledRef.current) return;
    const next = await enqueueFailedPrint({ id: `${order.id}:${Date.now()}`, order: JSON.parse(JSON.stringify(order)), printer: JSON.parse(JSON.stringify(printer)), storeName: store, reason });
    setPendingPrintQueue(next);
    if (next.length > queueAlertCountRef.current) {
      queueAlertCountRef.current = next.length;
      void loadNativeBridge().then((native) => native.previewOrderSound(orderSoundRef.current)).catch(() => undefined);
    }
  }, []);

  useEffect(() => {
    let active = true;
    void readPendingPrintQueue().then((queue) => {
      if (!active) return;
      setPendingPrintQueue(queue);
      queueAlertCountRef.current = queue.length;
    });
    return () => { active = false; };
  }, []);

  useEffect(() => {
    let active = true;
    void AsyncStorage.getItem(VIRTUAL_PRINT_AUTO_RETRIES_KEY).then((raw) => {
      if (!active || !raw) return;
      const ids = JSON.parse(raw) as unknown;
      if (Array.isArray(ids)) virtualAutoRetryAttemptedIds.current = new Set(ids.filter((id): id is string => typeof id === "string"));
    }).catch(() => undefined).finally(() => { if (active) virtualAutoRetryStateLoaded.current = true; });
    return () => { active = false; };
  }, []);

  const emitMissedPrintVoiceEvent = useCallback(async (orderId: string) => {
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      if ((current as ExtendedEngineerConfig).missedPrintVoiceEnabled === false) return;
      const saved = await native.saveEngineerConfig({
        ...current,
        missedPrintVoiceEventId: `${orderId}:${Date.now()}`,
      } as EngineerConfig);
      if (!saved.saved) console.warn("Could not persist missed-print voice event for order", orderId);
    } catch (error) { console.warn("Could not request missed-print voice reminder", error); }
  }, []);

  const scheduleVirtualPrinterAutoRetry = useCallback((order: RemoteOrder) => {
    const orderId = order.id;
    if (!orderId || virtualAutoRetryAttemptedIds.current.has(orderId) || virtualAutoRetryScheduledIds.current.has(orderId)) return;
    virtualAutoRetryScheduledIds.current.add(orderId);
    setTimeout(() => {
      virtualAutoRetryScheduledIds.current.delete(orderId);
      if (!virtualAutoRetryStateLoaded.current) {
        setTimeout(() => scheduleVirtualPrinterAutoRetry(order), 250);
        return;
      }
      if (virtualAutoRetryAttemptedIds.current.has(orderId)) return;
      void (async () => {
        let retryOrder: RemoteOrder | undefined;
        try {
          const native = await loadNativeBridge();
          const latestOrders = await native.getOrders();
          retryOrder = latestOrders.find((candidate) => candidate.id === orderId);
          if (!retryOrder || retryOrder.status !== "preparing" || retryOrder.printSubmitted === true || retryOrder.printDispatchFailed !== true || retryOrder.nativePrintPending === true || retryOrder.reprintFlag === true) return;

          virtualAutoRetryAttemptedIds.current.add(orderId);
          autoPrintedOrderIds.current.add(orderId);
          await AsyncStorage.setItem(VIRTUAL_PRINT_AUTO_RETRIES_KEY, JSON.stringify(Array.from(virtualAutoRetryAttemptedIds.current).slice(-2000))).catch(() => undefined);
          const persistedConfig = await native.getEngineerConfig();
          const outputPrinter = deliveryOutputSettings(printerSettingsRef.current, persistedConfig.deliveryPrinter, persistedConfig.invoicePrinter);
          const results = await printConfiguredOrder(retryOrder, outputPrinter, storeNameRef.current || "橘點門市", Math.max(1, outputPrinter.copies));
          const failed = results.allResults.find((result) => !result.success);
          if (failed) {
            const reason = failed.error || "1.5 秒後自動補印仍未成功";
            await persistVirtualPrintOutcome(orderId, false, reason, "auto");
            await keepForReprint(retryOrder, outputPrinter, storeNameRef.current || "橘點門市", reason);
            setPrinterStatus(`漏單警示：訂單 #${visibleOrderNumber(retryOrder)} 自動補印仍失敗：${reason}`);
            await emitMissedPrintVoiceEvent(orderId);
            return;
          }

          await persistVirtualPrintOutcome(orderId, true, "", "auto");
          let stateSaved = true;
          if (retryOrder.serviceMode === "delivery" && results.receiptResults.length > 0) {
            stateSaved = await native.markDeliverySnapshotPrintSubmitted(orderId);
          }
          const updatedOrders = await native.getOrders();
          await cacheOrderHistory(updatedOrders, { ...retryOrder, printSubmitted: true, nativePrintPending: false });
          setOrders(updatedOrders.map((candidate) => candidate.id === orderId ? { ...candidate, printSubmitted: true, nativePrintPending: false, printDispatchFailed: false } : candidate));
          setPrinterStatus(stateSaved
            ? `自動補印已送出訂單 #${visibleOrderNumber(retryOrder)}；請以紙張確認實際出紙。`
            : `自動補印資料已送出訂單 #${visibleOrderNumber(retryOrder)}，但本機狀態回寫失敗；請先確認紙張。`);
        } catch (error) {
          const reason = errorText(error);
          virtualAutoRetryAttemptedIds.current.add(orderId);
          autoPrintedOrderIds.current.add(orderId);
          await AsyncStorage.setItem(VIRTUAL_PRINT_AUTO_RETRIES_KEY, JSON.stringify(Array.from(virtualAutoRetryAttemptedIds.current).slice(-2000))).catch(() => undefined);
          await persistVirtualPrintOutcome(orderId, false, reason, "auto");
          if (retryOrder) await keepForReprint(retryOrder, printerSettingsRef.current, storeNameRef.current || "橘點門市", reason);
          setPrinterStatus(`漏單警示：訂單 #${orderId.slice(-3).toUpperCase()} 自動補印仍失敗：${reason}`);
          await emitMissedPrintVoiceEvent(orderId);
        }
      })();
    }, 1500);
  }, [emitMissedPrintVoiceEvent, keepForReprint]);

  const refresh = useCallback(async (): Promise<string | null> => {
    try {
      const native = await loadNativeBridge();
      const [nextOrders, online, operations, tunnelConfig] = await Promise.all([native.getOrders(), native.getServerStatus(), native.getLocalOperations(), native.getEngineerConfig()]);
      for (const order of nextOrders) {
        if (order.source === "uber" && order.printSubmitted === true) {
          void persistVirtualPrintOutcome(order.id, true, "", "auto").catch(() => undefined);
        }
      }
      const dualMode = tunnelConfig.modes?.dual ?? tunnelConfig.operationMode === "dual";
      const shouldPrintLocally = (order: RemoteOrder) => !dualMode || order.serviceMode === "delivery" || order.source === "uber" || order.source === "foodpanda";
      const failedDeliveryPrint = (order: RemoteOrder) => order.serviceMode === "delivery" && order.status === "preparing" &&
        order.printDispatchFailed === true && order.printSubmitted !== true && order.nativePrintPending !== true && order.reprintFlag !== true;
      try { await cacheOrderHistory(nextOrders); }
      catch (cacheError) { console.warn("OrangePOS could not mirror native order history to AsyncStorage", cacheError); }
      if (!orderBaselineReady.current) {
        nextOrders.forEach((order) => knownOrderIds.current.add(order.id));
        nextOrders.filter((order) => (order.status === "preparing" && order.reprintFlag && order.reprintTarget === "local" && !order.reprintPrintSubmitted && shouldPrintLocally(order)) || failedDeliveryPrint(order)).forEach((order) => {
          if (autoPrintedOrderIds.current.has(order.id)) return;
          if (failedDeliveryPrint(order) && order.source === "uber" && order.serviceMode === "delivery" && order.autoCaptureEligible === true && !!order.captureFingerprint) {
            scheduleVirtualPrinterAutoRetry(order);
            return;
          }
          autoPrintedOrderIds.current.add(order.id);
          const activePrinter = printerSettingsRef.current;
          void (async () => {
            try {
              const nativeBridge = await loadNativeBridge();
              const persistedConfig = order.serviceMode === "delivery" || order.source === "uber" || order.source === "foodpanda" ? await nativeBridge.getEngineerConfig() : undefined;
              const outputPrinter = persistedConfig ? deliveryOutputSettings(activePrinter, persistedConfig.deliveryPrinter, persistedConfig.invoicePrinter) : activePrinter;
              const results = await printConfiguredOrder(order, outputPrinter, storeNameRef.current || "橘點門市", Math.max(1, outputPrinter.copies));
              const failed = results.allResults.find((item) => !item.success);
              if (order.source === "uber") await persistVirtualPrintOutcome(order.id, !failed, failed?.error || "", order.reprintFlag ? "reprint" : "auto");
              if (!failed) await nativeBridge.markReprintPrintSubmitted(order.id);
              else await keepForReprint(order, outputPrinter, storeNameRef.current || "橘點門市", failed.error || "啟動後補印傳輸失敗");
              setPrinterStatus(failed ? `訂單 #${visibleOrderNumber(order)} 補印失敗：${failed.error || "出單機未完成傳輸"}` : `✅ 已送出補印：單號 #${visibleOrderNumber(order)}；實際出紙仍需確認。`);
            } catch (error) { if (order.source === "uber") await persistVirtualPrintOutcome(order.id, false, errorText(error), "auto").catch(() => undefined); await keepForReprint(order, activePrinter, storeNameRef.current || "橘點門市", errorText(error)); setPrinterStatus(`訂單 #${visibleOrderNumber(order)} 補印失敗：${errorText(error)}`); }
          })();
        });
        orderBaselineReady.current = true;
      } else {
        const added = nextOrders.filter((order) => !knownOrderIds.current.has(order.id));
        added.forEach((order) => knownOrderIds.current.add(order.id));
        const now = Date.now();
        const pendingOrders = nextOrders.filter((order) => order.status === "pending");
        if (pendingOrders.length && !autoAcceptOrdersRef.current && orderSoundEnabledRef.current) {
          pendingOrders.forEach((order) => {
            const lastReminder = pendingReminderAt.current.get(order.id) || 0;
            if (now - lastReminder >= 30_000) {
              pendingReminderAt.current.set(order.id, now);
              void loadNativeBridge().then((native) => native.previewOrderSound(orderSoundRef.current)).catch(() => undefined);
            }
          });
        }
        {
          const failedCaptures = nextOrders.filter(failedDeliveryPrint);
          const candidateById = new Map([...added, ...failedCaptures].map((order) => [order.id, order]));
          const printCandidates = [...candidateById.values()].filter((order) => order.status === "preparing" && !order.nativePrintPending && !autoPrintedOrderIds.current.has(order.id) &&
            !(order.source === "uber" && order.serviceMode === "delivery" && order.autoCaptureEligible === true && !!order.captureFingerprint && order.printSubmitted === true) &&
            (order.reprintFlag ? order.reprintTarget === "local" && !order.reprintPrintSubmitted : autoAcceptOrdersRef.current || failedDeliveryPrint(order)) && shouldPrintLocally(order));
          printCandidates.forEach((order) => {
            if (failedDeliveryPrint(order) && order.source === "uber" && order.serviceMode === "delivery" && order.autoCaptureEligible === true && !!order.captureFingerprint) {
              scheduleVirtualPrinterAutoRetry(order);
              return;
            }
            autoPrintedOrderIds.current.add(order.id);
            const activePrinter = printerSettingsRef.current;
            void (async () => {
              try {
                const nativeBridge = await loadNativeBridge();
                if (orderSoundEnabledRef.current) await nativeBridge.previewOrderSound(orderSoundRef.current);
                const persistedConfig = order.serviceMode === "delivery" || order.source === "uber" || order.source === "foodpanda" ? await nativeBridge.getEngineerConfig() : undefined;
                const outputPrinter = persistedConfig ? deliveryOutputSettings(activePrinter, persistedConfig.deliveryPrinter, persistedConfig.invoicePrinter) : activePrinter;
                const receiptCopies = order.reprintFlag ? Math.max(1, outputPrinter.copies) : outputPrinter.copies;
                const results = await printConfiguredOrder(order, outputPrinter, storeNameRef.current || "橘點門市", receiptCopies);
                const receiptResult = results.receiptResults;
                const labelResult = results.labelResults;
                const failed = results.allResults.find((item) => !item.success);
                if (order.source === "uber") await persistVirtualPrintOutcome(order.id, !failed, failed?.error || "", order.reprintFlag ? "reprint" : "auto");
                if (failed) await keepForReprint(order, outputPrinter, storeNameRef.current || "橘點門市", failed.error || "自動列印傳輸失敗");
                if (order.reprintFlag && !failed) await nativeBridge.markReprintPrintSubmitted(order.id);
                if (!order.reprintFlag && order.serviceMode === "delivery" && !failed && receiptResult.length > 0) {
                  const saved = await nativeBridge.markDeliverySnapshotPrintSubmitted(order.id);
                  if (saved) {
                    const latestOrders = await nativeBridge.getOrders();
                    const printedOrder = latestOrders.find((item) => item.id === order.id) || { ...order, printSubmitted: true };
                    await cacheOrderHistory(latestOrders, printedOrder);
                  }
                }
                setPrinterStatus(failed ? `訂單 #${orderNumber(order.id)} ${order.reprintFlag ? "補印" : "自動列印"}失敗：${failed.error || "出單機未完成傳輸"}` : order.reprintFlag ? `✅ 已送出補印：單號 #${visibleOrderNumber(order)}；實際出紙仍需確認。` : `新單 #${orderNumber(order.id)} 已自動送出${results.kitchenResults.length ? "廚房單、" : ""}收據${labelResult.length ? "及標籤" : ""}；實際出紙仍需以紙張確認。`);
              } catch (error) {
                if (order.source === "uber") await persistVirtualPrintOutcome(order.id, false, errorText(error), order.reprintFlag ? "reprint" : "auto").catch(() => undefined);
                await keepForReprint(order, printerSettingsRef.current, storeNameRef.current || "橘點門市", errorText(error));
                setPrinterStatus(`訂單 #${orderNumber(order.id)} ${order.reprintFlag ? "補印" : "自動列印／提示音"}失敗：${errorText(error)}`);
              }
            })();
          });
        }
        const livePending = new Set(pendingOrders.map((order) => order.id));
        pendingReminderAt.current.forEach((_time, id) => { if (!livePending.has(id)) pendingReminderAt.current.delete(id); });
      }
      setOrders(nextOrders);
      nextOrders.filter((order) => order.invoiceStatus === "issued" && order.invoicePrintStatus === "pending" && !invoicePrintBusyIds.current.has(order.id)).forEach((order) => {
        invoicePrintBusyIds.current.add(order.id);
        void (async () => {
          let status: "submitted" | "failed" = "failed";
          let message = "";
          try {
            if (!await native.claimInvoiceProofPrint(order.id)) {
              invoicePrintBusyIds.current.delete(order.id);
              return;
            }
            const target = { ...DEFAULT_INVOICE_PRINTER, ...(tunnelConfig.invoicePrinter || {}) };
            const results = await sendInvoiceProof(order, target);
            message = invoicePrintFailure(results) || "";
            if (!message) status = "submitted";
          } catch (error) { message = errorText(error); }
          try { await native.markInvoicePrintResult(order.id, status, message); }
          catch (error) { message = `${message}${message ? "；" : ""}列印狀態未保存：${errorText(error)}`; }
          setPrinterStatus(status === "submitted" ? `發票 ${String((order.invoice as { invoiceNumber?: string } | undefined)?.invoiceNumber || "")} 已送至電子發票專用印表機；請核對實際出紙。` : `發票已開立但未能送至專用印表機：${message}。一般出單機不會接收發票。`);
          invoicePrintBusyIds.current.delete(order.id);
        })();
      });
      setServerOnline(online);
      if (businessHoursFocusCount.current === 0) setLocalOperations(operations);
      setTunnelReportStatus(tunnelConfig.tunnelReportStatus || "waiting_url");
      setTunnelReportMessage(tunnelConfig.tunnelReportMessage || "尚未取得 Tunnel 公開網址");
      const bluetoothBridge = await native.getBluetoothPrinterBridgeStatus();
      setBluetoothBridgeStatus(bluetoothBridge);
      setBluetoothIdentity(supportedBluetoothIdentity(bluetoothBridge.deviceName || "TM-m30-ORANGE"));
      setBatteryUnrestricted(await native.isIgnoringBatteryOptimizations());
      const savedQueue = await readPendingPrintQueue();
      setPendingPrintQueue(savedQueue);
      queueAlertCountRef.current = savedQueue.length;
      const today = new Date();
      setTodayCount(nextOrders.filter((item) => {
        if (!item.createdAt) return false;
        const d = new Date(item.createdAt);
        return d.getFullYear() === today.getFullYear() && d.getMonth() === today.getMonth() && d.getDate() === today.getDate();
      }).length);
      return null;
    } catch (error) {
      return reportFailure("訂單／伺服器狀態讀取", error);
    }
  }, [keepForReprint, reportFailure, scheduleVirtualPrinterAutoRetry]);

  const reconnectTunnel = useCallback(async () => {
    setTunnelReconnectBusy(true);
    setTunnelReportStatus("waiting_url");
    setTunnelReportMessage("正在重新連線 Cloudflare Tunnel…");
    try {
      const native = await loadNativeBridge();
      if (!(await native.reconnectTunnel())) throw new Error("原生服務未接受重新連線命令");
      await refresh();
    } catch (error) {
      const detail = errorText(error);
      setTunnelReportStatus("error");
      setTunnelReportMessage(`Tunnel 重新連線失敗：${detail}`);
      reportFailure("Cloudflare Tunnel 手動重新連線", error);
    } finally {
      setTunnelReconnectBusy(false);
    }
  }, [refresh, reportFailure]);

  const executeNotificationAction = useCallback(async (action: string) => {
    if (action === "open") return;
    if (notificationPrintBusy.current) {
      Alert.alert("操作進行中", "請等候目前快捷操作完成，再進行下一次列印。");
      return;
    }
    notificationPrintBusy.current = true;
    const printer = printerSettingsRef.current;
    const store = storeNameRef.current || "橘點門市";
    try {
      const native = await loadNativeBridge();
      if (action === "reprint_last") {
        const deliveryOrders = (await native.getOrders()).filter((order) => order.serviceMode === "delivery" || order.source === "uber" || order.source === "foodpanda");
        const snapshots = await Promise.all(deliveryOrders.map((order) => native.getDeliverySnapshot(order.id).catch(() => null)));
        const latest = snapshots.filter((snapshot): snapshot is NonNullable<typeof snapshot> => !!snapshot)
          .sort((a, b) => b.capturedAtEpochMs - a.capturedAtEpochMs)[0];
        if (!latest || !latest.items?.length) {
          Alert.alert("無法補印", "歷史外送訂單快照庫中尚無可補印的完整訂單。");
          return;
        }
        const sourceOrder = deliveryOrders.find((order) => order.id === latest.orderId);
        const reprintOrder: RemoteOrder = {
          ...(sourceOrder || {} as RemoteOrder),
          id: `notification-reprint-${Date.now()}`,
          source: latest.platform,
          sourceLabel: "補印最後一單",
          serviceMode: "delivery",
          platformOrderId: latest.platformOrderId || sourceOrder?.platformOrderId || latest.orderId,
          createdAt: latest.capturedAt || sourceOrder?.createdAt,
          total: latest.total,
          items: latest.items,
          note: latest.note || sourceOrder?.note || "",
          status: "preparing",
          reprintFlag: true,
        };
        const persistedConfig = await native.getEngineerConfig();
        const outputPrinter = deliveryOutputSettings(printer, persistedConfig.deliveryPrinter, persistedConfig.invoicePrinter);
        const results = await printConfiguredOrder(reprintOrder, outputPrinter, store, Math.max(1, outputPrinter.copies));
        const receiptResults = results.receiptResults;
        const labelResults = results.labelResults;
        const failed = results.allResults.find((result) => !result.success);
        if (failed) await keepForReprint(reprintOrder, printer, store, failed.error || "通知補印傳輸失敗");
        const message = failed
          ? `傳輸失敗：${failed.error || "請檢查印表機設定"}`
          : `已送出單號 #${visibleOrderNumber(reprintOrder)} 的收據及 ${labelResults.length} 張標籤；不會變更營業額或開立發票。實際出紙請以紙張確認。`;
        setPrinterStatus(failed ? `通知補印失敗：${failed.error || "傳輸失敗"}` : message);
        Alert.alert(failed ? "補印未完成" : "已送出補印", message);
        return;
      }
      if (action === "test_delivery") {
        if (!(await native.previewDeliveryTestAlert())) throw new Error("測試語音未能啟動，請確認 Android 音量及通知權限。");
        const id = `delivery-test-${Date.now()}`;
        const items = Array.from({ length: 8 }, (_, index) => ({
          id: `${id}-item-${index + 1}`,
          itemId: `test-item-${index + 1}`,
          name: `外送測試商品 ${index + 1}`,
          quantity: 1,
          unitPrice: 100,
          printLabel: true,
        }));
        const testOrder: RemoteOrder = {
          id,
          phone: "",
          pickupTime: "",
          status: "preparing",
          total: 800,
          items,
          createdAt: Date.now(),
          source: "uber",
          sourceLabel: "外送測試單",
          serviceMode: "delivery",
          platformOrderId: "TEST-001",
          isTestOrder: true,
        };
        const persistedConfig = await native.getEngineerConfig();
        const outputPrinter = deliveryOutputSettings(printer, persistedConfig.deliveryPrinter, persistedConfig.invoicePrinter);
        const results = await printConfiguredOrder(testOrder, outputPrinter, store, 1);
        const receiptResults = results.receiptResults;
        const labelResults = results.labelResults;
        const failed = results.allResults.find((result) => !result.success);
        if (!failed) {
          const cached = await native.recordPrintedTestOrder(testOrder);
          if (!cached) throw new Error("測試單列印成功，但補印快取寫入失敗。");
          await cacheOrderHistory(await native.getOrders(), {
            ...testOrder,
            isTestOrder: true,
            reprintFlag: true,
            printSubmitted: true,
          });
        }
        const message = failed
          ? `測試單已播報；列印傳輸失敗：${failed.error || "請檢查印表機設定"}`
          : `測試單已播報並送出 8 項收據及 ${labelResults.length} 張 TSPL 標籤。已存入補印快取，不計入真實營業額或發票；請確認實際紙張。`;
        setPrinterStatus(failed ? `測試外送單列印失敗：${failed.error || "傳輸失敗"}` : message);
        Alert.alert(failed ? "測試列印未完成" : "測試外送單完成", message);
      }
    } catch (error) {
      const detail = errorText(error);
      setPrinterStatus(`通知快捷操作失敗：${detail}`);
      Alert.alert("快捷操作失敗", detail);
    } finally {
      notificationPrintBusy.current = false;
    }
  }, []);

  useEffect(() => {
    const acceptNotificationUrl = (url: string | null | undefined) => {
      if (!url) return;
      try {
        const parsed = new URL(url);
        if (parsed.protocol === "op:" && parsed.hostname === "88") {
          setShowAssistant(true);
          setShowEngineerAuth(true);
          return;
        }
        if (parsed.protocol !== "orangepos:") return;
        const action = parsed.searchParams.get("notificationAction");
        const nonce = parsed.searchParams.get("nonce") || `${action}-${Date.now()}`;
        if (!action || handledNotificationNonces.current.has(nonce)) return;
        handledNotificationNonces.current.add(nonce);
        if (handledNotificationNonces.current.size > 32) handledNotificationNonces.current.clear();
        setNotificationActionRequest({ action, nonce });
      } catch (error) {
        console.warn("Could not parse notification action URL", error);
      }
    };
    const subscription = Linking.addEventListener("url", ({ url }) => acceptNotificationUrl(url));
    void Linking.getInitialURL().then(acceptNotificationUrl).catch((error) => console.warn("Could not get notification action URL", error));
    return () => subscription.remove();
  }, []);

  useEffect(() => {
    if (!ready || !notificationActionRequest) return;
    const request = notificationActionRequest;
    setNotificationActionRequest(null);
    void executeNotificationAction(request.action);
  }, [ready, notificationActionRequest, executeNotificationAction]);

  const changeAutoAcceptMode = async (enabled: boolean) => {
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const result = await native.saveEngineerConfig({ ...current, autoAcceptOrders: enabled });
      if (!result.saved) throw new Error("接單模式未能保存");
      setAutoAcceptOrders(enabled);
      updateStartupStatus(enabled ? "已切換為自動接單。" : "已切換為手動接單；新訂單待確認後才會出單。", false);
    } catch (error) {
      Alert.alert("接單模式保存失敗", errorText(error));
    }
  };

  const saveLocalOperations = useCallback(async (next: Partial<Pick<LocalOperations, "temporaryClosed" | "weeklyOpenDays" | "businessHours">>) => {
    setOperationsSaving(true);
    setLocalOperations((current) => ({ ...current, ...next }));
    try {
      const native = await loadNativeBridge();
      const saved = await native.saveLocalOperations(next);
      if (businessHoursFocusCount.current === 0) setLocalOperations(saved);
      if (next.businessHours) {
        setOperationsSavedHint("營業時間已儲存");
        setTimeout(() => setOperationsSavedHint(""), 2500);
        updateStartupStatus("本機營業時間已儲存，顧客接單時段與取餐時間上限已更新。", false);
      } else updateStartupStatus("本機臨時休息／營業日設定已儲存。", false);
    } catch (error) {
      reportFailure("本機營業設定儲存", error);
      try {
        const latest = await (await loadNativeBridge()).getLocalOperations();
        if (businessHoursFocusCount.current === 0) setLocalOperations(latest);
      } catch { /* retain optimistic state if storage cannot be re-read */ }
    } finally {
      setOperationsSaving(false);
    }
  }, [reportFailure, updateStartupStatus]);

  // Render the verification form and the board shell first. Only after the first
  // paint do we load storage/native modules and touch the Android service or SAF.
  useEffect(() => {
    if (!showAssistant) return;
    let cancelled = false;
    const timer = setTimeout(() => {
      void (async () => {
        try {
          updateStartupStatus("載入本機開通設定…");
          const [storageModule, native] = await Promise.all([
            import("@react-native-async-storage/async-storage"),
            loadNativeBridge(),
          ]);
          if (cancelled) return;
          if (!(await native.isAvailable())) {
            reportFailure("原生服務初始化", "找不到 OrangePOSNative；請安裝包含原生模組的 Android Release APK。");
            return;
          }

          if (Platform.OS === "android" && Number(Platform.Version) >= 33) {
            const permission = await PermissionsAndroid.request(PermissionsAndroid.PERMISSIONS.POST_NOTIFICATIONS, {
              title: "允許橘點小助手通知",
              message: "需要通知權限，才能在通知列常駐顯示服務狀態與補印、測試外送單等快捷操作。",
              buttonPositive: "允許",
              buttonNegative: "暫不允許",
            });
            if (permission !== PermissionsAndroid.RESULTS.GRANTED) {
              Alert.alert("通知權限尚未開啟", "通知列快捷操作無法顯示；可至 Android 系統設定的通知頁開啟橘點小助手通知。背景接單服務仍會依目前設定嘗試啟動。");
            }
          }

          const isConfigured = (await storageModule.default.getItem(SETUP_KEY)) === "yes";
          const saved = await native.getEngineerConfig();
          if (cancelled) return;
          const restoredModuleSelection = engineerModuleSelectionFromConfig(saved);
          setEngineerModuleSelection(restoredModuleSelection);
          setEngineerModuleSelectionLoaded(true);
          setPrinterModuleEnabled(restoredModuleSelection.printer);
          setConfig(saved);
          setLicenseStatus(await native.getLicenseStatus());
          setAutoAcceptOrders(saved.autoAcceptOrders !== false);
          const rawRestoredModes: ModuleModes = saved.modes || { single: saved.operationMode === "single", dual: saved.operationMode !== "single", uber: false, foodpanda: false };
          const restoredModes: ModuleModes = { ...rawRestoredModes, single: rawRestoredModes.single === true && rawRestoredModes.dual !== true };
          setModuleModes(restoredModes);
          setOperationMode(restoredModes.dual ? "dual" : "single");
          setDeliveryBigOrderThreshold(String(saved.deliveryBigOrderThreshold ?? 1000));
          const loadedPrinter = { ...DEFAULT_PRINTER, ...(saved.printer || {}), labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(saved.printer?.labelPrinter || {}) } };
          setPrinterSettings({ ...loadedPrinter, profiles: saved.printer?.profiles || migratePrinterProfiles(loadedPrinter) });
          setInvoicePrinterSettings({ ...DEFAULT_INVOICE_PRINTER, ...(saved.invoicePrinter || {}) });
          setTicketStartNumber(String(saved.ticketStartNumber || 1));
          setOrderSoundEnabled(saved.orderSoundEnabled !== false);
          setOrderSound(saved.orderSound || "voice1");
          setUberCommissionRate(String(saved.uberCommissionRate ?? 32));
          setFoodpandaCommissionRate(String(saved.foodpandaCommissionRate ?? 32));
          setCloudflareToken(saved.cloudflareToken || "");
          setPublicUrl(saved.publicUrl || "");
          setRedirectServerUrl(saved.redirectServerUrl || DEFAULT_REDIRECT_SERVER_URL);
          setStoreId(saved.storeId || DEFAULT_STORE_ID);
          setTunnelReportStatus(saved.tunnelReportStatus || "waiting_url");
          setTunnelReportMessage(saved.tunnelReportMessage || "尚未取得 Tunnel 公開網址");
          setFolderUri(saved.folderUri || "");
          setBackupFolderUri(saved.backupFolderUri || "");
          setStoreName(saved.storeName || "橘點門市");
          setRoutingSettingsLoaded(true);
          setConfigured(isConfigured);

          const hasWifiHost = saved.lanPosEnabled === true && !!(saved.lanPosHostIp || "").trim();
          const hasSharedFolder = !!saved.folderUri && saved.folderUri !== "selection-pending";
          const needsHostSetup = restoredModes.dual && !hasWifiHost && !hasSharedFolder;
          updateStartupStatus(restoredModes.dual ? "雙機版已選取；可稍後授權共享資料夾或設定 Wi‑Fi POS 主機 IP，不會阻擋服務啟動。" : "單機作業模式：正在啟動本機伺服器…");
          if (cancelled) return;

          const failures: string[] = [];
          const networkEnabled = restoredModes.single || restoredModes.dual;
          const backgroundServiceEnabled = networkEnabled || restoredModes.uber || restoredModes.foodpanda;
          updateStartupStatus(backgroundServiceEnabled ? needsHostSetup ? "雙機模式可正常啟動；尚未設定 POS 主機 IP 或共用資料夾，可稍後在雙機卡片完成。" : "跨機 Wi‑Fi／單機服務不需 SAF，正在啟動常駐接單服務…" : "接單服務目前關閉。", false);
          if (backgroundServiceEnabled) {
            try {
              const started = await native.startServer();
              if (cancelled) return;
              setServerOnline(networkEnabled && started);
              if (!started) failures.push("常駐服務啟動失敗：請檢查 Android 通知權限及背景執行限制");
            } catch (error) {
              failures.push(`常駐接單服務啟動失敗：${errorText(error)}`);
              console.warn("OrangePOS server startup failed", error);
            }
          } else setServerOnline(false);

          await new Promise((resolve) => setTimeout(resolve, 600));
          const refreshError = await refresh();
          if (refreshError) failures.push(`訂單狀態讀取失敗：${refreshError}`);
          if (cancelled) return;
          updateStartupStatus(
            failures.length ? failures.join("\n") : isConfigured
              ? networkEnabled ? restoredModes.dual ? needsHostSetup ? "初始化完成：雙機模式已啟動；尚未設定 POS 主機 IP／共享資料夾，請稍後在雙機卡片完成。" : "初始化完成：雙機 Wi‑Fi POS 同步服務已啟動。" : "初始化完成：單機接單服務已啟動。" : backgroundServiceEnabled ? "初始化完成：外送抓單常駐服務已啟動；請確認已開啟無障礙權限。" : "接單服務保持關閉；請在設定中選擇需要的接單模式。"
              : "本機背景服務已啟動；工程師開通設定尚未完成。雙機主機或共用資料夾可稍後在設定卡片完成。",
            failures.length > 0,
          );
        } catch (error) {
          if (!cancelled) reportFailure("本機設定／服務初始化", error);
        } finally {
          if (!cancelled) setReady(true);
        }
      })();
    }, 800);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [showAssistant, refresh, reportFailure, updateStartupStatus]);

  useEffect(() => {
    if (!engineerModuleSelectionLoaded) return;
    let active = true;
    void import("@react-native-async-storage/async-storage").then(({ default: storage }) => {
      if (active) return storage.setItem(ENGINEER_MODULES_KEY, JSON.stringify(engineerModuleSelection));
      return undefined;
    }).catch((error) => console.warn("Could not persist engineer panel module selection", error));
    return () => { active = false; };
  }, [engineerModuleSelection, engineerModuleSelectionLoaded]);

  // The fixed redirect URL and store ID are persisted as the engineer types.
  useEffect(() => {
    if (!routingSettingsLoaded) return;
    const timer = setTimeout(() => {
      void (async () => {
        try {
          const native = await loadNativeBridge();
          const saved = await native.getEngineerConfig();
            await native.saveEngineerConfig({ ...saved, redirectServerUrl: redirectServerUrl.trim() || DEFAULT_REDIRECT_SERVER_URL, storeId: storeId.trim() || DEFAULT_STORE_ID, operationMode, modes: moduleModes, autoAcceptOrders,
              deliveryBigOrderThreshold: Math.max(0, Number(deliveryBigOrderThreshold) || 1000),
              ticketStartNumber: Math.max(1, Math.min(999999, Number(ticketStartNumber) || 1)), orderSoundEnabled, orderSound, printer: { ...printerSettings, labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(printerSettings.labelPrinter || {}) } } });
        } catch (error) {
          reportFailure("固定網址設定自動保存", error);
        }
      })();
    }, 500);
    return () => clearTimeout(timer);
  }, [routingSettingsLoaded, redirectServerUrl, storeId, operationMode, moduleModes, autoAcceptOrders, deliveryBigOrderThreshold, printerSettings, ticketStartNumber, orderSoundEnabled, orderSound, reportFailure]);

  useEffect(() => {
    if (!ready) return;
    const subscription = AppState.addEventListener("change", (state) => {
      if (state !== "active") return;
      void (async () => {
        try {
          const native = await loadNativeBridge();
          const saved = await native.getEngineerConfig();
          setFolderUri(saved.folderUri || "");
          setBackupFolderUri(saved.backupFolderUri || "");
          setLicenseStatus(await native.getLicenseStatus());
        } catch (error) {
          reportFailure("恢復前景時讀取設定", error);
        }
      })();
    });
    return () => subscription.remove();
  }, [ready, reportFailure]);

  useEffect(() => {
    if (!ready || !routingSettingsLoaded) return;
    let cancelled = false;
    let syncing = false;
    const syncMenu = async () => {
      if (cancelled || syncing) return;
      const boundStoreId = storeId.trim() || DEFAULT_STORE_ID;
      if (!/^[A-Za-z0-9_-]{1,80}$/.test(boundStoreId)) return;
      syncing = true;
      try {
        const native = await loadNativeBridge();
        const localState = JSON.parse(await native.getMenuEditorState()) as { ok?: boolean; menu?: Record<string, unknown> };
        if (localState.ok === false || !localState.menu) throw new Error("無法讀取本機菜單");
        const localMenu = localState.menu;
        const localUpdatedAt = readMenuTimestamp(localMenu.updatedAt);
        const response = await fetch(`${MENU_WORKER_URL}/api/menu?storeId=${encodeURIComponent(boundStoreId)}`, {
          method: "GET", cache: "no-store", headers: { Accept: "application/json" },
        });
        if (cancelled) return;
        if (response.status === 404 && localUpdatedAt > 0) {
          void postMenuToWorker(boundStoreId, localMenu);
          return;
        }
        if (!response.ok) throw new Error(`Worker 菜單查詢失敗（${response.status}）`);
        const cloud = readWorkerMenuResponse(await response.json());
        if (cancelled) return;
        if (!cloud.updatedAt) throw new Error("Worker 菜單回應缺少有效 updatedAt");
        if (cloud.updatedAt > localUpdatedAt) {
          const result = JSON.parse(await native.saveMenuFromHelper(JSON.stringify({ ...cloud.menu, updatedAt: cloud.updatedAt }))) as { ok?: boolean; error?: string; message?: string };
          if (!result.ok && result.error !== "stale_menu_version") throw new Error(result.error || result.message || "無法套用較新的雲端菜單");
        } else if (localUpdatedAt > cloud.updatedAt) {
          void postMenuToWorker(boundStoreId, localMenu);
        }
      } catch (error) {
        console.warn("OrangePOS menu cloud sync failed", error);
      } finally {
        syncing = false;
      }
    };
    void syncMenu();
    const timer = setInterval(() => { void syncMenu(); }, MENU_CLOUD_SYNC_INTERVAL_MS);
    return () => { cancelled = true; clearInterval(timer); };
  }, [ready, routingSettingsLoaded, storeId]);

  useEffect(() => {
    const locked = !ready || !licenseStatus.valid;
    if (!locked) return;
    const subscription = BackHandler.addEventListener("hardwareBackPress", () => true);
    return () => subscription.remove();
  }, [ready, licenseStatus.valid]);

  useEffect(() => {
    if (!ready || !licenseStatus.valid || licenseStatus.permanent) return;
    const timer = setInterval(() => {
      void loadNativeBridge().then((native) => native.getLicenseStatus()).then(setLicenseStatus)
        .catch((error) => reportFailure("本機授權狀態檢查", error));
    }, 60_000);
    return () => clearInterval(timer);
  }, [ready, licenseStatus.valid, licenseStatus.permanent, reportFailure]);

  useEffect(() => {
    if (!ready || !configured) return;
    const timer = setInterval(() => { void refresh(); }, 3000);
    return () => clearInterval(timer);
  }, [ready, configured, refresh]);

  useEffect(() => {
    if ((!configured && !showSupportQr && !showHqQr) || qrCodeComponent) return;
    let cancelled = false;
    void import("react-native-qrcode-svg")
      .then((module) => {
        if (!cancelled) setQrCodeComponent(() => module.default as ComponentType<QrCodeProps>);
      })
      .catch((error) => {
        if (!cancelled) reportFailure("顧客點餐 QR Code 元件載入", error);
      });
    return () => { cancelled = true; };
  }, [configured, showSupportQr, showHqQr, qrCodeComponent, reportFailure]);

  const history = useMemo(() => orders.filter((order) => {
    if (!["pending", "preparing", "ready", "cancelled", "canceled"].includes(order.status)) return false;
    if (!order.createdAt) return false;
    const created = new Date(order.createdAt);
    const now = new Date();
    return created.getFullYear() === now.getFullYear() && created.getMonth() === now.getMonth() && created.getDate() === now.getDate();
  }).sort((a, b) => new Date(b.createdAt || 0).getTime() - new Date(a.createdAt || 0).getTime()).slice(0, 20), [orders]);
  const dailySummary = useMemo(() => summarizeTodayOrders(orders), [orders]);
  const pendingCount = history.filter((order) => order.status === "pending").length;
  const customerBaseUrl = useMemo(() => {
    const configuredUrl = redirectServerUrl.trim() || DEFAULT_REDIRECT_SERVER_URL;
    try {
      const parsed = new URL(configuredUrl.includes("://") ? configuredUrl : `https://${configuredUrl}`);
      return `${parsed.protocol}//${parsed.host}/${encodeURIComponent(storeId.trim() || DEFAULT_STORE_ID)}`;
    } catch {
      return `${DEFAULT_REDIRECT_SERVER_URL}/${encodeURIComponent(storeId.trim() || DEFAULT_STORE_ID)}`;
    }
  }, [redirectServerUrl, storeId]);
  const fixedOrderUrl = `${customerBaseUrl}/`;
  const fixedHqUrl = `${customerBaseUrl}/hq-orangepos`;
  const customerQrUrls = useMemo(() => [
    { id: "remote", title: "遠端線上點餐 QR Code", description: "遠端預約：需填聯絡電話、預計取餐時間與驗證碼。", url: fixedOrderUrl },
    { id: "dinein", title: "現場內用點餐 QR Code（全店共用，客人自選桌號）", description: "內用掃碼後在結帳區選擇桌號；免填電話、取餐時間與驗證碼。", url: `${customerBaseUrl}/?type=dinein` },
    { id: "takeout", title: "現場外帶點餐 QR Code", description: "現場外帶：免填電話、取餐時間與驗證碼。", url: `${customerBaseUrl}/?type=takeout` },
  ], [customerBaseUrl, fixedOrderUrl]);
  const hqQrUrl = fixedHqUrl;

  if (!showAssistant) return (
    <View style={styles.launchPage}>
      <View style={styles.launchBadge}><Text style={styles.launchBadgeText}>V4</Text></View>
      <Text accessibilityRole="header" style={styles.launchTitle}>橘點遠端接單助手 v6 - 單頁啟動</Text>
      <Text style={styles.launchStatus}>首頁與接單助手使用同一個 Expo 路由；按下按鈕後以 React state 切換介面，不再導航至 /assistant。</Text>
      <Text style={styles.launchNote}>服務、Native Bridge 與 SAF 仍只會在接單助手介面顯示後延遲初始化。</Text>
      <Pressable accessibilityRole="button" style={styles.launchButton} onPress={() => setShowAssistant(true)}>
        <Text style={styles.launchButtonText}>進入接單助手</Text>
      </Pressable>
    </View>
  );

  const handleTitleTap = () => {
    titleTaps.current += 1;
    if (titleTapTimer.current) clearTimeout(titleTapTimer.current);
    if (titleTaps.current >= 5) {
      titleTaps.current = 0;
      setEngineerPassword("");
      setShowEngineerAuth(true);
      return;
    }
    titleTapTimer.current = setTimeout(() => { titleTaps.current = 0; }, 1400);
  };

  const authorizeEngineer = () => {
    if (engineerPassword !== ENGINEER_PASSWORD) {
      Alert.alert("驗證失敗", "工程師密碼錯誤。");
      return;
    }
    setShowEngineerAuth(false);
    setEngineerPassword("");
    setShowEngineerPanel(true);
  };

  const chooseFolder = async () => {
    try {
      const native = await loadNativeBridge();
      const result = await native.pickSharedFolder();
      if (result.launched) {
        setFolderUri("selection-pending");
        setFolderTest("請在系統選擇器選取 Download/OrangePOS 資料夾，返回後執行讀取測試。");
      } else {
        const message = result.error || "未知錯誤";
        setFolderTest(`無法開啟系統資料夾選擇器：${message}`);
        reportFailure("資料夾選擇器啟動", message);
      }
    } catch (error) {
      setFolderTest(`無法開啟系統資料夾選擇器：${errorText(error)}`);
      reportFailure("資料夾選擇器啟動", error);
    }
  };

  const testFolder = async () => {
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const result = await native.testSharedFolder();
      if (result.uri) setFolderUri(result.uri);
      if (!result.ok) reportFailure("SAF 共享資料夾測試", result.error || "資料夾尚未授權");
      else updateStartupStatus("SAF 共享資料夾測試完成。", false);
      setFolderTest(result.ok
        ? result.menuReadable ? `測試成功：${result.menuSourceFile || "menu_sync.json"} 已解析（${result.menuCategoryCount || 0} 分類、${result.menuProductCount || 0} 商品、${result.menuGroupCount || 0} 客製群組）；可寫入接單檔案。`
        : result.menuFileFound ? `已找到 ${result.menuSourceFile || "候選菜單檔"}，但內容不是可辨識的菜單 JSON；請確認包含 categories 與 products/groups。`
          : `資料夾權限正常（${result.displayName || "OrangePOS"}），但找不到 menu_sync.json 或 OrangePOS_FullBackup_*.json。`
        : `測試失敗：${result.error || "資料夾尚未授權"}`);
    } catch (error) {
      setFolderTest(`測試失敗：${errorText(error)}`);
      reportFailure("SAF 共享資料夾測試", error);
    } finally { setBusy(false); }
  };

  const chooseUsbFolder = async () => {
    try {
      const native = await loadNativeBridge();
      const result = await native.pickUsbBackupFolder();
      if (result.launched) {
        setBackupFolderUri("selection-pending");
        setBackupStatus("請在系統選擇器側邊欄選取 USB 隨身碟，再選擇備份資料夾並授權持續存取。");
      } else {
        const message = result.error || "未知錯誤";
        setBackupStatus(`無法開啟 USB 資料夾選擇器：${message}`);
        reportFailure("USB 資料夾選擇器啟動", message);
      }
    } catch (error) {
      setBackupStatus(`無法開啟 USB 資料夾選擇器：${errorText(error)}`);
      reportFailure("USB 資料夾選擇器啟動", error);
    }
  };

  const exportBackup = async () => {
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const result = await native.exportBackupToUsb();
      if (!result.ok) {
        const message = `${result.error || "USB_FOLDER_NOT_AVAILABLE"}${result.detail ? `（${result.detail}）` : ""}`;
        setBackupStatus(`匯出失敗：${message}`);
        reportFailure("USB 備份匯出", message);
        return;
      }
      if (result.uri) setBackupFolderUri(result.uri);
      setBackupStatus(`備份已寫入 ${result.fileName || "orangepos_helper_backup.json"}；備份包含 Tunnel Token，請妥善保管 USB 隨身碟。`);
      updateStartupStatus("USB 設定備份已匯出。", false);
    } catch (error) {
      setBackupStatus(`匯出失敗：${errorText(error)}`);
      reportFailure("USB 備份匯出", error);
    } finally { setBusy(false); }
  };

  const restoreBackup = () => Alert.alert(
    "從 USB 還原開通設定",
    "這會以 USB 備份覆寫目前的 Tunnel、門市設定、黑名單與菜單。是否繼續？",
    [
      { text: "取消", style: "cancel" },
      { text: "還原備份", style: "destructive", onPress: async () => {
        setBusy(true);
        try {
          const native = await loadNativeBridge();
          const storage = (await import("@react-native-async-storage/async-storage")).default;
          const result = await native.restoreBackupFromUsb();
          if (!result.ok) {
            const message = `${result.error || "USB_BACKUP_NOT_AVAILABLE"}${result.detail ? `（${result.detail}）` : ""}`;
            setBackupStatus(`還原失敗：${message}`);
            reportFailure("USB 備份還原", message);
            return;
          }
          const restoredConfig: EngineerConfig = {
            cloudflareToken: result.cloudflareToken || "",
            publicUrl: result.publicUrl || "",
            folderUri,
            backupFolderUri: result.backupFolderUri || backupFolderUri,
            storeName: result.storeName || "橘點門市",
            redirectServerUrl: result.redirectServerUrl || DEFAULT_REDIRECT_SERVER_URL,
            storeId: result.storeId || DEFAULT_STORE_ID,
            operationMode,
            modes: moduleModes,
            deliveryBigOrderThreshold: Math.max(0, Number(deliveryBigOrderThreshold) || 1000),
            printer: printerSettings,
            activated: true,
          };
          setCloudflareToken(restoredConfig.cloudflareToken);
          setPublicUrl(restoredConfig.publicUrl || "");
          setRedirectServerUrl(restoredConfig.redirectServerUrl || DEFAULT_REDIRECT_SERVER_URL);
          setStoreId(restoredConfig.storeId || DEFAULT_STORE_ID);
          setStoreName(restoredConfig.storeName);
          setOperationMode(restoredConfig.operationMode || "dual");
          const restoredPrinter = { ...DEFAULT_PRINTER, ...(restoredConfig.printer || {}) };
          setPrinterSettings({ ...restoredPrinter, profiles: restoredConfig.printer?.profiles || migratePrinterProfiles(restoredPrinter) });
          setConfig(restoredConfig);
          setBackupFolderUri(restoredConfig.backupFolderUri || "");
          const hostFolder = await native.testSharedFolder();
          if (hostFolder.ok && hostFolder.canRead && hostFolder.canWrite) {
            restoredConfig.folderUri = hostFolder.uri || folderUri;
            const saved = await native.saveEngineerConfig(restoredConfig);
            if (!saved.saved) throw new Error("儲存還原設定失敗");
            const started = await native.startServer();
            setServerOnline(started);
            await storage.setItem(SETUP_KEY, "yes");
            setConfigured(true);
            setFolderUri(restoredConfig.folderUri);
            setShowEngineerPanel(false);
            const refreshError = await refresh();
            if (!started) reportFailure("還原後伺服器啟動", "服務未回報啟動");
            else if (refreshError) reportFailure("還原後訂單狀態讀取", refreshError);
            else updateStartupStatus("USB 備份已還原，服務已啟動。", false);
            setBackupStatus(`還原完成${started ? "並已啟動" : "，但服務未啟動"}；已載入 ${result.menuCategoryCount || 0} 個菜單分類。`);
            Alert.alert("還原開通完成", started ? "Tunnel 與門市設定已還原，背景接單服務已啟動。" : "設定已還原，但背景服務未啟動；請查看畫面狀態訊息。");
          } else {
            setFolderTest("換機還原不會複製舊手機的 SAF 授權。請重新授權 Download/OrangePOS，測試讀取後再按「儲存並啟動」。");
            const message = `設定已從 USB 還原（${result.menuCategoryCount || 0} 個菜單分類）；尚需重新授權此手機的 POS 資料夾。`;
            setBackupStatus(message);
            reportFailure("還原後 SAF 資料夾授權", hostFolder.error || "請重新授權資料夾");
          }
        } catch (error) {
          setBackupStatus(`還原失敗：${errorText(error)}`);
          reportFailure("USB 備份還原", error);
        } finally { setBusy(false); }
      } },
    ],
  );

  const loadPrinterDevices = async (connection: PrinterSettings["connection"] = printerSettings.connection) => {
    setPrinterBusy(true);
    try {
      const { listPairedPrinters, scanUsbPrinters } = await import("@/lib/orangepos/printer");
      const result = connection === "bluetooth-spp" ? await listPairedPrinters() : await scanUsbPrinters();
      setPrinterDevices(result.devices || []);
      setPrinterStatus(result.devices?.length ? `找到 ${result.devices.length} 台設備，點選一台套用。` : "目前沒有找到設備；確認已配對／已插入後重試。");
    } catch (error) {
      setPrinterStatus(`設備搜尋失敗：${errorText(error)}`);
    } finally { setPrinterBusy(false); }
  };

  const selectPrinterDevice = async (device: PrinterDevice, target: "receipt" | "label" = "receipt") => {
    const connection = target === "label" ? printerSettings.labelPrinter?.connection || "network" : printerSettings.connection;
    if (connection === "usb") {
      try {
        const { requestPrinterUsbPermission } = await import("@/lib/orangepos/printer");
        if (!(await requestPrinterUsbPermission(device.id))) throw new Error("USB 權限未授予");
      } catch (error) { setPrinterStatus(`USB 權限失敗：${errorText(error)}`); return; }
      if (target === "label") setPrinterSettings((current) => ({ ...current, labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(current.labelPrinter || {}), usbDeviceId: device.id, printerName: device.name } }));
      else setPrinterSettings((current) => ({ ...current, usbDeviceId: device.id, printerName: device.name }));
    } else if (connection === "bluetooth-spp") {
      if (target === "label") setPrinterSettings((current) => ({ ...current, labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(current.labelPrinter || {}), bluetoothAddress: device.address || device.id, printerName: device.name } }));
      else setPrinterSettings((current) => ({ ...current, bluetoothAddress: device.address || device.id, printerName: device.name }));
    }
    setPrinterStatus(`已選取${target === "label" ? "標籤" : "收據"}印表機 ${device.name}；設定將自動保存。`);
    if (target === "label") setLabelPrinterStatus(`已選取標籤印表機 ${device.name}。`);
    else setReceiptPrinterStatus(`已選取收據印表機 ${device.name}。`);
  };

  const printTestReceipt = async () => {
    setPrinterBusy(true);
    try {
      const testOrder: RemoteOrder = { id: "TEST-0001", phone: "", pickupTime: "", status: "preparing", total: 100, items: [{ name: "印表機測試品項", quantity: 1, unitPrice: 100 }] };
      const results = await printOrder(testOrder, printerSettings, 1, true);
      const failed = results.find((item) => !item.success);
      setPrinterStatus(failed ? `測試列印失敗：${failed.error || "傳輸失敗"}` : "測試單資料已送至印表機通道；請確認實際出紙、字碼與切刀。 ");
    } catch (error) { setPrinterStatus(`測試列印失敗：${errorText(error)}`); }
    finally { setPrinterBusy(false); }
  };

  const printTestLabel = async () => {
    if (labelPrintInProgress.current) return;
    labelPrintInProgress.current = true;
    setIsPrintingLabel(true);
    try {
      const label = { ...DEFAULT_LABEL_PRINTER, ...(printerSettings.labelPrinter || {}) };
      const testOrder: RemoteOrder = { id: "TEST-LABEL-01", phone: "", pickupTime: "", status: "preparing", total: 100, items: [{ name: "商品標籤測試品項", quantity: 1, unitPrice: 100, printLabel: true }] };
      const results = await printRawBatch([{ id: "TEST-LABEL-01", payload: labelText(testOrder, testOrder.items[0], 1, 1, label, storeName || "橘點門市"), profile: printerTarget(label, "tspl") }]);
      const failed = results.find((item) => !item.success);
      setPrinterStatus(failed ? `TSPL 測試標籤傳輸失敗：${failed.error || "傳輸失敗"}` : "TSPL 測試標籤資料已送至印表機通道；請確認實際出紙、紙張尺寸與字碼。 ");
    } catch (error) { setPrinterStatus(`TSPL 測試標籤失敗：${errorText(error)}`); }
    finally { labelPrintInProgress.current = false; setIsPrintingLabel(false); }
  };

  const testPrinterProfile = async (profile: PrinterProfile) => {
    const testOrder: RemoteOrder = { id: `PROFILE-TEST-${Date.now()}`, phone: "", pickupTime: "", status: "preparing", total: 100, items: [{ name: "印表機測試品項", quantity: 1, unitPrice: 100, printLabel: true }] };
    try {
      const results = [];
      if (profile.purpose === "receipt" || profile.purpose === "both") {
        const receipt: PrinterSettings = { ...printerSettings, ...profile, connection: profile.connection, paperWidth: profile.paperWidth, copies: 1 };
        results.push(...await printOrder(testOrder, receipt, 1, true, storeName || "橘點門市"));
      }
      if (profile.purpose === "label" || profile.purpose === "both") {
        const label: LabelPrinterSettings = { connection: profile.connection, host: profile.host, port: profile.port, bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId, printerName: profile.printerName, widthMm: profile.labelWidthMm, heightMm: profile.labelHeightMm, enabled: true };
        results.push(...await printOrderLabels(testOrder, label, storeName || "橘點門市"));
      }
      const failed = results.find((result) => !result.success);
      setPrinterStatus(failed ? `${profile.id} 測試列印失敗：${failed.error || "傳輸失敗"}` : `${profile.id} 測試資料已送出；請確認實際出紙，傳輸成功不代表印表機已出紙。`);
    } catch (error) { setPrinterStatus(`${profile.id} 測試列印失敗：${errorText(error)}`); }
  };

  const testDeliveryPrinter = async () => {
    const delivery = { ...DEFAULT_DELIVERY_PRINTER, ...(config.deliveryPrinter || {}) };
    if (!delivery.enabled) throw new Error("請先啟用並保存外送平台實體印表機設定。");
    const target = deliveryOutputSettings(printerSettings, delivery, { ...DEFAULT_INVOICE_PRINTER, ...invoicePrinterSettings });
    if (target.connection === "network" && !target.host.trim()) throw new Error("請輸入外送印表機 IPv4 位址。");
    if (target.connection === "bluetooth-spp" && !target.bluetoothAddress.trim()) throw new Error("請選擇已配對的外送藍牙印表機。");
    if (target.connection === "usb" && !target.usbDeviceId.trim()) throw new Error("請選擇並授權外送 USB 印表機。");
    const id = `delivery-printer-test-${Date.now()}`;
    const order: RemoteOrder = { id, phone: "", pickupTime: "", status: "preparing", total: 100,
      items: [{ id: `${id}-item`, name: "外送印表機測試品項", quantity: 1, unitPrice: 100 }], source: "uber", sourceLabel: "外送印表機測試", serviceMode: "delivery", platformOrderId: "TEST-PRINTER" };
    const results = await printOrder(order, target, 1, true, storeName || "橘點門市");
    const failed = results.find((result) => !result.success);
    if (failed) throw new Error(failed.error || "外送印表機傳輸失敗。");
    setPrinterStatus("外送測試收據資料已送入所選傳輸通道；傳輸成功不代表實際出紙，請現場確認。");
  };

  const printLatestInvoiceOnDedicatedPrinter = async () => {
    const latest = orders.filter((order) => order.invoiceStatus === "issued" && order.invoice).slice().sort((a, b) => String(b.createdAt || "").localeCompare(String(a.createdAt || "")))[0];
    if (!latest) throw new Error("本機尚無供應商確認已開立的發票；不會製作假發票作測試。先在測試環境開立一張測試發票，再用此按鈕確認專用印表機輸出。");
    const results = await sendInvoiceProof(latest, invoicePrinterSettings);
    const failed = invoicePrintFailure(results);
    if (failed) throw new Error(failed);
    setPrinterStatus(`已將訂單 ${latest.id} 的真實已開立發票送至「電子發票專用印表機」；請核對實際紙張與切刀，傳輸成功不代表已出紙。`);
  };

  const changeOrderStatus = async (id: string, status: "preparing" | "ready" | "cancelled") => {
    try {
      const native = await loadNativeBridge();
      const result = await native.setOrderStatus(id, status);
      if (!result.ok) throw new Error(result.error || "狀態更新失敗");
      await refresh();
    } catch (error) { reportFailure("單機訂單狀態更新", error); }
  };

  const acceptPendingOrder = async (id: string) => {
    try {
      const native = await loadNativeBridge();
      if (!(await native.acceptOrder(id))) throw new Error("訂單未能確認；請檢查共享資料夾權限或狀態是否已變更。");
      const order = (await native.getOrders()).find((item) => item.id === id);
      if (!order) throw new Error("已接受訂單，但讀取最新訂單資料失敗；請確認訂單看板狀態。");
      autoPrintedOrderIds.current.add(id);
      if (operationMode === "dual" && order.serviceMode !== "delivery" && order.source !== "uber" && order.source !== "foodpanda") {
        setPrinterStatus(`訂單 #${orderNumber(order.id)} 已送入 POS 主機，雙機掃碼單不由小助手本機列印。`);
        await refresh();
        return;
      }
      const persistedConfig = order.serviceMode === "delivery" || order.source === "uber" || order.source === "foodpanda" ? await native.getEngineerConfig() : undefined;
      const outputPrinter = persistedConfig ? deliveryOutputSettings(printerSettings, persistedConfig.deliveryPrinter, persistedConfig.invoicePrinter) : printerSettings;
      const results = await printConfiguredOrder(order, outputPrinter, storeName || "橘點門市", outputPrinter.copies);
      const failed = results.allResults.find((item) => !item.success);
      if (failed) await keepForReprint(order, outputPrinter, storeName || "橘點門市", failed.error || "手動接單後列印失敗");
      if (!failed && order.serviceMode === "delivery" && results.receiptResults.length > 0) {
        await native.markDeliverySnapshotPrintSubmitted(order.id);
      }
      if (failed) setPrinterStatus(`訂單 #${orderNumber(order.id)} 已接受，但列印傳輸失敗：${failed.error || "請檢查印表機"}`);
      else setPrinterStatus(`訂單 #${orderNumber(order.id)} 已確認並送出列印；請核對實際出紙。`);
      await refresh();
    } catch (error) {
      Alert.alert("確認接單失敗", errorText(error));
    }
  };

  const rejectPendingOrder = async (id: string) => {
    Alert.alert("拒絕／取消此訂單？", "此操作會將待確認訂單標記為拒絕，不會列印。", [
      { text: "返回", style: "cancel" },
      { text: "拒絕訂單", style: "destructive", onPress: async () => {
        try {
          if (!(await (await loadNativeBridge()).rejectOrder(id, false))) throw new Error("訂單已變更或無法拒絕。");
          pendingReminderAt.current.delete(id);
          await refresh();
        } catch (error) { Alert.alert("拒絕失敗", errorText(error)); }
      } },
    ]);
  };

  const loadGeneralPrinterDevices = async (target: "receipt" | "label") => {
    const current = target === "receipt" ? printerSettings.connection : printerSettings.labelPrinter?.connection || "network";
    if (target === "receipt") setReceiptPrinterBusy(true); else setLabelPrinterBusy(true);
    try {
      const { listPairedPrinters, scanUsbPrinters } = await import("@/lib/orangepos/printer");
      const result = current === "bluetooth-spp" ? await listPairedPrinters() : await scanUsbPrinters();
      if (target === "receipt") {
        setReceiptDevices(result.devices || []);
        setReceiptPrinterStatus(result.devices?.length ? `找到 ${result.devices.length} 台收據印表機，請選擇。` : "未找到收據印表機，請確認配對或 USB 連線。");
      } else {
        setLabelDevices(result.devices || []);
        setLabelPrinterStatus(result.devices?.length ? `找到 ${result.devices.length} 台標籤印表機，請選擇。` : "未找到標籤印表機，請確認配對或 USB 連線。");
      }
    } catch (error) {
      const message = `設備搜尋失敗：${errorText(error)}`;
      if (target === "receipt") setReceiptPrinterStatus(message); else setLabelPrinterStatus(message);
    } finally {
      if (target === "receipt") setReceiptPrinterBusy(false); else setLabelPrinterBusy(false);
    }
  };

  const saveGeneralPrinterSettings = async () => {
    const native = await loadNativeBridge();
    const current = await native.getEngineerConfig();
    const result = await native.saveEngineerConfig({ ...current, autoAcceptOrders, printerModuleEnabled, printer: { ...printerSettings, labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(printerSettings.labelPrinter || {}) } }, invoicePrinter: { ...invoicePrinterSettings }, deliveryPrinter: config.deliveryPrinter || DEFAULT_DELIVERY_PRINTER });
    if (!result.saved) throw new Error("印表機設定未能保存");
    setPrinterStatus("印表機設定已保存。");
    return true;
  };

  const retryPendingPrintQueue = () => {
    if (!printerModuleEnabledRef.current) {
      Alert.alert("印表機模組已停用", "請先在工程師面板啟用「出單機／標籤機」，再執行補印。");
      return;
    }
    if (reprintQueueBusy || pendingPrintQueue.length === 0) return;
    Alert.alert("依序補印待處理單據？", `${pendingPrintQueue.length} 筆單據將使用失敗當時保存的內容與印表機設定重送。傳輸中斷時可能已有部分出紙，請先確認避免重複出單；此操作不會改動訂單、營業額或發票。`, [
      { text: "取消", style: "cancel" },
      { text: "開始補印", onPress: () => void (async () => {
        setReprintQueueBusy(true);
        try {
          for (const entry of await readPendingPrintQueue()) {
            if (operationMode === "dual" && entry.order.serviceMode !== "delivery" && entry.order.source !== "uber" && entry.order.source !== "foodpanda") {
              const remaining = await removeQueuedPrint(entry.id); setPendingPrintQueue(remaining); queueAlertCountRef.current = remaining.length; continue;
            }
            const results = await printConfiguredOrder(entry.order, entry.printer, entry.storeName, entry.printer.copies);
            const failed = results.allResults.find((result) => !result.success);
            if (failed) {
              setPrinterStatus(`補印佇列暫停：${failed.error || entry.reason}。已完成項目已移除，失敗項仍保留。`);
              break;
            }
            const remaining = await removeQueuedPrint(entry.id);
            setPendingPrintQueue(remaining);
            queueAlertCountRef.current = remaining.length;
          }
        } catch (error) {
          setPrinterStatus(`補印佇列暫停：${errorText(error)}。未確認完成的項目仍保留。`);
        } finally { setReprintQueueBusy(false); }
      })() },
    ]);
  };

  const confirmClearPendingPrintQueue = () => {
    if (reprintQueueBusy || pendingPrintQueue.length === 0) return;
    const count = pendingPrintQueue.length;
    Alert.alert("清除待補印佇列？", `確定要清除這 ${count} 筆待補印紀錄嗎？清除後將不再提醒`, [
      { text: "取消", style: "cancel" },
      { text: "清除佇列", style: "destructive", onPress: () => void (async () => {
        try {
          await clearPendingPrintQueue();
          setPendingPrintQueue([]);
          queueAlertCountRef.current = 0;
          setPrinterStatus(`已清除 ${count} 筆待補印紀錄；訂單歷史與營業額未變更。`);
        } catch (error) {
          Alert.alert("清除失敗", `佇列仍保留。${errorText(error)}`);
        }
      })() },
    ]);
  };

  const activateOfflineTrial = async () => {
    if (licenseBusy) return;
    setLicenseBusy(true);
    try {
      const result = await (await loadNativeBridge()).activateOfflineTrial(licenseCode.trim());
      if (result.status) setLicenseStatus(result.status);
      if (!result.ok) {
        const message = result.error === "trial_expired_contact_vendor" ? "本機試用已到期，請由工程師登入後開通永久正式版。" : result.error === "activation_rate_limited" ? `授權碼連續輸入錯誤，請 ${Math.ceil(Number(result.retryAfterSeconds || 900) / 60)} 分鐘後再試。` : "授權碼不正確或本機授權紀錄異常，請檢查後重試。";
        setLicenseFeedback(message);
        return;
      }
      setLicenseCode("");
      setLicenseFeedback("本機授權驗證成功，7 天保護期已啟動。");
    } catch (error) {
      setLicenseFeedback(`本機授權失敗：${errorText(error)}`);
    } finally { setLicenseBusy(false); }
  };

  const activatePermanentLicense = async () => {
    if (licenseBusy) return;
    setLicenseBusy(true);
    try {
      const result = await (await loadNativeBridge()).activatePermanentLicense(ENGINEER_PASSWORD);
      if (result.status) setLicenseStatus(result.status);
      if (!result.ok) throw new Error(result.error === "license_storage_failed" ? "永久授權無法安全保存。" : "原生工程師密碼核對失敗。");
      setLicenseFeedback("永久正式版已在本機安全保存，可離線使用。");
      Alert.alert("開通完成", "永久正式版已在本機保存。此授權僅限此裝置，離線仍可使用。");
    } catch (error) {
      setLicenseFeedback(`永久版開通失敗：${errorText(error)}`);
      Alert.alert("開通失敗", errorText(error));
    } finally { setLicenseBusy(false); }
  };

  const performReprint = async (order: RemoteOrder, kind: "all" | "receipt" | "label"): Promise<boolean> => {
    try {
      let sourceOrder = order;
      if (order.serviceMode === "delivery") {
        const snapshot = await (await loadNativeBridge()).getDeliverySnapshot(order.id);
        if (!snapshot) throw new Error("此單已無可用 180 天歷史快照，為避免重算金額，已拒絕補印。");
        sourceOrder = {
          ...order, id: snapshot.orderId, source: snapshot.platform, platformOrderId: snapshot.platformOrderId,
          total: snapshot.total, items: snapshot.items, note: snapshot.note || "", createdAt: snapshot.capturedAt,
          reprintFlag: true,
        };
      }
      const result = await printConfiguredOrder(sourceOrder, printerSettings, storeName || "橘點門市", 1, kind === "all" ? undefined : kind);
      const failed = result.allResults.find((item) => !item.success);
      if (failed) await keepForReprint(sourceOrder, printerSettings, storeName || "橘點門市", failed.error || "歷史補印傳輸失敗");
      const label = kind === "all" ? "收據／廚房單與標籤" : kind === "receipt" ? "收據／廚房單" : "商品標籤";
      setPrinterStatus(failed ? `補印失敗：${failed.error || "傳輸失敗"}` : result.allResults.length ? `${label}補印資料已送出（牌號 ${visibleOrderNumber(order)}）；請確認實際出紙。` : "此單沒有啟用標籤的商品，沒有可列印的標籤。 ");
      if (failed) Alert.alert("補印失敗", failed.error || "印表機傳輸失敗");
      return !failed && result.allResults.length > 0;
    } catch (error) { Alert.alert("補印失敗", errorText(error)); return false; }
  };

  const reprintOrder = (order: RemoteOrder) => {
    if (operationMode === "dual" && order.serviceMode !== "delivery" && order.source !== "uber" && order.source !== "foodpanda") {
      Alert.alert("雙機訂單由 POS 主機列印", "此 QR 訂單已送至 POS 主機；小助手不會在本機重複列印。");
      return;
    }
    Alert.alert("選擇補印內容", `訂單牌號 ${visibleOrderNumber(order)}`, [
    { text: "全部補印", onPress: () => void performReprint(order, "all") },
    { text: "僅收據／廚房單", onPress: () => void performReprint(order, "receipt") },
    { text: "僅標籤", onPress: () => void performReprint(order, "label") },
    ]);
  };

  const deleteOrder = (order: RemoteOrder) => Alert.alert("刪除此訂單？", `牌號 ${visibleOrderNumber(order)} 將標記為作廢，並從有效銷售統計排除。`, [
    { text: "取消", style: "cancel" },
    { text: "刪除／作廢", style: "destructive", onPress: () => void changeOrderStatus(order.id, "cancelled") },
  ]);

  const loadDeliveryReport = async () => {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(deliveryReportFrom) || !/^\d{4}-\d{2}-\d{2}$/.test(deliveryReportTo)) {
      Alert.alert("日期格式錯誤", "請使用 YYYY-MM-DD 格式輸入查帳起訖日期。");
      return;
    }
    setDeliveryReportBusy(true);
    try {
      const report = await (await loadNativeBridge()).getDeliveryReport(deliveryReportPlatform, deliveryReportFrom, deliveryReportTo, deliveryReportSearch.trim());
      if (!report.ok) throw new Error(report.error || "查帳報表讀取失敗");
      setDeliveryReport(report);
    } catch (error) {
      setDeliveryReport(null);
      Alert.alert("查帳失敗", errorText(error));
    } finally { setDeliveryReportBusy(false); }
  };

  const exportDeliveryReport = async () => {
    setDeliveryReportBusy(true);
    try {
      const result = await (await loadNativeBridge()).exportDeliveryReportCsv(deliveryReportPlatform, deliveryReportFrom, deliveryReportTo, deliveryReportSearch.trim());
      if (!result.ok) throw new Error(result.error || "CSV 匯出失敗");
      Alert.alert("CSV 已匯出", `${result.fileName}\n已保存至 Download/OrangePOS/Reports。\n明細 ${result.rowCount ?? 0} 筆`);
    } catch (error) { Alert.alert("CSV 匯出失敗", errorText(error)); }
    finally { setDeliveryReportBusy(false); }
  };

  const printDeliveryReport = async () => {
    if (!deliveryReport?.ok || !deliveryReport.totals) {
      Alert.alert("請先查詢", "載入報表後才能列印對帳單。");
      return;
    }
    setDeliveryReportBusy(true);
    try {
      const width = printerSettings.paperWidth === 58 ? 32 : 48;
      const lines = ["外送平台對帳單", `${deliveryReport.fromDate} 至 ${deliveryReport.toDate}`, `平台：${deliveryReport.platform}`, "-".repeat(width),
        `原價合計：${money(deliveryReport.totals.grossAmount)}`, `抽成合計：${money(deliveryReport.totals.commissionAmount)}`, `淨額合計：${money(deliveryReport.totals.netAmount)}`,
        `訂單：${deliveryReport.totals.orderCount} 筆　作廢：${deliveryReport.totals.voidedCount} 筆`, "", "逐日明細"];
      for (const day of deliveryReport.daily || []) lines.push(`${day.date} ${money(day.grossAmount)} - ${money(day.commissionAmount)} = ${money(day.netAmount)} (${day.orderCount}單)`);
      lines.push("", "訂單明細");
      for (const row of deliveryReport.orders || []) lines.push(`${row.date} ${row.platform} ${row.platformOrderId || row.orderId}`, `${row.voided ? "作廢扣除" : row.status} 原價${money(row.originalAmount)} 抽成${money(row.commissionAmount)} 淨額${money(row.netAmount)}`);
      const payload = `\u001b@\u001ba\u0001${lines.join("\n")}\n\n\n`;
      const result = await printRawBatch([{ id: `delivery-report-${Date.now()}`, payload, profile: printerTarget(printerSettings, "receipt", printerSettings.paperWidth) }]);
      const failed = result.find((item) => !item.success);
      if (failed) throw new Error(failed.error || "印表機傳輸失敗");
      Alert.alert("對帳單已送出", "資料已送至印表機通道；仍需確認實際出紙內容。");
    } catch (error) { Alert.alert("對帳單列印失敗", errorText(error)); }
    finally { setDeliveryReportBusy(false); }
  };

  const printDailyReport = async () => {
    setDailyReportBusy(true);
    try {
      const result = await printDailyOperationsReport(dailySummary, printerSettings, storeName || "橘點門市");
      Alert.alert("日報表已送出", `已送至 ${result.printers} 台啟用的收據印表機；仍請確認實際出紙與切紙。`);
    } catch (error) {
      Alert.alert("日報表列印失敗", errorText(error));
    } finally { setDailyReportBusy(false); }
  };

  const saveDeliveryRates = async () => {
    const uber = Number(uberCommissionRate);
    const panda = Number(foodpandaCommissionRate);
    if (!Number.isFinite(uber) || !Number.isFinite(panda) || uber < 0 || uber > 100 || panda < 0 || panda > 100) {
      Alert.alert("抽成率無效", "Uber Eats 與 foodpanda 抽成率須介於 0 到 100%。");
      return;
    }
    try {
      const result = await (await loadNativeBridge()).saveDeliveryCommissionRates(uber, panda);
      if (!result.ok) throw new Error(result.error || "抽成率保存失敗");
      setConfig((current) => ({ ...current, uberCommissionRate: uber, foodpandaCommissionRate: panda }));
      Alert.alert("抽成率已儲存", "新查詢報表將套用這兩項費率；既有快照金額不會被更改。");
    } catch (error) { Alert.alert("抽成率保存失敗", errorText(error)); }
  };

  const activate = async () => {
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const storage = (await import("@react-native-async-storage/async-storage")).default;
      const nextConfig: EngineerConfig = {
        ...config,
        cloudflareToken: cloudflareToken.trim(), publicUrl: publicUrl.trim(), folderUri,
        storeName: storeName.trim() || "橘點門市", redirectServerUrl: redirectServerUrl.trim() || DEFAULT_REDIRECT_SERVER_URL,
        storeId: storeId.trim() || DEFAULT_STORE_ID, operationMode, modes: moduleModes,
        lanPosEnabled: config.lanPosEnabled === true, lanPosHostIp: config.lanPosHostIp || "",
        autoAcceptOrders,
        deliveryBigOrderThreshold: Math.max(0, Number(deliveryBigOrderThreshold) || 1000),
        uberCommissionRate: Number(uberCommissionRate), foodpandaCommissionRate: Number(foodpandaCommissionRate),
        ticketStartNumber: Math.max(1, Math.min(999999, Number(ticketStartNumber) || 1)),
        orderSoundEnabled, orderSound, printer: { ...printerSettings, labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(printerSettings.labelPrinter || {}) } }, activated: true,
      };
      const saved = await native.saveEngineerConfig(nextConfig);
      if (!saved.saved) throw new Error("工程師設定儲存失敗");
      setConfig(nextConfig);
      setFolderUri(nextConfig.folderUri || "");
      await storage.setItem(SETUP_KEY, "yes");
      setConfigured(true);
      setShowEngineerPanel(false);
      setBusy(false);
      updateStartupStatus("設定已保存並返回主畫面；正在背景啟動服務…", false);
      void (async () => {
        const networkEnabled = moduleModes.single || moduleModes.dual;
        const backgroundServiceEnabled = networkEnabled || moduleModes.uber || moduleModes.foodpanda;
        try {
          const serviceStarted = backgroundServiceEnabled ? await native.startServer() : false;
          setServerOnline(networkEnabled && serviceStarted);
          const refreshError = await refresh();
          if (!serviceStarted && backgroundServiceEnabled) reportFailure("常駐服務啟動", "原生服務未回報啟動，請檢查 Android 通知權限與背景執行限制");
          else if (refreshError) reportFailure("伺服器啟動後訂單狀態讀取", refreshError);
          else updateStartupStatus(serviceStarted ? "設定已保存，常駐接單服務已啟動。" : "設定已保存；接單服務目前關閉。", false);
          if (!serviceStarted && backgroundServiceEnabled && Platform.OS === "android") {
            Alert.alert("設定已保存", "請檢查通知權限與 Android 背景執行限制。若使用 Expo Go，需改用含原生模組的 APK。");
          }
        } catch (error) {
          reportFailure("工程師設定保存後的服務啟動", error);
        }
      })();
    } catch (error) {
      reportFailure("工程師開通／服務啟動", error);
    } finally { setBusy(false); }
  };

  const toggleEngineerPanelModule = async (key: EngineerModuleKey) => {
    const enabled = !engineerModuleSelection[key];
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const rawCurrentModes: ModuleModes = current.modes || { single: current.operationMode === "single", dual: current.operationMode !== "single", uber: false, foodpanda: false };
      const currentModes: ModuleModes = { ...rawCurrentModes, single: rawCurrentModes.single === true && rawCurrentModes.dual !== true };
      let modes: ModuleModes = currentModes;
      if (key === "single" || key === "dual" || key === "uber" || key === "foodpanda") {
        modes = { ...currentModes, [key]: enabled };
        if (key === "single" && enabled) modes.dual = false;
        if (key === "dual" && enabled) modes.single = false;
      }
      const flags: Partial<EngineerConfig> = key === "printer" ? { printerModuleEnabled: enabled }
        : key === "invoice" ? { invoiceModuleEnabled: enabled }
        : key === "reconciliation" ? { reconciliationModuleEnabled: enabled }
        : key === "stealth" ? { stealthModeEnabled: enabled } : {};
      const next: EngineerConfig = { ...current, ...flags, modes, operationMode: modes.dual ? "dual" : "single" };
      const result = await native.saveEngineerConfig(next);
      if (!result.saved) throw new Error("模組設定未能寫入原生 SharedPreferences");
      const anyService = modes.single || modes.dual || modes.uber || modes.foodpanda;
      const networkEnabled = modes.single || modes.dual;
      const serviceOk = anyService ? await native.startServer() : (await native.stopServer(), true);
      const nextSelection: EngineerModuleSelection = { ...engineerModuleSelection, [key]: enabled };
      if (key === "single" && enabled) nextSelection.dual = false;
      if (key === "dual" && enabled) nextSelection.single = false;
      setEngineerModuleSelection(nextSelection);
      setModuleModes(modes);
      setOperationMode(next.operationMode || "single");
      if (key === "printer") { printerModuleEnabledRef.current = enabled; setPrinterModuleEnabled(enabled); }
      setConfig(next);
      setServerOnline(networkEnabled && serviceOk);
      const storage = (await import("@react-native-async-storage/async-storage")).default;
      await storage.setItem(ENGINEER_MODULES_KEY, JSON.stringify(nextSelection));
      updateStartupStatus(`${ENGINEER_MODULE_CARDS.find((module) => module.key === key)?.label || key}已${enabled ? "啟用" : "停用"}；原生設定與服務狀態已同步。`, false);
    } catch (error) {
      Alert.alert("模組切換失敗", errorText(error));
      reportFailure("模組設定保存／服務切換", error);
    } finally {
      setBusy(false);
    }
  };

  const saveEngineerModuleSettings = async (key: "printer" | "invoice" | "reconciliation" | "stealth") => {
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const enabled = engineerModuleSelection[key];
      const flag: Partial<EngineerConfig> = key === "printer" ? { printerModuleEnabled: enabled }
        : key === "invoice" ? { invoiceModuleEnabled: enabled }
        : key === "reconciliation" ? { reconciliationModuleEnabled: enabled } : { stealthModeEnabled: enabled };
      const extra = key === "printer" ? { printer: { ...printerSettings, labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(printerSettings.labelPrinter || {}) } } } : config;
      const result = await native.saveEngineerConfig({ ...current, ...extra, ...flag });
      if (!result.saved) throw new Error("設定未能保存到原生 SharedPreferences");
      setConfig((saved) => ({ ...saved, ...extra, ...flag }));
      Alert.alert("已儲存", `${ENGINEER_MODULE_CARDS.find((module) => module.key === key)?.label || key}設定已保存。`);
    } catch (error) {
      Alert.alert("設定儲存失敗", errorText(error));
    } finally {
      setBusy(false);
    }
  };

  const saveDualSettings = async () => {
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const currentModes: ModuleModes = current.modes || { single: false, dual: true, uber: false, foodpanda: false };
      const modes = { ...currentModes, single: false, dual: true };
      const next: EngineerConfig = { ...current, ...config, modes, operationMode: "dual", lanPosHostIp: (config.lanPosHostIp || "").trim() };
      const saved = await native.saveEngineerConfig(next);
      if (!saved.saved) throw new Error("雙機主機 IP 未能保存至原生設定");
      setConfig(next);
      await native.startServer();
      await new Promise((resolve) => setTimeout(resolve, 400));
      const serverOk = await native.getServerStatus();
      setServerOnline(serverOk);
      const savedMessage = next.lanPosHostIp ? `POS 主機 IP ${next.lanPosHostIp} 已保存。` : "尚未填入 POS 主機 IP，可稍後再設定。";
      Alert.alert(serverOk ? "雙機設定已保存" : "雙機設定已保存・服務待啟動", serverOk ? savedMessage : `${savedMessage}\n本機服務目前未回報監聽中；請確認 Android 背景服務權限，保存的設定不會遺失。`);
    } catch (error) {
      Alert.alert("雙機設定保存失敗", errorText(error));
    } finally { setBusy(false); }
  };

  const saveDeliveryVoiceEnabled = async (enabled: boolean) => {
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const saved = await native.saveEngineerConfig({ ...current, deliveryVoiceEnabled: enabled });
      if (!saved.saved) throw new Error("外送語音設定未能保存至原生 SharedPreferences");
      setConfig((existing) => ({ ...existing, deliveryVoiceEnabled: enabled }));
    } catch (error) {
      Alert.alert("外送語音設定保存失敗", errorText(error));
    } finally { setBusy(false); }
  };

  const saveMissedPrintVoiceEnabled = async (enabled: boolean) => {
    setBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const updated = { ...current, missedPrintVoiceEnabled: enabled } as EngineerConfig;
      const saved = await native.saveEngineerConfig(updated);
      if (!saved.saved) throw new Error("漏單語音提醒設定未能保存至原生 SharedPreferences");
      setConfig((existing) => ({ ...existing, missedPrintVoiceEnabled: enabled } as EngineerConfig));
    } catch (error) {
      Alert.alert("漏單語音提醒設定保存失敗", errorText(error));
    } finally { setBusy(false); }
  };

  const requestBluetoothPermissions = async (permissionNames: string[]) => {
    if (Platform.OS !== "android" || Number(Platform.Version) < 31) return;
    const grants = await PermissionsAndroid.requestMultiple(permissionNames as never) as Record<string, string>;
    if (permissionNames.some((permission) => grants[permission] !== PermissionsAndroid.RESULTS.GRANTED)) {
      throw new Error("未授予藍牙權限；請在 Android 系統提示中允許藍牙連線及可搜尋權限。");
    }
  };

  const startBluetoothBridge = async () => {
    setBluetoothBridgeBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const useBluetooth = config.virtualPrinterBluetoothEnabled !== false;
      const useTcp = config.virtualPrinterTcpEnabled !== false;
      const selectedIdentity = supportedBluetoothIdentity(bluetoothIdentity);
      if (useBluetooth) {
        const permissions = PermissionsAndroid.PERMISSIONS as Record<string, string>;
        await requestBluetoothPermissions([
          permissions.BLUETOOTH_CONNECT || "android.permission.BLUETOOTH_CONNECT",
          permissions.BLUETOOTH_ADVERTISE || "android.permission.BLUETOOTH_ADVERTISE",
        ]);
      }
      const configSave = await native.saveEngineerConfig({ ...current, virtualPrinterIdentity: selectedIdentity as NonNullable<EngineerConfig["virtualPrinterIdentity"]>, virtualPrinterBluetoothEnabled: useBluetooth, virtualPrinterTcpEnabled: useTcp });
      if (!configSave.saved) throw new Error("虛擬印表機設定未能永久保存");
      const result = await native.startBluetoothPrinterBridge(selectedIdentity, useBluetooth, useTcp);
      if (!result.ok) throw new Error(result.detail || result.error || "藍牙接收服務未啟動");
      const discoverability = useBluetooth ? await native.requestBluetoothPrinterDiscoverability() : { ok: false, error: "bluetooth_disabled" };
      const status = await native.getBluetoothPrinterBridgeStatus();
      setBluetoothBridgeStatus(status);
      const actualName = status.actualBluetoothName || result.actualBluetoothName || "無法讀取";
      const renameWarning = useBluetooth && actualName !== bluetoothIdentity ? `\nAndroid 實際藍牙名稱為「${actualName}」，請到「設定 ＞ 關於平板 ＞ 裝置名稱」手動更改為「${bluetoothIdentity}」。` : "";
      Alert.alert(discoverability.ok ? "請在 Android 系統視窗確認" : "接收服務啟動狀態", `TCP ${useTcp ? `9100：${status.localIp || "區網 IP 未取得"}` : "已關閉"}；藍牙實際名稱：${actualName}。${useBluetooth && discoverability.ok ? "已送出可搜尋請求，請在系統視窗明確同意。" : ""}${renameWarning}\n服務可能受 Android／廠商省電政策影響，無法保證永不中斷。`);
    } catch (error) { Alert.alert("藍牙接收服務啟動失敗", errorText(error)); }
    finally { setBluetoothBridgeBusy(false); }
  };

    const cloneCk710Protocol = async () => {
    Alert.alert(
      "確認探測實體 Star 印表機",
      "將廣播 Star STR_BCAST、連線唯一找到的 Star 印表機 TCP 9100，並向已配對且名稱完全為「Star Micronics」的 SPP 裝置傳送測試命令。注意：10 14 06/08 並非 Star 官方已確認的查詢命令，可能有未文件化副作用；請只在可接受風險的測試機執行。未找到唯一設備時不會任意選擇。",
      [
        { text: "取消", style: "cancel" },
        { text: "我了解，開始探測", style: "destructive", onPress: () => { void (async () => {
          setBluetoothBridgeBusy(true);
          try {
            const permissions = PermissionsAndroid.PERMISSIONS as Record<string, string>;
            await requestBluetoothPermissions([permissions.BLUETOOTH_CONNECT || "android.permission.BLUETOOTH_CONNECT"]);
            const native = await loadNativeBridge();
            const result = await native.cloneCk710PrinterProtocol();
            setBluetoothBridgeStatus(await native.getBluetoothPrinterBridgeStatus());
            if (!result.ok) throw new Error(result.detail || result.error || "協定探測／保存失敗");
            const applied = result.applied || {};
            Alert.alert("CK710 探測流程結束", `本機 IP：${String(applied.localIp || "未取得")}；虛擬名稱：${String(applied.virtualName || "STR_T-002")}。Star UDP 真實模板：${applied.udpTemplateApplied ? "已取得並套用" : "未取得，Star SDP 不會冒充克隆成功"}；實測 TCP 回覆覆寫 ${Number(applied.tcpReplyOverridesApplied || 0)} 項；SPP 回覆覆寫 ${Number(applied.bluetoothReplyOverridesApplied || 0)} 項。服務啟動：${String(applied.serviceStarted || false)}。無回覆通道保留原 fallback；請在下方核對 RX Hex。`);
          } catch (error) { Alert.alert("克隆探測未完成", errorText(error)); }
          finally { setBluetoothBridgeBusy(false); }
        })(); } },
      ],
    );
  };

  const stopBluetoothBridge = async () => {
    setBluetoothBridgeBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      await native.saveEngineerConfig({ ...current, virtualPrinterBluetoothEnabled: false, virtualPrinterTcpEnabled: false });
      if (!await native.stopBluetoothPrinterBridge()) throw new Error("原生服務未能停止");
      setBluetoothBridgeStatus(await native.getBluetoothPrinterBridgeStatus());
    } catch (error) { Alert.alert("停止藍牙接收服務失敗", errorText(error)); }
    finally { setBluetoothBridgeBusy(false); }
  };

  const selectBluetoothIdentity = async (identity: BluetoothBridgeIdentity) => {
    if (bluetoothBridgeBusy) return;
    setBluetoothIdentity(identity);
    setBluetoothBridgeBusy(true);
    try {
      const native = await loadNativeBridge();
      const current = await native.getEngineerConfig();
      const useBluetooth = current.virtualPrinterBluetoothEnabled !== false;
      const useTcp = current.virtualPrinterTcpEnabled !== false;
      const saved = await native.saveEngineerConfig({ ...current, virtualPrinterIdentity: identity as NonNullable<EngineerConfig["virtualPrinterIdentity"]> });
      if (!saved.saved) throw new Error("白名單名稱未能永久保存");
      setConfig((config) => ({ ...config, virtualPrinterIdentity: identity as NonNullable<EngineerConfig["virtualPrinterIdentity"]> }));
      if (!useBluetooth && !useTcp) return;
      const started = await native.startBluetoothPrinterBridge(identity, useBluetooth, useTcp);
      if (!started.ok) throw new Error(started.detail || started.error || "虛擬印表機 listener 重啟失敗");
      setBluetoothBridgeStatus(await native.getBluetoothPrinterBridgeStatus());
    } catch (error) {
      Alert.alert("白名單切換失敗", errorText(error));
    } finally { setBluetoothBridgeBusy(false); }
  };

  const requestBluetoothDiscoverability = async () => {
    setBluetoothBridgeBusy(true);
    try {
      const native = await loadNativeBridge();
      const permissions = PermissionsAndroid.PERMISSIONS as Record<string, string>;
      await requestBluetoothPermissions([permissions.BLUETOOTH_ADVERTISE || "android.permission.BLUETOOTH_ADVERTISE"]);
      const result = await native.requestBluetoothPrinterDiscoverability();
      if (!result.ok) throw new Error(result.error || "無法送出可搜尋請求");
      Alert.alert("請在 Android 系統視窗確認", "已向 Android 送出最長 300 秒的可搜尋請求。系統會顯示同意視窗；是否允許由使用者決定，本 App 無法確認你是否接受。藍牙名稱可被搜尋不代表 SPP 相容性已驗證。");
    } catch (error) { Alert.alert("藍牙可搜尋請求失敗", errorText(error)); }
    finally { setBluetoothBridgeBusy(false); }
  };

  const openBatterySettings = async () => {
    try {
      if (!await (await loadNativeBridge()).openBatteryOptimizationSettings()) throw new Error("Android 未能開啟設定頁面");
    } catch (error) { reportFailure("電池最佳化設定捷徑", error); }
  };

  const engineerModalProps = {
    visible: showEngineerPanel,
    onClose: () => setShowEngineerPanel(false),
    storeName, setStoreName, token: cloudflareToken, setToken: setCloudflareToken,
    publicUrl, setPublicUrl, redirectServerUrl, setRedirectServerUrl, storeId, setStoreId,
    operationMode, setOperationMode,
    onOpenBatterySettings: () => void openBatterySettings(),
    batteryReady: batteryUnrestricted,
    bluetoothIdentity, setBluetoothIdentity, onSelectBluetoothIdentity: selectBluetoothIdentity, bluetoothBridgeStatus, setBluetoothBridgeStatus, bluetoothBridgeBusy,
        onStartBluetoothBridge: () => void startBluetoothBridge(), onStopBluetoothBridge: () => void stopBluetoothBridge(), onRequestBluetoothDiscoverability: () => void requestBluetoothDiscoverability(), onCloneCk710Protocol: () => void cloneCk710Protocol(),
    panelModules: engineerModuleSelection, onTogglePanelModule: toggleEngineerPanelModule,
    printerReady: (printerSettings.profiles || []).some((profile) => profile.enabled),
    onOpenPrinterSettings: () => { setShowEngineerPanel(false); setShowGeneralSettings(true); },
    deliveryBigOrderThreshold, setDeliveryBigOrderThreshold,
    uberCommissionRate, setUberCommissionRate, foodpandaCommissionRate, setFoodpandaCommissionRate,
    onShowDeliveryReport: () => { setDeliveryReportReturnToEngineer(true); setShowEngineerPanel(false); setShowDeliveryReport(true); }, onSaveDeliveryRates: () => void saveDeliveryRates(),
    onSaveModuleSettings: (key: "printer" | "invoice" | "reconciliation" | "stealth") => void saveEngineerModuleSettings(key),
    orders,
    onReprintUberCapture: async (orderId: string) => {
      const order = orders.find((candidate) => candidate.id === orderId) || await (await loadNativeBridge()).getOrderById(orderId);
      if (!order) { Alert.alert("無法補印", "本機訂單記錄已不存在，請至今日訂單明細確認。 "); return false; }
      const success = await performReprint(order, "receipt");
      await persistVirtualPrintOutcome(order.id, success, success ? "" : "補印未成功或未取得傳輸成功回報", "reprint").catch(() => undefined);
      return success;
    },
    onSaveDualSettings: () => void saveDualSettings(), onToggleDeliveryVoice: (enabled: boolean) => void saveDeliveryVoiceEnabled(enabled),
    onToggleMissedPrintVoice: (enabled: boolean) => void saveMissedPrintVoiceEnabled(enabled),
    printerSettings, setPrinterSettings, printerDevices, printerStatus, printerBusy,
    ticketStartNumber, setTicketStartNumber, orderSoundEnabled, setOrderSoundEnabled, orderSound, setOrderSound,
    onTestSound: async () => { const native = await loadNativeBridge(); if (!(await native.previewOrderSound(orderSound))) throw new Error("音效無法播放，請檢查裝置音量及 Android 通知權限。"); },
    onLoadPrinterDevices: loadPrinterDevices, onSelectPrinterDevice: selectPrinterDevice, onTestPrinter: printTestReceipt, onTestLabel: printTestLabel,
    folderUri, backupFolderUri, folderTest, backupStatus, busy,
    onChooseFolder: chooseFolder, onTestFolder: testFolder, onChooseBackupFolder: chooseUsbFolder,
    onExportBackup: exportBackup, onRestoreBackup: restoreBackup, onSave: activate,
    hqQrUrl, qrCodeComponent: qrCodeComponent, showHqQr, onToggleHqQr: () => setShowHqQr((value) => !value),
    settings: config, onSettingsChange: (patch: Partial<EngineerConfig>) => setConfig((current) => ({ ...current, ...patch })), licenseStatus, licenseFeedback, onActivatePermanentLicense: activatePermanentLicense, licenseBusy,
  };
  const deliveryReportModalProps = {
    visible: showDeliveryReport,
    onClose: () => { setShowDeliveryReport(false); if (deliveryReportReturnToEngineer) setShowEngineerPanel(true); setDeliveryReportReturnToEngineer(false); },
    platform: deliveryReportPlatform, setPlatform: setDeliveryReportPlatform,
    fromDate: deliveryReportFrom, setFromDate: setDeliveryReportFrom, toDate: deliveryReportTo, setToDate: setDeliveryReportTo,
    search: deliveryReportSearch, setSearch: setDeliveryReportSearch, report: deliveryReport, busy: deliveryReportBusy,
    onRun: () => void loadDeliveryReport(), onExport: () => void exportDeliveryReport(), onPrint: () => void printDeliveryReport(),
  };
  const generalSettingsModalProps = {
    visible: showGeneralSettings, onClose: () => setShowGeneralSettings(false),
    autoAcceptOrders, setAutoAcceptOrders: changeAutoAcceptMode,
    printerSettings, setPrinterSettings,
    invoicePrinterSettings, setInvoicePrinterSettings,
    settings: config, onSettingsChange: (patch: Partial<EngineerConfig>) => setConfig((current) => ({ ...current, ...patch })),
    receiptDevices, labelDevices, receiptPrinterStatus, labelPrinterStatus,
    receiptPrinterBusy, labelPrinterBusy, onLoadDevices: loadGeneralPrinterDevices,
    isPrintingLabel,
    onSelectPrinterDevice: selectPrinterDevice, onSavePrinterSettings: saveGeneralPrinterSettings,
    onTestPrinter: printTestReceipt, onTestLabel: printTestLabel, onTestProfile: testPrinterProfile,
    onTestInvoicePrinter: printLatestInvoiceOnDedicatedPrinter,
    onTestDeliveryPrinter: testDeliveryPrinter,
  };

  const handleMenuManagerMessage = async (event: { nativeEvent: { data: string } }) => {
    if (menuImportBusy.current) return;
    let message: { type?: string; filename?: string; text?: string; base64?: string };
    try { message = JSON.parse(event.nativeEvent.data); }
    catch { return; }
    if (message.type === "menu-saved") {
      void publishLocalMenuToWorker(storeId).catch((error) => console.warn("Could not publish saved menu to Worker", error));
      return;
    }
    if (message.type !== "import-menu-csv" && message.type !== "import-menu-xlsx") return;
    menuImportBusy.current = true;
    const sendResult = (ok: boolean, resultMessage: string) => {
      menuManagerWebView.current?.injectJavaScript(`window.menuEditorImportResult(${ok ? "true" : "false"},${JSON.stringify(resultMessage)});true;`);
    };
    try {
      const currentResponse = await fetch("http://127.0.0.1:8080/api/menu-manager/menu", { cache: "no-store" });
      const currentBody = await currentResponse.json() as { mode?: string; menu?: Record<string, unknown> };
      if (!currentResponse.ok) throw new Error("無法取得本機菜單，請確認服務正在執行。");
      if (currentBody.mode === "dual") throw new Error("雙機版菜單唯讀，請由橘點 POS 主機管理。");
      const imported = message.type === "import-menu-csv"
        ? menuFromCsv(message.text || "", currentBody.menu || {})
        : menuFromXlsx(base64ToBytes(message.base64 || ""), currentBody.menu || {});
      const saveResponse = await fetch("http://127.0.0.1:8080/api/menu-manager/save", {
        method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ menu: imported }),
      });
      const savedBody = await saveResponse.json() as { message?: string; error?: string };
      if (!saveResponse.ok) throw new Error(savedBody.message || savedBody.error || `菜單儲存失敗（${saveResponse.status}）`);
      void publishLocalMenuToWorker(storeId).catch((error) => console.warn("Could not publish imported menu to Worker", error));
      sendResult(true, `「${message.filename || "菜單檔案"}」已合併匯入並立即生效。`);
    } catch (error) {
      sendResult(false, `匯入失敗：${errorText(error)}`);
    } finally { menuImportBusy.current = false; }
  };

  const StatusMessage = () => (
    <View style={[styles.startupBanner, startupError && styles.startupBannerError]}>
      <Text style={[styles.startupBannerText, startupError && styles.startupBannerErrorText]}>{startupError ? "系統需要檢查，請確認一般設定與服務權限。" : configured ? "系統已就緒，可正常接單。" : "正在準備接單服務…"}</Text>
      {licenseStatus.valid && !licenseStatus.permanent ? <Text style={[styles.startupBannerText, { fontSize: 12, marginTop: 3 }]}>授權保護期：剩餘 {licenseStatus.trialDaysRemaining} 天</Text> : null}
    </View>
  );
  const QRCodeView = qrCodeComponent;

  if (!ready) return (
    <View style={styles.safe}>
      <StatusBar barStyle="dark-content" />
      <StatusMessage />
      <View style={styles.boardPreview}>
        <Text style={styles.previewTitle}>已轉發至主機</Text>
        <View style={styles.emptyCard}><Text style={styles.emptyTitle}>正在檢查背景接單服務</Text><Text style={styles.emptyText}>畫面已先就緒，完成資料夾授權檢查後會自動啟動服務。</Text></View>
      </View>
    </View>
  );

  if (!licenseStatus.valid) return (
    <View style={[styles.safe, { justifyContent: "center", paddingHorizontal: 22, backgroundColor: "#FFF8F2" }]}>
      <StatusBar barStyle="dark-content" />
      <View style={{ backgroundColor: "#FFFFFF", borderRadius: 22, padding: 24, borderWidth: 1, borderColor: "#F1D2BE", gap: 12 }}>
        <Text style={{ color: "#A53A16", fontSize: 13, fontWeight: "900", letterSpacing: 1 }}>ORANGEPOS 本機授權</Text>
        <Text style={{ color: "#17211D", fontSize: 24, fontWeight: "900" }}>{licenseStatus.state === "expired" ? "授權保護期已到期" : "系統授權開通"}</Text>
        <Text style={styles.bodyText}>{licenseStatus.state === "expired" ? "請聯絡工程師開通永久正式版。此裝置的資料仍保留在本機。" : "此裝置首次使用須先以機器碼對應的授權碼啟動 7 天保護期。"}</Text>
        <Text style={styles.label}>本機機器碼</Text>
        <Text selectable style={{ color: "#17211D", fontSize: 30, fontWeight: "900", letterSpacing: 5, textAlign: "center", paddingVertical: 8 }}>{licenseStatus.machineCode || "----"}</Text>
        {licenseStatus.state !== "expired" ? <>
          <Text style={styles.label}>請輸入 4–5 碼授權碼</Text>
          <TextInput value={licenseCode} onChangeText={(value) => setLicenseCode(value.replace(/\D/g, "").slice(0, 5))} keyboardType="number-pad" maxLength={5} placeholder="依原授權公式輸入" style={styles.input} accessibilityLabel="本機授權碼" onSubmitEditing={() => void activateOfflineTrial()} />
          <Pressable style={[styles.primaryButton, (licenseBusy || licenseCode.length < 4) && styles.disabledButton]} disabled={licenseBusy || licenseCode.length < 4} onPress={() => void activateOfflineTrial()}><Text style={styles.primaryButtonText}>{licenseBusy ? "正在驗證…" : "驗證並啟動 7 天保護期"}</Text></Pressable>
        </> : null}
        {licenseFeedback ? <Text style={[styles.testResult, { color: licenseStatus.state === "expired" ? "#A53A16" : "#B42318" }]}>{licenseFeedback}</Text> : null}
        <Pressable style={styles.outlineButton} onPress={() => setShowEngineerAuth(true)}><Text style={styles.outlineButtonText}>工程師登入／開通永久正式版</Text></Pressable>
        <Text style={styles.helpText}>離線授權儲存於本機 Android Keystore 與 App 私有資料；清除 App 資料、卸載重裝、root 或遭反編譯不在此純本機保護的抵抗範圍。</Text>
      </View>
      {showEngineerAuth ? <View style={styles.modalShade}><View style={styles.modalCard}><Text style={styles.modalTitle}>工程師驗證</Text><Text style={styles.modalText}>請輸入工程師密碼以開啟後台。</Text><TextInput value={engineerPassword} onChangeText={setEngineerPassword} secureTextEntry keyboardType="number-pad" style={styles.input} placeholder="工程師密碼" accessibilityLabel="工程師密碼" /><View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => { setShowEngineerAuth(false); setEngineerPassword(""); }}><Text style={styles.secondaryText}>取消</Text></Pressable><Pressable style={styles.primaryCompact} onPress={() => {
        if (engineerPassword !== ENGINEER_PASSWORD) { Alert.alert("驗證失敗", "工程師密碼錯誤。"); return; }
        setEngineerPassword(""); setShowEngineerAuth(false); setShowEngineerPanel(true);
      }}><Text style={styles.primaryButtonText}>驗證並進入後台</Text></Pressable></View></View></View> : null}
      <EngineerModal {...engineerModalProps} />
    </View>
  );

  if (!configured) return (
    <View style={styles.safe}>
      <StatusBar barStyle="dark-content" />
      <StatusMessage />
      <ScrollView contentContainerStyle={styles.setupPage} keyboardShouldPersistTaps="handled">
        <View style={styles.brandMark}><Text style={styles.brandMarkText}>橘</Text></View>
        <Text style={styles.eyebrow}>ORANGEPOS REMOTE HELPER</Text>
        <Text style={styles.setupTitle}>工程師專屬開通驗證</Text>
        <Text style={styles.bodyText}>本 App 與橘點 POS 主系統分離，僅在本機處理資料。請由工程師完成一次性開通。</Text>
        <Text style={styles.label}>工程師密碼</Text>
        <TextInput value={engineerPassword} onChangeText={setEngineerPassword} secureTextEntry keyboardType="number-pad" maxLength={16} placeholder="輸入工程師開通密碼" style={styles.input} accessibilityLabel="工程師開通密碼" />
        <Pressable style={[styles.primaryButton, !ready && styles.disabledButton]} disabled={!ready} onPress={() => {
          if (engineerPassword !== ENGINEER_PASSWORD) { Alert.alert("驗證失敗", "工程師密碼錯誤。"); return; }
          setEngineerPassword("");
          setShowEngineerPanel(true);
        }}><Text style={styles.primaryButtonText}>{ready ? "驗證並設定裝置" : "初始化中…"}</Text></Pressable>
        <Text style={styles.privacyNote}>店家端無帳號、無設定入口。完成開通後，工程師面板將隱藏。</Text>

        <View style={styles.boardPreview}>
          <Text style={styles.previewTitle}>店員接單看板</Text>
          <View style={styles.sectionHeading}><Text style={styles.sectionTitle}>待確認新訂單</Text><View style={styles.badge}><Text style={styles.badgeText}>0</Text></View></View>
          <View style={styles.emptyCard}><Text style={styles.emptyTitle}>看板外框已就緒</Text><Text style={styles.emptyText}>完成開通並連結 POS 共享資料夾後，訂單會顯示於此。</Text></View>
          <View style={[styles.sectionHeading, styles.historyHeading]}><Text style={styles.sectionTitle}>今日已送入主機</Text></View>
          <Text style={styles.historyEmpty}>尚無已接單紀錄</Text>
        </View>
      </ScrollView>
      <EngineerModal {...engineerModalProps} />
      <DeliveryReportModal {...deliveryReportModalProps} />
    </View>
  );

  return (
    <View style={styles.safe}>
      <StatusBar barStyle="dark-content" />
      <StatusMessage />
      {pendingPrintQueue.length > 0 ? <View style={{ flexDirection: "row", alignItems: "stretch", gap: 7, marginHorizontal: 14, marginTop: 8, marginBottom: 6 }}>
        <Pressable accessibilityRole="button" disabled={reprintQueueBusy} onPress={retryPendingPrintQueue} style={{ flex: 1, backgroundColor: "#B42318", borderRadius: 10, paddingVertical: 11, paddingHorizontal: 12, justifyContent: "center" }}>
          <Text style={{ color: "#FFFFFF", fontSize: 13, lineHeight: 19, fontWeight: "900", textAlign: "center" }}>{reprintQueueBusy ? "正在依序補印，請勿關閉小助手…" : `⚠️ 出單機異常，尚有 ${pendingPrintQueue.length} 筆訂單待補印（點此一鍵補印）`}</Text>
        </Pressable>
        <Pressable accessibilityRole="button" accessibilityLabel="清除待補印佇列" disabled={reprintQueueBusy} onPress={confirmClearPendingPrintQueue} style={{ minWidth: 98, paddingHorizontal: 10, borderRadius: 10, backgroundColor: "#7F1D1D", alignItems: "center", justifyContent: "center" }}>
          <Text style={{ color: "#FFFFFF", fontSize: 12, lineHeight: 17, fontWeight: "900", textAlign: "center" }}>✕ 清除佇列</Text>
        </Pressable>
      </View> : null}
      <View style={styles.header}>
        <Pressable onPress={handleTitleTap} onLongPress={handleTitleTap} style={styles.titleTapArea} accessibilityLabel="門市標題">
          <Text style={styles.storeTitle} numberOfLines={1}>{config.storeName || "橘點門市"}</Text>
        </Pressable>
        <View style={styles.headerRow}>
          <View style={{ flex: 1, flexDirection: "row", flexWrap: "wrap", alignItems: "center", columnGap: 12, rowGap: 4 }}>
            <View style={styles.statusWrap}><View style={[styles.led, serverOnline ? styles.ledOn : styles.ledOff]} /><Text style={styles.statusText}>{serverOnline ? "接單服務正常" : "接單服務未連線"}</Text></View>
            {((bluetoothBridgeStatus.activeConnectionCount || 0) > 0 || ((bluetoothBridgeStatus.state !== "stopped") && ((bluetoothBridgeStatus.bluetoothEnabled && bluetoothBridgeStatus.sppListenerReady) || (bluetoothBridgeStatus.tcpEnabled && bluetoothBridgeStatus.tcpListenerReady)))) ? <View style={styles.statusWrap}>
              <View style={[styles.led, (bluetoothBridgeStatus.activeConnectionCount || 0) > 0 ? styles.ledOn : { backgroundColor: "#E0A341" }]} />
              <Text style={styles.statusText}>{(bluetoothBridgeStatus.activeConnectionCount || 0) > 0 ? "外送平台連線正常" : "外送平台待連線"}</Text>
            </View> : null}
          </View>
          <Text style={styles.countText}>今日線上訂單 <Text style={styles.countNumber}>{todayCount}</Text></Text>
        </View>
        <View style={styles.headerControls}>
          <View style={styles.acceptModePanel}><Text style={styles.acceptModeTitle}>接單方式</Text><View style={styles.acceptModeButtons}>
            <Pressable accessibilityRole="button" accessibilityState={{ selected: autoAcceptOrders }} onPress={() => void changeAutoAcceptMode(true)} style={[styles.acceptModeButton, autoAcceptOrders && styles.acceptModeButtonActive]}><Text style={[styles.acceptModeText, autoAcceptOrders && styles.acceptModeTextActive]}>自動接單</Text></Pressable>
            <Pressable accessibilityRole="button" accessibilityState={{ selected: !autoAcceptOrders }} onPress={() => void changeAutoAcceptMode(false)} style={[styles.acceptModeButton, !autoAcceptOrders && styles.acceptModeButtonManual]}><Text style={[styles.acceptModeText, !autoAcceptOrders && styles.acceptModeTextManual]}>手動接單{pendingCount ? `（${pendingCount}）` : ""}</Text></Pressable>
          </View></View>
          <Pressable accessibilityRole="button" style={styles.settingsButton} onPress={() => setShowGeneralSettings(true)}><Text style={styles.settingsButtonText}>一般設定</Text></Pressable>
        </View>
        <Pressable style={styles.qrButton} onPress={() => setShowSupportQr(true)}><Text style={styles.qrButtonText}>▦　查看顧客點餐 QR Code</Text></Pressable>
      </View>
      <ScrollView contentContainerStyle={styles.board}>
        <OperationsPanel operations={localOperations} dailySummary={dailySummary} dailyReportBusy={dailyReportBusy} showReconciliation={engineerModuleSelection.reconciliation} onPrintDailyReport={() => void printDailyReport()} onShowDeliveryReport={() => { setDeliveryReportReturnToEngineer(false); setShowDeliveryReport(true); }} busy={operationsSaving} savedHint={operationsSavedHint} onBusinessHoursFocus={() => { businessHoursFocusCount.current += 1; }} onBusinessHoursChange={(field, value) => {
          const businessHours = { ...localOperations.businessHours, [field]: value };
          setLocalOperations((current) => ({ ...current, businessHours }));
        }} onBusinessHoursBlur={(field, value) => {
          const businessHours = { ...localOperations.businessHours, [field]: value };
          const valid = /^(?:[01]\d|2[0-3]):[0-5]\d$/.test(businessHours.open) && /^(?:[01]\d|2[0-3]):[0-5]\d$/.test(businessHours.close);
          if (!valid) {
            businessHoursFocusCount.current = Math.max(0, businessHoursFocusCount.current - 1);
            Alert.alert("時間格式無效", "請使用 24 小時制 HH:MM（例如 09:00 或 21:00）。未完成的輸入不會儲存。");
            void refresh();
            return;
          }
          void saveLocalOperations({ businessHours }).finally(() => {
            businessHoursFocusCount.current = Math.max(0, businessHoursFocusCount.current - 1);
          });
        }} onBusinessHoursCancel={() => { businessHoursFocusCount.current = Math.max(0, businessHoursFocusCount.current - 1); }} onToggleTemporaryClosed={() => void saveLocalOperations({ temporaryClosed: !localOperations.temporaryClosed, weeklyOpenDays: localOperations.weeklyOpenDays })} onToggleDay={(day) => {
          const days = new Set(localOperations.weeklyOpenDays);
          if (days.has(day)) days.delete(day); else days.add(day);
          void saveLocalOperations({ temporaryClosed: localOperations.temporaryClosed, weeklyOpenDays: WEEKDAYS.map((item) => item.id).filter((id) => days.has(id)) });
        }} />
        <Pressable accessibilityRole="button" onPress={() => setShowMenuManager(true)} style={{ marginTop: 12, marginBottom: 12, backgroundColor: "#EF6A24", borderRadius: 12, paddingVertical: 14, alignItems: "center" }}><Text style={{ color: "#FFFFFF", fontSize: 15, fontWeight: "900" }}>菜單設定（貨品板）</Text></Pressable>
        <FixedLinksCard status={tunnelReportStatus} message={tunnelReportMessage} reconnecting={tunnelReconnectBusy} onReconnect={() => void reconnectTunnel()} />
        <View style={styles.sectionHeading}><Text style={styles.sectionTitle}>{operationMode === "dual" ? "已轉發至主機・今日訂單明細" : "今日訂單明細"}</Text>{pendingCount ? <View style={styles.badge}><Text style={styles.badgeText}>待確認 {pendingCount}</Text></View> : null}</View>
        {history.length === 0 ? <View style={styles.emptyCard}><Text style={styles.emptyIcon}>✓</Text><Text style={styles.emptyTitle}>尚無訂單紀錄</Text><Text style={styles.emptyText}>{operationMode === "dual" ? "雙機模式訂單會自動轉入主機共享資料夾。" : "單機模式訂單會保存在本機，並在此顯示品項與狀態。"}</Text></View> : history.map((order) => <HistoryOrder key={order.id} order={order} singleMode={moduleModes.single} onNotify={() => void changeOrderStatus(order.id, "ready")} onDelete={() => deleteOrder(order)} onReprint={() => reprintOrder(order)} onAccept={() => void acceptPendingOrder(order.id)} onReject={() => rejectPendingOrder(order.id)} />)}
        <Text style={styles.footer}>橘點遠端接單助手・本機資料模式</Text>
        <Text style={[styles.footer, { marginTop: 2 }]}>版本 v8.9.9-syncfix</Text>
      </ScrollView>
      <Modal visible={showEngineerAuth} transparent animationType="fade" onRequestClose={() => setShowEngineerAuth(false)}>
        <View style={styles.modalShade}><View style={styles.modalCard}><Text style={styles.modalTitle}>工程師驗證</Text><Text style={styles.modalText}>請輸入工程師密碼以繼續。</Text><TextInput value={engineerPassword} onChangeText={setEngineerPassword} secureTextEntry keyboardType="number-pad" style={styles.input} placeholder="工程師密碼" /><View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => setShowEngineerAuth(false)}><Text style={styles.secondaryText}>取消</Text></Pressable><Pressable style={styles.primaryCompact} onPress={authorizeEngineer}><Text style={styles.primaryButtonText}>驗證</Text></Pressable></View></View></View>
      </Modal>
      <EngineerModal {...engineerModalProps} />
      <DeliveryReportModal {...deliveryReportModalProps} />
      <GeneralSettingsModal {...generalSettingsModalProps} />
      <Modal visible={showMenuManager} animationType="slide" onRequestClose={() => setShowMenuManager(false)}>
        <View style={styles.safe}>
          <View style={{ minHeight: 52, paddingHorizontal: 14, flexDirection: "row", alignItems: "center", justifyContent: "space-between", borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: "#D6D9DE", backgroundColor: "#FFFFFF" }}>
            <Text style={{ color: "#1F2933", fontSize: 17, fontWeight: "900" }}>菜單設定（貨品板）</Text>
            <Pressable accessibilityRole="button" onPress={() => setShowMenuManager(false)} style={{ paddingHorizontal: 12, paddingVertical: 8 }}><Text style={{ color: "#B54708", fontWeight: "800" }}>關閉</Text></Pressable>
          </View>
          <NativeWebView ref={menuManagerWebView} source={{ uri: "http://127.0.0.1:8080/menu-manager" }} originWhitelist={["http://127.0.0.1:8080"]} javaScriptEnabled domStorageEnabled allowFileAccess onMessage={(event: { nativeEvent: { data: string } }) => void handleMenuManagerMessage(event)} startInLoadingState renderLoading={() => <View style={{ flex: 1, alignItems: "center", justifyContent: "center" }}><Text style={styles.helpText}>正在載入本機菜單管理…</Text></View>} />
        </View>
      </Modal>
      <Modal visible={showSupportQr} transparent animationType="fade" onRequestClose={() => setShowSupportQr(false)}>
        <View style={styles.modalShade}><View style={styles.qrCard}><Text style={styles.modalTitle}>顧客點餐 QR Code 專區</Text><Text style={styles.modalText}>以下 QR Code 統一使用分店永久固定網址；遠端預約需驗證，內用桌邊與現場外帶免填電話及驗證碼。</Text><ScrollView style={styles.qrScroll} contentContainerStyle={styles.customerQrList}>
          {customerQrUrls.map((item) => <View key={item.id} style={styles.customerQrItem}><Text style={styles.customerQrTitle}>{item.title}</Text><Text style={styles.helpText}>{item.description}</Text>{QRCodeView ? <View style={styles.qrFrame}><QRCodeView value={item.url} size={136} color="#17211d" backgroundColor="#ffffff" /></View> : <Text style={styles.emptyText}>QR Code 元件載入中…</Text>}<Text selectable style={styles.qrUrl}>{item.url}</Text></View>)}
        </ScrollView><View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => setShowSupportQr(false)}><Text style={styles.secondaryText}>關閉</Text></Pressable></View></View></View>
      </Modal>
    </View>
  );
}

const WEEKDAYS = [
  { id: "mon", label: "一" }, { id: "tue", label: "二" }, { id: "wed", label: "三" },
  { id: "thu", label: "四" }, { id: "fri", label: "五" }, { id: "sat", label: "六" }, { id: "sun", label: "日" },
];

function OperationsPanel(props: {
  operations: LocalOperations;
  dailySummary: DailyOperationsSummary;
  dailyReportBusy: boolean;
  showReconciliation: boolean;
  onPrintDailyReport: () => void;
  onShowDeliveryReport: () => void;
  busy: boolean;
  savedHint: string;
  onBusinessHoursFocus: () => void;
  onBusinessHoursChange: (field: "open" | "close", value: string) => void;
  onBusinessHoursBlur: (field: "open" | "close", value: string) => void;
  onBusinessHoursCancel: () => void;
  onToggleTemporaryClosed: () => void;
  onToggleDay: (day: string) => void;
}) {
  const [timePickerField, setTimePickerField] = useState<"open" | "close" | null>(null);
  const [selectedTime, setSelectedTime] = useState("09:00");
  const hourScrollRef = useRef<ScrollViewInstance>(null);
  const minuteScrollRef = useRef<ScrollViewInstance>(null);
  const hours = Array.from({ length: 24 }, (_, index) => String(index).padStart(2, "0"));
  const minutes = Array.from({ length: 60 }, (_, index) => String(index).padStart(2, "0"));

  useEffect(() => {
    if (!timePickerField) return;
    const [hour, minute] = selectedTime.split(":").map(Number);
    const timer = setTimeout(() => {
      hourScrollRef.current?.scrollTo({ y: hour * 44, animated: false });
      minuteScrollRef.current?.scrollTo({ y: minute * 44, animated: false });
    }, 80);
    return () => clearTimeout(timer);
  }, [timePickerField, selectedTime]);

  const openTimePicker = (field: "open" | "close") => {
    const fallback = field === "open" ? "09:00" : "21:00";
    const value = operations.businessHours?.[field] || fallback;
    setSelectedTime(/^([01]\d|2[0-3]):[0-5]\d$/.test(value) ? value : fallback);
    props.onBusinessHoursFocus();
    setTimePickerField(field);
  };

  const closeTimePicker = (save: boolean) => {
    const field = timePickerField;
    if (!field) return;
    setTimePickerField(null);
    if (save) {
      props.onBusinessHoursChange(field, selectedTime);
      props.onBusinessHoursBlur(field, selectedTime);
    } else {
      props.onBusinessHoursCancel();
    }
  };

  const { operations } = props;
  return <>
  <View style={styles.operationsCard}>
    <View style={styles.operationTitleRow}><Text style={styles.operationTitle}>本機門市營運</Text><Text style={styles.operationLocalTag}>僅此平板</Text></View>
    <Text style={styles.operationLabel}>營業時段（台北時間）</Text>
    <View style={extraStyles.businessHoursRow}>
      <View style={extraStyles.businessTimeField}><Text style={styles.helpText}>開始</Text><Pressable accessibilityRole="button" accessibilityLabel={`選擇開始營業時間，${operations.businessHours?.open || "09:00"}`} onPress={() => openTimePicker("open")} style={extraStyles.timePickerButton}><Text style={extraStyles.timePickerValue}>{operations.businessHours?.open || "09:00"}</Text><Text style={extraStyles.timePickerIcon}>◷</Text></Pressable></View>
      <Text style={extraStyles.businessHoursDash}>–</Text>
      <View style={extraStyles.businessTimeField}><Text style={styles.helpText}>結束</Text><Pressable accessibilityRole="button" accessibilityLabel={`選擇結束營業時間，${operations.businessHours?.close || "21:00"}`} onPress={() => openTimePicker("close")} style={extraStyles.timePickerButton}><Text style={extraStyles.timePickerValue}>{operations.businessHours?.close || "21:00"}</Text><Text style={extraStyles.timePickerIcon}>◷</Text></Pressable></View>
    </View>
    {props.savedHint ? <Text style={extraStyles.savedHint}>{props.savedHint}</Text> : null}
    <Text style={styles.operationHint}>點擊時間選擇器設定；營業時段會套用至顧客接單與取餐時間限制。</Text>
    <View style={styles.operationSwitchRow}>
      <View style={styles.operationSwitchCopy}><Text style={styles.operationLabel}>手動臨時休息</Text><Text style={styles.operationHint}>{operations.temporaryClosed ? "目前休息，顧客端暫停接單" : "目前依營業日與總部掃碼設定接單"}</Text></View>
      <Pressable accessibilityRole="switch" accessibilityState={{ checked: operations.temporaryClosed, disabled: props.busy }} accessibilityLabel="手動臨時休息總開關" disabled={props.busy} onPress={props.onToggleTemporaryClosed} style={[styles.operationToggle, operations.temporaryClosed ? styles.operationToggleOn : styles.operationToggleOff]}>
        <View style={[styles.operationToggleKnob, operations.temporaryClosed && styles.operationToggleKnobOn]} />
      </Pressable>
    </View>
    <Text style={styles.operationLabel}>每週營業日</Text>
    <View style={styles.weekdayRow}>{WEEKDAYS.map((day) => {
      const open = operations.weeklyOpenDays.includes(day.id);
      return <Pressable key={day.id} accessibilityRole="checkbox" accessibilityState={{ checked: open, disabled: props.busy }} disabled={props.busy} onPress={() => props.onToggleDay(day.id)} style={[styles.weekdayChip, open && styles.weekdayChipOpen]}>
        <Text style={[styles.weekdayText, open && styles.weekdayTextOpen]}>週{day.label}{open ? "・營業" : "・公休"}</Text>
      </Pressable>;
    })}</View>
    <View style={styles.salesSummary}><View><Text style={styles.operationHint}>今日銷售金額</Text><Text style={styles.salesAmount}>{money(operations.todaySalesAmount)}</Text></View><Text style={styles.operationHint}>{props.busy ? "儲存中…" : "依台北時間統計，排除取消／拒絕訂單"}</Text></View>
    <View style={extraStyles.dailyOpsCard}>
      <Text style={styles.operationTitle}>今日即時營運參考</Text>
      <View style={extraStyles.dailyOpsMetrics}>
        <View style={extraStyles.dailyOpsMetric}><Text style={styles.operationHint}>今日累計預估營收</Text><Text style={extraStyles.dailyOpsAmount}>{money(props.dailySummary.amount)}</Text></View>
        <View style={extraStyles.dailyOpsMetric}><Text style={styles.operationHint}>有效訂單數</Text><Text style={extraStyles.dailyOpsCount}>{props.dailySummary.orderCount} 單</Text></View>
      </View>
      <Text style={extraStyles.dailyOpsBreakdown}>Uber Eats：{props.dailySummary.sources.uber.orderCount} 單 {money(props.dailySummary.sources.uber.amount)}　／　foodpanda：{props.dailySummary.sources.foodpanda.orderCount} 單 {money(props.dailySummary.sources.foodpanda.amount)}　／　線上掃碼：{props.dailySummary.sources.qr.orderCount} 單 {money(props.dailySummary.sources.qr.amount)}</Text>
      <View style={extraStyles.dailyOpsActions}>
        <Pressable accessibilityRole="button" disabled={props.dailyReportBusy} onPress={props.onPrintDailyReport} style={[extraStyles.dailyPrintButton, props.dailyReportBusy && styles.disabledButton]}><Text style={styles.primaryButtonText}>{props.dailyReportBusy ? "日報列印中…" : "列印日報表"}</Text></Pressable>
        {props.showReconciliation ? <Pressable accessibilityRole="button" onPress={props.onShowDeliveryReport} style={extraStyles.dailyReconcileButton}><Text style={extraStyles.dailyReconcileText}>查帳明細</Text></Pressable> : null}
      </View>
      <Text style={extraStyles.dailyOpsDisclaimer}>※ 本數據僅供門市即時營運參考，實際應收撥款金額（扣除抽成、優惠與調整項）請以外送平台官方結算帳單為準。</Text>
    </View>
  </View>
  <Modal visible={timePickerField !== null} transparent animationType="fade" onRequestClose={() => closeTimePicker(false)}>
    <View style={styles.modalShade}><View style={extraStyles.timePickerModal}>
      <Text style={styles.modalTitle}>{timePickerField === "open" ? "選擇開始時間" : "選擇結束時間"}</Text>
      <Text style={styles.modalText}>選擇小時與分鐘，確認後立即保存為 24 小時制。</Text>
      <View style={extraStyles.timePickerColumns}>
        <View style={extraStyles.timePickerColumn}><Text style={extraStyles.timePickerColumnTitle}>小時</Text><ScrollView ref={hourScrollRef} style={extraStyles.timePickerWheel} showsVerticalScrollIndicator>{hours.map((hour) => <Pressable key={hour} accessibilityRole="button" accessibilityState={{ selected: selectedTime.slice(0, 2) === hour }} onPress={() => setSelectedTime(`${hour}:${selectedTime.slice(3, 5)}`)} style={[extraStyles.timePickerOption, selectedTime.slice(0, 2) === hour && extraStyles.timePickerOptionActive]}><Text style={[extraStyles.timePickerOptionText, selectedTime.slice(0, 2) === hour && extraStyles.timePickerOptionTextActive]}>{hour}</Text></Pressable>)}</ScrollView></View>
        <Text style={extraStyles.timePickerColon}>:</Text>
        <View style={extraStyles.timePickerColumn}><Text style={extraStyles.timePickerColumnTitle}>分鐘</Text><ScrollView ref={minuteScrollRef} style={extraStyles.timePickerWheel} showsVerticalScrollIndicator>{minutes.map((minute) => <Pressable key={minute} accessibilityRole="button" accessibilityState={{ selected: selectedTime.slice(3, 5) === minute }} onPress={() => setSelectedTime(`${selectedTime.slice(0, 2)}:${minute}`)} style={[extraStyles.timePickerOption, selectedTime.slice(3, 5) === minute && extraStyles.timePickerOptionActive]}><Text style={[extraStyles.timePickerOptionText, selectedTime.slice(3, 5) === minute && extraStyles.timePickerOptionTextActive]}>{minute}</Text></Pressable>)}</ScrollView></View>
      </View>
      <Text style={extraStyles.timePickerPreview}>{selectedTime}</Text>
      <View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => closeTimePicker(false)}><Text style={styles.secondaryText}>取消</Text></Pressable><Pressable style={styles.primaryCompact} onPress={() => closeTimePicker(true)}><Text style={styles.primaryButtonText}>確認並保存</Text></Pressable></View>
    </View></View>
  </Modal>
  </>;
}

function FixedLinksCard(props: {
  status: string; message: string; reconnecting: boolean; onReconnect: () => void;
}) {
  const statusColor = props.status === "success" ? styles.fixedStatusSuccess : props.status === "error" ? styles.fixedStatusError : styles.fixedStatusWaiting;
  const label = props.status === "success" ? "🟢 線上點餐連線正常" : props.status === "error" ? "🔴 線上點餐未連線（請點下方重新連線）" : "🟡 線上點餐連線中…";
  return <View style={styles.fixedLinksCard}>
    <Text style={styles.fixedLinksTitle}>線上點餐通道</Text>
    <Text style={[styles.fixedStatus, statusColor]}>{label}</Text>
    <Pressable accessibilityRole="button" disabled={props.reconnecting} onPress={props.onReconnect} style={[styles.tunnelReconnectButton, props.reconnecting && styles.disabledButton]}><Text style={styles.tunnelReconnectText}>{props.reconnecting ? "正在重新連線…" : "重新連線"}</Text></Pressable>
  </View>;
}

function HistoryOrder(props: {
  order: RemoteOrder; singleMode: boolean;
  onNotify: () => void; onDelete: () => void; onReprint: () => void; onAccept: () => void; onReject: () => void;
}) {
  const { order } = props;
  const ready = order.status === "ready";
  const pending = order.status === "pending";
  const cancelled = order.status === "cancelled" || order.status === "canceled" || order.status === "rejected";
  const modeLabel = order.serviceMode === "instore_dinein" ? `內用・${order.tableNumber || "未標桌"}` : order.serviceMode === "instore_takeout" ? "現場外帶" : "遠端預約外帶";
  const displayOrderNumber = order.serviceMode === "delivery" && order.platformOrderId?.trim()
    ? order.platformOrderId.trim()
    : orderNumber(order.id);
  const createdAt = order.createdAt ? new Date(order.createdAt).toLocaleTimeString("zh-TW", { hour: "2-digit", minute: "2-digit" }) : "";
  return <View style={styles.historyCard}>
    <View style={styles.historyMain}>
      <View style={extraStyles.historyTop}><Text style={styles.historyOrderId}>#{displayOrderNumber}　{createdAt}</Text><Text style={styles.historyStatus}>{order.sourceLabel || modeLabel}</Text></View>
      <Text style={extraStyles.historyMeta}>{modeLabel}{order.phone ? `　電話 ${order.phone}` : ""}{order.pickupTime ? `　取餐 ${order.pickupTime}` : ""}</Text>
      {order.note ? <Text style={extraStyles.historyMeta}>{order.note}</Text> : null}
      <View style={extraStyles.orderItemList}>{(order.items || []).map((item, index) => {
        const subtotal = Math.max(0, Number(item.unitPrice) || 0) * Math.max(0, Number(item.quantity) || 0);
        return <View key={`${item.id || item.productId || item.name}-${index}`} style={extraStyles.orderItemRow}>
          <View style={extraStyles.orderItemCopy}><Text style={extraStyles.orderItemName}>{item.name} × {item.quantity}</Text>{item.customizations?.length ? item.customizations.map((choice, choiceIndex) => <Text key={`${choice.optionId || choice.name}-${choiceIndex}`} style={extraStyles.orderCustomization}>　{choice.group ? `${choice.group}：` : ""}{choice.name}{choice.price ? `（+${money(choice.price)}）` : ""}</Text>) : (item.options || []).map((option, optionIndex) => <Text key={`${option}-${optionIndex}`} style={extraStyles.orderCustomization}>　{option}</Text>)}</View>
          <Text style={extraStyles.orderItemPrice}>{money(subtotal)}</Text>
        </View>;
      })}</View>
      <View style={extraStyles.historyTotalRow}><Text style={extraStyles.historyTotalLabel}>合計</Text><Text style={extraStyles.historyTotalValue}>{money(order.total)}</Text></View>
      <Text style={[styles.historyStatus, cancelled ? extraStyles.cancelledStatus : ready ? styles.readyStatus : pending ? extraStyles.pendingStatus : styles.preparingStatus]}>{cancelled ? "已作廢／取消" : ready ? "綠燈可取餐" : pending ? "待確認・尚未列印" : "製作中・已接單"}</Text>
      {pending ? <View style={extraStyles.pendingActions}>
        <Pressable accessibilityRole="button" style={extraStyles.acceptPendingButton} onPress={props.onAccept}><Text style={extraStyles.acceptPendingText}>確認接單並出單</Text></Pressable>
        <Pressable accessibilityRole="button" style={extraStyles.rejectPendingButton} onPress={props.onReject}><Text style={extraStyles.rejectPendingText}>拒絕／取消</Text></Pressable>
      </View> : null}
      {props.singleMode && !pending ? <View style={extraStyles.orderActionRow}>
        {!cancelled ? <Pressable style={extraStyles.orderActionPrimary} onPress={props.onNotify}><Text style={extraStyles.orderActionPrimaryText}>通知客人</Text></Pressable> : null}
        {!cancelled ? <Pressable style={extraStyles.orderActionSecondary} onPress={props.onReprint}><Text style={extraStyles.orderActionText}>補單</Text></Pressable> : null}
        {!cancelled ? <Pressable style={extraStyles.orderActionDanger} onPress={props.onDelete}><Text style={extraStyles.orderActionDangerText}>刪除</Text></Pressable> : null}
      </View> : null}
    </View>
  </View>;
}

function DeliveryReportModal(props: {
  visible: boolean; onClose: () => void; platform: "all" | "uber" | "foodpanda"; setPlatform: (value: "all" | "uber" | "foodpanda") => void;
  fromDate: string; setFromDate: (value: string) => void; toDate: string; setToDate: (value: string) => void;
  search: string; setSearch: (value: string) => void; report: DeliveryReport | null; busy: boolean;
  onRun: () => void; onExport: () => void; onPrint: () => void;
}) {
  const report = props.report;
  return <Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <View style={styles.safe}>
      <ScrollView contentContainerStyle={styles.engineerPage} keyboardShouldPersistTaps="handled">
        <Text style={styles.eyebrow}>DELIVERY RECONCILIATION</Text><Text style={styles.setupTitle}>外送平台查帳報表</Text>
        <Text style={styles.helpText}>只讀取首次成功擷取時保存的原始訂單快照；不重算訂單商品、不重開發票，也不把補印或補查重複計入。</Text>
        <Text style={styles.label}>平台</Text>
        <View style={extraStyles.modeChoiceRow}>{([{ id: "all", label: "全部" }, { id: "uber", label: "Uber Eats" }, { id: "foodpanda", label: "foodpanda" }] as const).map((item) => <Pressable key={item.id} onPress={() => props.setPlatform(item.id)} style={[extraStyles.modeChoice, props.platform === item.id && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, props.platform === item.id && extraStyles.modeChoiceTextActive]}>{item.label}</Text></Pressable>)}</View>
        <View style={extraStyles.printerAddressRow}>
          <View style={{ flex: 1 }}><Text style={styles.helpText}>起日（YYYY-MM-DD）</Text><TextInput style={styles.input} value={props.fromDate} onChangeText={props.setFromDate} autoCapitalize="none" placeholder="2026-12-01" /></View>
          <View style={{ flex: 1 }}><Text style={styles.helpText}>迄日（YYYY-MM-DD）</Text><TextInput style={styles.input} value={props.toDate} onChangeText={props.setToDate} autoCapitalize="none" placeholder="2026-12-13" /></View>
        </View>
        <Text style={styles.label}>平台單號／助手單號搜尋</Text><TextInput style={styles.input} value={props.search} onChangeText={props.setSearch} autoCapitalize="none" placeholder="輸入部分或完整單號" />
        <Pressable style={[styles.primaryButton, props.busy && styles.disabledButton]} disabled={props.busy} onPress={props.onRun}><Text style={styles.primaryButtonText}>{props.busy ? "處理中…" : "查詢報表"}</Text></Pressable>
        {report?.ok && report.totals ? <>
          <View style={extraStyles.reportSummary}>
            <Text style={styles.operationLabel}>{report.fromDate} 至 {report.toDate} · {report.platform}</Text>
            <Text style={extraStyles.reportMetric}>原價／作廢扣除：{money(report.totals.grossAmount)}</Text>
            <Text style={extraStyles.reportMetric}>抽成總額：{money(report.totals.commissionAmount)}</Text>
            <Text style={extraStyles.reportNet}>應結淨額：{money(report.totals.netAmount)}</Text>
            <Text style={styles.helpText}>共 {report.totals.orderCount} 筆，作廢 {report.totals.voidedCount} 筆；採目前費率 Uber {report.rates?.uber ?? 32}%／foodpanda {report.rates?.foodpanda ?? 32}%。</Text>
          </View>
          <Text style={styles.label}>逐日明細</Text>
          {(report.daily || []).map((day) => <View key={day.date} style={extraStyles.reportRow}><Text style={extraStyles.reportRowTitle}>{day.date}　{day.orderCount} 筆（作廢 {day.voidedCount}）</Text><Text style={styles.helpText}>原價 {money(day.grossAmount)}　抽成 {money(day.commissionAmount)}　淨額 {money(day.netAmount)}</Text></View>)}
          <Text style={styles.label}>逐筆訂單（含原始明細）</Text>
          {(report.orders || []).map((order) => <View key={order.snapshotId} style={extraStyles.reportRow}>
            <Text style={extraStyles.reportRowTitle}>{order.platform === "uber" ? "Uber Eats" : "foodpanda"} · {order.platformOrderId || order.orderId}</Text>
            <Text style={styles.helpText}>{order.date}　{order.voided ? "作廢／扣除" : order.status}　原價 {money(order.originalAmount)}　抽成 {money(order.commissionAmount)}　淨額 {money(order.netAmount)}</Text>
            {order.items.map((item, index) => <Text key={`${order.snapshotId}-${index}`} style={extraStyles.reportItem}>{item.quantity} × {item.name}{item.customizations?.length ? `（${item.customizations.map((entry) => entry.name).join("、")}）` : ""}</Text>)}
          </View>)}
          <Pressable style={[styles.secondaryWide, props.busy && styles.disabledButton]} disabled={props.busy} onPress={props.onExport}><Text style={styles.secondaryText}>匯出 CSV 至 Download/OrangePOS/Reports</Text></Pressable>
          <Pressable style={[styles.secondaryWide, props.busy && styles.disabledButton]} disabled={props.busy} onPress={props.onPrint}><Text style={styles.secondaryText}>列印對帳單</Text></Pressable>
        </> : <View style={styles.emptyCard}><Text style={styles.emptyTitle}>尚未查詢</Text><Text style={styles.emptyText}>選擇日期與平台後查詢，資料只會來自已保存的外送訂單快照。</Text></View>}
        <View style={styles.engineerActions}><Pressable style={styles.secondaryButton} onPress={props.onClose}><Text style={styles.secondaryText}>返回設定</Text></Pressable></View>
      </ScrollView>
    </View>
  </Modal>;
}

function CloneProfileResult({ profile }: { profile: Record<string, unknown> }) {
  const udp = (profile.udp && typeof profile.udp === "object" ? profile.udp : {}) as Record<string, unknown>;
  const tcp = (profile.tcp && typeof profile.tcp === "object" ? profile.tcp : {}) as Record<string, unknown>;
  const bluetooth = (profile.bluetooth && typeof profile.bluetooth === "object" ? profile.bluetooth : {}) as Record<string, unknown>;
  const rows = (value: unknown) => Array.isArray(value) ? value as Record<string, unknown>[] : [];
  const renderRows = (title: string, list: Record<string, unknown>[]) => <View style={{ marginTop: 6 }}><Text style={styles.operationLabel}>{title}</Text>{list.map((row, index) => <Text selectable key={`${title}-${index}`} style={[styles.helpText, { fontFamily: "monospace", marginTop: 3 }]}>TX {String(row.txHex || row.commandHex || "")} → RX {String(row.responseHex || "（無回覆）")}{row.error ? `｜${String(row.error)}` : ""}</Text>)}</View>;
  return <View style={{ marginTop: 8, backgroundColor: "#FFFFFF", borderRadius: 10, padding: 10 }}>
    <Text style={styles.operationLabel}>CK710 克隆設定（保存時間：{profile.capturedAt ? new Date(Number(profile.capturedAt)).toLocaleString() : "未知"}）</Text>
    <Text style={styles.helpText}>Star UDP：{udp.found === true ? `找到 ${String(udp.host || "設備")}（${String(udp.byteCount || 0)} bytes）` : `未找到／不唯一（${String(udp.error || "尚未探測")}）`}</Text>
    {typeof profile.udpResponseHex === "string" && profile.udpResponseHex ? <Text selectable style={[styles.helpText, { fontFamily: "monospace", marginTop: 3 }]}>UDP RX Hex（302-byte response）：{String(profile.udpResponseHex)}</Text> : null}
    {renderRows(`TCP 9100（${String(tcp.host || "未探測")}）`, rows(tcp.probes))}
    {renderRows(`Bluetooth SPP（${String(bluetooth.deviceName || "Star Micronics")}；連線 ${bluetooth.connected === true ? "成功" : "未成功"}）`, rows(bluetooth.probes))}
    <Text style={[styles.helpText, { marginTop: 6 }]}>套用目標：本機 {String(profile.localIp || "IP 未取得")}／STR_T-002。Hex 僅代表原生讀到的位元組；未取得回覆不會用假資料覆寫。</Text>
  </View>;
}

function EngineerModal(props: {
  visible: boolean; onClose: () => void; storeName: string; setStoreName: (v: string) => void; token: string; setToken: (v: string) => void;
  publicUrl: string; setPublicUrl: (v: string) => void; redirectServerUrl: string; setRedirectServerUrl: (v: string) => void;
  panelModules: EngineerModuleSelection; onTogglePanelModule: (key: EngineerModuleKey) => void;
  onOpenBatterySettings: () => void;
  batteryReady: boolean; printerReady: boolean; onOpenPrinterSettings: () => void;
  bluetoothIdentity: string; setBluetoothIdentity: (identity: string) => void; onSelectBluetoothIdentity: (identity: BluetoothBridgeIdentity) => void; bluetoothBridgeStatus: BluetoothPrinterBridgeStatus; setBluetoothBridgeStatus: (status: BluetoothPrinterBridgeStatus) => void; bluetoothBridgeBusy: boolean;
  onStartBluetoothBridge: () => void; onStopBluetoothBridge: () => void; onRequestBluetoothDiscoverability: () => void; onCloneCk710Protocol: () => void;
  deliveryBigOrderThreshold: string; setDeliveryBigOrderThreshold: (value: string) => void;
  uberCommissionRate: string; setUberCommissionRate: (value: string) => void; foodpandaCommissionRate: string; setFoodpandaCommissionRate: (value: string) => void;
  onShowDeliveryReport: () => void; onSaveDeliveryRates: () => void;
  onSaveModuleSettings: (key: "printer" | "invoice" | "reconciliation" | "stealth") => void;
  onSaveDualSettings: () => void; onToggleDeliveryVoice: (enabled: boolean) => void; onToggleMissedPrintVoice: (enabled: boolean) => void;
  orders: RemoteOrder[]; onReprintUberCapture: (orderId: string) => Promise<boolean>;
  printerSettings: PrinterSettings; setPrinterSettings: (updater: (current: PrinterSettings) => PrinterSettings) => void;
  printerDevices: PrinterDevice[]; printerStatus: string; printerBusy: boolean;
  ticketStartNumber: string; setTicketStartNumber: (value: string) => void; orderSoundEnabled: boolean; setOrderSoundEnabled: (value: boolean) => void;
  orderSound: NonNullable<EngineerConfig["orderSound"]>; setOrderSound: (value: NonNullable<EngineerConfig["orderSound"]>) => void; onTestSound: () => Promise<void>;
  onLoadPrinterDevices: (connection?: PrinterSettings["connection"]) => void; onSelectPrinterDevice: (device: PrinterDevice, target?: "receipt" | "label") => void; onTestPrinter: () => void; onTestLabel: () => void;
  storeId: string; setStoreId: (v: string) => void; folderUri: string; backupFolderUri: string; folderTest: string; backupStatus: string; busy: boolean;
  onChooseFolder: () => void; onTestFolder: () => void; onChooseBackupFolder: () => void; onExportBackup: () => void; onRestoreBackup: () => void; onSave: () => void;
  hqQrUrl: string; qrCodeComponent: ComponentType<QrCodeProps> | null; showHqQr: boolean; onToggleHqQr: () => void;
  settings: EngineerConfig; onSettingsChange: (patch: Partial<EngineerConfig>) => void; licenseStatus: LicenseStatus;
  licenseFeedback: string; onActivatePermanentLicense: () => Promise<void>; licenseBusy: boolean;
}) {
  const QRCode = props.qrCodeComponent;
  const [invoiceQuota, setInvoiceQuota] = useState({ remaining: -1, lowStock: false, periodChangeReminder: false, amegoUrl: "https://www.amego.tw/", ecpayUrl: "https://vendor.ecpay.com.tw/" });
  const [lanStatus, setLanStatus] = useState<{ enabled?: boolean; hostIp?: string; status?: string; lastSyncAt?: string; scanning?: boolean }>({ status: "not_configured" });
  const [lanScanBusy, setLanScanBusy] = useState(false);
  const panelScroll = useRef<any>(null);
  const [showCaptureDiagnostics, setShowCaptureDiagnostics] = useState(false);
  const [captureLogsClearedAt, setCaptureLogsClearedAt] = useState(0);
  const [hideHeartbeatPackets, setHideHeartbeatPackets] = useState(false);
  const [clipboardWebViewReady, setClipboardWebViewReady] = useState(false);
  const [copyFallbackText, setCopyFallbackText] = useState("");
  const clipboardWebView = useRef<any>(null);
  const [diagnosticBaseline, setDiagnosticBaseline] = useState({ sent: 0, success: 0 });
  const [virtualPrintEvents, setVirtualPrintEvents] = useState<VirtualPrintEvent[]>([]);
  const [virtualPrintOutcomes, setVirtualPrintOutcomes] = useState<Record<string, VirtualPrintOutcome>>({});
  const [reprintingCaptureId, setReprintingCaptureId] = useState("");
  const diagnosticsVisibilityTouched = useRef(false);
  useEffect(() => {
    if (!props.visible) return;
    let active = true;
    diagnosticsVisibilityTouched.current = false;
    void AsyncStorage.getItem(ENGINEER_DIAGNOSTICS_VISIBLE_KEY).then((visible) => {
      if (active && !diagnosticsVisibilityTouched.current && visible !== null) setShowCaptureDiagnostics(visible === "true");
    }).catch(() => undefined);
    return () => { active = false; };
  }, [props.visible]);
  useEffect(() => {
    if (!props.visible) return;
    let active = true;
    void loadNativeBridge().then((native) => native.getInvoiceQuotaWarnings()).then((value) => { if (active) setInvoiceQuota(value); }).catch(() => undefined);
    return () => { active = false; };
  }, [props.visible, props.settings.invoiceRemaining]);
  useEffect(() => {
    if (!props.visible) return;
    let active = true;
    const refreshBridge = async () => {
      try {
        const status = await (await loadNativeBridge()).getBluetoothPrinterBridgeStatus();
        if (active) {
          props.setBluetoothBridgeStatus(status);
          if (status.deviceName) props.setBluetoothIdentity(supportedBluetoothIdentity(status.deviceName));
        }
      } catch { /* Native status remains the last confirmed state. */ }
      try {
        const [clearedAt, baseline, events, outcomes, hideHeartbeat] = await Promise.all([
          AsyncStorage.getItem(ENGINEER_DIAGNOSTICS_CLEAR_AT_KEY),
          AsyncStorage.getItem(ENGINEER_DIAGNOSTICS_BASELINE_KEY),
          AsyncStorage.getItem(VIRTUAL_PRINT_EVENTS_KEY),
          AsyncStorage.getItem(VIRTUAL_PRINT_OUTCOMES_KEY),
          AsyncStorage.getItem(ENGINEER_DIAGNOSTICS_HIDE_HEARTBEAT_KEY),
        ]);
        if (!active) return;
        if (clearedAt) setCaptureLogsClearedAt(Number(clearedAt) || 0);
        if (baseline) setDiagnosticBaseline(JSON.parse(baseline) as { sent: number; success: number });
        if (events) setVirtualPrintEvents(JSON.parse(events) as VirtualPrintEvent[]);
        if (outcomes) setVirtualPrintOutcomes(JSON.parse(outcomes) as Record<string, VirtualPrintOutcome>);
        if (hideHeartbeat !== null) setHideHeartbeatPackets(hideHeartbeat === "true");
      } catch { /* Keep the most recent in-memory engineer diagnostics. */ }
    };
    void refreshBridge();
    const timer = setInterval(() => void refreshBridge(), 1500);
    return () => { active = false; clearInterval(timer); };
  }, [props.visible]);
  useEffect(() => {
    if (!props.visible || !props.settings.lanPosEnabled) return;
    let active = true;
    const refreshLanStatus = async () => {
      try {
        const native = await loadNativeBridge();
        const status = await native.getLanPosStatus();
        if (!active) return;
        setLanStatus(status);
        if (status.hostIp && status.hostIp !== props.settings.lanPosHostIp) props.onSettingsChange({ lanPosHostIp: status.hostIp });
      } catch { if (active) setLanStatus({ status: "status_unavailable" }); }
    };
    void refreshLanStatus();
    const timer = setInterval(() => void refreshLanStatus(), 1500);
    return () => { active = false; clearInterval(timer); };
  }, [props.visible, props.settings.lanPosEnabled, props.settings.lanPosHostIp]);
  const scanLanPosHost = async () => {
    setLanScanBusy(true);
    try {
      const native = await loadNativeBridge();
      const status = await native.scanLanPosHost();
      setLanStatus(status);
      if (status.hostIp) props.onSettingsChange({ lanPosHostIp: status.hostIp });
    } catch (error) { setLanStatus({ status: errorText(error) }); }
    finally { setLanScanBusy(false); }
  };
  const lanStatusText = lanStatus.scanning || lanStatus.status === "searching" ? "正在搜尋本機 Wi‑Fi 網段內的 POS 主機…" : lanStatus.status === "connected" ? `已連線：${lanStatus.hostIp || props.settings.lanPosHostIp || "POS 主機"}（菜單同步中）` : lanStatus.status === "connection_failed" ? `連線失敗，將背景重掃；目前記憶 IP：${lanStatus.hostIp || props.settings.lanPosHostIp || "尚無"}` : lanStatus.status === "not_found" ? "目前網段未找到 POS 主機；可再次掃描或輸入備用 IP。" : lanStatus.status === "wifi_unavailable" ? "尚未連上門市 Wi‑Fi，連線後再掃描。" : lanStatus.status === "saved" ? `已記住 POS 主機 IP：${lanStatus.hostIp || props.settings.lanPosHostIp || ""}` : `主機狀態：${lanStatus.status || "待搜尋"}`;
  const bluetoothStateText = props.bluetoothBridgeStatus.state === "listening" ? "接收服務運作中" : props.bluetoothBridgeStatus.state === "starting" ? "正在啟動" : props.bluetoothBridgeStatus.state === "reconnecting" ? "連線中斷，正在重新監聽" : props.bluetoothBridgeStatus.state === "error" ? `錯誤：${props.bluetoothBridgeStatus.error || "未知錯誤"}` : "已停止";
  const bluetoothDiagnostics = props.bluetoothBridgeStatus as BluetoothPrinterBridgeStatus & {
    secureSppListenerReady?: boolean; insecureSppListenerReady?: boolean;
    bluetoothClassSpoofAttempted?: boolean; bluetoothClassSpoofed?: boolean; bluetoothClassError?: string; bluetoothAdapterEnabled?: boolean;
  };
  const bluetoothClassStatusText = props.settings.virtualPrinterBluetoothEnabled === false
    ? "藍牙裝置類別：藍牙 SPP 未啟用，尚未檢查"
    : bluetoothDiagnostics.bluetoothAdapterEnabled === false
      ? "藍牙裝置類別：藍牙尚未開啟，CoD 偽裝尚未測試"
    : bluetoothDiagnostics.bluetoothClassSpoofed === true
      ? "藍牙裝置類別：🖨️ 已偽裝為打印機（0x040680）"
      : bluetoothDiagnostics.bluetoothClassSpoofAttempted === true
        ? "藍牙裝置類別：⚠️ 系統鎖定手機圖示（若 Uber Eats 過濾藍牙，請直接改連 Wi-Fi 網路印表機）"
        : "藍牙裝置類別：尚未確認（CoD 0x040680 設定／讀回進行中）";
  const sppChannelStatusText = props.settings.virtualPrinterBluetoothEnabled === false
    ? "Secure 與 Insecure SPP：藍牙接收已關閉"
    : `Secure（加密）SPP：${bluetoothDiagnostics.secureSppListenerReady === true ? "已監聽" : "尚未監聽"}；Insecure（免加密）SPP：${bluetoothDiagnostics.insecureSppListenerReady === true ? "已監聽" : "尚未監聽"}`;
  const diagnosticStatus = props.bluetoothBridgeStatus as BluetoothPrinterBridgeStatus & {
    recentRawHexPackets?: Array<{ transport?: string; byteCount?: number; hex?: string; txReplyHex?: string; txError?: string; packetKind?: string; replyExpected?: boolean; truncated?: boolean; receivedAt?: number; isPrintContent?: boolean; previewByteCount?: number; time?: string }>;
    virtualPrinterDiagnostics?: Array<Record<string, unknown>>; uberSentCount?: number;
  };
  const bluetoothLatestText = typeof props.bluetoothBridgeStatus.latestJob?.rawText === "string" ? String(props.bluetoothBridgeStatus.latestJob.rawText).slice(0, 1800) : "";
  const recentRawHexPackets = diagnosticStatus.recentRawHexPackets || [];
  const sortedRawHexPackets = recentRawHexPackets
    .filter((packet) => (packet.receivedAt || 0) > captureLogsClearedAt)
    .sort((left, right) => (right.receivedAt ?? 0) - (left.receivedAt ?? 0));
  const visibleRawHexPackets = sortedRawHexPackets.filter((packet) => {
    if (!hideHeartbeatPackets) return true;
    return !(packet.byteCount === 3 && (packet.hex || "").trim().toUpperCase() === "10 04 01");
  });
  const packetKindLabel = (kind?: string) => kind === "control" ? "握手／狀態控制（不送 OCR）" : kind === "partial" ? "待續封包（尚未送 OCR）" : kind === "mixed" ? "控制＋候選列印資料" : kind === "candidate_data" ? "候選列印資料（仍需內容判定）" : "舊版／未分類封包";
  const packetTxLabel = (packet: { txReplyHex?: string; txError?: string; packetKind?: string; replyExpected?: boolean }) => packet.txReplyHex?.trim() || (packet.txError?.trim() ? `（回覆寫入／flush 失敗：${packet.txError}）` : packet.packetKind === "partial" ? "（命令未收齊；等待續包，尚未回覆）" : packet.replyExpected === false ? "（已辨識；此封包沒有需回覆的命令）" : "（本次 RX 無成功 flush 的回覆）");
  const virtualReceiptHistory = diagnosticStatus.virtualPrinterDiagnostics || [];
  const latestReceiptImage = virtualReceiptHistory.find((entry) => typeof entry.imagePreviewUri === "string" && entry.imagePreviewUri.length > 0);
  const currentUberSent = Math.max(0, Number(diagnosticStatus.uberSentCount || 0) - diagnosticBaseline.sent);
  const currentPrintSuccess = Math.max(0, virtualPrintEvents.length - diagnosticBaseline.success);
  const unprintedCount = Math.max(0, currentUberSent - currentPrintSuccess);
  const latestRecord = virtualReceiptHistory[0];
  const latestOrderId = String(latestRecord?.orderId || "");
  const latestOrder = latestOrderId ? props.orders.find((candidate) => candidate.id === latestOrderId) : undefined;
  const latestOutcome = latestOrderId ? virtualPrintOutcomes[latestOrderId] : undefined;
  const latestStage4 = latestOutcome?.success === false
    ? `單機列印錯誤：${latestOutcome.reason || "失敗原因未提供"}`
    : latestOrder?.printSubmitted || latestOutcome?.success === true
      ? "單機列印流程回報成功傳輸（紙張仍須目視確認）"
      : String(latestRecord?.stage4 || "尚無列印結果");
  const toggleCaptureDiagnostics = async () => {
    const next = !showCaptureDiagnostics;
    diagnosticsVisibilityTouched.current = true;
    setShowCaptureDiagnostics(next);
    await AsyncStorage.setItem(ENGINEER_DIAGNOSTICS_VISIBLE_KEY, String(next)).catch(() => undefined);
  };
  const clearVisibleCaptureLogs = async () => {
    const at = Date.now();
    setCaptureLogsClearedAt(at);
    await AsyncStorage.setItem(ENGINEER_DIAGNOSTICS_CLEAR_AT_KEY, String(at)).catch(() => undefined);
  };
  const toggleHeartbeatPacketFilter = async () => {
    const next = !hideHeartbeatPackets;
    setHideHeartbeatPackets(next);
    await AsyncStorage.setItem(ENGINEER_DIAGNOSTICS_HIDE_HEARTBEAT_KEY, String(next)).catch(() => undefined);
  };
  const copyCaptureLogs = () => {
    const content = visibleRawHexPackets.map((packet) => {
      const time = packet.time || (packet.receivedAt ? new Date(packet.receivedAt).toISOString().slice(11, 23) : "時間未記錄");
      const rx = `${packet.hex || "（無 Hex 資料）"}${packet.truncated ? " …（截斷預覽）" : ""}`;
      return `${time}・${packet.transport || "未知通道"}・${packet.byteCount ?? 0} bytes\n封包類型：${packetKindLabel(packet.packetKind)}\nRX Hex: ${rx}\nTx 已回傳 Hex: ${packetTxLabel(packet)}`;
    }).join("\n\n");
    if (!content) { Alert.alert("沒有抓包資料", "目前篩選條件下沒有可複製的封包。"); return; }
    setCopyFallbackText("");
    if (!clipboardWebViewReady || !clipboardWebView.current) {
      setCopyFallbackText(content);
      return;
    }
    const script = `(function(){var text=${JSON.stringify(content)};function fallback(){try{var area=document.createElement('textarea');area.value=text;area.setAttribute('readonly','');area.style.position='fixed';area.style.left='-9999px';document.body.appendChild(area);area.focus();area.select();var ok=document.execCommand('copy');document.body.removeChild(area);window.ReactNativeWebView.postMessage(ok?'copied':'failed');}catch(e){window.ReactNativeWebView.postMessage('failed');}}try{if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(text).then(function(){window.ReactNativeWebView.postMessage('copied');}).catch(fallback);}else{fallback();}}catch(e){fallback();}})();true;`;
    clipboardWebView.current.injectJavaScript(script);
  };
  const handleClipboardMessage = (event: any) => {
    const message = String(event?.nativeEvent?.data || "");
    if (message === "copied") {
      setCopyFallbackText("");
      Alert.alert("已複製抓包日誌", `已複製 ${visibleRawHexPackets.length} 筆目前顯示的 RX／TX 記錄。`);
    } else if (message === "failed") {
      const content = visibleRawHexPackets.map((packet) => `${packet.time || "時間未記錄"}・${packet.transport || "未知通道"}・${packet.byteCount ?? 0} bytes\n封包類型：${packetKindLabel(packet.packetKind)}\nRX Hex: ${packet.hex || ""}\nTx 已回傳 Hex: ${packetTxLabel(packet)}`).join("\n\n");
      setCopyFallbackText(content);
      Alert.alert("裝置未允許剪貼簿寫入", "已在抓包區下方展開可選取文字，請長按內容手動複製。");
    }
  };
  const resetReconciliationCounters = async () => {
    const next = { sent: Number(diagnosticStatus.uberSentCount || 0), success: virtualPrintEvents.length };
    setDiagnosticBaseline(next);
    await AsyncStorage.setItem(ENGINEER_DIAGNOSTICS_BASELINE_KEY, JSON.stringify(next)).catch(() => undefined);
  };
  const reprintVirtualReceipt = async (orderId: string) => {
    if (!orderId || reprintingCaptureId) return;
    setReprintingCaptureId(orderId);
    try {
      await props.onReprintUberCapture(orderId);
      const [events, outcomes] = await Promise.all([AsyncStorage.getItem(VIRTUAL_PRINT_EVENTS_KEY), AsyncStorage.getItem(VIRTUAL_PRINT_OUTCOMES_KEY)]);
      if (events) setVirtualPrintEvents(JSON.parse(events) as VirtualPrintEvent[]);
      if (outcomes) setVirtualPrintOutcomes(JSON.parse(outcomes) as Record<string, VirtualPrintOutcome>);
    } finally { setReprintingCaptureId(""); }
  };
  const discoveryStatusText = props.bluetoothBridgeStatus.networkDiscoveryStarted === true ? "已啟動（Epson ENPC 與 mDNS 已回報就緒）" : props.bluetoothBridgeStatus.discoveryError ? `未完整啟動：${props.bluetoothBridgeStatus.discoveryError}` : "啟動中或探索服務尚未就緒";
  const labelSettings: LabelPrinterSettings = { ...DEFAULT_LABEL_PRINTER, ...(props.printerSettings.labelPrinter || {}) };
  const updateLabelSettings = (patch: Partial<LabelPrinterSettings>) => props.setPrinterSettings((current) => ({ ...current, labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(current.labelPrinter || {}), ...patch } }));
  return <Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <View style={styles.safe}>
      <ScrollView ref={panelScroll} contentContainerStyle={styles.engineerPage} keyboardShouldPersistTaps="handled">
        <Text style={styles.eyebrow}>ENGINEER ONLY</Text><Text style={styles.setupTitle}>工程師開通面板</Text><Text style={styles.bodyText}>完成設定後立即鎖定回店員看板。請勿將此面板交由店員使用。</Text>
        <View style={{ backgroundColor: "#F2F6F3", borderRadius: 14, padding: 12, marginBottom: 12 }}>
          <Text style={styles.operationTitle}>裝機檢查精靈（三步）</Text>
          {([
            { n: "①", title: "電池省電無限制", ready: props.batteryReady, action: props.onOpenBatterySettings, info: props.batteryReady ? "已設為無限制" : "點此檢查電池設定" },
            { n: "②", title: "出單機／標籤機已啟用", ready: props.printerReady, action: props.onOpenPrinterSettings, info: props.printerReady ? "至少一台已啟用" : "點此設定印表機" },
            { n: "③", title: "授權狀態", ready: props.licenseStatus.valid, action: () => panelScroll.current?.scrollTo({ y: 0, animated: true }), info: props.licenseStatus.permanent ? "永久正式版（已永久開通）" : props.licenseStatus.valid ? `7 天保護期（剩餘 ${props.licenseStatus.trialDaysRemaining} 天）` : "未授權・請在下方工程師授權卡處理" },
          ]).map((step) => <Pressable key={step.n} accessibilityRole="button" onPress={step.action} style={{ flexDirection: "row", alignItems: "center", paddingVertical: 8, gap: 9 }}><Text style={{ color: step.ready ? "#16804A" : "#B42318", fontSize: 18, fontWeight: "900" }}>{step.ready ? "🟢" : "🔴"}</Text><View style={{ flex: 1 }}><Text style={styles.operationLabel}>{step.n} {step.title}</Text><Text style={styles.helpText}>{step.info}</Text></View><Text style={styles.outlineButtonText}>{step.ready ? "就緒" : "設定"}</Text></Pressable>)}
        </View>
        <View style={{ backgroundColor: "#FFF4E8", borderColor: "#F29A42", borderWidth: 1.5, borderRadius: 14, padding: 14, marginBottom: 12 }}>
          <Text style={{ color: "#8A4300", fontSize: 17, fontWeight: "900" }}>商業授權開通（工程師專用）</Text>
          <Text selectable style={[styles.testResult, { marginTop: 8, fontWeight: "800" }]}>本機 4 碼機器碼：{props.licenseStatus.machineCode || "載入中"}</Text>
          <Text style={[styles.helpText, { marginTop: 5, fontWeight: "700" }]}>目前授權狀態：{props.licenseStatus.permanent ? "永久正式版（已永久開通）" : props.licenseStatus.valid ? `7 天保護期（剩餘 ${props.licenseStatus.trialDaysRemaining} 天）` : props.licenseStatus.state === "expired" ? "7 天保護期已到期，待工程師開通" : "尚未開通"}</Text>
          {props.licenseStatus.permanent ? <Text style={{ color: "#16804A", fontSize: 15, fontWeight: "900", marginTop: 10 }}>永久授權已保存於本機安全儲存區。</Text> : <Pressable accessibilityRole="button" accessibilityLabel="開通永久正式版" disabled={props.licenseBusy} onPress={() => void props.onActivatePermanentLicense()} style={{ backgroundColor: props.licenseBusy ? "#B8B8B8" : "#E87817", borderRadius: 12, paddingVertical: 13, paddingHorizontal: 14, alignItems: "center", marginTop: 12 }}><Text style={{ color: "#FFFFFF", fontSize: 16, fontWeight: "900" }}>{props.licenseBusy ? "正在安全保存…" : "開通永久正式版"}</Text></Pressable>}
          {props.licenseFeedback ? <Text style={[styles.testResult, { marginTop: 8 }]}>{props.licenseFeedback}</Text> : null}
        </View>
        <View style={{ backgroundColor: "#F2F6F3", borderRadius: 14, padding: 12, marginBottom: 12 }}>
          <Text style={styles.operationTitle}>虛擬印表機接收（工程師專用）</Text>
          <Text style={styles.helpText}>藍牙 SPP 與 Wi-Fi TCP 9100 可同時監聽；狀態回覆只代表虛擬接收端回覆，不代表實體印表機有紙或相容性通過。Android／廠商省電政策可能中止服務，不能保證永不中斷。</Text>
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.settings.virtualPrinterBluetoothEnabled !== false }} onPress={() => props.onSettingsChange({ virtualPrinterBluetoothEnabled: props.settings.virtualPrinterBluetoothEnabled === false })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>啟用藍牙 SPP 接收</Text><Text style={styles.outlineButtonText}>{props.settings.virtualPrinterBluetoothEnabled === false ? "關閉" : "開啟"}</Text></Pressable>
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.settings.virtualPrinterTcpEnabled !== false }} onPress={() => props.onSettingsChange({ virtualPrinterTcpEnabled: props.settings.virtualPrinterTcpEnabled === false })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>啟用 Wi‑Fi 網口 TCP 9100</Text><Text style={styles.outlineButtonText}>{props.settings.virtualPrinterTcpEnabled === false ? "關閉" : "開啟"}</Text></Pressable>
          <Text style={styles.label}>藍牙名稱（白名單）</Text>
          <View style={extraStyles.modeChoiceRow}>{BLUETOOTH_BRIDGE_IDENTITIES.map((identity) => <Pressable key={identity} accessibilityRole="button" accessibilityState={{ selected: props.bluetoothIdentity === identity }} onPress={() => props.onSelectBluetoothIdentity(identity)} style={[extraStyles.modeChoice, props.bluetoothIdentity === identity && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, props.bluetoothIdentity === identity && extraStyles.modeChoiceTextActive]}>{identity}</Text></Pressable>)}</View>
          <Text style={[styles.helpText, { marginTop: 8 }]}>服務狀態：{bluetoothStateText}</Text>
          <Text style={{ color: bluetoothDiagnostics.bluetoothClassSpoofed === true ? "#16804A" : bluetoothDiagnostics.bluetoothClassSpoofAttempted === true ? "#B42318" : "#6B7280", fontSize: 13, marginTop: 5 }}>{bluetoothClassStatusText}</Text>
          {bluetoothDiagnostics.bluetoothClassSpoofAttempted === true && bluetoothDiagnostics.bluetoothClassSpoofed !== true && bluetoothDiagnostics.bluetoothClassError ? <Text style={{ color: "#B42318", fontSize: 12, marginTop: 3 }}>CoD 設定／讀回失敗資訊：{bluetoothDiagnostics.bluetoothClassError}</Text> : null}
          <Text style={styles.helpText}>{sppChannelStatusText}</Text>
          {props.settings.virtualPrinterBluetoothEnabled !== false ? <Text style={{ color: props.bluetoothBridgeStatus.actualBluetoothName === props.bluetoothIdentity ? "#16804A" : "#B42318", fontSize: 13, marginTop: 5 }}>Android 系統實際藍牙名稱：{props.bluetoothBridgeStatus.actualBluetoothName || "尚未取得"}{props.bluetoothBridgeStatus.actualBluetoothName !== props.bluetoothIdentity ? `。請至「設定 ＞ 關於平板 ＞ 裝置名稱」手動改為 ${props.bluetoothIdentity}` : ""}</Text> : null}
          {props.settings.virtualPrinterTcpEnabled !== false ? <>
            <Text style={styles.helpText}>TCP 9100 區網位址：{props.bluetoothBridgeStatus.localIp ? `${props.bluetoothBridgeStatus.localIp}:9100` : "尚未取得本機區網 IP"}</Text>
            <Text style={styles.helpText}>同一台平板位址：127.0.0.1:9100（監聽所有介面；商家 App 是否允許連入仍須在目標平板實測）</Text>
            <Text style={[styles.helpText, { marginTop: 6 }]}>網路探索狀態：{discoveryStatusText}</Text>
            <Text style={styles.helpText}>EPSON ENPC UDP 3289：{props.bluetoothBridgeStatus.epsonEnpcListening ? "已監聽" : "未監聽"}；mDNS _pdl-datastream._tcp：{props.bluetoothBridgeStatus.mdnsRegistered ? `已註冊（${props.bluetoothBridgeStatus.mdnsInstanceName || "EPSON TM-m30"}）` : "未註冊"}；Star SDP UDP 22222：{props.bluetoothBridgeStatus.starSdpListening ? "已監聽（STR_T-002）" : "未啟用／未監聽"}。</Text>
            <Text style={styles.helpText}>探索回覆屬於指定的虛擬印表機設定；商家 App 搜尋結果與實體型號相容性仍須在目標平板實測。</Text>
          </> : null}
          {props.bluetoothBridgeStatus.error ? <Text style={{ color: "#B42318", fontSize: 13, marginTop: 6 }}>{props.bluetoothBridgeStatus.error}</Text> : null}
                    <Pressable accessibilityRole="button" disabled={props.bluetoothBridgeBusy} style={styles.outlineButton} onPress={props.onStartBluetoothBridge}><Text style={styles.outlineButtonText}>{props.bluetoothBridgeBusy ? "處理中…" : "啟動／套用名稱"}</Text></Pressable>
          <Pressable accessibilityRole="button" disabled={props.bluetoothBridgeBusy} style={[styles.outlineButton, { backgroundColor: "#E87817", marginTop: 8 }]} onPress={props.onCloneCk710Protocol}><Text style={[styles.outlineButtonText, { color: "#FFFFFF", fontWeight: "900" }]}>{props.bluetoothBridgeBusy ? "正在探測／保存…" : "一鍵克隆 CK710 實體機協定"}</Text></Pressable>
          {props.bluetoothBridgeStatus.ck710CloneProfile ? <CloneProfileResult profile={props.bluetoothBridgeStatus.ck710CloneProfile} /> : null}
          <Pressable accessibilityRole="button" disabled={props.bluetoothBridgeBusy} style={styles.outlineButton} onPress={props.onRequestBluetoothDiscoverability}><Text style={styles.outlineButtonText}>請求可搜尋 300 秒</Text></Pressable>
          <Pressable accessibilityRole="button" disabled={props.bluetoothBridgeBusy || props.bluetoothBridgeStatus.state === "stopped"} style={styles.outlineButton} onPress={props.onStopBluetoothBridge}><Text style={styles.outlineButtonText}>停止接收服務</Text></Pressable>
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: showCaptureDiagnostics }} onPress={() => void toggleCaptureDiagnostics()} style={[extraStyles.cutterToggle, { marginTop: 10, backgroundColor: showCaptureDiagnostics ? "#FFF1E5" : "#FFFFFF" }]}>
            <View style={{ flex: 1 }}><Text style={styles.operationLabel}>工程師收單診斷與補印監控</Text><Text style={styles.helpText}>{showCaptureDiagnostics ? "顯示中：抓包、對帳與補印監控" : "隱藏中：診斷資料已收合"}</Text></View>
            <Text style={styles.outlineButtonText}>{showCaptureDiagnostics ? "顯示" : "隱藏"}</Text>
          </Pressable>
          {showCaptureDiagnostics ? <View style={{ marginTop: 12, paddingTop: 10, borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: "#D6D9DE" }}>
            <View style={{ backgroundColor: unprintedCount > 0 ? "#FFF0F0" : "#EEF8F1", borderRadius: 12, padding: 12, borderWidth: 1, borderColor: unprintedCount > 0 ? "#E5A1A1" : "#B9DEC5" }}>
              <Text style={{ color: "#17211D", fontSize: 15, fontWeight: "900" }}>Uber 送單：{currentUberSent} 張 ｜ 成功送印：{currentPrintSuccess} 張 ｜ 未印漏單：<Text style={{ color: unprintedCount > 0 ? "#B42318" : "#16804A" }}>{unprintedCount} 張</Text></Text>
              <Text style={[styles.helpText, { marginTop: 5 }]}>成功數依單機列印流程的無錯誤回報／本機 printSubmitted 記錄；不等同紙張感測器確認實際出紙。</Text>
              <Pressable accessibilityRole="button" onPress={() => void resetReconciliationCounters()} style={[styles.outlineButton, { marginTop: 8 }]}><Text style={styles.outlineButtonText}>歸零重置計數</Text></Pressable>
            </View>

            <Text style={styles.label}>最新收據 Bitmap 原圖預覽</Text>
            {latestReceiptImage ? <Image source={{ uri: String(latestReceiptImage.imagePreviewUri) }} resizeMode="contain" style={{ width: "100%", height: 260, backgroundColor: "#FFFFFF", borderRadius: 8 }} /> : <Text style={styles.helpText}>最近工作尚未還原出 Bitmap；若收據以文字模式傳送，仍會進入既有 OCR／解析管線。</Text>}
            {virtualReceiptHistory[0] ? <View style={{ marginTop: 8, backgroundColor: "#FFFFFF", borderRadius: 10, padding: 10 }}>
              <Text style={styles.operationLabel}>最新一筆四階段處理進度</Text>
              {(["stage1", "stage2", "stage3", "stage4"] as const).map((key, index) => <Text key={key} style={[styles.helpText, { marginTop: 4 }]}>{["①", "②", "③", "④"][index]} {key === "stage4" ? latestStage4 : String(virtualReceiptHistory[0][key] || "尚無狀態")}</Text>)}
            </View> : null}

            <Text style={styles.label}>近期收據追蹤／一鍵補印（最多 50 筆）</Text>
            {virtualReceiptHistory.length ? virtualReceiptHistory.map((entry, index) => {
              const orderId = String(entry.orderId || "");
              const order = props.orders.find((candidate) => candidate.id === orderId);
              const outcome = orderId ? virtualPrintOutcomes[orderId] : undefined;
              const reprinted = outcome?.reprinted === true;
              const submitted = order?.printSubmitted === true || outcome?.success === true;
              const failed = outcome?.success === false || entry.status === "failed";
              const label = reprinted ? "🟢 已補印（傳輸回報）" : submitted ? "🟢 已列印（傳輸回報）" : "🔴 未列印／待確認";
              const reason = outcome?.success === false ? outcome.reason : String(entry.failureReason || (order?.nativePrintPending ? "列印工作等待處理" : submitted ? "" : "尚未取得成功列印回報"));
              return <View key={String(entry.id || index)} style={{ marginTop: 8, backgroundColor: "#FFFFFF", borderRadius: 10, padding: 10, borderWidth: 1, borderColor: failed ? "#E5A1A1" : "#E2E5E8" }}>
                <Text style={styles.operationLabel}>{String(entry.time || "時間未記錄")}・{String(entry.platform || "待辨識平台")}・{String(entry.orderNumber || "未辨識單號")}</Text>
                <Text style={styles.helpText}>{String(entry.summary || "尚無商品摘要")}　{Number(entry.receivedBytes || 0)} bytes</Text>
                <Text style={{ color: reprinted || submitted ? "#16804A" : "#B42318", fontSize: 13, fontWeight: "900", marginTop: 4 }}>{label}</Text>
                {reason ? <Text style={{ color: "#B42318", fontSize: 12, marginTop: 3 }}>原因／狀態：{reason}</Text> : null}
                {orderId ? <Pressable accessibilityRole="button" disabled={!!reprintingCaptureId} onPress={() => void reprintVirtualReceipt(orderId)} style={{ alignSelf: "flex-end", marginTop: 7, backgroundColor: reprintingCaptureId === orderId ? "#B8B8B8" : "#E87817", borderRadius: 8, paddingHorizontal: 16, paddingVertical: 8 }}><Text style={{ color: "#FFFFFF", fontWeight: "900" }}>{reprintingCaptureId === orderId ? "補印中…" : "補印收據"}</Text></Pressable> : <Text style={[styles.helpText, { marginTop: 6 }]}>尚未建立可用本機訂單，無法由此記錄補印。</Text>}
              </View>;
            }) : <Text style={styles.helpText}>尚無近期虛擬印表機工作。</Text>}

            {bluetoothLatestText ? <><Text style={styles.label}>最近收到的收據文字（供檢查，不等同已列印）</Text><Text selectable style={styles.helpText}>{bluetoothLatestText}</Text></> : null}
            <Text style={[styles.label, { marginTop: 4 }]}>最近收到的原始 Hex 封包（最多 100 筆）</Text>
            <Text style={styles.helpText}>原始抓包會保留；純握手／狀態命令只記錄 RX／TX，不建立訂單或進 OCR。舊版已存的工作紀錄不會由此重構自動刪除。</Text>
            <Pressable accessibilityRole="checkbox" accessibilityState={{ checked: hideHeartbeatPackets }} onPress={() => void toggleHeartbeatPacketFilter()} style={[extraStyles.cutterToggle, { marginTop: 2 }]}>
              <Text style={styles.operationLabel}>僅顯示資料封包（隱藏 10 04 01 心跳）</Text><Text style={styles.outlineButtonText}>{hideHeartbeatPackets ? "☑" : "☐"}</Text>
            </Pressable>
            <View style={{ flexDirection: "row", gap: 8, marginTop: 7 }}>
              <Pressable accessibilityRole="button" onPress={copyCaptureLogs} style={{ flex: 1, backgroundColor: "#E87817", borderRadius: 8, paddingHorizontal: 8, paddingVertical: 9, alignItems: "center" }}><Text style={{ color: "#FFFFFF", fontSize: 12, fontWeight: "900" }}>一鍵複製抓包日誌</Text></Pressable>
              <Pressable accessibilityRole="button" onPress={() => void clearVisibleCaptureLogs()} style={{ flex: 1, backgroundColor: "#7F1D1D", borderRadius: 8, paddingHorizontal: 8, paddingVertical: 9, alignItems: "center" }}><Text style={{ color: "#FFFFFF", fontSize: 12, fontWeight: "900" }}>清除抓包紀錄</Text></Pressable>
            </View>
            <Text style={[styles.helpText, { marginTop: 4 }]}>清除會將此面板的顯示游標移至現在；Android 原生端仍暫存最多 100 筆，舊項目會自然被新資料淘汰。</Text>
            <ScrollView nestedScrollEnabled style={{ maxHeight: 260, marginTop: 8, backgroundColor: "#FFFFFF", borderRadius: 8, padding: 8 }}>
              {visibleRawHexPackets.length > 0 ? visibleRawHexPackets.map((packet, index) => <View key={`${packet.receivedAt || index}-${index}`} style={{ marginBottom: 10, paddingBottom: 8, borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: "#D6D9DE" }}>
                <Text style={styles.helpText}>{packet.time || (packet.receivedAt ? new Date(packet.receivedAt).toISOString().slice(11, 23) : "時間未記錄")}・{packet.transport || "未知通道"}・總計 {packet.byteCount ?? 0} bytes{(packet.byteCount ?? 0) > 20 ? "（大封包：顯示前 64 bytes Hex）" : packet.truncated ? `（Hex 顯示前 ${packet.previewByteCount ?? 80} bytes）` : ""}</Text>
                <Text style={styles.helpText}>封包類型：{packetKindLabel(packet.packetKind)}</Text>
                <Text selectable style={[styles.helpText, { fontFamily: "monospace" }]}>{packet.hex || "（無 Hex 資料）"}</Text>
                <Text style={[styles.helpText, { marginTop: 3 }]}>Tx 已回傳 Hex：{packetTxLabel(packet)}</Text>
              </View>) : <Text style={styles.helpText}>{sortedRawHexPackets.length ? "目前篩選條件下沒有資料封包。" : "清除時間之後尚無新抓包。"}</Text>}
            </ScrollView>
            {copyFallbackText ? <View style={{ marginTop: 8, backgroundColor: "#FFF8E8", borderRadius: 8, padding: 8 }}><Text style={styles.helpText}>剪貼簿寫入未成功；請長按以下內容手動複製：</Text><Text selectable style={[styles.helpText, { fontFamily: "monospace" }]}>{copyFallbackText}</Text></View> : null}
          </View> : null}
        </View>
        <View style={extraStyles.moduleConsole}>
          <Text style={styles.operationTitle}>功能模組控制台</Text>
          <Text style={styles.helpText}>勾選方塊會立即保存至本機與 Android 原生設定，並直接啟用或停用對應服務；設定區只展開已啟用的模組。</Text>
          <ScrollView horizontal showsHorizontalScrollIndicator={false} contentContainerStyle={extraStyles.moduleConsoleRow}>
            {ENGINEER_MODULE_CARDS.map((module) => {
              const checked = props.panelModules[module.key];
              return <Pressable key={module.key} accessibilityRole="checkbox" accessibilityState={{ checked }} onPress={() => props.onTogglePanelModule(module.key)} style={[extraStyles.moduleTile, checked && extraStyles.moduleTileActive]}>
                <Text style={[extraStyles.moduleCheck, checked && extraStyles.moduleCheckActive]}>{checked ? "☑" : "☐"}</Text>
                <Text style={extraStyles.moduleTileTitle}>{module.label}</Text>
                <Text style={extraStyles.moduleTileDetail}>{module.detail}</Text>
              </Pressable>;
            })}
          </ScrollView>
        </View>
        <Text style={styles.label}>門市名稱</Text><TextInput style={styles.input} value={props.storeName} onChangeText={props.setStoreName} placeholder="例如：橘點台北店" />
        <Text style={styles.label}>總部固定轉址伺服器網址</Text><TextInput style={styles.input} value={props.redirectServerUrl} onChangeText={props.setRedirectServerUrl} autoCapitalize="none" keyboardType="url" placeholder={DEFAULT_REDIRECT_SERVER_URL} />
        <Text style={styles.label}>分店代號（Store ID）</Text><TextInput style={styles.input} value={props.storeId} onChangeText={(value) => props.setStoreId(value.replace(/[^A-Za-z0-9_-]/g, "").slice(0, 80))} autoCapitalize="none" autoCorrect={false} placeholder="store01" />
        <Text style={styles.helpText}>菜單同步正式網域：{MENU_WORKER_URL}</Text><Text style={styles.helpText}>目前菜單綁定分店代號：{props.storeId.trim() || DEFAULT_STORE_ID}。以上設定會自動保存；分店代號只可使用英文字母、數字、底線或連字號。</Text>
        {(props.panelModules.uber || props.panelModules.foodpanda) ? <>
          <Pressable style={styles.outlineButton} onPress={props.onOpenBatterySettings}><Text style={styles.outlineButtonText}>前往關閉電池省電限制</Text></Pressable>
          <Text style={styles.helpText}>電池背景限制由使用者在 Android 系統設定頁自行確認；App 不會修改系統權限。</Text>
          <Text style={styles.label}>外送大單語音提醒門檻（新台幣）</Text><TextInput style={styles.input} value={props.deliveryBigOrderThreshold} onChangeText={(value) => props.setDeliveryBigOrderThreshold(value.replace(/[^0-9]/g, "").slice(0, 7))} keyboardType="number-pad" maxLength={7} placeholder="1000" />
        </> : null}
        {props.panelModules.reconciliation ? <>
          <Text style={styles.label}>查帳報表抽成率（各平台分開設定）</Text>
          <View style={extraStyles.printerAddressRow}><View style={{ flex: 1 }}><Text style={styles.helpText}>Uber Eats（%）</Text><TextInput style={styles.input} value={props.uberCommissionRate} onChangeText={(value) => props.setUberCommissionRate(value.replace(/[^0-9.]/g, "").slice(0, 6))} keyboardType="decimal-pad" /></View><View style={{ flex: 1 }}><Text style={styles.helpText}>foodpanda（%）</Text><TextInput style={styles.input} value={props.foodpandaCommissionRate} onChangeText={(value) => props.setFoodpandaCommissionRate(value.replace(/[^0-9.]/g, "").slice(0, 6))} keyboardType="decimal-pad" /></View></View>
          <Pressable style={styles.secondaryWide} onPress={props.onSaveDeliveryRates}><Text style={styles.secondaryText}>保存平台抽成率</Text></Pressable>
          <Pressable style={styles.outlineButton} onPress={props.onShowDeliveryReport}><Text style={styles.outlineButtonText}>開啟三欄式外送查帳／CSV 報表</Text></Pressable>
        </> : null}
        {props.panelModules.invoice ? <>
        <Text style={styles.label}>電子發票設定（憑證留空即不開票）</Text>
        <View style={extraStyles.modeChoiceRow}>{([{ id: "amego", label: "光貿 AMEGO" }, { id: "ecpay", label: "綠界 ECPay" }] as const).map((choice) => <Pressable key={choice.id} onPress={() => props.onSettingsChange({ invoiceProvider: choice.id })} style={[extraStyles.modeChoice, (props.settings.invoiceProvider || "amego") === choice.id && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, (props.settings.invoiceProvider || "amego") === choice.id && extraStyles.modeChoiceTextActive]}>{choice.label}</Text></Pressable>)}</View>
        <View style={extraStyles.modeChoiceRow}>{([{ id: "test", label: "測試環境" }, { id: "production", label: "正式環境" }] as const).map((choice) => <Pressable key={choice.id} onPress={() => props.onSettingsChange({ invoiceEnvironment: choice.id, invoicePrefix: choice.id === "test" ? props.settings.invoiceTestPrefix || "" : props.settings.invoiceProductionPrefix || "", invoiceNextNumber: choice.id === "test" ? props.settings.invoiceTestNextNumber || "" : props.settings.invoiceProductionNextNumber || "", invoiceRemaining: choice.id === "test" ? props.settings.invoiceTestRemaining ?? -1 : props.settings.invoiceProductionRemaining ?? -1 })} style={[extraStyles.modeChoice, (props.settings.invoiceEnvironment || "test") === choice.id && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, (props.settings.invoiceEnvironment || "test") === choice.id && extraStyles.modeChoiceTextActive]}>{choice.label}</Text></Pressable>)}</View>
        {props.settings.invoiceEnvironment === "test" ? <Text style={styles.helpText}>{props.settings.invoiceProvider === "ecpay" ? "綠界 Stage 測試特店 2000132、官方 HashKey／HashIV 由原生服務帶入。" : "光貿官方測試統編 12345678 與 App Key 由原生服務帶入。"}測試發票由供應商依測試帳戶配號；成功回傳的測試字軌與餘量會獨立保存，正式帳密與正式字軌不會被覆蓋。</Text> : <Text style={styles.helpText}>正式環境只讀寫店家正式憑證與正式字軌；測試設定獨立保存、不會覆蓋正式資料。</Text>}
        {props.settings.invoiceProvider === "ecpay" ? props.settings.invoiceEnvironment === "test" ? null : <>
          <Text style={styles.helpText}>綠界正式特店編號</Text><TextInput style={styles.input} value={props.settings.ecpayMerchantId || ""} onChangeText={(value) => props.onSettingsChange({ ecpayMerchantId: value.trim() })} autoCapitalize="none" placeholder="留空表示未設定" />
          <Text style={styles.helpText}>正式 HashKey（安全輸入）</Text><TextInput style={styles.input} value={props.settings.ecpayHashKey || ""} onChangeText={(value) => props.onSettingsChange({ ecpayHashKey: value })} secureTextEntry autoCapitalize="none" placeholder="留空表示未設定" />
          <Text style={styles.helpText}>正式 HashIV（安全輸入）</Text><TextInput style={styles.input} value={props.settings.ecpayHashIV || ""} onChangeText={(value) => props.onSettingsChange({ ecpayHashIV: value })} secureTextEntry autoCapitalize="none" placeholder="留空表示未設定" />
          <Text style={styles.helpText}>綠界正式賣方統一編號（8 位）</Text><TextInput style={styles.input} value={props.settings.ecpaySellerTaxId || ""} onChangeText={(value) => props.onSettingsChange({ ecpaySellerTaxId: value.replace(/\D/g, "").slice(0, 8) })} keyboardType="number-pad" placeholder="8 位統一編號" />
        </> : props.settings.invoiceEnvironment === "test" ? null : <>
          <Text style={styles.helpText}>AMEGO 正式商家統一編號</Text><TextInput style={styles.input} value={props.settings.amegoSellerTaxId || ""} onChangeText={(value) => props.onSettingsChange({ amegoSellerTaxId: value.replace(/\D/g, "").slice(0, 8) })} keyboardType="number-pad" placeholder="8 位統一編號" />
          <Text style={styles.helpText}>AMEGO 正式 App Key（安全輸入）</Text><TextInput style={styles.input} value={props.settings.amegoAppKey || ""} onChangeText={(value) => props.onSettingsChange({ amegoAppKey: value })} secureTextEntry autoCapitalize="none" placeholder="留空表示未設定" />
        </>}
        <Text style={styles.helpText}>發票賣方營業地址（證明聯列印必填）</Text><TextInput style={styles.input} value={props.settings.invoiceSellerAddress || ""} onChangeText={(value) => props.onSettingsChange({ invoiceSellerAddress: value.slice(0, 120) })} placeholder="請輸入營業人登記地址" />
        <Text style={styles.helpText}>MOF QR 加密金鑰（安全輸入；未設定不產生電子發票雙 QR）</Text><TextInput style={styles.input} value={props.settings.mofQrAesKey || ""} onChangeText={(value) => props.onSettingsChange({ mofQrAesKey: value })} secureTextEntry autoCapitalize="none" placeholder="留空表示未設定" />
        {props.settings.invoiceEnvironment === "test" ? <Text style={styles.helpText}>測試字軌由供應商自動配號，不提供通用固定測試字軌。{props.settings.invoicePrefix ? `本測試環境最近字軌：${props.settings.invoicePrefix}；下張號碼：${props.settings.invoiceNextNumber || "由供應商決定"}。` : "成功開立測試發票後，這裡會顯示供應商實際回傳字軌。"}</Text> : <View style={extraStyles.printerAddressRow}><View style={{ flex: 1 }}><Text style={styles.helpText}>正式字軌（兩碼）</Text><TextInput style={styles.input} value={props.settings.invoicePrefix || ""} onChangeText={(value) => props.onSettingsChange({ invoicePrefix: value.toUpperCase().replace(/[^A-Z]/g, "").slice(0, 2) })} autoCapitalize="characters" maxLength={2} /></View><View style={{ flex: 1 }}><Text style={styles.helpText}>正式下張號碼</Text><TextInput style={styles.input} value={props.settings.invoiceNextNumber || ""} onChangeText={(value) => props.onSettingsChange({ invoiceNextNumber: value.replace(/\D/g, "").slice(0, 8) })} keyboardType="number-pad" /></View><View style={{ flex: 1 }}><Text style={styles.helpText}>正式剩餘張數</Text><TextInput style={styles.input} value={String(props.settings.invoiceRemaining ?? "")} onChangeText={(value) => props.onSettingsChange({ invoiceRemaining: value === "" ? -1 : Math.max(0, Number(value.replace(/\D/g, "")) || 0) })} keyboardType="number-pad" /></View></View>}
        <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.settings.invoiceAutoIssue === true }} onPress={() => props.onSettingsChange({ invoiceAutoIssue: !(props.settings.invoiceAutoIssue === true) })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>新訂單自動開立電子發票</Text><Text style={styles.outlineButtonText}>{props.settings.invoiceAutoIssue === true ? "開啟" : "關閉（預設）"}</Text></Pressable>
        {invoiceQuota.lowStock ? <Text style={[styles.testResult, { color: "#B42318", fontWeight: "900" }]}>紅燈：目前字軌剩餘 {invoiceQuota.remaining} 張，低於 50 張，請立即補充。</Text> : <Text style={styles.helpText}>目前字軌餘量：{invoiceQuota.remaining >= 0 ? `${invoiceQuota.remaining} 張` : "尚未取得供應商餘量"}</Text>}
        {invoiceQuota.periodChangeReminder ? <Text style={[styles.testResult, { color: "#A34B2A", fontWeight: "800" }]}>雙月更換字軌提醒：請於本期更換下期字軌。</Text> : null}
        <Text style={styles.helpText}>尚需供應商正式帳號／格式及 MOF 金鑰實測。</Text>
        <View style={extraStyles.modeChoiceRow}><Pressable onPress={() => void Linking.openURL("https://www.amego.tw/")} style={extraStyles.modeChoice}><Text style={extraStyles.modeChoiceText}>開啟 AMEGO 加值中心</Text></Pressable><Pressable onPress={() => void Linking.openURL("https://vendor.ecpay.com.tw/")} style={extraStyles.modeChoice}><Text style={extraStyles.modeChoiceText}>開啟 ECPay 後台</Text></Pressable></View>
        <Pressable style={styles.primaryButton} disabled={props.busy} onPress={() => props.onSaveModuleSettings("invoice")}><Text style={styles.primaryButtonText}>儲存設定</Text></Pressable>
        </> : null}
        {props.panelModules.reconciliation ? <>
        <Text style={styles.label}>每日報表 Email（需設定 SMTP）</Text>
        <Text style={styles.helpText}>老闆收件 Email；留空不寄送</Text><TextInput style={styles.input} value={props.settings.bossEmail || ""} onChangeText={(value) => props.onSettingsChange({ bossEmail: value.trim() })} keyboardType="email-address" autoCapitalize="none" placeholder="boss@example.com" />
        <View style={extraStyles.printerAddressRow}><View style={{ flex: 1 }}><Text style={styles.helpText}>打烊寄送時間（台北時間 HH:mm）</Text><TextInput style={styles.input} value={props.settings.closingSendTime || ""} onChangeText={(value) => props.onSettingsChange({ closingSendTime: value.replace(/[^0-9:]/g, "").slice(0, 5) })} placeholder="21:30" /></View><View style={{ flex: 1 }}><Text style={styles.helpText}>SMTP 主機</Text><TextInput style={styles.input} value={props.settings.smtpHost || "smtp.gmail.com"} onChangeText={(value) => { const host = value.trim(); const normalized = host.replace(/^https?:\/\//i, "").replace(/\/$/, "").toLowerCase(); props.onSettingsChange({ smtpHost: ["gmail.com", "www.gmail.com", "smtp.gmail.com"].includes(normalized) ? "smtp.gmail.com" : host }); }} autoCapitalize="none" placeholder="smtp.gmail.com" /></View></View>
        <View style={extraStyles.printerAddressRow}><View style={{ flex: 1 }}><Text style={styles.helpText}>SMTP Port</Text><TextInput style={styles.input} value={String(props.settings.smtpPort ?? 465)} onChangeText={(value) => props.onSettingsChange({ smtpPort: Math.max(1, Math.min(65535, Number(value.replace(/\D/g, "")) || 465)) })} keyboardType="number-pad" /></View><View style={{ flex: 2 }}><Text style={styles.helpText}>SMTP 帳號</Text><TextInput style={styles.input} value={props.settings.smtpUser || ""} onChangeText={(value) => props.onSettingsChange({ smtpUser: value.trim() })} autoCapitalize="none" /></View></View>
        <Text style={styles.helpText}>SMTP 密碼（安全輸入）</Text><TextInput style={styles.input} value={props.settings.smtpPassword || ""} onChangeText={(value) => props.onSettingsChange({ smtpPassword: value })} secureTextEntry autoCapitalize="none" placeholder="留空表示未設定" />
        <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.settings.smtpUseTls !== false }} onPress={() => props.onSettingsChange({ smtpUseTls: props.settings.smtpUseTls === false })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>SMTP TLS</Text><Text style={styles.outlineButtonText}>{props.settings.smtpUseTls !== false ? "開啟" : "關閉"}</Text></Pressable>
        <Text style={styles.helpText}>排程於設定時間附近每分鐘檢查；寄送成功後當日不重寄。需網路及有效 SMTP 帳密，尚未用店家郵件伺服器驗證。</Text>
        <Pressable style={styles.primaryButton} disabled={props.busy} onPress={() => props.onSaveModuleSettings("reconciliation")}><Text style={styles.primaryButtonText}>儲存設定</Text></Pressable>
        </> : null}
        {props.panelModules.single ? <>
          <Text style={styles.label}>每日流水牌號起始值（僅單機模式）</Text>
          <TextInput style={styles.input} value={props.ticketStartNumber} onChangeText={(value) => props.setTicketStartNumber(value.replace(/\D/g, "").slice(0, 6))} keyboardType="number-pad" maxLength={6} placeholder="1" />
          <Text style={styles.helpText}>以台北時間每日重新編號；資料會自動保存。</Text>
        </> : null}
        <Text style={styles.label}>新訂單提示音</Text>
        <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.orderSoundEnabled }} onPress={() => props.setOrderSoundEnabled(!props.orderSoundEnabled)} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>接單提示音</Text><Text style={styles.outlineButtonText}>{props.orderSoundEnabled ? "開啟" : "關閉"}</Text></Pressable>
        <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.settings.deliveryVoiceEnabled !== false, disabled: props.busy }} disabled={props.busy} onPress={() => props.onToggleDeliveryVoice(props.settings.deliveryVoiceEnabled === false)} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>外送新單語音播報</Text><Text style={styles.outlineButtonText}>{props.settings.deliveryVoiceEnabled !== false ? "開啟" : "關閉"}</Text></Pressable>
        <Pressable accessibilityRole="switch" accessibilityState={{ checked: (props.settings as ExtendedEngineerConfig).missedPrintVoiceEnabled !== false, disabled: props.busy }} disabled={props.busy} onPress={() => props.onToggleMissedPrintVoice((props.settings as ExtendedEngineerConfig).missedPrintVoiceEnabled === false)} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>漏單語音提醒（自動補印仍失敗時）</Text><Text style={styles.outlineButtonText}>{(props.settings as ExtendedEngineerConfig).missedPrintVoiceEnabled === false ? "關閉" : "開啟"}</Text></Pressable>
        <View style={extraStyles.modeChoiceRow}>{([{ id: "voice1", label: "國語語音一" }, { id: "voice2", label: "國語語音二" }, { id: "doorbell", label: "雙聲門鈴" }, { id: "triple", label: "三連提示音" }, { id: "silent", label: "靜音" }] as const).map((choice) => <Pressable key={choice.id} onPress={() => props.setOrderSound(choice.id)} style={[extraStyles.modeChoice, props.orderSound === choice.id && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, props.orderSound === choice.id && extraStyles.modeChoiceTextActive]}>{choice.label}</Text></Pressable>)}</View>
        <Pressable style={styles.outlineButton} onPress={() => void props.onTestSound().catch((error) => Alert.alert("音效試聽失敗", errorText(error)))}><Text style={styles.outlineButtonText}>試聽目前選取音效</Text></Pressable>
        {(props.panelModules.single || props.panelModules.dual) ? <>
          <Text style={styles.label}>Cloudflare Tunnel Token（具名固定 Tunnel）</Text><TextInput style={styles.input} value={props.token} onChangeText={props.setToken} secureTextEntry autoCapitalize="none" placeholder="貼上此分店的 Tunnel Token" />
          <Text style={styles.label}>固定 Tunnel 公開網址（選填）</Text><TextInput style={styles.input} value={props.publicUrl} onChangeText={props.setPublicUrl} autoCapitalize="none" keyboardType="url" placeholder="https://tunnel-store01.orangepos-tw.com" />
          <Text style={styles.helpText}>有填 Token 時會啟動具名固定 Tunnel，並立即以上方網址或 https://tunnel-{props.storeId}.orangepos-tw.com 上報；不等待 trycloudflare.com 臨時網址。連線上報以總部 Worker 回應為準。</Text>
          <Text style={styles.helpText}>此連線設定需依目標 Android 機型與網路環境實測。</Text>
          <Text style={styles.label}>總部監控後台 QR Code</Text>
          <Pressable style={styles.outlineButton} onPress={props.onToggleHqQr}><Text style={styles.outlineButtonText}>{props.showHqQr ? "隱藏總部後台 QR Code" : "顯示總部後台 QR Code"}</Text></Pressable>
          {props.showHqQr ? <View style={styles.customerQrItem}><Text style={styles.customerQrTitle}>掃描開啟總部監控後台</Text>{QRCode && props.hqQrUrl !== "http://localhost:8080/hq-orangepos" ? <View style={styles.qrFrame}><QRCode value={props.hqQrUrl} size={160} color="#17211d" backgroundColor="#ffffff" /></View> : <Text style={styles.helpText}>{props.hqQrUrl === "http://localhost:8080/hq-orangepos" ? "尚未設定公開網域，也無法取得 LAN IP。請連上門市 Wi-Fi 後重試。" : "QR Code 元件載入中…"}</Text>}<Text selectable style={styles.qrUrl}>{props.hqQrUrl}</Text></View> : null}
        </> : null}
        {props.panelModules.printer ? <View style={extraStyles.moduleDetailCard}><Text style={styles.operationLabel}>出單機／標籤機</Text><Text style={styles.helpText}>藍牙、網口與 USB 的三張折疊設定卡可同時啟用多台印表機。</Text><Pressable style={styles.outlineButton} onPress={props.onOpenPrinterSettings}><Text style={styles.outlineButtonText}>前往印表機設定</Text></Pressable><Pressable style={styles.primaryButton} disabled={props.busy} onPress={() => props.onSaveModuleSettings("printer")}><Text style={styles.primaryButtonText}>儲存設定</Text></Pressable></View> : null}
        {props.panelModules.stealth ? <View style={extraStyles.moduleDetailCard}><Text style={styles.operationLabel}>深度隱形模式</Text><Text style={styles.helpText}>{props.settings.stealthModeEnabled ? "桌面啟動圖示已隱藏；可透過 op://88 深連結喚醒小助手。" : "桌面啟動圖示顯示中；啟用方塊會隱藏桌面圖示，op://88 深連結仍可開啟工程師面板。"}</Text><Pressable style={styles.primaryButton} disabled={props.busy} onPress={() => props.onSaveModuleSettings("stealth")}><Text style={styles.primaryButtonText}>儲存設定</Text></Pressable></View> : null}
        {props.panelModules.dual ? <>
          <View style={extraStyles.moduleDetailCard}>
            <Text style={styles.operationLabel}>雙機版（僅供橘點 POS 連線使用）</Text>
            <Text style={styles.helpText}>掃描同一 Wi‑Fi 網段 .1–.254 的 POS 主機 Port 8899（GET /api/lan/menu-sync），找到後記住 IP 並每 3 秒同步菜單與售完狀態；連續 2 次失敗會背景靜默重掃。</Text>
            <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.settings.lanPosEnabled === true }} onPress={() => props.onSettingsChange({ lanPosEnabled: props.settings.lanPosEnabled !== true })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>啟用跨機 Wi‑Fi 同步</Text><Text style={styles.outlineButtonText}>{props.settings.lanPosEnabled === true ? "開啟" : "關閉"}</Text></Pressable>
            <Text style={styles.helpText}>主機狀態：{lanStatusText}</Text>
            <Text style={styles.helpText}>跨機 Wi-Fi POS 主機 IP 位址</Text>
            <TextInput style={styles.input} value={props.settings.lanPosHostIp || ""} onChangeText={(value) => props.onSettingsChange({ lanPosHostIp: value.replace(/[^0-9.]/g, "").slice(0, 15) })} keyboardType="decimal-pad" placeholder="例如 192.168.1.50" autoCapitalize="none" />
            <Pressable style={[styles.secondaryWide, (lanScanBusy || lanStatus.scanning) && styles.disabledButton]} disabled={lanScanBusy || lanStatus.scanning} onPress={() => void scanLanPosHost()}><Text style={styles.secondaryText}>{lanScanBusy || lanStatus.scanning ? "正在掃描…" : "掃描／重新掃描 POS 主機"}</Text></Pressable>
            <Text style={styles.helpText}>可先選擇雙機模式並稍後設定資料夾或主機 IP；兩者都不會阻擋展開本卡片。</Text>
            <Pressable style={styles.primaryButton} disabled={props.busy} onPress={props.onSaveDualSettings}><Text style={styles.primaryButtonText}>儲存 POS 主機 IP 與雙機設定</Text></Pressable>
          </View>
          <Text style={styles.label}>POS 共享資料夾（Download/OrangePOS）</Text>
          <Text style={styles.helpText}>授權狀態：{props.folderUri && props.folderUri !== "selection-pending" ? "已保存資料夾授權" : "尚未授權"}。雙機模式會保留此 URI；Wi‑Fi 主機同步可同時使用，資料夾作為 SAF 備援。</Text>
          <Pressable style={styles.outlineButton} onPress={props.onChooseFolder}><Text style={styles.outlineButtonText}>授權 Download/OrangePOS 共用資料夾</Text></Pressable>
          {props.folderUri && props.folderUri !== "selection-pending" ? <Text numberOfLines={2} style={styles.uriText}>{props.folderUri}</Text> : null}
          <Pressable style={[styles.secondaryWide, !props.folderUri && styles.disabledButton]} onPress={props.onTestFolder} disabled={!props.folderUri || props.busy}><Text style={styles.secondaryText}>{props.busy ? "測試中…" : "一鍵測試讀取主系統菜單檔"}</Text></Pressable>
          {props.folderTest ? <Text style={styles.testResult}>{props.folderTest}</Text> : null}
        </> : null}
        <Text style={styles.label}>USB 隨身碟備份與換機還原</Text>
        <Pressable style={styles.outlineButton} onPress={props.onChooseBackupFolder}><Text style={styles.outlineButtonText}>{props.backupFolderUri && props.backupFolderUri !== "selection-pending" ? "已記住 USB 資料夾・重新選擇" : "選擇 USB 隨身碟資料夾"}</Text></Pressable>
        {props.backupFolderUri && props.backupFolderUri !== "selection-pending" ? <Text numberOfLines={2} style={styles.uriText}>{props.backupFolderUri}</Text> : null}
        <Text style={styles.helpText}>備份檔含 Tunnel Token 明文及最新本機菜單。舊手機的 POS 資料夾授權不會移轉，換機後需重新選取。</Text>
        <Pressable style={[styles.secondaryWide, (!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy) && styles.disabledButton]} onPress={props.onExportBackup} disabled={!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy}><Text style={styles.secondaryText}>{props.busy ? "處理中…" : "匯出設定備份至 USB 隨身碟"}</Text></Pressable>
        <Pressable style={[styles.secondaryWide, (!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy) && styles.disabledButton]} onPress={props.onRestoreBackup} disabled={!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy}><Text style={styles.secondaryText}>從 USB 隨身碟一鍵還原開通</Text></Pressable>
        {props.backupStatus ? <Text style={styles.testResult}>{props.backupStatus}</Text> : null}
        <Text style={styles.label}>總部秘密 BCC 備份信箱（僅工程師可見）</Text><TextInput style={styles.input} value={props.settings.hqBackupEmail || ""} onChangeText={(value) => props.onSettingsChange({ hqBackupEmail: value.trim() })} keyboardType="email-address" autoCapitalize="none" autoCorrect={false} placeholder="輸入有效的總部備份 Email" />
        <Text style={styles.helpText}>此信箱由 Android 原生 SecretVault 加密保存；留白或地址無效時不會加入密件收件人，也不會顯示 BCC 郵件標頭。</Text>
        <View style={styles.engineerActions}><Pressable style={styles.secondaryButton} onPress={props.onClose}><Text style={styles.secondaryText}>取消</Text></Pressable><Pressable style={styles.primaryCompact} onPress={props.onSave}><Text style={styles.primaryButtonText}>儲存並啟動</Text></Pressable></View>
      </ScrollView>
      <NativeWebView
        ref={clipboardWebView}
        source={{ html: "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body></body></html>" }}
        originWhitelist={["*"]}
        javaScriptEnabled
        onLoadEnd={() => setClipboardWebViewReady(true)}
        onMessage={handleClipboardMessage}
        scrollEnabled={false}
        style={{ width: 1, height: 1, opacity: 0 }}
      />
    </View>
  </Modal>;
}

function GeneralSettingsModal(props: {
  visible: boolean; onClose: () => void; autoAcceptOrders: boolean; setAutoAcceptOrders: (value: boolean) => void;
  printerSettings: PrinterSettings; setPrinterSettings: (updater: (current: PrinterSettings) => PrinterSettings) => void;
  invoicePrinterSettings: InvoicePrinterSettings; setInvoicePrinterSettings: (updater: (current: InvoicePrinterSettings) => InvoicePrinterSettings) => void;
  settings: EngineerConfig; onSettingsChange: (patch: Partial<EngineerConfig>) => void;
  onSavePrinterSettings: () => Promise<boolean>; onTestProfile: (profile: PrinterProfile) => Promise<void>;
  onTestInvoicePrinter: () => Promise<void>; onTestDeliveryPrinter: () => Promise<void>;
}) {
  const [expandedId, setExpandedId] = useState<PrinterProfile["id"] | null>(null);
  const [scanningId, setScanningId] = useState<PrinterProfile["id"] | null>(null);
  const [devices, setDevices] = useState<Record<string, PrinterDevice[]>>({});
  const [status, setStatus] = useState<Record<string, string>>({});
  const [testBusy, setTestBusy] = useState<string | null>(null);
  const [enabledProfiles, setEnabledProfiles] = useState<PrinterProfile[]>(props.printerSettings.profiles || emptyPrinterProfiles());
  const [invoiceExpanded, setInvoiceExpanded] = useState(false);
  const [invoiceScanning, setInvoiceScanning] = useState(false);
  const [invoiceDevices, setInvoiceDevices] = useState<PrinterDevice[]>([]);
  const [invoiceStatus, setInvoiceStatus] = useState("");
  const [invoiceTestBusy, setInvoiceTestBusy] = useState(false);
  const [deliveryExpanded, setDeliveryExpanded] = useState(false);
  const [deliveryScanning, setDeliveryScanning] = useState(false);
  const [deliveryDevices, setDeliveryDevices] = useState<PrinterDevice[]>([]);
  const [deliveryStatus, setDeliveryStatus] = useState("");
  const [deliveryTestBusy, setDeliveryTestBusy] = useState(false);
  useEffect(() => {
    const profiles = props.printerSettings.profiles || migratePrinterProfiles(props.printerSettings);
    setEnabledProfiles(profiles);
    if (props.visible && !props.printerSettings.profiles) props.setPrinterSettings((current) => ({ ...current, profiles }));
  }, [props.visible, props.printerSettings.profiles]);
  const profiles = props.printerSettings.profiles || enabledProfiles;
  const deliverySettings: DeliveryPrinterSettings = { ...DEFAULT_DELIVERY_PRINTER, ...(props.settings.deliveryPrinter || {}) };
  const updateDeliveryPrinter = (patch: Partial<DeliveryPrinterSettings>) => props.onSettingsChange({ deliveryPrinter: { ...deliverySettings, ...patch } });
  const profileOf = (id: PrinterProfile["id"]) => profiles.find((profile) => profile.id === id) || emptyPrinterProfiles().find((profile) => profile.id === id)!;
  const updateProfile = (id: PrinterProfile["id"], patch: Partial<PrinterProfile>) => {
    props.setPrinterSettings((current) => {
      const existing = current.profiles || migratePrinterProfiles(current);
      return { ...current, profiles: existing.map((profile) => profile.id === id ? { ...profile, ...patch } : profile) };
    });
  };
  const labels: Record<PrinterProfile["id"], string> = { bluetooth: "藍牙印表機（Bluetooth）", network: "網口印表機（TCP/IP）", usb: "USB 印表機（OTG）" };
  const selectedName = (profile: PrinterProfile) => profile.printerName || (profile.connection === "network" ? profile.host : profile.connection === "bluetooth-spp" ? profile.bluetoothAddress : profile.usbDeviceId);
  const scan = async (id: PrinterProfile["id"]) => {
    setScanningId(id);
    try {
      if (id === "network") {
        const result = await scanNetworkPrinters();
        setDevices((old) => ({ ...old, [id]: result.devices || [] }));
        setStatus((old) => ({ ...old, [id]: result.devices?.length ? `掃描完成（${result.subnet || "本機 /24"}）：找到 ${result.devices.length} 個 9100 埠回應裝置。` : `掃描完成（${result.subnet || "本機 /24"}），未找到 9100 埠回應裝置；也可手動輸入 IP。` }));
        return;
      }
      const result = id === "bluetooth" ? await listPairedPrinters() : await scanUsbPrinters();
      setDevices((old) => ({ ...old, [id]: result.devices || [] }));
      setStatus((old) => ({ ...old, [id]: result.devices?.length ? `找到 ${result.devices.length} 台裝置，選擇後會保存到此卡片。` : "未找到裝置；請配對藍牙或插入 USB 印表機後重試。" }));
    } catch (error) { setStatus((old) => ({ ...old, [id]: `搜尋失敗：${errorText(error)}` })); }
    finally { setScanningId(null); }
  };
  const selectDevice = async (id: PrinterProfile["id"], device: PrinterDevice) => {
    try {
      if (id === "usb" && !(await requestPrinterUsbPermission(device.id))) throw new Error("USB 權限未授予");
      updateProfile(id, id === "bluetooth" ? { bluetoothAddress: device.address || device.id, printerName: device.name } : { usbDeviceId: device.id, printerName: device.name });
      setStatus((old) => ({ ...old, [id]: `已選取 ${device.name}；請按「確認並收合」保存。` }));
    } catch (error) { setStatus((old) => ({ ...old, [id]: `設備權限失敗：${errorText(error)}` })); }
  };
  const saveAndCollapse = async (id: PrinterProfile["id"]) => {
    try { await props.onSavePrinterSettings(); setExpandedId(null); setStatus((old) => ({ ...old, [id]: "設定已保存。" })); }
    catch (error) { setStatus((old) => ({ ...old, [id]: `設定保存失敗：${errorText(error)}` })); }
  };
  const updateInvoicePrinter = (patch: Partial<InvoicePrinterSettings>) => props.setInvoicePrinterSettings((current) => ({ ...current, ...patch }));
  const scanInvoicePrinter = async () => {
    setInvoiceScanning(true);
    try {
      const connection = props.invoicePrinterSettings.connection;
      if (connection === "network") {
        const result = await scanNetworkPrinters();
        setInvoiceDevices(result.devices || []);
        setInvoiceStatus(result.devices?.length ? `區網找到 ${result.devices.length} 個 9100 埠回應裝置。` : "未找到網口設備；可手動輸入 IP 位址。");
      } else {
        const result = connection === "bluetooth-spp" ? await listPairedPrinters() : await scanUsbPrinters();
        setInvoiceDevices(result.devices || []);
        setInvoiceStatus(result.devices?.length ? `找到 ${result.devices.length} 台裝置，點選後只保存至電子發票印表機。` : "未找到設備；確認已配對藍牙或插入 USB 印表機。");
      }
    } catch (error) { setInvoiceStatus(`搜尋失敗：${errorText(error)}`); }
    finally { setInvoiceScanning(false); }
  };
  const selectInvoicePrinter = async (device: PrinterDevice) => {
    try {
      const connection = props.invoicePrinterSettings.connection;
      if (connection === "usb" && !(await requestPrinterUsbPermission(device.id))) throw new Error("USB 權限未授予");
      updateInvoicePrinter(connection === "network" ? { host: device.address || device.id, port: 9100, printerName: device.name } : connection === "usb" ? { usbDeviceId: device.id, printerName: device.name } : { bluetoothAddress: device.address || device.id, printerName: device.name });
      setInvoiceStatus(`已選取 ${device.name}；只保存至電子發票專用設定。`);
    } catch (error) { setInvoiceStatus(`設備權限失敗：${errorText(error)}`); }
  };
  const saveInvoicePrinter = async () => {
    try { await props.onSavePrinterSettings(); setInvoiceStatus("電子發票專用印表機設定已保存；一般出單機與標籤機未變更。"); }
    catch (error) { setInvoiceStatus(`保存失敗：${errorText(error)}`); }
  };
  const testInvoicePrinter = async () => {
    setInvoiceTestBusy(true);
    try { await props.onTestInvoicePrinter(); setInvoiceStatus("最近一張已開立發票已送至電子發票專用印表機；請核對實際出紙。 "); }
    catch (error) { setInvoiceStatus(`發票測試列印未送出：${errorText(error)}`); }
    finally { setInvoiceTestBusy(false); }
  };
  const scanDeliveryPrinter = async () => {
    setDeliveryScanning(true);
    try {
      if (deliverySettings.connection === "network") {
        const result = await scanNetworkPrinters();
        setDeliveryDevices(result.devices || []);
        setDeliveryStatus(result.devices?.length ? `區網找到 ${result.devices.length} 個 9100 埠回應裝置。` : "未找到網口設備；可手動輸入 IP 位址。");
      } else {
        const result = deliverySettings.connection === "bluetooth-spp" ? await listPairedPrinters() : await scanUsbPrinters();
        setDeliveryDevices(result.devices || []);
        setDeliveryStatus(result.devices?.length ? `找到 ${result.devices.length} 台裝置，選取後只保存至外送印表機設定。` : "未找到設備；請配對藍牙或插入 USB 印表機後重試。");
      }
    } catch (error) { setDeliveryStatus(`搜尋失敗：${errorText(error)}`); }
    finally { setDeliveryScanning(false); }
  };
  const selectDeliveryPrinter = async (device: PrinterDevice) => {
    try {
      if (deliverySettings.connection === "usb" && !(await requestPrinterUsbPermission(device.id))) throw new Error("USB 權限未授予");
      updateDeliveryPrinter(deliverySettings.connection === "network"
        ? { host: device.address || device.id, port: 9100, printerName: device.name }
        : deliverySettings.connection === "usb"
          ? { usbDeviceId: device.id, printerName: device.name }
          : { bluetoothAddress: device.address || device.id, printerName: device.name });
      setDeliveryStatus(`已選取 ${device.name}；請保存設定。`);
    } catch (error) { setDeliveryStatus(`設備權限失敗：${errorText(error)}`); }
  };
  const saveDeliveryPrinter = async () => {
    try { await props.onSavePrinterSettings(); setDeliveryStatus("外送平台實體印表機設定已保存，與內部出單機設定分開。"); }
    catch (error) { setDeliveryStatus(`保存失敗：${errorText(error)}`); }
  };
  const testDeliveryPrinter = async () => {
    setDeliveryTestBusy(true);
    try { await props.onSavePrinterSettings(); await props.onTestDeliveryPrinter(); setDeliveryStatus("外送測試收據已送至設定的實體印表機傳輸通道；請確認實際出紙。"); }
    catch (error) { setDeliveryStatus(`測試列印未送出：${errorText(error)}`); }
    finally { setDeliveryTestBusy(false); }
  };
  const renderCard = (id: PrinterProfile["id"]) => {
    const profile = profileOf(id);
    const name = selectedName(profile);
    const expanded = expandedId === id;
    return <View key={id} style={extraStyles.printerSummaryCard}>
      <View style={extraStyles.printerSummaryHeader}>
        <View style={{ flex: 1 }}><Text style={styles.operationLabel}>{labels[id]}</Text><Text style={styles.helpText}>{name ? `目前連接：${name}` : "尚未連接印表機"}・{profile.enabled ? "已啟用" : "未啟用"}</Text></View>
        <Pressable style={extraStyles.printerConfigureButton} onPress={() => setExpandedId(expanded ? null : id)}><Text style={styles.outlineButtonText}>{expanded ? "收合" : "設定／變更"}</Text></Pressable>
      </View>
      {expanded ? <View style={extraStyles.printerExpanded}>
        <Pressable accessibilityRole="switch" accessibilityState={{ checked: profile.enabled }} onPress={() => updateProfile(id, { enabled: !profile.enabled })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>啟用此印表機</Text><Text style={styles.outlineButtonText}>{profile.enabled ? "開啟" : "關閉"}</Text></Pressable>
        <Text style={styles.helpText}>用途（各卡片獨立設定）</Text><View style={extraStyles.modeChoiceRow}>{([{ id: "receipt", label: "收據小票" }, { id: "label", label: "TSPL 標籤貼紙" }] as const).map((choice) => <Pressable key={choice.id} onPress={() => updateProfile(id, { purpose: choice.id })} style={[extraStyles.modeChoice, profile.purpose === choice.id && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, profile.purpose === choice.id && extraStyles.modeChoiceTextActive]}>{choice.label}</Text></Pressable>)}</View>
        {id === "network" ? <><View style={extraStyles.printerAddressRow}><View style={{ flex: 1 }}><Text style={styles.helpText}>區網 IPv4 位址</Text><TextInput style={styles.input} value={profile.host} onChangeText={(value) => updateProfile(id, { host: value, printerName: "" })} autoCapitalize="none" autoCorrect={false} keyboardType="decimal-pad" placeholder="192.168.1.80" /></View><View style={extraStyles.portField}><Text style={styles.helpText}>Port</Text><TextInput style={styles.input} value={String(profile.port || 9100)} onChangeText={(value) => updateProfile(id, { port: Math.max(1, Math.min(65535, Number(value.replace(/\D/g, "")) || 9100)) })} keyboardType="number-pad" /></View></View><Pressable style={styles.outlineButton} disabled={scanningId === id} onPress={() => void scan(id)}><Text style={styles.outlineButtonText}>{scanningId === id ? "掃描本機區網 9100 中…" : "掃描區網 9100 印表機"}</Text></Pressable>{(devices[id] || []).map((device) => <Pressable key={device.id} onPress={() => { updateProfile(id, { host: device.address || device.id, port: 9100, printerName: device.name }); setStatus((old) => ({ ...old, [id]: `已選取 ${device.address || device.id}；請確認並保存。` })); }} style={[extraStyles.deviceChoice, profile.host === device.id && extraStyles.modeChoiceActive]}><Text style={extraStyles.deviceChoiceName}>{device.name}</Text><Text style={styles.helpText}>{device.address || device.id}:9100</Text></Pressable>)}</> : <>
          <Pressable style={styles.outlineButton} disabled={scanningId === id} onPress={() => void scan(id)}><Text style={styles.outlineButtonText}>{scanningId === id ? "搜尋設備中…" : id === "usb" ? "偵測 USB 設備並請求權限" : "搜尋已配對藍牙設備"}</Text></Pressable>
          {(devices[id] || []).map((device) => <Pressable key={device.id} onPress={() => void selectDevice(id, device)} style={[extraStyles.deviceChoice, selectedName(profile) === (device.address || device.id) && extraStyles.modeChoiceActive]}><Text style={extraStyles.deviceChoiceName}>{device.name}</Text><Text style={styles.helpText}>{device.address || device.id}{device.hasPermission === false ? "・需授權" : ""}</Text></Pressable>)}
        </>}
        {profile.purpose === "receipt" ? <>
          <Text style={styles.helpText}>收據紙寬／自動列印張數</Text><View style={extraStyles.modeChoiceRow}>{([58, 80] as const).map((width) => <Pressable key={width} onPress={() => updateProfile(id, { paperWidth: width })} style={[extraStyles.modeChoice, profile.paperWidth === width && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, profile.paperWidth === width && extraStyles.modeChoiceTextActive]}>{width} mm</Text></Pressable>)}<TextInput style={[styles.input, { flex: 0.5, minWidth: 65 }]} value={String(profile.copies)} onChangeText={(value) => updateProfile(id, { copies: Math.max(0, Math.min(5, Number(value.replace(/\D/g, "")) || 0)) })} keyboardType="number-pad" /></View>
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: profile.autoCut }} onPress={() => updateProfile(id, { autoCut: !profile.autoCut })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>自動切刀</Text><Text style={styles.outlineButtonText}>{profile.autoCut ? "開啟" : "關閉"}</Text></Pressable>
        </> : <><Text style={styles.helpText}>TSPL 標籤尺寸</Text><View style={extraStyles.modeChoiceRow}>{([40, 50] as const).map((width) => <Pressable key={width} onPress={() => updateProfile(id, { labelWidthMm: width })} style={[extraStyles.modeChoice, profile.labelWidthMm === width && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, profile.labelWidthMm === width && extraStyles.modeChoiceTextActive]}>{width} × 30 mm</Text></Pressable>)}</View></>}
        {status[id] ? <Text style={styles.testResult}>{status[id]}</Text> : null}
        <Pressable style={[styles.secondaryWide, testBusy === id && styles.disabledButton]} disabled={testBusy === id} onPress={() => { setTestBusy(id); void props.onTestProfile(profile).finally(() => setTestBusy(null)); }}><Text style={styles.secondaryText}>{testBusy === id ? "測試列印中…" : profile.purpose === "receipt" ? "測試列印小票" : "測試列印 TSPL 標籤"}</Text></Pressable>
        <Pressable style={styles.primaryButton} onPress={() => void saveAndCollapse(id)}><Text style={styles.primaryButtonText}>儲存設定並收合</Text></Pressable>
      </View> : null}
    </View>;
  };
  return <Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <View style={styles.safe}><ScrollView contentContainerStyle={styles.engineerPage} keyboardShouldPersistTaps="handled">
      <Text style={styles.eyebrow}>門市設定</Text><Text style={styles.setupTitle}>一般設定</Text>
      <View style={styles.operationsCard}><Text style={styles.operationTitle}>接單方式</Text><Text style={styles.helpText}>自動接單會依設定流程接受並出單；手動接單需在訂單卡按確認後才出單。</Text><View style={extraStyles.modeChoiceRow}>
        <Pressable accessibilityRole="button" accessibilityState={{ selected: props.autoAcceptOrders }} onPress={() => props.setAutoAcceptOrders(true)} style={[extraStyles.modeChoice, props.autoAcceptOrders && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, props.autoAcceptOrders && extraStyles.modeChoiceTextActive]}>自動接單（預設）</Text></Pressable>
        <Pressable accessibilityRole="button" accessibilityState={{ selected: !props.autoAcceptOrders }} onPress={() => props.setAutoAcceptOrders(false)} style={[extraStyles.modeChoice, !props.autoAcceptOrders && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, !props.autoAcceptOrders && extraStyles.modeChoiceTextActive]}>手動接單</Text></Pressable>
      </View></View>
      <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.printerSettings.showReceiptCategoryHeadings !== false }} onPress={() => props.setPrinterSettings((current) => ({ ...current, showReceiptCategoryHeadings: current.showReceiptCategoryHeadings === false }))} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>收據顯示分類標題</Text><Text style={styles.outlineButtonText}>{props.printerSettings.showReceiptCategoryHeadings === false ? "關閉" : "開啟"}</Text></Pressable>
      <Text style={[styles.helpText, { marginBottom: 8 }]}>預設開啟；設定會保存於本機，關閉時仍依菜單分類順序排列商品。</Text>
      {renderCard("bluetooth")}{renderCard("network")}{renderCard("usb")}
      <Text style={styles.helpText}>可同時啟用藍牙、網口與 USB 等多台裝置。傳輸成功不保證印表機實際出紙；請現場確認紙張、字碼及切刀。</Text>
      <View style={extraStyles.printerSummaryCard}>
        <View style={extraStyles.printerSummaryHeader}>
          <View style={{ flex: 1 }}><Text style={styles.operationLabel}>電子發票專用印表機</Text><Text style={styles.helpText}>{props.invoicePrinterSettings.printerName || (props.invoicePrinterSettings.connection === "network" ? props.invoicePrinterSettings.host : props.invoicePrinterSettings.connection === "usb" ? props.invoicePrinterSettings.usbDeviceId : props.invoicePrinterSettings.bluetoothAddress) || "尚未連接"}・{props.invoicePrinterSettings.enabled ? "已啟用" : "未啟用"}</Text></View>
          <Pressable style={extraStyles.printerConfigureButton} onPress={() => setInvoiceExpanded((value) => !value)}><Text style={styles.outlineButtonText}>{invoiceExpanded ? "收合" : "設定／變更"}</Text></Pressable>
        </View>
        {invoiceExpanded ? <View style={extraStyles.printerExpanded}>
          <Text style={styles.helpText}>本設定另存於 invoicePrinter，所有發票列印只使用此端點，不會路由至廚房或標籤印表機。</Text>
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.invoicePrinterSettings.enabled }} onPress={() => updateInvoicePrinter({ enabled: !props.invoicePrinterSettings.enabled })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>啟用電子發票專用印表機</Text><Text style={styles.outlineButtonText}>{props.invoicePrinterSettings.enabled ? "開啟" : "關閉"}</Text></Pressable>
          <Text style={styles.helpText}>連線方式</Text>
          <View style={extraStyles.modeChoiceRow}>{([{ connection: "bluetooth-spp", label: "藍牙 SPP" }, { connection: "usb", label: "USB／OTG" }, { connection: "network", label: "網口 TCP/IP" }] as const).map((option) => <Pressable key={option.connection} onPress={() => updateInvoicePrinter({ connection: option.connection, printerName: "" })} style={[extraStyles.modeChoice, props.invoicePrinterSettings.connection === option.connection && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, props.invoicePrinterSettings.connection === option.connection && extraStyles.modeChoiceTextActive]}>{option.label}</Text></Pressable>)}</View>
          {props.invoicePrinterSettings.connection === "network" ? <>
            <View style={extraStyles.printerAddressRow}><View style={{ flex: 1 }}><Text style={styles.helpText}>專用印表機 IPv4 位址</Text><TextInput style={styles.input} value={props.invoicePrinterSettings.host} onChangeText={(value) => updateInvoicePrinter({ host: value, printerName: "" })} autoCapitalize="none" autoCorrect={false} keyboardType="decimal-pad" placeholder="192.168.1.80" /></View><View style={extraStyles.portField}><Text style={styles.helpText}>Port</Text><TextInput style={styles.input} value={String(props.invoicePrinterSettings.port || 9100)} onChangeText={(value) => updateInvoicePrinter({ port: Math.max(1, Math.min(65535, Number(value.replace(/\D/g, "")) || 9100)) })} keyboardType="number-pad" /></View></View>
            <Pressable style={styles.outlineButton} disabled={invoiceScanning} onPress={() => void scanInvoicePrinter()}><Text style={styles.outlineButtonText}>{invoiceScanning ? "掃描區網印表機中…" : "掃描區網 9100 印表機"}</Text></Pressable>
            {invoiceDevices.map((device) => <Pressable key={device.id} onPress={() => void selectInvoicePrinter(device)} style={extraStyles.deviceChoice}><Text style={extraStyles.deviceChoiceName}>{device.name}</Text><Text style={styles.helpText}>{device.address || device.id}:9100</Text></Pressable>)}
          </> : <>
            <Pressable style={styles.outlineButton} disabled={invoiceScanning} onPress={() => void scanInvoicePrinter()}><Text style={styles.outlineButtonText}>{invoiceScanning ? "搜尋設備中…" : props.invoicePrinterSettings.connection === "usb" ? "偵測 USB 設備並請求權限" : "搜尋已配對藍牙設備"}</Text></Pressable>
            {invoiceDevices.map((device) => <Pressable key={device.id} onPress={() => void selectInvoicePrinter(device)} style={extraStyles.deviceChoice}><Text style={extraStyles.deviceChoiceName}>{device.name}</Text><Text style={styles.helpText}>{device.address || device.id}{device.hasPermission === false ? "・需授權" : ""}</Text></Pressable>)}
          </>}
          <Text style={styles.helpText}>證明聯紙寬</Text><View style={extraStyles.modeChoiceRow}>{([58, 80] as const).map((width) => <Pressable key={width} onPress={() => updateInvoicePrinter({ paperWidth: width })} style={[extraStyles.modeChoice, props.invoicePrinterSettings.paperWidth === width && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, props.invoicePrinterSettings.paperWidth === width && extraStyles.modeChoiceTextActive]}>{width} mm</Text></Pressable>)}</View>
          {invoiceStatus ? <Text style={styles.testResult}>{invoiceStatus}</Text> : null}
          <Text style={styles.helpText}>「測試」會補印最近一張真實已開立發票，不另開新票。需供應商回傳有效雙 QR 與條碼資料；ECPay Issue 若未回傳 POS 授權列印資料，系統會拒印而不造假。</Text>
          <Pressable style={[styles.secondaryWide, invoiceTestBusy && styles.disabledButton]} disabled={invoiceTestBusy} onPress={() => void testInvoicePrinter()}><Text style={styles.secondaryText}>{invoiceTestBusy ? "正在送印…" : "測試專用印表機（補印最近已開立發票）"}</Text></Pressable>
          <Pressable style={styles.primaryButton} onPress={() => void saveInvoicePrinter()}><Text style={styles.primaryButtonText}>保存電子發票印表機</Text></Pressable>
        </View> : null}
      </View>
      <View style={extraStyles.printerSummaryCard}>
        <View style={extraStyles.printerSummaryHeader}>
          <View style={{ flex: 1 }}><Text style={styles.operationLabel}>外送平台打印機（實體輸出設定）</Text><Text style={styles.helpText}>{deliverySettings.printerName || (deliverySettings.connection === "network" ? deliverySettings.host : deliverySettings.connection === "usb" ? deliverySettings.usbDeviceId : deliverySettings.bluetoothAddress) || "尚未連接"}・{deliverySettings.enabled ? "已啟用" : "未啟用"}</Text></View>
          <Pressable style={extraStyles.printerConfigureButton} onPress={() => setDeliveryExpanded((value) => !value)}><Text style={styles.outlineButtonText}>{deliveryExpanded ? "收合" : "設定／變更"}</Text></Pressable>
        </View>
        {deliveryExpanded ? <View style={extraStyles.printerExpanded}>
          <Text style={styles.helpText}>設定獨立儲存在 deliveryPrinter。實際訂單派送只適用於已可信辨識並進入小助手訂單流程的訂單；接收器 OCR 不會自行建立帳務。</Text>
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: deliverySettings.enabled }} onPress={() => updateDeliveryPrinter({ enabled: !deliverySettings.enabled })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>啟用外送平台實體印表機</Text><Text style={styles.outlineButtonText}>{deliverySettings.enabled ? "開啟" : "關閉"}</Text></Pressable>
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: deliverySettings.shareInvoicePrinter }} onPress={() => updateDeliveryPrinter({ shareInvoicePrinter: !deliverySettings.shareInvoicePrinter })} style={extraStyles.cutterToggle}><Text style={styles.operationLabel}>與電子發票專用打印機共用同一台出單機</Text><Text style={styles.outlineButtonText}>{deliverySettings.shareInvoicePrinter ? "共用" : "不共用"}</Text></Pressable>
          {deliverySettings.shareInvoicePrinter ? <Text style={styles.helpText}>勾選後使用上方電子發票印表機連線參數；電子發票本身的版模與列印流程不變。</Text> : <>
            <Text style={styles.helpText}>連線方式</Text>
            <View style={extraStyles.modeChoiceRow}>{([{ connection: "bluetooth-spp", label: "藍牙 SPP" }, { connection: "usb", label: "USB／OTG" }, { connection: "network", label: "網口 TCP/IP" }] as const).map((option) => <Pressable key={option.connection} onPress={() => updateDeliveryPrinter({ connection: option.connection, printerName: "" })} style={[extraStyles.modeChoice, deliverySettings.connection === option.connection && extraStyles.modeChoiceActive]}><Text style={[extraStyles.modeChoiceText, deliverySettings.connection === option.connection && extraStyles.modeChoiceTextActive]}>{option.label}</Text></Pressable>)}</View>
            {deliverySettings.connection === "network" ? <>
              <View style={extraStyles.printerAddressRow}><View style={{ flex: 1 }}><Text style={styles.helpText}>外送印表機 IPv4 位址</Text><TextInput style={styles.input} value={deliverySettings.host} onChangeText={(value) => updateDeliveryPrinter({ host: value, printerName: "" })} autoCapitalize="none" autoCorrect={false} keyboardType="decimal-pad" placeholder="192.168.1.80" /></View><View style={extraStyles.portField}><Text style={styles.helpText}>Port</Text><TextInput style={styles.input} value={String(deliverySettings.port || 9100)} onChangeText={(value) => updateDeliveryPrinter({ port: Math.max(1, Math.min(65535, Number(value.replace(/\D/g, "")) || 9100)) })} keyboardType="number-pad" /></View></View>
              <Pressable style={styles.outlineButton} disabled={deliveryScanning} onPress={() => void scanDeliveryPrinter()}><Text style={styles.outlineButtonText}>{deliveryScanning ? "掃描區網印表機中…" : "掃描區網 9100 印表機"}</Text></Pressable>
              {deliveryDevices.map((device) => <Pressable key={device.id} onPress={() => void selectDeliveryPrinter(device)} style={extraStyles.deviceChoice}><Text style={extraStyles.deviceChoiceName}>{device.name}</Text><Text style={styles.helpText}>{device.address || device.id}:9100</Text></Pressable>)}
            </> : <>
              <Pressable style={styles.outlineButton} disabled={deliveryScanning} onPress={() => void scanDeliveryPrinter()}><Text style={styles.outlineButtonText}>{deliveryScanning ? "搜尋設備中…" : deliverySettings.connection === "usb" ? "偵測 USB 設備並請求權限" : "搜尋已配對藍牙設備"}</Text></Pressable>
              {deliveryDevices.map((device) => <Pressable key={device.id} onPress={() => void selectDeliveryPrinter(device)} style={extraStyles.deviceChoice}><Text style={extraStyles.deviceChoiceName}>{device.name}</Text><Text style={styles.helpText}>{device.address || device.id}{device.hasPermission === false ? "・需授權" : ""}</Text></Pressable>)}
            </>}
          </>}
          {deliveryStatus ? <Text style={styles.testResult}>{deliveryStatus}</Text> : null}
          <Pressable style={styles.primaryButton} onPress={() => void saveDeliveryPrinter()}><Text style={styles.primaryButtonText}>保存外送印表機設定</Text></Pressable>
          <Pressable style={[styles.secondaryWide, deliveryTestBusy && styles.disabledButton]} disabled={deliveryTestBusy} onPress={() => void testDeliveryPrinter()}><Text style={styles.secondaryText}>{deliveryTestBusy ? "測試列印中…" : "測試列印外送收據"}</Text></Pressable>
        </View> : null}
      </View>
      <View style={styles.engineerActions}><Pressable style={styles.secondaryButton} onPress={props.onClose}><Text style={styles.secondaryText}>完成</Text></Pressable></View>
    </ScrollView></View>
  </Modal>;
}
const extraStyles = StyleSheet.create({
  businessHoursRow: { flexDirection: "row", alignItems: "flex-end", gap: 10, marginBottom: 4 },
  businessTimeField: { flex: 1 },
  businessHoursDash: { color: "#657169", fontSize: 21, paddingBottom: 8 },
  timeInput: { height: 46, borderRadius: 11, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "#FFFFFF", paddingHorizontal: 13, color: "#17211D", fontSize: 17, fontWeight: "700", fontVariant: ["tabular-nums"] },
  timePickerButton: { height: 46, borderRadius: 11, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "#FFFFFF", paddingHorizontal: 13, flexDirection: "row", alignItems: "center", justifyContent: "space-between" },
  timePickerValue: { color: "#17211D", fontSize: 17, fontWeight: "800", fontVariant: ["tabular-nums"] },
  timePickerIcon: { color: "#B74E2D", fontSize: 22, fontWeight: "800" },
  timePickerModal: { backgroundColor: "#FFFFFF", borderRadius: 20, padding: 20, width: "100%", maxWidth: 420 },
  timePickerColumns: { flexDirection: "row", alignItems: "center", justifyContent: "center", gap: 12, marginTop: 8 },
  timePickerColumn: { flex: 1, maxWidth: 120 },
  timePickerColumnTitle: { color: "#657169", fontSize: 12, fontWeight: "800", textAlign: "center", marginBottom: 5 },
  timePickerWheel: { height: 220, borderRadius: 12, backgroundColor: "#F7F9F7" },
  timePickerOption: { height: 44, alignItems: "center", justifyContent: "center", borderRadius: 9, marginHorizontal: 6, marginVertical: 1 },
  timePickerOptionActive: { backgroundColor: "#E7F5EC", borderWidth: 1, borderColor: "#A9D9BF" },
  timePickerOptionText: { color: "#536057", fontSize: 16, fontVariant: ["tabular-nums"] },
  timePickerOptionTextActive: { color: "#177447", fontSize: 18, fontWeight: "900" },
  timePickerColon: { color: "#17211D", fontSize: 25, fontWeight: "900", marginTop: 18 },
  timePickerPreview: { color: "#17211D", fontSize: 30, fontWeight: "900", fontVariant: ["tabular-nums"], textAlign: "center", marginTop: 12 },
  savedHint: { color: "#177447", fontSize: 13, fontWeight: "800", marginTop: 6 },
  dailyOpsCard: { marginTop: 14, padding: 12, borderRadius: 13, backgroundColor: "#F7FAF8", borderWidth: 1, borderColor: "#DDE9E1" },
  dailyOpsMetrics: { flexDirection: "row", gap: 10, marginTop: 8 },
  dailyOpsMetric: { flex: 1, minWidth: 0 },
  dailyOpsAmount: { color: "#177447", fontSize: 23, lineHeight: 30, fontWeight: "900", fontVariant: ["tabular-nums"] },
  dailyOpsCount: { color: "#17211D", fontSize: 23, lineHeight: 30, fontWeight: "900", fontVariant: ["tabular-nums"] },
  dailyOpsBreakdown: { color: "#55635A", fontSize: 11, lineHeight: 18, marginTop: 7 },
  dailyOpsActions: { flexDirection: "row", gap: 8, marginTop: 10 },
  dailyPrintButton: { flex: 1, minHeight: 46, paddingHorizontal: 10, borderRadius: 10, backgroundColor: "#E9673B", alignItems: "center", justifyContent: "center" },
  dailyReconcileButton: { minWidth: 110, minHeight: 46, paddingHorizontal: 12, borderRadius: 10, borderWidth: 1, borderColor: "#D9B5A7", backgroundColor: "#FFF8F4", alignItems: "center", justifyContent: "center" },
  dailyReconcileText: { color: "#A74627", fontSize: 13, fontWeight: "900" },
  dailyOpsDisclaimer: { color: "#8A512E", fontSize: 10, lineHeight: 15, fontWeight: "700", marginTop: 9 },
  moduleConsole: { backgroundColor: "#F2F6F3", borderWidth: 1, borderColor: "#DFE8E2", borderRadius: 14, padding: 12, marginBottom: 12 },
  moduleConsoleRow: { gap: 8, paddingVertical: 10, paddingRight: 5 },
  moduleTile: { width: 142, minHeight: 95, padding: 10, borderRadius: 12, borderWidth: 1, borderColor: "#DDE4DF", backgroundColor: "#FFFFFF" },
  moduleTileActive: { borderColor: "#55A879", backgroundColor: "#EFF9F2" },
  moduleCheck: { color: "#78837D", fontSize: 18, fontWeight: "900" },
  moduleCheckActive: { color: "#177447" },
  moduleTileTitle: { color: "#25312B", fontSize: 13, fontWeight: "900", marginTop: 4 },
  moduleTileDetail: { color: "#657169", fontSize: 10, lineHeight: 14, marginTop: 4 },
  moduleDetailCard: { padding: 12, marginTop: 13, borderRadius: 12, backgroundColor: "#F8FAF9", borderWidth: 1, borderColor: "#E2E8E4" },
  historyTop: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", gap: 6, flexWrap: "wrap" },
  historyMeta: { color: "#657169", fontSize: 12, lineHeight: 18, marginTop: 5 },
  orderItemList: { borderTopWidth: 1, borderTopColor: "#EDF0EE", marginTop: 10, paddingTop: 6 },
  orderItemRow: { flexDirection: "row", alignItems: "flex-start", justifyContent: "space-between", gap: 8, paddingVertical: 5 },
  orderItemCopy: { flex: 1 },
  orderItemName: { color: "#26342B", fontSize: 13, fontWeight: "700" },
  orderCustomization: { color: "#6D7971", fontSize: 11, lineHeight: 16, marginTop: 2 },
  orderItemPrice: { color: "#445149", fontSize: 12, fontWeight: "700" },
  historyTotalRow: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", borderTopWidth: 1, borderTopColor: "#EDF0EE", marginTop: 6, paddingTop: 8 },
  historyTotalLabel: { color: "#68736D", fontSize: 13, fontWeight: "700" },
  historyTotalValue: { color: "#17211D", fontSize: 18, fontWeight: "900" },
  cancelledStatus: { color: "#B42318" },
  pendingStatus: { color: "#B26A00", fontWeight: "900" },
  pendingActions: { flexDirection: "row", gap: 8, marginTop: 11 },
  acceptPendingButton: { flex: 1.35, minHeight: 46, borderRadius: 11, backgroundColor: "#1EA765", alignItems: "center", justifyContent: "center" },
  acceptPendingText: { color: "#FFFFFF", fontSize: 14, fontWeight: "900" },
  rejectPendingButton: { flex: 1, minHeight: 46, borderRadius: 11, backgroundColor: "#FFF0EF", borderWidth: 1, borderColor: "#F8D7D4", alignItems: "center", justifyContent: "center" },
  rejectPendingText: { color: "#B93632", fontSize: 14, fontWeight: "800" },
  orderActionRow: { flexDirection: "row", flexWrap: "wrap", gap: 7, marginTop: 10 },
  orderActionPrimary: { minHeight: 38, paddingHorizontal: 12, borderRadius: 9, backgroundColor: "#1EA765", alignItems: "center", justifyContent: "center" },
  orderActionPrimaryText: { color: "white", fontSize: 12, fontWeight: "800" },
  orderActionSecondary: { minHeight: 38, paddingHorizontal: 11, borderRadius: 9, backgroundColor: "#EFF2EF", alignItems: "center", justifyContent: "center" },
  orderActionText: { color: "#46534A", fontSize: 12, fontWeight: "800" },
  orderActionDanger: { minHeight: 38, paddingHorizontal: 11, borderRadius: 9, backgroundColor: "#FFF0EF", alignItems: "center", justifyContent: "center" },
  orderActionDangerText: { color: "#B42318", fontSize: 12, fontWeight: "800" },
  modeChoiceRow: { flexDirection: "row", flexWrap: "wrap", gap: 7, marginTop: 6, marginBottom: 3 },
  modeChoice: { minHeight: 40, paddingHorizontal: 11, borderRadius: 10, borderWidth: 1, borderColor: "#DDE4DF", backgroundColor: "#F8F9F8", alignItems: "center", justifyContent: "center" },
  modeChoiceActive: { borderColor: "#E99B7F", backgroundColor: "#FFF1E9" },
  modeChoiceText: { color: "#536057", fontSize: 12, fontWeight: "700" },
  modeChoiceTextActive: { color: "#B74E2D", fontWeight: "900" },
  printerAddressRow: { flexDirection: "row", gap: 9, alignItems: "flex-end", marginTop: 5 },
  portField: { width: 90 },
  deviceChoice: { borderWidth: 1, borderColor: "#E1E6E2", backgroundColor: "#FFFFFF", borderRadius: 11, padding: 11, marginTop: 7 },
  deviceChoiceName: { color: "#25312B", fontSize: 14, fontWeight: "800" },
  settingRow: { flexDirection: "row", gap: 12, alignItems: "flex-end", marginTop: 10 },
  paperWidthChoices: { flex: 1 },
  copiesField: { width: 120 },
  cutterToggle: { minHeight: 48, marginTop: 11, paddingHorizontal: 12, borderRadius: 11, borderWidth: 1, borderColor: "#E2E8E4", flexDirection: "row", alignItems: "center", justifyContent: "space-between" },
  receiptFooterInput: { height: 76, paddingTop: 12, textAlignVertical: "top" },
  reportSummary: { backgroundColor: "#FFFFFF", borderWidth: 1, borderColor: "#E2E8E4", borderRadius: 14, padding: 14, marginTop: 18 },
  reportMetric: { color: "#46534A", fontSize: 15, fontWeight: "700", marginTop: 8 },
  reportNet: { color: "#177447", fontSize: 19, fontWeight: "900", marginTop: 8 },
  reportRow: { backgroundColor: "#FFFFFF", borderWidth: 1, borderColor: "#E9EEEA", borderRadius: 12, padding: 12, marginBottom: 8 },
  reportRowTitle: { color: "#25312B", fontSize: 13, fontWeight: "800" },
  reportItem: { color: "#69746D", fontSize: 12, marginTop: 4 },
  printerSummaryCard: { backgroundColor: "#FFFFFF", borderWidth: 1, borderColor: "#E2E8E4", borderRadius: 14, padding: 14, marginTop: 12 },
  printerSummaryHeader: { flexDirection: "row", alignItems: "center", gap: 10 },
  printerConfigureButton: { minHeight: 40, paddingHorizontal: 12, borderRadius: 10, backgroundColor: "#FFF8F4", borderWidth: 1, borderColor: "#E2B9A9", alignItems: "center", justifyContent: "center" },
  printerExpanded: { borderTopWidth: 1, borderTopColor: "#EDF0EE", marginTop: 12, paddingTop: 10 },
});

const styles = StyleSheet.create({
  launchPage: { flex: 1, alignItems: "center", justifyContent: "center", paddingHorizontal: 28, backgroundColor: "#0B1120" },
  launchBadge: { width: 58, height: 58, borderRadius: 18, alignItems: "center", justifyContent: "center", marginBottom: 24, backgroundColor: "#F26A3D" },
  launchBadgeText: { color: "#FFFFFF", fontSize: 20, fontWeight: "900" },
  launchTitle: { color: "#FFFFFF", fontSize: 24, lineHeight: 34, fontWeight: "800", textAlign: "center" },
  launchStatus: { marginTop: 18, color: "#E5E7EB", fontSize: 15, lineHeight: 23, textAlign: "center" },
  launchNote: { marginTop: 12, color: "#AAB4C3", fontSize: 13, lineHeight: 20, textAlign: "center" },
  launchButton: { minHeight: 52, marginTop: 30, paddingHorizontal: 24, borderRadius: 14, alignItems: "center", justifyContent: "center", backgroundColor: "#F26A3D" },
  launchButtonText: { color: "#FFFFFF", fontSize: 16, fontWeight: "800" },
  fixedLinksCard: { backgroundColor: "white", borderRadius: 17, padding: 16, marginBottom: 20, borderWidth: 1, borderColor: "#E6EBE7" },
  fixedLinksTitle: { color: "#17211D", fontSize: 18, fontWeight: "800", marginBottom: 6 },
  fixedStatus: { fontSize: 12, lineHeight: 18, fontWeight: "700" },
  fixedStatusSuccess: { color: "#177447" }, fixedStatusError: { color: "#B42318" }, fixedStatusWaiting: { color: "#996515" },
  tunnelLogBox: { marginTop: 10, padding: 10, borderRadius: 10, backgroundColor: "#FFF4F2", borderWidth: 1, borderColor: "#F1D0CA" }, tunnelLogTitle: { color: "#9E342C", fontSize: 11, fontWeight: "800", marginBottom: 5 }, tunnelLogText: { color: "#5B302C", fontSize: 11, lineHeight: 16, fontFamily: Platform.OS === "android" ? "monospace" : undefined }, tunnelReconnectButton: { minHeight: 43, marginTop: 10, borderRadius: 11, alignItems: "center", justifyContent: "center", backgroundColor: "#FFF4EE", borderWidth: 1, borderColor: "#F3D0C2" }, tunnelReconnectText: { color: "#B84E2A", fontSize: 13, fontWeight: "800" },
  fixedLinkItem: { alignItems: "center", borderTopWidth: 1, borderTopColor: "#EEF1EF", marginTop: 12, paddingTop: 12, width: "100%" },
  operationsCard: { backgroundColor: "white", borderRadius: 17, padding: 16, marginBottom: 23, borderWidth: 1, borderColor: "#E6EBE7" }, operationTitleRow: { flexDirection: "row", alignItems: "center", justifyContent: "space-between" }, operationTitle: { color: "#17211D", fontSize: 18, fontWeight: "800" }, operationLocalTag: { color: "#A34B2A", fontSize: 11, fontWeight: "800", backgroundColor: "#FFF1E8", borderRadius: 8, paddingHorizontal: 8, paddingVertical: 4 }, operationHint: { color: "#78837D", fontSize: 12, lineHeight: 18 }, operationSwitchRow: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 12, paddingVertical: 13, marginTop: 12, borderTopWidth: 1, borderBottomWidth: 1, borderColor: "#EEF1EF" }, operationSwitchCopy: { flex: 1 }, operationLabel: { color: "#303B34", fontSize: 14, fontWeight: "800", marginBottom: 5 }, operationToggle: { width: 54, height: 31, borderRadius: 16, padding: 3, justifyContent: "center" }, operationToggleOff: { backgroundColor: "#1FA96B", alignItems: "flex-start" }, operationToggleOn: { backgroundColor: "#D92D20", alignItems: "flex-end" }, operationToggleKnob: { width: 25, height: 25, borderRadius: 13, backgroundColor: "white" }, operationToggleKnobOn: { backgroundColor: "white" }, weekdayRow: { flexDirection: "row", flexWrap: "wrap", gap: 7, marginTop: 5, marginBottom: 14 }, weekdayChip: { minWidth: "30%", minHeight: 38, paddingHorizontal: 8, borderRadius: 10, borderWidth: 1, borderColor: "#E0E6E2", backgroundColor: "#F6F7F6", alignItems: "center", justifyContent: "center" }, weekdayChipOpen: { borderColor: "#A9D9BF", backgroundColor: "#EAF7EF" }, weekdayText: { color: "#7A847E", fontSize: 12, fontWeight: "700" }, weekdayTextOpen: { color: "#177447" }, salesSummary: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 10, borderTopWidth: 1, borderColor: "#EEF1EF", paddingTop: 12 }, salesAmount: { color: "#17211D", fontSize: 23, fontWeight: "900", marginTop: 2 },
  safe: { flex: 1, backgroundColor: "#F5F6F4", paddingTop: Platform.OS === "android" ? (StatusBar.currentHeight ?? 24) : 0 },
  startupBanner: { paddingHorizontal: 16, paddingVertical: 10, backgroundColor: "#EAF4EE", borderBottomWidth: 1, borderBottomColor: "#D7E8DC" }, startupBannerError: { backgroundColor: "#FFF0F0", borderBottomColor: "#F1CACA" }, startupBannerText: { color: "#2F6D49", fontSize: 12, lineHeight: 17, fontWeight: "700" }, startupBannerErrorText: { color: "#B42318" }, boardPreview: { marginTop: 32, paddingTop: 20, borderTopWidth: 1, borderTopColor: "#E2E8E4" }, previewTitle: { color: "#17211D", fontSize: 20, fontWeight: "800", marginBottom: 12 },
  setupPage: { flexGrow: 1, justifyContent: "center", padding: 26, paddingTop: 50 }, brandMark: { width: 62, height: 62, borderRadius: 19, backgroundColor: "#F26A3D", alignItems: "center", justifyContent: "center", marginBottom: 24 }, brandMarkText: { color: "white", fontSize: 31, fontWeight: "900" }, eyebrow: { color: "#E16A43", fontWeight: "800", letterSpacing: 1.7, fontSize: 11, marginBottom: 10 }, setupTitle: { color: "#17211D", fontSize: 28, fontWeight: "800", marginBottom: 12 }, bodyText: { color: "#67716C", fontSize: 15, lineHeight: 23, marginBottom: 26 }, label: { color: "#28332D", fontWeight: "700", fontSize: 14, marginBottom: 8, marginTop: 15 }, input: { height: 52, borderRadius: 13, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "white", paddingHorizontal: 15, color: "#17211D", fontSize: 16 }, primaryButton: { minHeight: 56, borderRadius: 15, backgroundColor: "#EF6A3C", alignItems: "center", justifyContent: "center", marginTop: 18 }, primaryButtonText: { color: "white", fontSize: 16, fontWeight: "800" }, privacyNote: { marginTop: 25, textAlign: "center", color: "#87918B", fontSize: 12, lineHeight: 18 },
  deliveryStatusColumn: { paddingTop: 7, gap: 5 }, deliveryStatusRow: { flexDirection: "row", alignItems: "center", gap: 8, minHeight: 23 }, deliveryStatusText: { fontSize: 12, fontWeight: "800" }, deliveryStatusSuccess: { color: "#177447" }, deliveryStatusError: { color: "#B42318" }, headerControls: { flexDirection: "row", alignItems: "center", gap: 10, marginTop: 10 }, acceptModePanel: { flex: 1, minHeight: 57, backgroundColor: "#F7F8F7", borderRadius: 12, paddingHorizontal: 10, paddingVertical: 6, borderWidth: 1, borderColor: "#E7EBE8" }, acceptModeTitle: { color: "#68736D", fontSize: 10, fontWeight: "800", marginBottom: 3 }, acceptModeButtons: { flexDirection: "row", gap: 5 }, acceptModeButton: { flex: 1, minHeight: 31, borderRadius: 8, alignItems: "center", justifyContent: "center", backgroundColor: "#EEF1EF" }, acceptModeButtonActive: { backgroundColor: "#E6F6EC" }, acceptModeButtonManual: { backgroundColor: "#FFF1E8" }, acceptModeText: { color: "#5F6A64", fontSize: 11, fontWeight: "800" }, acceptModeTextActive: { color: "#167547" }, acceptModeTextManual: { color: "#B34E2A" }, settingsButton: { minHeight: 52, paddingHorizontal: 13, borderRadius: 12, backgroundColor: "#FFF8F4", borderWidth: 1, borderColor: "#F0D2C5", justifyContent: "center", alignItems: "center" }, settingsButtonText: { color: "#B74E2D", fontSize: 13, fontWeight: "800" }, header: { backgroundColor: "white", paddingHorizontal: 20, paddingTop: 12, paddingBottom: 16, borderBottomWidth: 1, borderBottomColor: "#E8ECE9" }, titleTapArea: { alignSelf: "flex-start", maxWidth: "100%" }, storeTitle: { color: "#17211D", fontSize: 22, fontWeight: "800" }, headerRow: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 8, minHeight: 30, marginTop: 10, paddingRight: 3 }, statusWrap: { flexDirection: "row", alignItems: "center", gap: 8, flexShrink: 1 }, led: { width: 10, height: 10, borderRadius: 5 }, ledOn: { backgroundColor: "#1FA96B" }, ledOff: { backgroundColor: "#E0A341" }, statusText: { color: "#5D6862", fontSize: 13, fontWeight: "600" }, countText: { color: "#647069", fontSize: 13, flexShrink: 0, includeFontPadding: false }, countNumber: { color: "#17211D", fontSize: 16, lineHeight: 22, fontWeight: "800", fontVariant: ["tabular-nums"], includeFontPadding: false }, qrButton: { height: 44, marginTop: 14, borderRadius: 12, backgroundColor: "#FFF4EE", borderWidth: 1, borderColor: "#F7D8CA", alignItems: "center", justifyContent: "center" }, qrButtonText: { color: "#C95731", fontWeight: "800", fontSize: 14 },
  board: { padding: 17, paddingBottom: 36 }, sectionHeading: { flexDirection: "row", alignItems: "center", gap: 9, marginBottom: 12, marginTop: 4 }, sectionTitle: { fontSize: 19, fontWeight: "800", color: "#17211D" }, badge: { minWidth: 25, height: 25, borderRadius: 13, backgroundColor: "#FCE8DF", alignItems: "center", justifyContent: "center", paddingHorizontal: 7 }, badgeText: { color: "#C95731", fontWeight: "800", fontSize: 13 }, emptyCard: { backgroundColor: "white", borderRadius: 17, padding: 26, alignItems: "center", borderWidth: 1, borderColor: "#E9EEEA" }, emptyIcon: { height: 44, width: 44, borderRadius: 22, backgroundColor: "#E8F7EF", color: "#1A9B60", fontSize: 24, lineHeight: 44, textAlign: "center", fontWeight: "800", marginBottom: 12 }, emptyTitle: { color: "#25312B", fontSize: 16, fontWeight: "800" }, emptyText: { marginTop: 7, color: "#839089", fontSize: 13 },
  orderCard: { backgroundColor: "white", borderRadius: 18, padding: 16, marginBottom: 14, borderWidth: 1, borderColor: "#E6EBE7", shadowColor: "#21382B", shadowOpacity: 0.05, shadowRadius: 10, elevation: 1 }, orderTop: { flexDirection: "row", justifyContent: "space-between", alignItems: "center" }, orderNumber: { color: "#D35F38", fontSize: 15, fontWeight: "800" }, orderTime: { color: "#657169", fontSize: 13, fontWeight: "700" }, phone: { color: "#17211D", fontSize: 23, fontWeight: "800", marginTop: 10, letterSpacing: 0.4 }, dashLine: { borderBottomWidth: 1, borderBottomColor: "#EDF0EE", borderStyle: "dashed", marginVertical: 13 }, lineRow: { flexDirection: "row", justifyContent: "space-between", gap: 10, paddingVertical: 4 }, lineName: { flex: 1, color: "#39463F", fontSize: 15 }, lineQuantity: { color: "#5B675F", fontSize: 15, fontWeight: "700" }, totalRow: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", borderTopWidth: 1, borderTopColor: "#EDF0EE", marginTop: 10, paddingTop: 12, marginBottom: 12 }, totalLabel: { color: "#68736D", fontSize: 14 }, totalValue: { color: "#17211D", fontSize: 21, fontWeight: "900" }, acceptButton: { minHeight: 64, borderRadius: 15, backgroundColor: "#1EA765", alignItems: "center", justifyContent: "center" }, acceptText: { color: "white", fontSize: 19, fontWeight: "900" }, rejectRow: { flexDirection: "row", gap: 9, marginTop: 10 }, rejectButton: { flex: 1, minHeight: 49, borderRadius: 13, backgroundColor: "#FFF0EF", alignItems: "center", justifyContent: "center", borderWidth: 1, borderColor: "#F8D7D4" }, rejectText: { color: "#C5453D", fontWeight: "800", fontSize: 15 }, blockButton: { flex: 1.5, minHeight: 49, borderRadius: 13, backgroundColor: "#FCE5E3", alignItems: "center", justifyContent: "center" }, blockText: { color: "#B93632", fontWeight: "800", fontSize: 14 }, noPrint: { textAlign: "center", fontSize: 11, color: "#909A94", marginTop: 10 },
  pendingActions: { flexDirection: "row", gap: 8, marginTop: 11 },
  acceptPendingButton: { flex: 1.35, minHeight: 46, borderRadius: 11, backgroundColor: "#1EA765", alignItems: "center", justifyContent: "center" },
  acceptPendingText: { color: "#FFFFFF", fontSize: 14, fontWeight: "900" },
  rejectPendingButton: { flex: 1, minHeight: 46, borderRadius: 11, backgroundColor: "#FFF0EF", borderWidth: 1, borderColor: "#F8D7D4", alignItems: "center", justifyContent: "center" },
  rejectPendingText: { color: "#B93632", fontSize: 14, fontWeight: "800" },
  historyHeading: { marginTop: 24 }, historyEmpty: { color: "#859089", fontSize: 14, paddingHorizontal: 3, paddingVertical: 5 }, historyCard: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 10, backgroundColor: "white", padding: 14, borderRadius: 14, borderWidth: 1, borderColor: "#E9EEEA", marginBottom: 9 }, historyMain: { flex: 1 }, historyOrderId: { color: "#344139", fontWeight: "700", fontSize: 14 }, historyStatus: { marginTop: 5, fontSize: 13, fontWeight: "700" }, preparingStatus: { color: "#3375C6" }, readyStatus: { color: "#149553" }, resendButton: { borderWidth: 1, borderColor: "#DDE4DF", borderRadius: 10, paddingHorizontal: 12, paddingVertical: 9 }, resendText: { color: "#59665E", fontSize: 12, fontWeight: "700" }, footer: { textAlign: "center", color: "#ADB5B0", fontSize: 11, marginTop: 18 },
  modalShade: { flex: 1, backgroundColor: "rgba(17,29,22,0.48)", alignItems: "center", justifyContent: "center", padding: 22 }, modalCard: { backgroundColor: "white", borderRadius: 20, padding: 21, width: "100%", maxWidth: 440 }, modalTitle: { fontSize: 21, fontWeight: "800", color: "#17211D" }, modalText: { color: "#6A756F", fontSize: 14, lineHeight: 21, marginTop: 8, marginBottom: 12 }, modalActions: { flexDirection: "row", justifyContent: "flex-end", gap: 9, marginTop: 16 }, primaryCompact: { minHeight: 45, paddingHorizontal: 19, borderRadius: 12, backgroundColor: "#EF6A3C", alignItems: "center", justifyContent: "center" }, secondaryButton: { minHeight: 45, paddingHorizontal: 17, borderRadius: 12, backgroundColor: "#F1F3F1", alignItems: "center", justifyContent: "center" }, secondaryText: { color: "#46534A", fontSize: 14, fontWeight: "800" }, engineerPage: { padding: 24, paddingBottom: 45 }, helpText: { color: "#8B948F", fontSize: 12, lineHeight: 18, marginTop: 8 }, outlineButton: { minHeight: 50, borderWidth: 1, borderColor: "#E2B9A9", backgroundColor: "#FFF8F4", borderRadius: 12, justifyContent: "center", alignItems: "center" }, outlineButtonText: { color: "#C95731", fontSize: 14, fontWeight: "800" }, uriText: { color: "#89938D", fontSize: 11, marginTop: 6 }, secondaryWide: { minHeight: 47, backgroundColor: "#EFF2EF", borderRadius: 12, justifyContent: "center", alignItems: "center", marginTop: 10 }, disabledButton: { opacity: 0.45 }, testResult: { color: "#39775A", fontSize: 13, lineHeight: 19, marginTop: 9 }, engineerActions: { flexDirection: "row", justifyContent: "flex-end", gap: 10, marginTop: 27 }, qrCard: { backgroundColor: "white", borderRadius: 20, padding: 18, width: "100%", maxWidth: 390, maxHeight: "90%", alignItems: "stretch" }, qrScroll: { flexGrow: 0, maxHeight: 430, width: "100%" }, customerQrList: { alignItems: "center", paddingBottom: 4 }, customerQrItem: { width: "100%", alignItems: "center", paddingVertical: 8, borderBottomWidth: 1, borderBottomColor: "#E8ECE9" }, customerQrTitle: { color: "#28332D", fontSize: 15, fontWeight: "800", textAlign: "center" }, qrFrame: { backgroundColor: "white", padding: 8, borderRadius: 14, marginVertical: 8 }, qrUrl: { color: "#67716C", fontSize: 11, textAlign: "center" },
});
