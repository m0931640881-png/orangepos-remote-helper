import AsyncStorage from "@react-native-async-storage/async-storage";
import type { PrinterSettings, RemoteOrder } from "./native";

const QUEUE_KEY = "orangepos-pending-print-queue-v1";
const MAX_QUEUE = 200;

export type PendingPrintEntry = {
  id: string;
  queuedAt: number;
  order: RemoteOrder;
  printer: PrinterSettings;
  storeName: string;
  reason: string;
};

export async function readPendingPrintQueue(): Promise<PendingPrintEntry[]> {
  try {
    const raw = await AsyncStorage.getItem(QUEUE_KEY);
    if (!raw) return [];
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((entry): entry is PendingPrintEntry => !!entry && typeof entry.id === "string" && !!entry.order && Array.isArray(entry.order.items) && !!entry.printer);
  } catch {
    return [];
  }
}

export async function enqueueFailedPrint(entry: Omit<PendingPrintEntry, "queuedAt">): Promise<PendingPrintEntry[]> {
  const queue = await readPendingPrintQueue();
  if (queue.some((item) => item.id === entry.id)) return queue;
  const next = [...queue, { ...entry, queuedAt: Date.now() }].slice(-MAX_QUEUE);
  await AsyncStorage.setItem(QUEUE_KEY, JSON.stringify(next));
  return next;
}

export async function removeQueuedPrint(id: string): Promise<PendingPrintEntry[]> {
  const next = (await readPendingPrintQueue()).filter((entry) => entry.id !== id);
  await AsyncStorage.setItem(QUEUE_KEY, JSON.stringify(next));
  return next;
}

export async function clearPendingPrintQueue(): Promise<void> {
  await AsyncStorage.removeItem(QUEUE_KEY);
}
