import type { RemoteOrder } from "./native";

const safe = (value: unknown) => String(value ?? "").replace(/[\u0000-\u001f\u007f]/g, "").trim();
const platformName = (order: RemoteOrder) => order.sourceLabel || (order.source === "UberEats" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : "QR 訂單");
const externalNumber = (order: RemoteOrder) => safe(order.platformOrderId || order.id);
const currency = (value: number) => `NT$${Math.round(Number(value) || 0)}`;

/** Text layout mirrors the requested eight-section thermal-receipt structure. Hardware printing requires a paired printer driver. */
export function buildDeliveryReceipt(order: RemoteOrder, storeName: string) {
  const created = order.createdAt ? new Date(order.createdAt).toLocaleString("zh-TW", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false }) : "時間未提供";
  const items = (Array.isArray(order.items) ? order.items : []).filter((item) => item && typeof item === "object");
  const rows = items.map((item) => {
    const name = safe(item.name);
    const amount = currency((Number(item.unitPrice) || 0) * (Number(item.quantity) || 0));
    const customizations = (Array.isArray(item.customizations) ? item.customizations : [])
      .filter((option) => option && typeof option === "object")
      .map((option) => `  ${safe(option.group)}${option.group ? "：" : ""}${safe(option.name)}`).filter((line) => line.trim().length > 2);
    return [`${name}  ×${item.quantity}  ${amount}`, ...customizations].join("\n");
  });
  const units = Number(order.units) || items.reduce((sum, item) => sum + (Number(item.quantity) || 0), 0);
  return [
    `      ${platformName(order)}`,
    `      單號：${externalNumber(order)}`,
    `時間：${created}`,
    "商品名稱                  數量      金額",
    "----------------------------------------",
    ...rows,
    "----------------------------------------",
    `應收金額：${currency(order.total)}　商品總數：${units}`,
    `門市：${safe(storeName)}`,
  ].join("\n");
}

/** Produces one human-readable label per unit, with split numbering; does not claim to print to a device. */
export function buildDeliveryLabels(order: RemoteOrder, storeName: string) {
  const lines: string[] = [];
  const shortId = externalNumber(order).slice(-4);
  const platform = platformName(order);
  const items = (Array.isArray(order.items) ? order.items : []).filter((item) => item && typeof item === "object");
  items.forEach((item) => {
    const qty = Math.max(0, Number(item.quantity) || 0);
    const options = (Array.isArray(item.customizations) ? item.customizations : [])
      .filter((option) => option && typeof option === "object")
      .map((option) => `${safe(option.group)}${option.group ? "：" : ""}${safe(option.name)}`).filter(Boolean);
    for (let index = 1; index <= qty; index += 1) {
      lines.push([
        `${platform}      單號:${shortId}`,
        "--------------------------------",
        safe(item.name),
        ...options.map((option) => `  ${option}`),
        currency(Number(item.unitPrice) || 0),
        "--------------------------------",
        `${safe(storeName)}      (${index}/${qty})`,
      ].join("\n"));
    }
  });
  return lines.join("\n\n===== 標籤分隔 =====\n\n");
}
