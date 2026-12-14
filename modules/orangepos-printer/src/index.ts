import { requireOptionalNativeModule } from "expo";
import type { PrinterBatchJob, PrinterProfile } from "@/lib/pos/types";
import { preparePrinterBatch } from "@/lib/pos/printer-formatter";
import {
  toNativePrinterBatchJobs,
  type NativePrinterBatchJob,
  type PrinterFontMode,
} from "./bridge-payload";
export type { PrinterFontMode } from "./bridge-payload";

export type PrinterDevice = {
  id: string;
  name: string;
  address?: string;
  vendorId?: number;
  productId?: number;
  hasPermission?: boolean;
};
export type DeviceResult = { devices: PrinterDevice[]; bluetoothEnabled?: boolean };
export type SendResult = { bytesWritten: number; message: string };
export type PrinterBatchResult = {
  id: string;
  success: boolean;
  bytesWritten?: number;
  error?: string;
};
export type PrinterTarget =
  | { connection: "network"; host: string; port?: number }
  | { connection: "bluetooth-spp"; address: string }
  | { connection: "usb"; deviceId: string };
type PrinterNative = {
  getPairedBluetoothDevices(): Promise<DeviceResult>;
  scanUsbDevices(): Promise<DeviceResult>;
  requestUsbPermission(deviceId: string): Promise<boolean>;
  send(target: PrinterTarget, payloadBase64: string): Promise<SendResult>;
  printBatch(
    jobs: NativePrinterBatchJob[],
  ): Promise<PrinterBatchResult[]>;
};

const Native = requireOptionalNativeModule<PrinterNative>("OrangePosPrinter");
const getNative = () => {
  if (!Native)
    throw new Error(
      "原生出單模組未載入；請安裝含自訂原生模組的 Android build，Expo Go 不支援設備連線。",
    );
  return Native;
};
export const getPairedBluetoothDevices = () =>
  getNative().getPairedBluetoothDevices();
export const scanUsbDevices = () => getNative().scanUsbDevices();
export const requestUsbPermission = (deviceId: string) =>
  getNative().requestUsbPermission(deviceId);
const OPERATION_TIMEOUT_MS = 10_000;
const endpointTails = new Map<string, Promise<void>>();

function endpointKey(target: PrinterTarget): string {
  switch (target.connection) {
    case "network":
      return `network:${target.host.trim().toLowerCase()}:${target.port ?? 9100}`;
    case "bluetooth-spp":
      return `bluetooth:${target.address.trim().replace(/-/g, ":").toUpperCase()}`;
    case "usb":
      return `usb:${target.deviceId.trim()}`;
  }
}

function targetForProfile(profile: PrinterProfile): PrinterTarget {
  if (profile.connection === "network") {
    const host = profile.host?.trim();
    if (!host) throw new Error(`出單機「${profile.name}」尚未設定 IP 位址。`);
    return { connection: "network", host, port: profile.port ?? 9100 };
  }
  if (profile.connection === "bluetooth-spp") {
    const address = profile.bluetoothAddress?.trim();
    if (!address) throw new Error(`出單機「${profile.name}」尚未選擇藍牙設備。`);
    return { connection: "bluetooth-spp", address };
  }
  const deviceId = profile.usbDeviceId?.trim();
  if (!deviceId) throw new Error(`出單機「${profile.name}」尚未選擇 USB 設備。`);
  return { connection: "usb", deviceId };
}

function untilDeadline<T>(promise: Promise<T>, deadline: number): Promise<T> {
  const remaining = deadline - Date.now();
  if (remaining <= 0) return Promise.reject(new Error("列印作業或同端點等待逾時（10 秒）。"));
  let timer: ReturnType<typeof setTimeout> | undefined;
  return Promise.race([
    promise,
    new Promise<T>((_, reject) => {
      timer = setTimeout(() => reject(new Error("列印作業或同端點等待逾時（10 秒）；已釋放 bridge 鎖。")), remaining);
    }),
  ]).finally(() => {
    if (timer !== undefined) clearTimeout(timer);
  });
}

async function withPrinterOperationLock<T>(keys: string[], operation: () => Promise<T>): Promise<T> {
  const deadline = Date.now() + OPERATION_TIMEOUT_MS;
  const held: { key: string; tail: Promise<void>; release: () => void }[] = [];
  try {
    for (const key of [...new Set(keys)].sort()) {
      const previous = endpointTails.get(key) ?? Promise.resolve();
      let release = () => {};
      const gate = new Promise<void>((resolve) => { release = resolve; });
      const tail = previous.then(() => gate);
      endpointTails.set(key, tail);
      held.push({ key, tail, release });
      await untilDeadline(previous, deadline);
    }
    return await untilDeadline(Promise.resolve().then(operation), deadline);
  } finally {
    for (const { key, tail, release } of held.reverse()) {
      release();
      void tail.then(() => {
        if (endpointTails.get(key) === tail) endpointTails.delete(key);
      });
    }
  }
}

export const sendPrinterBytes = (target: PrinterTarget, payloadBase64: string) =>
  withPrinterOperationLock([endpointKey(target)], () => getNative().send(target, payloadBase64));

export const printPrinterBatch = async (
  jobs: PrinterBatchJob[],
): Promise<PrinterBatchResult[]> => {
  const endpointKeys = jobs.flatMap((job) => {
    try { return [endpointKey(targetForProfile(job.profile))]; }
    catch { return []; }
  });
  return withPrinterOperationLock(endpointKeys, async () => {
    const native = getNative();
    const { formatted, failures } = preparePrinterBatch(jobs);
    const transported = formatted.length
      ? await native.printBatch(toNativePrinterBatchJobs(formatted))
      : [];
    const resultsById = new Map(transported.map((result) => [result.id, result]));
    const failuresById = new Map(failures.map((failure) => [failure.id, failure.error]));
    return jobs.map((job) => {
      const result = resultsById.get(job.id);
      if (result) return result;
      return {
        id: job.id,
        success: false,
        error: failuresById.get(job.id) ?? "原生出單模組未回報此工作結果。",
      };
    });
  });
};
export const encodePrinterPayload = (bytes: Uint8Array) => {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 0x8000)
    binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return globalThis.btoa(binary);
};
