import { requireNativeModule } from "expo-modules-core";
import { OrangePOSNative } from "./native";

export type PrinterConnection = "network" | "bluetooth-spp" | "usb";

export type PrinterTarget = {
  connection: PrinterConnection;
  host?: string;
  port?: number;
  bluetoothAddress?: string;
  usbDeviceId?: string;
  paperWidth?: number;
  mode?: string;
  fontMode?: "traditional-big5" | "simplified-gbk" | "utf8" | "raster";
};

export type PrinterDevice = {
  id: string;
  name: string;
  address?: string;
  vendorId?: number;
  productId?: number;
  hasPermission?: boolean;
};

type PrinterJob = { id: string; payload?: string; payloadBase64?: string; profile: PrinterTarget };
export type PrinterResult = { id: string; success: boolean; bytesWritten?: number; error?: string; warning?: string };
type PrinterModule = {
  getPairedBluetoothDevices(): Promise<{ devices: PrinterDevice[]; bluetoothEnabled?: boolean }>;
  scanUsbDevices(): Promise<{ devices: PrinterDevice[] }>;
  scanNetworkPrinters(): Promise<{ devices: PrinterDevice[]; port?: number; subnet?: string }>;
  requestUsbPermission(deviceId: string): Promise<boolean>;
  printBatch(jobs: PrinterJob[]): Promise<PrinterResult[]>;
};

let cached: PrinterModule | null = null;
function nativePrinter(): PrinterModule {
  if (!cached) cached = requireNativeModule<PrinterModule>("OrangePosPrinter");
  return cached;
}

export const listPairedPrinters = () => nativePrinter().getPairedBluetoothDevices();
export const scanUsbPrinters = () => nativePrinter().scanUsbDevices();
export const scanNetworkPrinters = () => nativePrinter().scanNetworkPrinters();
export const requestPrinterUsbPermission = (deviceId: string) => nativePrinter().requestUsbPermission(deviceId);
export const printRawBatch = async (jobs: PrinterJob[]): Promise<PrinterResult[]> => {
  if (jobs.length === 0) return [];
  try {
    const config = await OrangePOSNative.getEngineerConfig();
    if (config.printerModuleEnabled === false) return jobs.map(({ id }) => ({ id, success: false, error: "印表機模組已停用" }));
  } catch {
    return jobs.map(({ id }) => ({ id, success: false, error: "無法確認印表機模組狀態，已停止送印" }));
  }
  return nativePrinter().printBatch(jobs);
};

/** Send Android Canvas GS v 0 bytes through the existing, unchanged printer transport. */
export const printRasterBatch = async (jobs: { id: string; payload?: string; payloadBase64?: string; profile: PrinterTarget }[]): Promise<PrinterResult[]> => {
  if (jobs.some((job) => (!job.payloadBase64 && !job.payload) || (job.payloadBase64?.length ?? 0) > 5_600_000)) {
    return jobs.map(({ id }) => ({ id, success: false, error: "光柵列印資料無效或超過傳輸上限。" }));
  }
  return printRawBatch(jobs.map((job) => ({ ...job, profile: { ...job.profile, mode: "receipt", fontMode: job.payloadBase64 ? "raster" : "traditional-big5" } })));
};
