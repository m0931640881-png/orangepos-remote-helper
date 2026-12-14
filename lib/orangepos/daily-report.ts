import type { RemoteOrder } from "./native";

export type DailySourceKey = "uber" | "foodpanda" | "qr";
export type DailySourceTotals = { orderCount: number; amount: number };
export type DailyOperationsSummary = {
  date: string;
  orderCount: number;
  amount: number;
  sources: Record<DailySourceKey, DailySourceTotals>;
};

function taipeiDateKey(value: Date) {
  return new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Taipei",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).format(value);
}

function sourceForOrder(order: RemoteOrder): DailySourceKey | null {
  const source = (order.source || "").trim().toLowerCase();
  const label = (order.sourceLabel || "").toLowerCase();
  if (source === "uber" || source.includes("uber") || label.includes("uber eats")) return "uber";
  if (source === "foodpanda" || source.includes("foodpanda") || label.includes("foodpanda")) return "foodpanda";
  if (["remote", "instore_dinein", "instore_takeout"].includes(order.serviceMode || "") || ["qr_remote", "qr", "online"].includes(source)) return "qr";
  return null;
}

export function summarizeTodayOrders(orders: RemoteOrder[], now = new Date()): DailyOperationsSummary {
  const date = taipeiDateKey(now);
  const result: DailyOperationsSummary = {
    date,
    orderCount: 0,
    amount: 0,
    sources: {
      uber: { orderCount: 0, amount: 0 },
      foodpanda: { orderCount: 0, amount: 0 },
      qr: { orderCount: 0, amount: 0 },
    },
  };
  const seen = new Set<string>();
  for (const order of orders) {
    if (!order || !order.id || seen.has(order.id)) continue;
    seen.add(order.id);
    const status = String(order.status || "").toLowerCase();
    if (["rejected", "cancelled", "canceled", "voided", "void", "deleted"].includes(status)) continue;
    if (order.reprintFlag || order.historicalReprint || order.isTestOrder || /^(?:test|delivery-test)(?:[-_]|$)/i.test(order.id)) continue;
    const createdAt = order.createdAt == null ? NaN : new Date(order.createdAt).getTime();
    if (!Number.isFinite(createdAt) || taipeiDateKey(new Date(createdAt)) !== date) continue;
    const source = sourceForOrder(order);
    if (!source) continue;
    const amount = Number(order.total);
    if (!Number.isFinite(amount) || amount < 0) continue;
    result.orderCount += 1;
    result.amount += amount;
    result.sources[source].orderCount += 1;
    result.sources[source].amount += amount;
  }
  return result;
}
