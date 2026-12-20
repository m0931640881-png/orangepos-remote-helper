import { Platform } from "react-native";
import { requireNativeModule } from "expo-modules-core";

export type OrderStatus = "pending" | "preparing" | "ready" | "rejected" | "cancelled" | "canceled";
export type OrderLine = {
  id?: string;
  itemId?: string;
  productId?: string;
  sourceProductId?: string;
  categoryId?: string;
  categoryName?: string;
  isPaidCustomization?: boolean;
  customizationGroup?: string;
  name: string;
  quantity: number;
  unitPrice: number;
  note?: string;
  printLabel?: boolean;
  isOrderExtra?: boolean;
  orderExtraId?: string;
  options?: string[];
  customizations?: { group: string; groupId?: string; name: string; optionId?: string; price: number; quantity?: number }[];
  choices?: ({ group?: string; name?: string; label?: string; price?: number } | string)[];
  modifiers?: { name: string; left?: number; top?: number }[];
};
export type RemoteOrder = {
  id: string;
  phone: string;
  customerName?: string;
  deviceId?: string;
  pickupTime: string;
  status: OrderStatus;
  total: number;
  items: OrderLine[];
  createdAt?: number | string;
  updatedAt?: string;
  source?: string;
  sourceLabel?: string;
  serviceMode?: "remote" | "instore_dinein" | "instore_takeout" | "delivery";
  platformOrderId?: string;
  cutleryRequired?: boolean;
  historicalReprint?: boolean;
  tableNumber?: string;
  carrierId?: string;
  note?: string;
  ticketNumber?: string;
  isAdditionalOrder?: boolean;
  reprintFlag?: boolean;
  reprintTarget?: "local" | "host";
  reprintPrintSubmitted?: boolean;
  printSubmitted?: boolean;
  nativePrintPending?: boolean;
  printDispatchFailed?: boolean;
  isTestOrder?: boolean;
  units?: number;
  totalEstimated?: boolean;
  amountAvailable?: boolean;
  autoCaptureEligible?: boolean;
  captureFingerprint?: string;
  capturedText?: string;
  rawAccessibilityNodes?: { text: string; left: number; top: number }[];
  invoiceStatus?: string;
  invoiceError?: string;
  invoicePrintStatus?: string;
  invoicePrintError?: string;
  invoice?: Record<string, unknown>;
};
export type DeliveryImportResult = { ok: boolean; order?: RemoteOrder; error?: string };
export type OperationMode = "dual" | "single";
export type ModuleModes = { single: boolean; dual: boolean; uber: boolean; foodpanda: boolean };
export type PrinterPurpose = "receipt" | "label" | "both";
export type PrinterProfile = {
  id: "bluetooth" | "network" | "usb";
  connection: "network" | "bluetooth-spp" | "usb";
  purpose: PrinterPurpose;
  enabled: boolean;
  host: string;
  port: number;
  bluetoothAddress: string;
  usbDeviceId: string;
  printerName?: string;
  paperWidth: 58 | 80;
  autoCut: boolean;
  copies: number;
  receiptHeader: string;
  receiptFooter: string;
  labelWidthMm: 40 | 50;
  labelHeightMm: 30;
};
export type PrinterSettings = {
  connection: "network" | "bluetooth-spp" | "usb";
  host: string;
  port: number;
  bluetoothAddress: string;
  usbDeviceId: string;
  paperWidth: 58 | 80;
  autoCut: boolean;
  copies: number;
  receiptHeader: string;
  receiptFooter: string;
  showReceiptCategoryHeadings?: boolean;
  printerName?: string;
  labelPrinter?: LabelPrinterSettings;
  profiles?: PrinterProfile[];
};
export type LabelPrinterSettings = {
  connection: "network" | "bluetooth-spp" | "usb";
  host: string;
  port: number;
  bluetoothAddress: string;
  usbDeviceId: string;
  widthMm: 40 | 50;
  heightMm: 30;
  enabled: boolean;
  printerName?: string;
};
export type InvoicePrinterSettings = {
  enabled: boolean;
  connection: "network" | "bluetooth-spp" | "usb";
  host: string;
  port: number;
  bluetoothAddress: string;
  usbDeviceId: string;
  printerName?: string;
  paperWidth: 58 | 80;
};
export type DeliveryPrinterSettings = {
  enabled: boolean;
  shareInvoicePrinter: boolean;
  connection: "network" | "bluetooth-spp" | "usb";
  host: string;
  port: number;
  bluetoothAddress: string;
  usbDeviceId: string;
  printerName?: string;
};
export type EngineerConfig = {
  cloudflareToken: string; folderUri: string; backupFolderUri?: string; storeName: string; publicUrl?: string;
  redirectServerUrl?: string; storeId?: string; latestTunnelUrl?: string;
  autoAcceptOrders?: boolean;
  ticketStartNumber?: number; orderSoundEnabled?: boolean; orderSound?: "voice1" | "voice2" | "doorbell" | "triple"; deliveryVoiceEnabled?: boolean;
  tunnelReportStatus?: string; tunnelReportAt?: string; tunnelReportMessage?: string; tunnelLogTail?: string;
  uberCommissionRate?: number; foodpandaCommissionRate?: number;
  invoiceProvider?: "amego" | "ecpay"; invoiceEnvironment?: "test" | "production"; invoiceAutoIssue?: boolean;
  ecpayMerchantId?: string; ecpayHashKey?: string; ecpayHashIV?: string; ecpaySellerTaxId?: string; amegoSellerTaxId?: string; amegoAppKey?: string; invoiceSellerAddress?: string;
  mofQrAesKey?: string; invoicePrefix?: string; invoiceNextNumber?: string; invoiceRemaining?: number;
  invoiceProductionPrefix?: string; invoiceProductionNextNumber?: string; invoiceProductionRemaining?: number;
  invoiceTestPrefix?: string; invoiceTestNextNumber?: string; invoiceTestRemaining?: number;
  bossEmail?: string; hqBackupEmail?: string; closingSendTime?: string; smtpHost?: string; smtpPort?: number; smtpUser?: string; smtpPassword?: string; smtpUseTls?: boolean;
  businessLicenseCode?: string;
  operationMode?: OperationMode; modes?: ModuleModes; deliveryBigOrderThreshold?: number; printer?: PrinterSettings; invoicePrinter?: InvoicePrinterSettings; deliveryPrinter?: DeliveryPrinterSettings; activated?: boolean;
  virtualPrinterBluetoothEnabled?: boolean; virtualPrinterTcpEnabled?: boolean; virtualPrinterIdentity?: "TM-m30-ORANGE" | "Star Micronics" | "CK710-UWB-ORANGE";
  ck710CloneProfile?: Record<string, unknown>;
  printerModuleEnabled?: boolean; invoiceModuleEnabled?: boolean; reconciliationModuleEnabled?: boolean; stealthModeEnabled?: boolean;
  lanPosEnabled?: boolean; lanPosHostIp?: string; lanPosStatus?: { enabled?: boolean; hostIp?: string; status?: string; lastSyncAt?: string; scanning?: boolean };
};
export type LicenseStatus = { machineCode: string; trialStartedAt: string; trialEndsAt: string; trialDaysRemaining: number; licensed: boolean; valid: boolean; permanent?: boolean; state?: "unlicensed" | "trial" | "expired" | "permanent" | "integrity_error" | "storage_error" };
export type LicenseActivationResult = { ok: boolean; error?: string; retryAfterSeconds?: number; status?: LicenseStatus };
export type DeliveryReportRow = {
  snapshotId: string; orderId: string; platformOrderId: string; platform: "uber" | "foodpanda";
  capturedAt: string; date: string; status: string; voided: boolean; originalAmount: number;
  grossImpact: number; commissionRate: number; commissionAmount: number; netAmount: number; items: OrderLine[];
};
export type DeliveryReport = {
  ok: boolean; error?: string; platform: "all" | "uber" | "foodpanda"; fromDate: string; toDate: string;
  rates?: { uber: number; foodpanda: number };
  totals?: { grossAmount: number; commissionAmount: number; netAmount: number; orderCount: number; voidedCount: number };
  orders?: DeliveryReportRow[];
  daily?: { date: string; grossAmount: number; commissionAmount: number; netAmount: number; orderCount: number; voidedCount: number }[];
  csv?: string;
};
export type DeliveryReportExport = { ok: boolean; error?: string; fileName?: string; uri?: string; rowCount?: number };
export type DeliveryOrderSnapshot = {
  snapshotId: string; orderId: string; platform: "uber" | "foodpanda"; platformOrderId: string;
  cutleryRequired?: boolean; historicalReprint?: boolean;
  capturedAt: string; capturedAtEpochMs: number; total: number; note?: string; items: OrderLine[];
  amountAvailable?: boolean; totalEstimated?: boolean;
  rawAccessibilityNodes?: { text: string; left: number; top: number }[]; capturedText?: string;
  printSubmitted?: boolean; printSubmittedAt?: string; nativePrintPending?: boolean; reprintClaimId?: string; reprintFlag?: boolean; isTestOrder?: boolean;
};
export type BluetoothPrinterBridgeStatus = {
  state: string; deviceName: string; error: string; receivedCount: number;
  lastConnectionAt: number; lastJobAt: number; latestJob?: Record<string, unknown> | null;
  actualBluetoothName?: string; bluetoothEnabled?: boolean; tcpEnabled?: boolean; tcpPort?: number; localIp?: string;
  sppListenerReady?: boolean; tcpListenerReady?: boolean; activeSppClients?: number; activeTcpClients?: number; activeConnectionCount?: number;
  epsonEnpcListening?: boolean; starSdpListening?: boolean; mdnsRegistered?: boolean; mdnsInstanceName?: string; ck710CloneProfile?: Record<string, unknown> | null;
  networkDiscoveryStarted?: boolean; discoveryError?: string;
};
export type ReceiptMenuCatalog = {
  categories: { id: string; name: string; sortOrder: number }[];
  products: { id: string; name: string; categoryId: string; categoryName: string; sortOrder: number }[];
};
export type LocalOperations = {
  temporaryClosed: boolean;
  weeklyOpenDays: string[];
  businessHours: { open: string; close: string };
  todaySalesAmount: number;
};
export type FolderPickerResult = { launched: boolean; suggestedFolder?: string; error?: string };
export type BackupResult = { ok: boolean; error?: string; detail?: string; fileName?: string; uri?: string; backupFolderUri?: string; storeName?: string; cloudflareToken?: string; publicUrl?: string; redirectServerUrl?: string; storeId?: string; menuCategoryCount?: number; hasSharedFolderAccess?: boolean };
export type FolderTestResult = {
  ok: boolean;
  error?: string;
  uri?: string;
  displayName?: string;
  canRead?: boolean;
  canWrite?: boolean;
  menuFileFound?: boolean;
  menuSourceFile?: string;
  menuReadable?: boolean;
  menuBytes?: number;
  menuCategoryCount?: number;
  menuProductCount?: number;
  menuGroupCount?: number;
};

