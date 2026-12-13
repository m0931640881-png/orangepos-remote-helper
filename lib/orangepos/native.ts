import { Platform } from "react-native";
import { requireNativeModule } from "expo-modules-core";

export type OrderStatus = "pending" | "preparing" | "ready" | "rejected";
export type OrderLine = {
  id?: string;
  itemId?: string;
  productId?: string;
  name: string;
  quantity: number;
  unitPrice: number;
  options?: string[];
  customizations?: { group: string; name: string; price: number }[];
};
export type RemoteOrder = {
  id: string;
  phone: string;
  deviceId?: string;
  pickupTime: string;
  status: OrderStatus;
  total: number;
  items: OrderLine[];
  createdAt?: number | string;
  updatedAt?: string;
  orderType?: string;
  source?: "UberEats" | "foodpanda" | "QR" | string;
  sourceType?: string;
  sourceLabel?: string;
  platformOrderId?: string;
  units?: number;
  snapshot?: Record<string, unknown>;
};
export type EngineerConfig = {
  cloudflareToken: string;
  folderUri: string;
  backupFolderUri?: string;
  storeName: string;
  publicUrl?: string;
  singleDeviceEnabled?: boolean;
  dualDeviceEnabled?: boolean;
  uberEatsEnabled?: boolean;
  foodpandaEnabled?: boolean;
};
export type DeliveryImportResult = { ok: boolean; order?: RemoteOrder; error?: string };
export type FolderPickerResult = { launched: boolean; suggestedFolder?: string; error?: string };
export type BackupResult = { ok: boolean; error?: string; detail?: string; fileName?: string; uri?: string; backupFolderUri?: string; storeName?: string; cloudflareToken?: string; publicUrl?: string; menuCategoryCount?: number; hasSharedFolderAccess?: boolean; singleDeviceEnabled?: boolean; dualDeviceEnabled?: boolean; uberEatsEnabled?: boolean; foodpandaEnabled?: boolean };
export type FolderTestResult = {
  ok: boolean;
  error?: string;
  uri?: string;
  displayName?: string;
  canRead?: boolean;
  canWrite?: boolean;
  menuFileFound?: boolean;
  menuReadable?: boolean;
};

type NativeOrangePOS = {
  startServer(): boolean;
  stopServer(): boolean;
  getPendingOrders(): RemoteOrder[];
  getOrderHistory(): RemoteOrder[];
  importDeliveryOrder(rawJson: string): DeliveryImportResult;
  acceptOrder(id: string): boolean;
  rejectOrder(id: string, blockPhone: boolean): boolean;
  setOrderStatus(id: string, status: Exclude<OrderStatus, "pending">): { ok: boolean; order?: RemoteOrder; error?: string };
  pickSharedFolder(): FolderPickerResult;
  pickUsbBackupFolder(): FolderPickerResult;
  exportBackupToUsb(): BackupResult;
  restoreBackupFromUsb(): BackupResult;
  testSharedFolder(): FolderTestResult;
  saveEngineerConfig(config: EngineerConfig): { saved: boolean; hasTunnelToken: boolean };
  getEngineerConfig(): EngineerConfig;
  getServerStatus(): boolean;
  openBatteryOptimizationSettings(): boolean;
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
  async startServer(): Promise<boolean> { return getNative()?.startServer() ?? false; },
  async stopServer(): Promise<boolean> { return getNative()?.stopServer() ?? false; },
  async getOrders(): Promise<RemoteOrder[]> { return getNative()?.getOrderHistory() ?? []; },
  async getPendingOrders(): Promise<RemoteOrder[]> { return getNative()?.getPendingOrders() ?? []; },
  async importDeliveryOrder(rawJson: string): Promise<DeliveryImportResult> { return getNative()?.importDeliveryOrder(rawJson) ?? { ok: false, error: "native_module_unavailable" }; },
  async acceptOrder(id: string): Promise<boolean> { return getNative()?.acceptOrder(id) ?? false; },
  async rejectOrder(id: string, blockPhone = false): Promise<boolean> { return getNative()?.rejectOrder(id, blockPhone) ?? false; },
  async setOrderStatus(id: string, status: Exclude<OrderStatus, "pending">) { return getNative()?.setOrderStatus(id, status) ?? { ok: false, error: "native_module_unavailable" }; },
  async pickSharedFolder(): Promise<FolderPickerResult> { return getNative()?.pickSharedFolder() ?? { launched: false, error: "native_module_unavailable" }; },
  async pickUsbBackupFolder(): Promise<FolderPickerResult> { return getNative()?.pickUsbBackupFolder() ?? { launched: false, error: "native_module_unavailable" }; },
  async exportBackupToUsb(): Promise<BackupResult> { return getNative()?.exportBackupToUsb() ?? { ok: false, error: "native_module_unavailable" }; },
  async restoreBackupFromUsb(): Promise<BackupResult> { return getNative()?.restoreBackupFromUsb() ?? { ok: false, error: "native_module_unavailable" }; },
  async testSharedFolder(): Promise<FolderTestResult> { return getNative()?.testSharedFolder() ?? { ok: false, error: "Android 原生模組尚未安裝，請先建置 APK。" }; },
  async saveEngineerConfig(config: EngineerConfig) { return getNative()?.saveEngineerConfig(config) ?? { saved: false, hasTunnelToken: false }; },
  async getEngineerConfig(): Promise<EngineerConfig> { return getNative()?.getEngineerConfig() ?? { cloudflareToken: "", folderUri: "", backupFolderUri: "", storeName: "橘點門市", publicUrl: "" }; },
  async getServerStatus(): Promise<boolean> { return getNative()?.getServerStatus() ?? false; },
  async openBatteryOptimizationSettings(): Promise<boolean> { return getNative()?.openBatteryOptimizationSettings() ?? false; },
};
