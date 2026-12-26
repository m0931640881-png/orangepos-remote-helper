import { Platform } from "react-native";
import { requireNativeModule } from "expo-modules-core";

export type OrderStatus = "pending" | "preparing" | "ready" | "rejected" | "cancelled" | "canceled";
export type OrderLine = {
  id?: string;
  itemId?: string;
  productId?: string;
  categoryId?: string;
  categoryName?: string;
  category?: string;
  name: string;
  quantity: number;
  unitPrice: number;
  printLabel?: boolean;
  isOrderExtra?: boolean;
  orderExtraId?: string;
  options?: string[];
  customizations?: { group: string; groupId?: string; name: string; optionId?: string; price: number; quantity?: number }[];
  choices?: ({ group?: string; name?: string; label?: string; price?: number } | string)[];
  modifiers?: { name: string; left?: number; top?: number }[];
  routeCategoryId?: string;
  routeMenuCategoryId?: string;
  routeCategoryName?: string;
  routeKitchenPrinterProfileId?: string;
  routePrintLabel?: boolean;
};
export type InvoiceRecord = { provider?: "amego" | "ecpay"; invoiceNumber?: string; issuedAt?: string; randomCode?: string; barcodeString?: string; leftQrString?: string; rightQrString?: string; invoiceHtml?: string; printError?: string; sellerTaxId?: string; buyerIdentifier?: string; totalAmount?: number; items?: Record<string, unknown>[]; remainingInvoiceCount?: number; [key: string]: unknown };
export type InvoiceTrackSummary = { code: string; category: number; automatic: boolean; status: number; remark?: string; start: string; end: string; validRange: boolean; totalBooklet: number; remaining?: number; nextNumber?: string };
export type InvoiceProviderSyncResult = { ok: boolean; provider?: "amego" | "ecpay"; environment?: "test" | "production"; status?: string; connectionVerified?: boolean; autoNumberingStatus?: string; message?: string; checkedAt?: string; settingsSaved?: boolean; trackCount?: number; activeAutomaticTrackCount?: number; year?: number; period?: number; tracks?: InvoiceTrackSummary[] };
export type InvoiceQuotaWarnings = { remaining: number; lowStock: boolean; periodChangeReminder: boolean; amegoUrl: string; ecpayUrl: string; provider?: "amego" | "ecpay"; environment?: "test" | "production"; connectionStatus?: string; connectionMessage?: string; connectionCheckedAt?: string; autoNumberingStatus?: string; trackCount?: number; trackSyncedAt?: string };
export type RemoteOrder = {
  id: string;
  phone: string;
  customerName?: string;
  pickupName?: string;
  name?: string;
  deviceId?: string;
  pickupTime: string;
  status: OrderStatus;
  total: number;
  items: OrderLine[];
  createdAt?: number | string;
  updatedAt?: string;
  source?: string;
  sourceType?: string;
  sourceLabel?: string;
  serviceMode?: "remote" | "instore_dinein" | "instore_takeout" | "delivery";
  clientRequestId?: string;
  orderNumber?: string;
  shortOrderId?: string;
  queueNumber?: string;
  platformOrderId?: string;
  cutleryRequired?: boolean;
  historicalReprint?: boolean;
  tableNumber?: string;
  carrierId?: string;
  invoiceType?: "paper" | "mobile_carrier" | "company" | "donation";
  buyerTaxId?: string;
  donationCode?: string;
  paymentStatus?: "unpaid" | "paid" | string;
  paid?: boolean;
  note?: string;
  ticketNumber?: string;
  isAdditionalOrder?: boolean;
  reprintFlag?: boolean;
  reprintTarget?: "local" | "host";
  reprintPrintSubmitted?: boolean;
  printed?: boolean;
  printSubmitted?: boolean;
  nativePrintPending?: boolean;
  isTestOrder?: boolean;
  units?: number;
  totalEstimated?: boolean;
  amountAvailable?: boolean;
  invoiceNumber?: string;
  invoiceStatus?: string;
  invoiceError?: string;
  invoice?: InvoiceRecord;
  invoiceHistory?: { invoiceNumber?: string; invoiceStatus?: string; invoice?: InvoiceRecord }[];
  invoiceIssueAttempt?: number;
  paidAmount?: number;
  changeAmount?: number;
  paymentMethod?: string;
  paidAt?: string;
  paymentReopenedAt?: string;
  buyerName?: string;
  buyerAddress?: string;
  buyerPhone?: string;
  buyerEmail?: string;
  sellerProfile?: { sellerName: string; taxId: string; address: string; telephone: string };
  capturedText?: string;
  rawAccessibilityNodes?: { text: string; left: number; top: number }[];
};
export type CheckoutResult = { ok: boolean; error?: string; warning?: string; order?: RemoteOrder; invoiceVoid?: { ok?: boolean; invoiceStatus?: string; error?: string } };
export type DeliveryImportResult = { ok: boolean; order?: RemoteOrder; error?: string };
export type OperationMode = "dual" | "single";
export type ModuleModes = { single: boolean; dual: boolean; uber: boolean; foodpanda: boolean };
export type PrintEngineMode = "auto" | "raster" | "big5";
export type PrinterPurpose = "receipt" | "kitchen" | "callNumber" | "label" | "invoice" | "both";
export type KitchenCutMode = "whole_order" | "per_item";
export type KitchenSmartSplitCategory = { id: string; name: string; kitchenKeywords: string; kitchenPrinterProfileId: string; printLabel: boolean };
export type KitchenSmartSplitSettings = { labelUsesComboSplit: boolean; categories: KitchenSmartSplitCategory[] };
export type PrinterProfile = {
  id: string;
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
  categoryIds?: string[];
  cutMode?: KitchenCutMode;
  rasterLabel?: boolean;
  labelWidthMm: 35 | 40 | 50;
  labelHeightMm: 25 | 30;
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
  printEngineMode?: PrintEngineMode;
  printerName?: string;
  labelPrinter?: LabelPrinterSettings;
  profiles?: PrinterProfile[];
  invoicePrinterMode?: "follow-main" | "dedicated";
  invoicePrinterProfileId?: string;
  smartSplit?: KitchenSmartSplitSettings;
};
export type LabelPrinterSettings = {
  connection: "network" | "bluetooth-spp" | "usb";
  host: string;
  port: number;
  bluetoothAddress: string;
  usbDeviceId: string;
  widthMm: 35 | 40 | 50;
  heightMm: 25 | 30;
  enabled: boolean;
  printerName?: string;
};
export type EngineerConfig = {
  cloudflareToken: string; folderUri: string; backupFolderUri?: string; storeName: string; publicUrl?: string;
  redirectServerUrl?: string; storeId?: string; latestTunnelUrl?: string;
  autoAcceptOrders?: boolean;
  autoPrint?: boolean;
  autoOpenDeliveryOrderDetails?: boolean;
  receiptCopies?: 1 | 2 | 3;
  ticketStartNumber?: number; voiceEnabled?: boolean; orderSoundEnabled?: boolean;
  orderSound?: "voice1" | "voice2" | "female" | "male_low" | "high_clear" | "doorbell" | "triple" | "chime" | "silent";
  tunnelReportStatus?: string; tunnelReportAt?: string; tunnelReportMessage?: string; tunnelLogTail?: string;
  uberCommissionRate?: number; foodpandaCommissionRate?: number;
  invoiceProvider?: "amego" | "ecpay"; invoiceEnvironment?: "test" | "production"; invoiceAutoIssue?: boolean;
  ecpayMerchantId?: string; ecpayHashKey?: string; ecpayHashIV?: string; amegoSellerTaxId?: string; amegoAppKey?: string;
  testEcpayMerchantId?: string; testEcpayHashKey?: string; testEcpayHashIV?: string; testAmegoSellerTaxId?: string; testAmegoAppKey?: string;
  testMofQrAesKey?: string; testInvoicePrefix?: string; testInvoiceNextNumber?: string; testInvoiceRemaining?: number;
  mofQrAesKey?: string; invoicePrefix?: string; invoiceNextNumber?: string; invoiceRemaining?: number;
  amegoInvoiceConnectionStatus?: string; amegoInvoiceConnectionMessage?: string; amegoInvoiceConnectionAt?: string; amegoInvoiceAutoNumberingStatus?: string; amegoInvoiceTrackCount?: number; amegoInvoiceTrackSyncedAt?: string;
  ecpayInvoiceConnectionStatus?: string; ecpayInvoiceConnectionMessage?: string; ecpayInvoiceConnectionAt?: string; ecpayInvoiceAutoNumberingStatus?: string; ecpayInvoiceTrackCount?: number;
  testAmegoInvoiceConnectionStatus?: string; testAmegoInvoiceConnectionMessage?: string; testAmegoInvoiceConnectionAt?: string; testAmegoInvoiceAutoNumberingStatus?: string; testAmegoInvoiceTrackCount?: number; testAmegoInvoiceTrackSyncedAt?: string;
  testEcpayInvoiceConnectionStatus?: string; testEcpayInvoiceConnectionMessage?: string; testEcpayInvoiceConnectionAt?: string; testEcpayInvoiceAutoNumberingStatus?: string; testEcpayInvoiceTrackCount?: number;
  bossEmail?: string; closingSendTime?: string; smtpHost?: string; smtpPort?: number; smtpUser?: string; smtpPassword?: string; smtpUseTls?: boolean;
  businessLicenseCode?: string;
  operationMode?: OperationMode; modes?: ModuleModes; deliveryBigOrderThreshold?: number; printer?: PrinterSettings; activated?: boolean;
  printerModuleEnabled?: boolean; invoiceModuleEnabled?: boolean; reconciliationModuleEnabled?: boolean; stealthModeEnabled?: boolean;
  staffOrderModuleEnabled?: boolean; quickInvoiceModuleEnabled?: boolean; eInvoiceModuleEnabled?: boolean;
  lanPosEnabled?: boolean; lanPosHostIp?: string; lanPosHostPort?: number;
  dualSafOrderEnabled?: boolean; dualWifiOrderEnabled?: boolean;
  lanPosStatus?: { enabled?: boolean; hostIp?: string; hostPort?: number; safAccess?: boolean; wifiOrderEnabled?: boolean; status?: string; lastSyncAt?: string; scanning?: boolean };
};
export type LicenseStatus = { machineCode: string; trialStartedAt: string; trialEndsAt: string; trialDaysRemaining: number; licensed: boolean; valid: boolean };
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
  menuApplied?: boolean;
  menuApplyError?: string;
  menuBytes?: number;
  menuCategoryCount?: number;
  menuProductCount?: number;
  menuGroupCount?: number;
};
export type RasterTemplateKind = "receipt" | "hold" | "kitchen" | "callNumber" | "label";
export type RasterRenderResult = { ok: boolean; payloadBase64?: string; bytes?: number; error?: string };
export type NativeDeliveryPrintResult = { ok: boolean; message?: string; error?: string };