type NativeOrangePOS = {
  startServer(): boolean;
  stopServer(): boolean;
  reconnectTunnel(): boolean;
  getPendingOrders(): RemoteOrder[];
  getOrderHistory(): RemoteOrder[];
  getMenuEditorState(): string;
  saveMenuFromHelper(rawJson: string): Promise<string>;
  importDeliveryOrder(rawJson: string): DeliveryImportResult;
  recordPrintedTestOrder(order: RemoteOrder): boolean;
  recordPrintedDeliveryOrder(order: RemoteOrder): RemoteOrder | null;
  markReprintPrintSubmitted(id: string): boolean;
  acceptOrder(id: string): boolean;
  rejectOrder(id: string, blockPhone: boolean): boolean;
  setOrderStatus(id: string, status: Exclude<OrderStatus, "pending">): { ok: boolean; order?: RemoteOrder; error?: string };
  pickSharedFolder(): FolderPickerResult;
  pickUsbBackupFolder(): FolderPickerResult;
  exportBackupToUsb(): BackupResult;
  restoreBackupFromUsb(): BackupResult;
  testSharedFolder(): FolderTestResult;
  scanLanPosHost(): { enabled?: boolean; hostIp?: string; status?: string; lastSyncAt?: string; scanning?: boolean };
  getLanPosStatus(): { enabled?: boolean; hostIp?: string; status?: string; lastSyncAt?: string; scanning?: boolean };
  saveEngineerConfig(config: EngineerConfig): { saved: boolean; hasTunnelToken: boolean };
  previewOrderSound(sound: string): boolean;
  previewDeliveryTestAlert(): boolean;
  getEngineerConfig(): EngineerConfig;
  getServerStatus(): boolean;
  getLanBaseUrl(): string;
  getLocalOperations(): LocalOperations;
  saveLocalOperations(config: { temporaryClosed?: boolean; weeklyOpenDays?: string[]; businessHours?: { open: string; close: string } }): LocalOperations;
  getDeliveryReport(platform: "all" | "uber" | "foodpanda", fromDate: string, toDate: string, search: string): DeliveryReport;
  getDeliverySnapshot(orderId: string): DeliveryOrderSnapshot | null;
  markDeliverySnapshotPrintSubmitted(orderId: string): boolean;
  markDeliverySnapshotPrintFailed(orderId: string): boolean;
  markInvoicePrintResult(id: string, status: string, error: string): boolean;
  claimInvoiceProofPrint(id: string): boolean;
  getOrderById(id: string): RemoteOrder | null;
  issueDeliveryInvoice(id: string): RemoteOrder | null;
  completeDeliveryCaptureDispatch(id: string): boolean;
  startBluetoothPrinterBridge(identity: string, bluetoothEnabled: boolean, tcpEnabled: boolean): { ok: boolean; state?: string; deviceName?: string; actualBluetoothName?: string; bluetoothEnabled?: boolean; tcpEnabled?: boolean; tcpPort?: number; error?: string; detail?: string };
  cloneCk710PrinterProtocol(): { ok: boolean; error?: string; detail?: string; udp?: Record<string, unknown>; tcp?: Array<Record<string, unknown>>; bluetooth?: Array<Record<string, unknown>>; applied?: Record<string, unknown> };
  stopBluetoothPrinterBridge(): boolean;
  getBluetoothPrinterBridgeStatus(): BluetoothPrinterBridgeStatus;
  getReceiptMenuCatalog(): ReceiptMenuCatalog;
  requestBluetoothPrinterDiscoverability(): { ok: boolean; durationSeconds?: number; userConfirmationRequired?: boolean; error?: string };
  claimLatestPrintedDeliverySnapshot(): DeliveryOrderSnapshot | null;
  releaseLatestPrintedDeliverySnapshotClaim(claimId: string): boolean;
  saveDeliveryCommissionRates(uberRate: number, foodpandaRate: number): { ok: boolean; error?: string; uberCommissionRate?: number; foodpandaCommissionRate?: number };
  exportDeliveryReportCsv(platform: "all" | "uber" | "foodpanda", fromDate: string, toDate: string, search: string): DeliveryReportExport;
  getLicenseStatus(): LicenseStatus;
  activateOfflineTrial(code: string): LicenseActivationResult;
  activatePermanentLicense(engineerPassword: string): LicenseActivationResult;
  getInvoiceQuotaWarnings(): { remaining: number; lowStock: boolean; periodChangeReminder: boolean; amegoUrl: string; ecpayUrl: string };
  openBatteryOptimizationSettings(): boolean;
  isIgnoringBatteryOptimizations(): boolean;
};

