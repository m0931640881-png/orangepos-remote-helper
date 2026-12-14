import type { RemoteOrder } from "./native";

export const ORDER_HISTORY_CACHE_KEY = "orangepos:order-history:v1";
export const LAST_PRINTED_ORDER_CACHE_KEY = "orangepos:last-printed-order:v1";

let previousHistoryPayload: string | null = null;

/** Mirror native history locally, retaining historical reprint cards while excluding test orders and unprinted captures. */
export async function cacheOrderHistory(orders: RemoteOrder[], lastPrintedOrder?: RemoteOrder): Promise<void> {
  const eligibleOrders = orders.filter((order) => {
    if (order.isTestOrder) return false;
    if (order.serviceMode === "delivery" && order.printSubmitted !== true) return false;
    return true;
  });
  const payload = JSON.stringify(eligibleOrders);
  const storage = (await import("@react-native-async-storage/async-storage")).default;
  if (previousHistoryPayload !== payload) {
    const existing = await storage.getItem(ORDER_HISTORY_CACHE_KEY);
    if (existing !== payload) await storage.setItem(ORDER_HISTORY_CACHE_KEY, payload);
    previousHistoryPayload = payload;
  }
  if (lastPrintedOrder) {
    await storage.setItem(LAST_PRINTED_ORDER_CACHE_KEY, JSON.stringify(lastPrintedOrder));
  }
}