type NativeOrangePOS = {
  startServer(): boolean;
  stopServer(): boolean;
  reconnectTunnel(): boolean;
  getPendingOrders(): RemoteOrder[];
  getOrderHistory(): RemoteOrder[];
  allocateDailyCallNumber(orderId: string): { date: string; number: string; reused?: boolean };
  resetDailyCallNumber(): { date: string; next: string };
  getPrintTemplates(): string;
  canEncodeTraditionalBig5(text: string): boolean;
  renderPrintTemplateRaster(kind: RasterTemplateKind, templateJson: string, documentJson: string, paperWidthMm: number, labelWidthMm: number, labelHeightMm: number): Promise<RasterRenderResult>;
  renderEInvoiceCertificateRaster(invoiceJson: string, sellerName: string, paperWidthMm: number): Promise<RasterRenderResult>;
  renderEcpayInvoiceHtmlRaster(invoiceHtmlUrl: string, paperWidthMm: number): Promise<RasterRenderResult>;
  getMenuEditorState(): string;
  createStaffOrder(rawJson: string): string;
  createQuickInvoice(rawJson: string): string;
  settleOrder(id: string, paymentJson: string): CheckoutResult;
  reopenPaidOrder(id: string, reason: string): CheckoutResult;
  saveMenuFromHelper(rawJson: string): string;
  importDeliveryOrder(rawJson: string): DeliveryImportResult;
  recordPrintedTestOrder(order: RemoteOrder): boolean;
  recordPrintedDeliveryOrder(order: RemoteOrder): RemoteOrder | null;
  printDeliveryReceipt(orderJson: string, printerSettingsJson: string, storeName: string, copies: number): Promise<NativeDeliveryPrintResult>;
  markReprintPrintSubmitted(id: string): boolean;
  acceptOrder(id: string): boolean;
  rejectOrder(id: string, blockPhone: boolean): boolean;
  setOrderStatus(id: string, status: Exclude<OrderStatus, "pending">): { ok: boolean; order?: RemoteOrder; error?: string; invoiceVoid?: { ok?: boolean; invoiceStatus?: string; error?: string } };
  pickSharedFolder(): FolderPickerResult;
  pickUsbBackupFolder(): FolderPickerResult;
  exportBackupToUsb(): BackupResult;
  restoreBackupFromUsb(): BackupResult;
  testSharedFolder(): FolderTestResult;
  syncSharedFolderMenu(): { ok: boolean; applied: boolean; status?: string; updatedAt?: number; error?: string };
  scanLanPosHost(): { enabled?: boolean; hostIp?: string; hostPort?: number; safAccess?: boolean; wifiOrderEnabled?: boolean; status?: string; lastSyncAt?: string; scanning?: boolean };
  getLanPosStatus(): { enabled?: boolean; hostIp?: string; hostPort?: number; safAccess?: boolean; wifiOrderEnabled?: boolean; status?: string; lastSyncAt?: string; scanning?: boolean };
  saveEngineerConfig(config: EngineerConfig): { saved: boolean; hasTunnelToken: boolean };
  previewOrderSound(sound: string): boolean;
  stopVoicePlayback(): boolean;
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
  notifyManualCapturePrintResult(platform: "uber" | "foodpanda", platformOrderId: string, success: boolean): boolean;
  claimLatestPrintedDeliverySnapshot(): DeliveryOrderSnapshot | null;
  releaseLatestPrintedDeliverySnapshotClaim(claimId: string): boolean;
  saveDeliveryCommissionRates(uberRate: number, foodpandaRate: number): { ok: boolean; error?: string; uberCommissionRate?: number; foodpandaCommissionRate?: number };
  exportDeliveryReportCsv(platform: "all" | "uber" | "foodpanda", fromDate: string, toDate: string, search: string): DeliveryReportExport;
  getLicenseStatus(): LicenseStatus;
  getInvoiceQuotaWarnings(): InvoiceQuotaWarnings;
  syncInvoiceProvider(): Promise<InvoiceProviderSyncResult>;
  openAccessibilitySettings(): boolean;
  openAppDetailsSettings(): boolean;
  isDeliveryAccessibilityEnabled(): boolean;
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
  async allocateDailyCallNumber(orderId: string): Promise<{ date: string; number: string; reused?: boolean }> { return getNative()?.allocateDailyCallNumber(orderId) ?? { date: "", number: "001" }; },
  async resetDailyCallNumber(): Promise<{ date: string; next: string }> { return getNative()?.resetDailyCallNumber() ?? { date: "", next: "001" }; },
  async getPrintTemplates(): Promise<string> { return getNative()?.getPrintTemplates() ?? "{}"; },
  async canEncodeTraditionalBig5(text: string): Promise<boolean> { return getNative()?.canEncodeTraditionalBig5(text) ?? false; },
  async renderPrintTemplateRaster(kind: RasterTemplateKind, template: Record<string, unknown>, document: Record<string, unknown>, paperWidthMm = 80, labelWidthMm = 40, labelHeightMm = 30): Promise<RasterRenderResult> {
    const native = getNative();
    if (!native) return { ok: false, error: "native_module_unavailable" };
    return native.renderPrintTemplateRaster(kind, JSON.stringify(template), JSON.stringify(document), paperWidthMm, labelWidthMm, labelHeightMm);
  },
  async renderEInvoiceCertificateRaster(invoice: InvoiceRecord, sellerName: string, paperWidthMm: 58 | 80): Promise<RasterRenderResult> {
    const native = getNative();
    if (!native) return { ok: false, error: "native_module_unavailable" };
    return native.renderEInvoiceCertificateRaster(JSON.stringify(invoice), sellerName, paperWidthMm);
  },
  async renderEcpayInvoiceHtmlRaster(invoiceHtmlUrl: string, paperWidthMm: 58 | 80): Promise<RasterRenderResult> {
    const native = getNative();
    if (!native) return { ok: false, error: "native_module_unavailable" };
    return native.renderEcpayInvoiceHtmlRaster(invoiceHtmlUrl, paperWidthMm);
  },
  async getMenuEditorState(): Promise<string> { return getNative()?.getMenuEditorState() ?? JSON.stringify({ ok: false, error: "native_module_unavailable" }); },
  async createStaffOrder(rawJson: string): Promise<string> { return getNative()?.createStaffOrder(rawJson) ?? JSON.stringify({ ok: false, error: "native_module_unavailable" }); },
  async createQuickInvoice(rawJson: string): Promise<string> { return getNative()?.createQuickInvoice(rawJson) ?? JSON.stringify({ ok: false, error: "native_module_unavailable" }); },
  async settleOrder(id: string, payment: Record<string, unknown>): Promise<CheckoutResult> { return getNative()?.settleOrder(id, JSON.stringify(payment)) ?? { ok: false, error: "native_module_unavailable" }; },
  async reopenPaidOrder(id: string, reason: string): Promise<CheckoutResult> { return getNative()?.reopenPaidOrder(id, reason) ?? { ok: false, error: "native_module_unavailable" }; },
  async saveMenuFromHelper(rawJson: string): Promise<string> { return getNative()?.saveMenuFromHelper(rawJson) ?? JSON.stringify({ ok: false, error: "native_module_unavailable" }); },
  async importDeliveryOrder(rawJson: string): Promise<DeliveryImportResult> { return getNative()?.importDeliveryOrder(rawJson) ?? { ok: false, error: "native_module_unavailable" }; },
  async recordPrintedTestOrder(order: RemoteOrder): Promise<boolean> { return getNative()?.recordPrintedTestOrder(order) ?? false; },
  async recordPrintedDeliveryOrder(order: RemoteOrder): Promise<RemoteOrder | null> { return getNative()?.recordPrintedDeliveryOrder(order) ?? null; },
  async printDeliveryReceipt(orderJson: string, printerSettingsJson: string, storeName: string, copies: number): Promise<NativeDeliveryPrintResult> {
    return getNative()?.printDeliveryReceipt(orderJson, printerSettingsJson, storeName, copies) ?? { ok: false, error: "native_module_unavailable" };
  },
  async markReprintPrintSubmitted(id: string): Promise<boolean> { return getNative()?.markReprintPrintSubmitted(id) ?? false; },
  async acceptOrder(id: string): Promise<boolean> { return getNative()?.acceptOrder(id) ?? false; },
  async rejectOrder(id: string, blockPhone = false): Promise<boolean> { return getNative()?.rejectOrder(id, blockPhone) ?? false; },
  async setOrderStatus(id: string, status: Exclude<OrderStatus, "pending">) { return getNative()?.setOrderStatus(id, status) ?? { ok: false, error: "native_module_unavailable" }; },
  async pickSharedFolder(): Promise<FolderPickerResult> { return getNative()?.pickSharedFolder() ?? { launched: false, error: "native_module_unavailable" }; },
  async pickUsbBackupFolder(): Promise<FolderPickerResult> { return getNative()?.pickUsbBackupFolder() ?? { launched: false, error: "native_module_unavailable" }; },
  async exportBackupToUsb(): Promise<BackupResult> { return getNative()?.exportBackupToUsb() ?? { ok: false, error: "native_module_unavailable" }; },
  async restoreBackupFromUsb(): Promise<BackupResult> { return getNative()?.restoreBackupFromUsb() ?? { ok: false, error: "native_module_unavailable" }; },
  async testSharedFolder(): Promise<FolderTestResult> { return getNative()?.testSharedFolder() ?? { ok: false, error: "Android 原生模組尚未安裝，請先建置 APK。" }; },
  async syncSharedFolderMenu(): Promise<{ ok: boolean; applied: boolean; status?: string; updatedAt?: number; error?: string }> { return getNative()?.syncSharedFolderMenu() ?? { ok: false, applied: false, error: "Android 原生模組尚未安裝。" }; },
  async scanLanPosHost() { return getNative()?.scanLanPosHost() ?? { enabled: false, hostIp: "", status: "native_module_unavailable", scanning: false }; },
  async getLanPosStatus() { return getNative()?.getLanPosStatus() ?? { enabled: false, hostIp: "", status: "native_module_unavailable", scanning: false }; },
  async saveEngineerConfig(config: EngineerConfig) { return getNative()?.saveEngineerConfig(config) ?? { saved: false, hasTunnelToken: false }; },
  async previewOrderSound(sound: string): Promise<boolean> { return getNative()?.previewOrderSound(sound) ?? false; },
  async stopVoicePlayback(): Promise<boolean> { return getNative()?.stopVoicePlayback() ?? false; },
  async previewDeliveryTestAlert(): Promise<boolean> { return getNative()?.previewDeliveryTestAlert() ?? false; },
  async getEngineerConfig(): Promise<EngineerConfig> { return getNative()?.getEngineerConfig() ?? { cloudflareToken: "", folderUri: "", backupFolderUri: "", storeName: "橘點門市", publicUrl: "", redirectServerUrl: "https://orangepos.orangepos-tw.workers.dev", storeId: "store01" }; },
  async getServerStatus(): Promise<boolean> { return getNative()?.getServerStatus() ?? false; },
  async getLanBaseUrl(): Promise<string> { return getNative()?.getLanBaseUrl() ?? ""; },
  async getLocalOperations(): Promise<LocalOperations> { return getNative()?.getLocalOperations() ?? { temporaryClosed: false, weeklyOpenDays: ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], businessHours: { open: "09:00", close: "21:00" }, todaySalesAmount: 0 }; },
  async saveLocalOperations(config: { temporaryClosed?: boolean; weeklyOpenDays?: string[]; businessHours?: { open: string; close: string } }): Promise<LocalOperations> { return getNative()?.saveLocalOperations(config) ?? { temporaryClosed: config.temporaryClosed ?? false, weeklyOpenDays: config.weeklyOpenDays ?? ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], businessHours: config.businessHours ?? { open: "09:00", close: "21:00" }, todaySalesAmount: 0 }; },
  async getDeliveryReport(platform: "all" | "uber" | "foodpanda", fromDate: string, toDate: string, search = ""): Promise<DeliveryReport> { return getNative()?.getDeliveryReport(platform, fromDate, toDate, search) ?? { ok: false, error: "native_module_unavailable", platform, fromDate, toDate }; },
  async getDeliverySnapshot(orderId: string): Promise<DeliveryOrderSnapshot | null> { return getNative()?.getDeliverySnapshot(orderId) ?? null; },
  async markDeliverySnapshotPrintSubmitted(orderId: string): Promise<boolean> { return getNative()?.markDeliverySnapshotPrintSubmitted(orderId) ?? false; },
  async markDeliverySnapshotPrintFailed(orderId: string): Promise<boolean> { return getNative()?.markDeliverySnapshotPrintFailed(orderId) ?? false; },
  async notifyManualCapturePrintResult(platform: "uber" | "foodpanda", platformOrderId: string, success: boolean): Promise<boolean> { return getNative()?.notifyManualCapturePrintResult(platform, platformOrderId, success) ?? false; },
  async claimLatestPrintedDeliverySnapshot(): Promise<DeliveryOrderSnapshot | null> { return getNative()?.claimLatestPrintedDeliverySnapshot() ?? null; },
  async releaseLatestPrintedDeliverySnapshotClaim(claimId: string): Promise<boolean> { return getNative()?.releaseLatestPrintedDeliverySnapshotClaim(claimId) ?? false; },
  async saveDeliveryCommissionRates(uberRate: number, foodpandaRate: number) { return getNative()?.saveDeliveryCommissionRates(uberRate, foodpandaRate) ?? { ok: false, error: "native_module_unavailable" }; },
  async exportDeliveryReportCsv(platform: "all" | "uber" | "foodpanda", fromDate: string, toDate: string, search = ""): Promise<DeliveryReportExport> { return getNative()?.exportDeliveryReportCsv(platform, fromDate, toDate, search) ?? { ok: false, error: "native_module_unavailable" }; },
  async getLicenseStatus(): Promise<LicenseStatus> { return getNative()?.getLicenseStatus() ?? { machineCode: "", trialStartedAt: "", trialEndsAt: "", trialDaysRemaining: 0, licensed: false, valid: false }; },
  async getInvoiceQuotaWarnings(): Promise<InvoiceQuotaWarnings> { return getNative()?.getInvoiceQuotaWarnings() ?? { remaining: -1, lowStock: false, periodChangeReminder: false, amegoUrl: "https://www.amego.tw/", ecpayUrl: "https://vendor.ecpay.com.tw/", connectionStatus: "unavailable", connectionMessage: "原生模組不可用。" }; },
  async syncInvoiceProvider(): Promise<InvoiceProviderSyncResult> { return getNative()?.syncInvoiceProvider() ?? { ok: false, status: "unavailable", message: "原生模組不可用，無法查詢供應商。" }; },
  async openAccessibilitySettings(): Promise<boolean> { return getNative()?.openAccessibilitySettings() ?? false; },
  async openAppDetailsSettings(): Promise<boolean> { return getNative()?.openAppDetailsSettings() ?? false; },
  async isDeliveryAccessibilityEnabled(): Promise<boolean> { return getNative()?.isDeliveryAccessibilityEnabled() ?? false; },
  async openBatteryOptimizationSettings(): Promise<boolean> { return getNative()?.openBatteryOptimizationSettings() ?? false; },
  async isIgnoringBatteryOptimizations(): Promise<boolean> { return getNative()?.isIgnoringBatteryOptimizations() ?? false; },
};