let moduleInstance: NativeOrangePOS | null = null;
function getNative(): NativeOrangePOS | null {
  if (Platform.OS !== "android") return null;
  if (!moduleInstance) {
    try {
      moduleInstance = requireNativeModule<NativeOrangePOS>("OrangePOSNative");
    } catch (error) {
      console.warn("OrangePOS native module is not available until an Android native build is installed.", error);
    }
  }
  return moduleInstance;
}

export const OrangePOSNative = {
  async isAvailable(): Promise<boolean> { return getNative() !== null; },
  async startServer(): Promise<boolean> { return getNative()?.startServer() ?? false; },
  async stopServer(): Promise<boolean> { return getNative()?.stopServer() ?? false; },
  async reconnectTunnel(): Promise<boolean> { return getNative()?.reconnectTunnel() ?? false; },
  async getOrders(): Promise<RemoteOrder[]> { return getNative()?.getOrderHistory() ?? []; },
  async getPendingOrders(): Promise<RemoteOrder[]> { return getNative()?.getPendingOrders() ?? []; },
  async getMenuEditorState(): Promise<string> { return getNative()?.getMenuEditorState() ?? JSON.stringify({ ok: false, error: "native_module_unavailable" }); },
  async saveMenuFromHelper(rawJson: string): Promise<string> { return getNative()?.saveMenuFromHelper(rawJson) ?? JSON.stringify({ ok: false, error: "native_module_unavailable" }); },
  async importDeliveryOrder(rawJson: string): Promise<DeliveryImportResult> { return getNative()?.importDeliveryOrder(rawJson) ?? { ok: false, error: "native_module_unavailable" }; },
  async recordPrintedTestOrder(order: RemoteOrder): Promise<boolean> { return getNative()?.recordPrintedTestOrder(order) ?? false; },
  async recordPrintedDeliveryOrder(order: RemoteOrder): Promise<RemoteOrder | null> { return getNative()?.recordPrintedDeliveryOrder(order) ?? null; },
  async markReprintPrintSubmitted(id: string): Promise<boolean> { return getNative()?.markReprintPrintSubmitted(id) ?? false; },
  async acceptOrder(id: string): Promise<boolean> { return getNative()?.acceptOrder(id) ?? false; },
  async rejectOrder(id: string, blockPhone = false): Promise<boolean> { return getNative()?.rejectOrder(id, blockPhone) ?? false; },
  async setOrderStatus(id: string, status: Exclude<OrderStatus, "pending">) { return getNative()?.setOrderStatus(id, status) ?? { ok: false, error: "native_module_unavailable" }; },
  async pickSharedFolder(): Promise<FolderPickerResult> { return getNative()?.pickSharedFolder() ?? { launched: false, error: "native_module_unavailable" }; },
  async pickUsbBackupFolder(): Promise<FolderPickerResult> { return getNative()?.pickUsbBackupFolder() ?? { launched: false, error: "native_module_unavailable" }; },
  async exportBackupToUsb(): Promise<BackupResult> { return getNative()?.exportBackupToUsb() ?? { ok: false, error: "native_module_unavailable" }; },
  async restoreBackupFromUsb(): Promise<BackupResult> { return getNative()?.restoreBackupFromUsb() ?? { ok: false, error: "native_module_unavailable" }; },
  async testSharedFolder(): Promise<FolderTestResult> { return getNative()?.testSharedFolder() ?? { ok: false, error: "Android 原生模組尚未安裝，請先建置 APK。" }; },
  async scanLanPosHost() { return getNative()?.scanLanPosHost() ?? { enabled: false, hostIp: "", status: "native_module_unavailable", scanning: false }; },
  async getLanPosStatus() { return getNative()?.getLanPosStatus() ?? { enabled: false, hostIp: "", status: "native_module_unavailable", scanning: false }; },
  async saveEngineerConfig(config: EngineerConfig) { return getNative()?.saveEngineerConfig(config) ?? { saved: false, hasTunnelToken: false }; },
  async previewOrderSound(sound: string): Promise<boolean> { return getNative()?.previewOrderSound(sound) ?? false; },
  async previewDeliveryTestAlert(): Promise<boolean> { return getNative()?.previewDeliveryTestAlert() ?? false; },
  async getEngineerConfig(): Promise<EngineerConfig> { return getNative()?.getEngineerConfig() ?? { cloudflareToken: "", folderUri: "", backupFolderUri: "", storeName: "橘點門市", publicUrl: "", redirectServerUrl: "https://orangepos.orangepos-tw.workers.dev", storeId: "store01", smtpHost: "smtp.gmail.com", virtualPrinterIdentity: "TM-m30-ORANGE", virtualPrinterBluetoothEnabled: false, virtualPrinterTcpEnabled: false }; },
  async getServerStatus(): Promise<boolean> { return getNative()?.getServerStatus() ?? false; },
  async getLanBaseUrl(): Promise<string> { return getNative()?.getLanBaseUrl() ?? ""; },
  async getLocalOperations(): Promise<LocalOperations> { return getNative()?.getLocalOperations() ?? { temporaryClosed: false, weeklyOpenDays: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], businessHours: { open: "09:00", close: "21:00" }, todaySalesAmount: 0 }; },
  async saveLocalOperations(config: { temporaryClosed?: boolean; weeklyOpenDays?: string[]; businessHours?: { open: string; close: string } }): Promise<LocalOperations> { return getNative()?.saveLocalOperations(config) ?? { temporaryClosed: config.temporaryClosed ?? false, weeklyOpenDays: config.weeklyOpenDays ?? ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], businessHours: config.businessHours ?? { open: "09:00", close: "21:00" }, todaySalesAmount: 0 }; },
  async getDeliveryReport(platform: "all" | "uber" | "foodpanda", fromDate: string, toDate: string, search = ""): Promise<DeliveryReport> { return getNative()?.getDeliveryReport(platform, fromDate, toDate, search) ?? { ok: false, error: "native_module_unavailable", platform, fromDate, toDate }; },
  async getDeliverySnapshot(orderId: string): Promise<DeliveryOrderSnapshot | null> { return getNative()?.getDeliverySnapshot(orderId) ?? null; },
  async markDeliverySnapshotPrintSubmitted(orderId: string): Promise<boolean> { return getNative()?.markDeliverySnapshotPrintSubmitted(orderId) ?? false; },
  async markDeliverySnapshotPrintFailed(orderId: string): Promise<boolean> { return getNative()?.markDeliverySnapshotPrintFailed(orderId) ?? false; },
  async startBluetoothPrinterBridge(identity: string, bluetoothEnabled = true, tcpEnabled = true) { return getNative()?.startBluetoothPrinterBridge(identity, bluetoothEnabled, tcpEnabled) ?? { ok: false, error: "native_module_unavailable" }; },
  async cloneCk710PrinterProtocol() { return getNative()?.cloneCk710PrinterProtocol() ?? { ok: false, error: "native_module_unavailable" }; },
  async stopBluetoothPrinterBridge(): Promise<boolean> { return getNative()?.stopBluetoothPrinterBridge() ?? false; },
  async getBluetoothPrinterBridgeStatus(): Promise<BluetoothPrinterBridgeStatus> { return getNative()?.getBluetoothPrinterBridgeStatus() ?? { state: "stopped", deviceName: "TM-m30-ORANGE", actualBluetoothName: "", bluetoothEnabled: false, tcpEnabled: false, tcpPort: 0, localIp: "", sppListenerReady: false, tcpListenerReady: false, activeSppClients: 0, activeTcpClients: 0, activeConnectionCount: 0, epsonEnpcListening: false, starSdpListening: false, mdnsRegistered: false, networkDiscoveryStarted: false, error: "native_module_unavailable", receivedCount: 0, lastConnectionAt: 0, lastJobAt: 0, latestJob: null }; },
  async getReceiptMenuCatalog(): Promise<ReceiptMenuCatalog> { return getNative()?.getReceiptMenuCatalog() ?? { categories: [], products: [] }; },
  async requestBluetoothPrinterDiscoverability() { return getNative()?.requestBluetoothPrinterDiscoverability() ?? { ok: false, error: "native_module_unavailable" }; },
  async markInvoicePrintResult(orderId: string, status: "submitted" | "failed" | "blocked_missing_qr", error = ""): Promise<boolean> { return getNative()?.markInvoicePrintResult(orderId, status, error) ?? false; },
  async claimInvoiceProofPrint(orderId: string): Promise<boolean> { return getNative()?.claimInvoiceProofPrint(orderId) ?? false; },
  async getOrderById(id: string): Promise<RemoteOrder | null> { return getNative()?.getOrderById(id) ?? null; },
  async issueDeliveryInvoice(id: string): Promise<RemoteOrder | null> { return getNative()?.issueDeliveryInvoice(id) ?? null; },
  async completeDeliveryCaptureDispatch(id: string): Promise<boolean> { return getNative()?.completeDeliveryCaptureDispatch(id) ?? false; },
  async claimLatestPrintedDeliverySnapshot(): Promise<DeliveryOrderSnapshot | null> { return getNative()?.claimLatestPrintedDeliverySnapshot() ?? null; },
  async releaseLatestPrintedDeliverySnapshotClaim(claimId: string): Promise<boolean> { return getNative()?.releaseLatestPrintedDeliverySnapshotClaim(claimId) ?? false; },
  async saveDeliveryCommissionRates(uberRate: number, foodpandaRate: number) { return getNative()?.saveDeliveryCommissionRates(uberRate, foodpandaRate) ?? { ok: false, error: "native_module_unavailable" }; },
  async exportDeliveryReportCsv(platform: "all" | "uber" | "foodpanda", fromDate: string, toDate: string, search = ""): Promise<DeliveryReportExport> { return getNative()?.exportDeliveryReportCsv(platform, fromDate, toDate, search) ?? { ok: false, error: "native_module_unavailable" }; },
  async getLicenseStatus(): Promise<LicenseStatus> { return getNative()?.getLicenseStatus() ?? { machineCode: "", trialStartedAt: "", trialEndsAt: "", trialDaysRemaining: 0, licensed: false, valid: false, state: "unlicensed" }; },
  async activateOfflineTrial(code: string): Promise<LicenseActivationResult> { return getNative()?.activateOfflineTrial(code) ?? { ok: false, error: "native_module_unavailable" }; },
  async activatePermanentLicense(engineerPassword: string): Promise<LicenseActivationResult> { return getNative()?.activatePermanentLicense(engineerPassword) ?? { ok: false, error: "native_module_unavailable" }; },
  async getInvoiceQuotaWarnings() { return getNative()?.getInvoiceQuotaWarnings() ?? { remaining: -1, lowStock: false, periodChangeReminder: false, amegoUrl: "https://www.amego.tw/", ecpayUrl: "https://vendor.ecpay.com.tw/" }; },
  async openBatteryOptimizationSettings(): Promise<boolean> { return getNative()?.openBatteryOptimizationSettings() ?? false; },
  async isIgnoringBatteryOptimizations(): Promise<boolean> { return getNative()?.isIgnoringBatteryOptimizations() ?? false; },
};
