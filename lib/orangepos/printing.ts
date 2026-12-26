import { OrangePOSNative, type LabelPrinterSettings, type PrintEngineMode, type PrinterProfile, type PrinterSettings, type RasterTemplateKind, type RemoteOrder } from "./native";
import { printRasterBatch, printRawBatch, type PrinterTarget } from "./printer";
import type { DailyOperationsSummary } from "./daily-report";
import { normalizeKitchenSmartSplitSettings, resolveKitchenRoute as resolveSmartKitchenRoute, spansDistinctKitchenCategories, splitKitchenCombinationName, type KitchenRouteCategory as SmartKitchenRouteCategory } from "./kitchen-routing";
import { migratePrinterProfiles } from "./printer-profiles";

const DEFAULT_TEMPLATE_KINDS: RasterTemplateKind[] = ["receipt", "hold", "kitchen", "callNumber", "label"];
const CUT_WITH_FEED = "\n\u001b\u0064\u0006\u001d\u0056\u0000";
function systemTemplate(kind: RasterTemplateKind): Record<string, unknown> {
  return {
    enabled: true,
    cutMode: "whole_order",
    totalQuantity: true,
    itemDivider: false,
    dividerWidthRatio: 1,
    hideIfEmpty: true,
    modifierWrapMode: "whole_token",
    footerFreeText: "",
    blocks: [],
    customFields: [],
  };
}

function completeSystemTemplates(saved: Record<string, Record<string, unknown>>) {
  return Object.fromEntries(DEFAULT_TEMPLATE_KINDS.map((kind) => [kind, { ...systemTemplate(kind), ...(saved[kind] || {}) }])) as Record<RasterTemplateKind, Record<string, unknown>>;
}

function money(value: number) {
  return new Intl.NumberFormat("zh-TW", { style: "currency", currency: "TWD", maximumFractionDigits: 0 }).format(value || 0);
}

function orderNumber(id: string) {
  return id.slice(-3).toUpperCase();
}

function visibleOrderNumber(order: RemoteOrder) {
  return order.ticketNumber || (order.serviceMode === "delivery" ? order.platformOrderId || orderNumber(order.id) : orderNumber(order.id));
}

function charColumns(value: string) {
  return Array.from(value).reduce((sum, char) => sum + (char.codePointAt(0)! > 255 ? 2 : 1), 0);
}

function customizationEntries(item: RemoteOrder["items"][number]) {
  const sources: unknown[][] = [
    (item.customizations || []) as unknown[],
    (item.choices || []) as unknown[],
    (item.options || []) as unknown[],
    (item.modifiers || []) as unknown[],
  ];
  const result: { group: string; name: string; price: number }[] = [];
  const seen = new Set<string>();
  for (const source of sources) for (const entry of source) {
    const object = entry && typeof entry === "object" ? entry as { group?: unknown; name?: unknown; label?: unknown; price?: unknown } : null;
    const name = (typeof entry === "string" ? entry : String(object?.name ?? object?.label ?? "")).trim();
    if (!name) continue;
    const group = String(object?.group ?? "").trim();
    const key = `${group.toLowerCase()}\u001f${name.toLowerCase()}`;
    if (seen.has(key)) continue;
    seen.add(key);
    result.push({ group, name, price: typeof object?.price === "number" ? object.price : 0 });
  }
  return result;
}

export async function renderTemplateRasterPayload(
  kind: RasterTemplateKind,
  document: Record<string, unknown>,
  target: PrinterTarget,
  documentId: string,
  options: { paperWidthMm?: 58 | 80; labelWidthMm?: 35 | 40 | 50; labelHeightMm?: 25 | 30 } = {},
) {
  try {
    const parsed = JSON.parse(await OrangePOSNative.getPrintTemplates()) as Record<string, Record<string, unknown>>;
    const template = completeSystemTemplates(parsed || {})[kind];
    if (template.enabled === false) return { ok: false, id: `${documentId}-${kind}`, error: "此類版模已由總部停用。" };
    const rendered = await OrangePOSNative.renderPrintTemplateRaster(
      kind,
      template,
      document,
      options.paperWidthMm ?? target.paperWidth ?? 80,
      options.labelWidthMm ?? 40,
      options.labelHeightMm ?? 30,
    );
    if (!rendered.ok || !rendered.payloadBase64) return { ok: false, id: `${documentId}-${kind}`, error: rendered.error || "Canvas 版模渲染失敗。" };
    return { ok: true, id: `${documentId}-${kind}-raster`, payloadBase64: rendered.payloadBase64 };
  } catch (error) {
    return { ok: false, id: `${documentId}-${kind}`, error: error instanceof Error ? error.message : "點陣版模讀取或傳送失敗。" };
  }
}

export async function printTemplateRaster(
  kind: RasterTemplateKind,
  document: Record<string, unknown>,
  target: PrinterTarget,
  documentId: string,
  options: { paperWidthMm?: 58 | 80; labelWidthMm?: 35 | 40 | 50; labelHeightMm?: 25 | 30 } = {},
) {
  if (kind === "hold") {
    const nativePayload = nativeHoldText(document, options.paperWidthMm ?? target.paperWidth ?? 80);
    if (await canPrintNativeBig5(nativePayload)) {
      const jobs = [{ id: `${documentId}-hold-big5`, payload: nativePayload, profile: target }];
      if (document.autoCut === true) jobs.push({ id: `${documentId}-hold-cut`, payload: CUT_WITH_FEED, profile: target });
      return printRawBatch(jobs);
    }
  }
  const rendered = await renderTemplateRasterPayload(kind, document, target, documentId, options);
  if (!rendered.ok || !rendered.payloadBase64) return [{ id: rendered.id, success: false, error: rendered.error }];
  return printRasterBatch([{ id: rendered.id, payloadBase64: rendered.payloadBase64, profile: target }]);
}

function wrapReceiptLine(value: string, width: number) {
  const lines: string[] = [];
  let current = "";
  let columns = 0;
  for (const char of Array.from(value)) {
    const next = char.codePointAt(0)! > 255 ? 2 : 1;
    if (columns + next > width && current) { lines.push(current); current = ""; columns = 0; }
    current += char; columns += next;
  }
  if (current || !lines.length) lines.push(current);
  return lines;
}

function fitColumns(value: string, width: number) {
  let out = ""; let used = 0;
  for (const char of Array.from(value)) { const size = charColumns(char); if (used + size > width) break; out += char; used += size; }
  return { text: out, used };
}

function padColumns(value: string, width: number, align: "left" | "center" | "right" = "left") {
  const fitted = fitColumns(value, width); const rest = Math.max(0, width - fitted.used);
  const left = align === "right" ? rest : align === "center" ? Math.floor(rest / 2) : 0;
  return " ".repeat(left) + fitted.text + " ".repeat(rest - left);
}

function nativeCharWidth(char: string) {
  const code = char.codePointAt(0) ?? 0;
  if (/\p{Mark}|\p{Cf}/u.test(char) || (code >= 0xfe00 && code <= 0xfe0f) || (code >= 0xe0100 && code <= 0xe01ef)) return 0;
  return (code >= 0x1100 && code <= 0x11ff)
    || (code >= 0x2e80 && code <= 0xa4cf)
    || (code >= 0xac00 && code <= 0xd7a3)
    || (code >= 0xf900 && code <= 0xfaff)
    || (code >= 0xfe10 && code <= 0xfe6f)
    || (code >= 0xff01 && code <= 0xff60)
    || (code >= 0xffe0 && code <= 0xffe6)
    || (code >= 0x1f000 && code <= 0x1faff)
    || (code >= 0x2600 && code <= 0x27bf)
    || (code >= 0x20000 && code <= 0x3fffd) ? 2 : 1;
}

function nativeDisplayWidth(value: string) {
  return Array.from(value).reduce((sum, char) => sum + nativeCharWidth(char), 0);
}

function wrapNativeReceiptLine(value: string, width: number) {
  const lines: string[] = [];
  let current = "";
  let used = 0;
  for (const char of Array.from(value)) {
    const next = nativeCharWidth(char);
    if (used + next > width && current) { lines.push(current); current = ""; used = 0; }
    current += char;
    used += next;
  }
  if (current || !lines.length) lines.push(current);
  return lines;
}

function padNativeColumns(value: string, width: number, align: "left" | "center" | "right" = "left") {
  let text = "";
  let used = 0;
  for (const char of Array.from(value)) {
    const charWidth = nativeCharWidth(char);
    if (used + charWidth > width) break;
    text += char;
    used += charWidth;
  }
  const rest = Math.max(0, width - used);
  const left = align === "right" ? rest : align === "center" ? Math.floor(rest / 2) : 0;
  return " ".repeat(left) + text + " ".repeat(rest - left);
}

function wrapNativeWholeTokens(tokens: string[], width: number) {
  const lines: string[] = [];
  let current = "";
  for (const token of tokens) {
    const next = current ? `${current}、${token}` : token;
    if (current && nativeDisplayWidth(next) > width) { lines.push(current); current = token; }
    else current = next;
  }
  if (current) lines.push(current);
  return lines;
}

async function canPrintNativeBig5(text: string) {
  try { return await OrangePOSNative.canEncodeTraditionalBig5(text); } catch { return false; }
}

async function useNativeBig5(mode: PrintEngineMode | undefined, text: string) {
  if (mode === "big5") return true;
  if (mode === "raster") return false;
  return canPrintNativeBig5(text);
}

function receiptRow(name: string, quantity: string, amount: string, width: number) {
  const logicalWidth = Math.floor(width / 2); const nameWidth = Math.floor((width === 32 ? 15 : 25) / 2); const qtyWidth = 3; const amountWidth = logicalWidth - nameWidth - qtyWidth;
  const names = wrapReceiptLine(name, nameWidth);
  return names.map((line, index) => `${padColumns(line, nameWidth)}${padColumns(index === 0 ? quantity : "", qtyWidth, "center")}${index === 0 ? padColumns(amount, amountWidth, "right") : " ".repeat(amountWidth)}`);
}

type SelfOrderReceiptColumns = { logicalWidth: number; nameWidth: number; quantityWidth: number; amountWidth: number };

function selfOrderReceiptColumns(width: number, amounts: string[]): SelfOrderReceiptColumns {
  const logicalWidth = Math.floor(width / 2);
  const quantityWidth = width === 32 ? 3 : 4;
  const minimumAmountWidth = width === 32 ? 5 : 7;
  const requestedAmountWidth = Math.max(minimumAmountWidth, ...amounts.map(charColumns));
  const amountWidth = Math.min(logicalWidth - quantityWidth - 1, requestedAmountWidth);
  return { logicalWidth, nameWidth: logicalWidth - quantityWidth - amountWidth, quantityWidth, amountWidth };
}

function selfOrderReceiptHeader(columns: SelfOrderReceiptColumns) {
  return `${padColumns("商品名稱", columns.nameWidth * 2)}${padColumns("數量", columns.quantityWidth * 2, "center")}${padColumns("金額", columns.amountWidth * 2, "right")}`;
}

function selfOrderReceiptItemRow(name: string, quantity: string, amount: string, columns: SelfOrderReceiptColumns) {
  return wrapReceiptLine(name, columns.nameWidth).map((line, index) =>
    `${padColumns(line, columns.nameWidth)}${padColumns(index === 0 ? quantity : "", columns.quantityWidth, "center")}${padColumns(index === 0 ? amount : "", columns.amountWidth, "right")}`,
  );
}

function selfOrderReceiptCountRow(units: number, columns: SelfOrderReceiptColumns) {
  const value = String(units);
  const label = "總數：";
  const quantityCenter = columns.nameWidth + columns.quantityWidth / 2;
  const valueStart = Math.max(0, Math.round(quantityCenter - charColumns(value) / 2));
  const labelStart = Math.max(0, valueStart - charColumns(label));
  return `${" ".repeat(labelStart)}${label}${" ".repeat(Math.max(0, valueStart - labelStart - charColumns(label)))}${value}`;
}

function cleanSelfOrderNote(value: string) {
  return value
    .replace(/【(?:遠端預約|現場點餐|追加訂單)】/gu, " ")
    .replace(/(^\s*|[;；,，\n|｜]\s*)(?:取餐人|聯絡電話|電話|預計取餐|預約取餐(?:時間)?|桌號)\s*[:：]\s*[^;；,，\n|｜]*/giu, "$1")
    .replace(/\bWorker\s*#\s*[A-Za-z0-9_-]+\b/gi, " ")
    .replace(/^\s*(?:整單)?備註\s*[:：]\s*/u, "")
    .replace(/^\s*\+[-=]{3,}\+\s*$/gm, "")
    .replace(/\+[-=─]{3,}\+/g, "")
    .replace(/^\s*[-=_]{3,}\s*$/gm, "")
    .replace(/[＊*★☆┌┐└┘├┤┬┴┼│─━═╔╗╚╝╠╣╦╩╬║╭╮╰╯|｜]/g, "")
    .replace(/^[\s,，;；|｜]+|[\s,，;；|｜]+$/g, "")
    .replace(/\s{2,}/g, " ")
    .trim();
}

function selfOrderDisplayNumber(order: RemoteOrder, fallback: string) {
  const supplied = String(order.ticketNumber || order.orderNumber || order.queueNumber || order.shortOrderId || "").trim();
  if (order.serviceMode === "instore_dinein" && order.tableNumber?.trim()) {
    const table = order.tableNumber.trim().replace(/\s*桌\s*$/, "");
    let numberPart = supplied.replace(/^內用\s*/i, "").trim();
    if (numberPart === table || numberPart === `${table}桌`) numberPart = "";
    else if (numberPart.startsWith(`${table}桌`)) numberPart = numberPart.slice(`${table}桌`.length).trim();
    else if (numberPart.startsWith(table) && /^\s/.test(numberPart.slice(table.length))) numberPart = numberPart.slice(table.length).trim();
    if (!numberPart) numberPart = `#${fallback.replace(/^#/, "")}`;
    return `內用 ${table}桌 ${numberPart}`;
  }
  if (!supplied) return `#${fallback.replace(/^#/, "")}`;
  return /^#?\d+$/.test(supplied) ? `#${supplied.replace(/^#/, "")}` : supplied;
}

function formatTaipeiDateTime(value?: number | string) {
  const candidate = value != null && value !== "" ? new Date(value) : new Date();
  const date = Number.isNaN(candidate.getTime()) ? new Date() : candidate;
  const parts = new Intl.DateTimeFormat("en-GB", {
    timeZone: "Asia/Taipei",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23",
  }).formatToParts(date);
  const part = (type: string) => parts.find((entry) => entry.type === type)?.value || "";
  return `${part("year")}/${part("month")}/${part("day")} ${part("hour")}:${part("minute")}`.replace(/[\s\u00a0\u202f]+/g, " ");
}

function formatTaipeiShortDateTime(value?: number | string) {
  const candidate = value != null && value !== "" ? new Date(value) : new Date();
  const date = Number.isNaN(candidate.getTime()) ? new Date() : candidate;
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: "Asia/Taipei",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23",
  }).formatToParts(date);
  const part = (type: string) => parts.find((entry) => entry.type === type)?.value || "";
  return `${part("month")}/${part("day")} ${part("hour")}:${part("minute")}`.replace(/[\s\u00a0\u202f]+/g, " ");
}

function selfOrderPickupDescription(order: RemoteOrder) {
  if (order.serviceMode === "instore_dinein") {
    const table = String(order.tableNumber || "").trim().replace(/\s*桌\s*$/, "");
    return table ? `現場點餐／內用 ${table}桌` : "現場點餐／內用";
  }
  if (order.serviceMode === "instore_takeout") return "現場點餐／外帶";
  return String(order.pickupTime || "").trim() || "遠端預約";
}

function nativeReceiptText(order: RemoteOrder, printer: PrinterSettings, storeName: string, test = false, sellerProfile?: SellerBusinessProfile) {
  const width = printer.paperWidth === 58 ? 32 : 48;
  const largeWidth = Math.floor(width / 2);
  const divider = "-".repeat(width);
  const visibleNumber = test ? "#001" : visibleOrderNumber(order);
  const serviceLabel = order.serviceMode === "instore_dinein"
    ? `內用  ${String(order.tableNumber || "").trim().replace(/\s*桌\s*$/, "") || "未標桌"}`
    : order.serviceMode === "instore_takeout" ? `現場外帶 ${visibleNumber}`
      : order.source === "qr_remote" ? `遠端預約 ${visibleNumber}` : `取餐 ${visibleNumber}`;
  const shop = storeName || printer.receiptHeader.trim() || "橘點門市";
  const items = order.items || [];
  const quantities = items.map((item) => String(Math.max(0, Number(item.quantity) || 0)));
  const amounts = items.map((item) => String(Math.round((Number(item.unitPrice) || 0) * Math.max(0, Number(item.quantity) || 0))));
  const quantityWidth = width === 32 ? 4 : 6;
  const amountWidth = width === 32 ? 8 : 12;
  const logicalWidth = Math.floor(width / 2);
  const itemQuantityWidth = Math.floor(quantityWidth / 2);
  const itemAmountWidth = Math.min(logicalWidth - itemQuantityWidth - 1, Math.max(Math.floor(amountWidth / 2), ...amounts.map(charColumns)));
  const itemColumns = { nameWidth: logicalWidth - itemQuantityWidth - itemAmountWidth, quantityWidth: itemQuantityWidth, amountWidth: itemAmountWidth };
  const centerLarge = (value: string) => wrapNativeReceiptLine(value, largeWidth).map((line) => padNativeColumns(line, largeWidth, "center"));
  const lines = ["\u001b@", "\u001b3\x18", "\u001bE\x01", "\u001d!\x11", "\u001ba\x01", ...centerLarge(shop), ...centerLarge(serviceLabel), "\u001d!\x00", "\u001ba\x00"];
  if (isSelfOrder(order)) lines.push(...sellerProfileLines(sellerProfile).flatMap((entry) => wrapNativeReceiptLine(entry, width)));
  lines.push(divider);
  const source = order.sourceLabel || ({ qr_remote: "遠端預約", qr: "現場掃碼", online: "線上點餐", wifi_local: "店內 Wi-Fi" } as Record<string, string>)[String(order.source || "")] || String(order.source || "");
  const isAdditionalOrder = Boolean(order.sourceLabel?.includes("追加") || order.isAdditionalOrder);
  const info = [
    source ? `來源：${source}` : "",
    `下單時間：${formatTaipeiDateTime(order.createdAt)}`,
    `取餐時間：${selfOrderPickupDescription(order)}`,
    `單號：${visibleNumber}`,
    order.phone && order.phone !== "店內顧客" ? `聯絡電話：${order.phone}` : "",
    String(order.customerName || order.pickupName || order.name || "").trim() ? `取餐姓名：${String(order.customerName || order.pickupName || order.name).trim()}` : "",
    !isSelfOrder(order) && order.invoiceNumber ? `發票號碼：${order.invoiceNumber}` : "",
    !isSelfOrder(order) && order.carrierId ? `發票載具：${order.carrierId}` : "",
    order.reprintFlag ? "【補印】" : "",
    isAdditionalOrder && !source.includes("追加") ? "【追加訂單】" : "",
  ].filter(Boolean);
  for (const entry of info) lines.push(...wrapNativeReceiptLine(entry, width));
  lines.push(divider, "\u001d!\x00", padNativeColumns("商品名稱", itemColumns.nameWidth * 2) + padNativeColumns("數量", itemColumns.quantityWidth * 2, "center") + padNativeColumns("金額", itemColumns.amountWidth * 2, "right"), "\u001d!\x00", divider);
  for (let index = 0; index < items.length; index++) {
    const item = items[index];
    const nameLines = wrapNativeReceiptLine(item.name, itemColumns.nameWidth);
    lines.push("\u001d!\x11", ...nameLines.map((name, row) => padNativeColumns(name, itemColumns.nameWidth) + padNativeColumns(row === 0 ? quantities[index] : "", itemColumns.quantityWidth, "center") + padNativeColumns(row === 0 ? amounts[index] : "", itemColumns.amountWidth, "right")), "\u001d!\x00");
    const options = customizationEntries(item).map((choice) => {
      const amount = choice.price ? ` (${choice.price > 0 ? "+" : ""}${Math.round(choice.price)})` : "";
      return `${choice.group ? `${choice.group}：` : ""}${choice.name}${amount}`;
    });
    if (options.length) lines.push("\u001d!\x11", ...wrapNativeWholeTokens(options, Math.floor(width / 2) - 2).map((line) => `  ${line}`), "\u001d!\x00");
  }
  const total = Math.round(Number(order.total) || 0);
  const units = items.reduce((sum, item) => sum + Math.max(0, Number(item.quantity) || 0), 0);
  const totalText = `應收：${total}`;
  const countText = `總數：${units}`;
  const statRow = padNativeColumns(totalText, Math.max(0, width - nativeDisplayWidth(countText))) + countText;
  lines.push(divider, "\u001d!\x01", "\u001bE\x01", statRow, "\u001bE\x00", "\u001d!\x00", divider);
  if (isSelfOrder(order) && order.paymentStatus === "paid") {
    lines.push(...wrapNativeReceiptLine(`實收：${Math.round(Number(order.paidAmount) || 0)}`, width));
    lines.push(...wrapNativeReceiptLine(`找零：${Math.round(Number(order.changeAmount) || 0)}`, width));
  }
  if (isSelfOrder(order)) lines.push(...receiptInvoiceLines(order).flatMap((entry) => wrapNativeReceiptLine(entry, width)));
  const note = cleanSelfOrderNote(order.note || "");
  if (note) lines.push("\u001d!\x01", ...wrapNativeReceiptLine(`備註：${note}`, width), "\u001d!\x00");
  if (printer.receiptFooter.trim()) lines.push(...wrapNativeReceiptLine(printer.receiptFooter.trim(), width));
  lines.push("\u001bE\x00", "\u001d!\x00", "\u001b2");
  if (!isSelfOrder(order)) lines.push("\n\n\n");
  return lines.join("\n") + "\n";
}

function deliveryReceiptRow(name: string, quantity: string, width: number) {
  const rowWidth = Math.floor(width / 2);
  const quantityWidth = charColumns(quantity);
  const targetColumn = Math.round((width * 0.68) / 2);
  const quantityColumn = Math.min(targetColumn, Math.max(1, rowWidth - quantityWidth));
  return wrapReceiptLine(name, quantityColumn).map((line, index) =>
    index === 0 ? `${padColumns(line, quantityColumn)}${quantity}` : line,
  );
}

export function receiptText(order: RemoteOrder, printer: PrinterSettings, storeName: string, test = false) {
  const width = printer.paperWidth === 58 ? 32 : 48;
  const deliveryPlatform = order.source === "uber" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : "";
  const mode = order.serviceMode === "delivery" ? deliveryPlatform : order.serviceMode === "instore_dinein" ? `內用 ${order.tableNumber || "未標桌"}` : order.serviceMode === "instore_takeout" ? "外帶" : "遠端";
  const isDelivery = order.serviceMode === "delivery";
  const isSelfOrder = !isDelivery && ["qr_remote", "qr", "online", "wifi_local"].includes(String(order.source || ""));
  const note = isDelivery
    ? (order.note || "").replace(/取得協助|get\s+help|help\s+center/gi, "").replace(/[\s；;，,]+$/g, "").trim()
    : isSelfOrder ? cleanSelfOrderNote(order.note || "") : order.note || "";
  const printWidth = isDelivery ? Math.max(1, width - 2) : width;
  const divider = "-".repeat(width);
  const number = test ? "001" : visibleOrderNumber(order);
  const time = formatTaipeiShortDateTime(order.createdAt);
  const selfOrderTime = formatTaipeiDateTime(order.createdAt);
  const selfNumber = test ? "#001" : selfOrderDisplayNumber(order, number);
  const selfOrderTitle = order.serviceMode === "instore_dinein" ? selfNumber : `取餐單號：${selfNumber}`;
  const selfOrderItemDivider = "-".repeat(width);
  const selfOrderColumns = isSelfOrder ? selfOrderReceiptColumns(width, (order.items || []).map((item) => String(Math.round((Number(item.unitPrice) || 0) * Math.max(0, Number(item.quantity) || 0))))) : null;
  const customerName = String(order.customerName || order.pickupName || order.name || "").trim();
  const customerPhone = String(order.phone || "").trim();
  const lines = isSelfOrder
    ? ["\u001b@", "\u001bE\x01", "\u001d!\x01", "\u001ba\x01",
      ...wrapReceiptLine(storeName || printer.receiptHeader.trim() || "橘點門市", width).map((line) => padColumns(line, width, "center")),
      ...wrapReceiptLine(selfOrderTitle, width).map((line) => padColumns(line, width, "center")),
      "\u001d!\x00", "\u001ba\x00", divider, "\u001d!\x01",
      `下單時間：${selfOrderTime}`,
      `取餐時間：${selfOrderPickupDescription(order)}`,
      ...(customerPhone && customerPhone !== "店內顧客" ? [`聯絡電話：${customerPhone}`] : []),
      ...(customerName ? [`取餐姓名：${customerName}`] : []),
      ...(order.reprintFlag ? ["【補印】"] : []),
      ...(order.sourceLabel?.includes("追加") || order.isAdditionalOrder ? ["【追加訂單】"] : []),
      "\u001d!\x00", selfOrderItemDivider, "\u001d!\x10", selfOrderReceiptHeader(selfOrderColumns!), "\u001d!\x00", selfOrderItemDivider]
    : ["\u001b@", ...(isDelivery ? ["\u001dL\x18\x00"] : []), "\u001ba\u0001", "\u001b!\x30", ...wrapReceiptLine(order.serviceMode === "delivery" ? deliveryPlatform : storeName || printer.receiptHeader.trim() || "橘點門市", printWidth / 2),
      ...wrapReceiptLine(order.serviceMode === "delivery" ? `單號：${order.platformOrderId || number}` : `${mode} ${number}`, printWidth / 2),
      "\u001b!\x00", "\u001ba\u0000", "\u001d!\x01", `時間：${time}`,
      ...(order.reprintFlag ? [isDelivery ? "【補印／歷史補單】" : "【補印】"] : []), ...(order.pickupTime ? [`取餐：${order.pickupTime}`] : []), ...(order.sourceLabel?.includes("追加") || order.isAdditionalOrder ? ["【追加訂單】"] : []),
      ...(order.phone ? [`電話：${order.phone}`] : []), divider,
      isDelivery
        ? `${padColumns("商品名稱", Math.round((printWidth * 0.68) / 2) * 2)}數量`
        : `${padColumns("商品名稱", width === 32 ? 15 : 25)}${padColumns("數量", 6, "center")}${padColumns("金額", width - (width === 32 ? 21 : 31), "right")}`,
      divider];
  for (const item of order.items || []) {
    const qty = Math.max(0, Number(item.quantity) || 0); const lineTotal = (Number(item.unitPrice) || 0) * qty;
    const itemRows = isSelfOrder
      ? selfOrderReceiptItemRow(item.name, String(qty), String(Math.round(lineTotal)), selfOrderColumns!)
      : isDelivery ? deliveryReceiptRow(item.name, `x${qty}`, printWidth) : receiptRow(item.name, String(qty), money(lineTotal), width);
    if (isSelfOrder) lines.push("\u001d!\x11", ...itemRows, "\u001d!\x01");
    else if (isDelivery) lines.push(`\u001d!\x11\u001bE\x01${itemRows.join("\n")}\u001bE\x00\u001d!\x01`);
    else lines.push("\u001d!\x11", ...itemRows, "\u001d!\x11");
    for (const choice of customizationEntries(item)) {
      const rawOptionName = choice.name.trim();
      const optionName = isDelivery ? rawOptionName.replace(/^\s*(?:客製化|客製選項)\s*[:：]\s*/, "").trim() : rawOptionName;
      if (!optionName) continue;
      const optionText = `  ${isDelivery ? optionName : `${isSelfOrder ? "+ " : ""}${choice.group ? `${choice.group}：` : ""}${optionName}${choice.price ? ` (+${isSelfOrder ? String(Math.round(choice.price)) : money(choice.price)})` : ""}`}`;
      if (isSelfOrder) lines.push("\u001d!\x11", ...wrapReceiptLine(optionText, Math.max(1, Math.floor(width / 2) - 2)), "\u001d!\x11");
      else if (isDelivery) lines.push(`\u001d!\x01${wrapReceiptLine(optionText, printWidth).join("\n")}\u001d!\x01`);
      else lines.push("\u001d!\x11", ...wrapReceiptLine(optionText, Math.max(1, Math.floor(width / 2) - 2)), "\u001d!\x11");
    }
  }
  const units = (order.items || []).reduce((sum, item) => sum + Math.max(0, Number(item.quantity) || 0), 0);
  const statLeft = `應收金額：${isSelfOrder ? String(Math.round(Number(order.total) || 0)) : isDelivery && order.amountAvailable === false ? "未顯示" : money(order.total)}`; const statRight = `商品總數：${units}`;
  const statColumns = charColumns(statLeft) + charColumns(statRight);
  const statRows = isSelfOrder
    ? [statLeft + " ".repeat(Math.max(1, width - statColumns)) + statRight]
    : isDelivery
    ? statColumns <= printWidth
      ? [statLeft + " ".repeat(printWidth - statColumns) + statRight]
      : [...wrapReceiptLine(statLeft, printWidth), ...wrapReceiptLine(statRight, printWidth)]
    : [statLeft + " ".repeat(Math.max(1, width - statColumns)) + statRight];
  if (isSelfOrder) {
    const totalLabel = `應收：${String(Math.round(Number(order.total) || 0))}`;
    const totalRows = wrapReceiptLine(totalLabel, selfOrderColumns!.logicalWidth);
    lines.push(divider, "\u001d!\x11", ...totalRows, selfOrderReceiptCountRow(units, selfOrderColumns!), "\u001d!\x01", divider);
  } else lines.push(divider, "\u001d!\x01", "\u001bE\x01", ...statRows, "\u001bE\x00", "\u001d!\x01", divider);
  if (isSelfOrder) lines.push(...receiptInvoiceLines(order).flatMap((entry) => wrapReceiptLine(entry, width)));
  if (note) {
    if (isSelfOrder) {
      const noteText = `備註：${note.trim()}`;
      lines.push("\u001d!\x01", ...wrapReceiptLine(noteText, width), "\u001d!\x00");
    } else if (isDelivery) {
      const noteText = `備註：${note}`;
      lines.push("\u001d!\x11\u001bE\x01", ...wrapReceiptLine(noteText, Math.floor(printWidth / 2)), "\u001bE\x00\u001d!\x01");
    } else {
      const noteText = `★★★ 客人備註：${note.trim()} ★★★`;
      const innerWidth = width - 4;
      const border = `+${"-".repeat(width - 2)}+`;
      lines.push("\u001d!\x01", "\u001bE\x01", border, ...wrapReceiptLine(noteText, innerWidth).map((line) => `| ${padColumns(line, innerWidth)} |`), border, "\u001bE\x00", "\u001d!\x01");
    }
  }
  if (isDelivery) {
    const cutleryText = order.cutleryRequired ? "【要附餐具】" : "不用餐具";
    lines.push("\u001d!\x11\u001bE\x01", ...wrapReceiptLine(cutleryText, Math.floor(printWidth / 2)), "\u001bE\x00\u001d!\x00");
  }
  if (printer.receiptFooter.trim()) lines.push(...wrapReceiptLine(printer.receiptFooter.trim(), printWidth));
  if (isSelfOrder) lines.push("\u001d!\x00", "\u001bE\x00");
  if (!isSelfOrder) lines.push("\n\n\n");
  const output = lines.join("\n") + "\n";
  return output;
}

export function labelText(order: RemoteOrder, item: RemoteOrder["items"][number], sequence: number, total: number, label: LabelPrinterSettings, storeName: string) {
  const safe = (value: string, maxLength = 36) => value.replace(/[\u0000-\u001f\u007f"\\]/g, " ").replace(/\s+/g, " ").slice(0, maxLength);
  const width = label.widthMm;
  const platformBase = order.source === "uber" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : order.serviceMode === "instore_dinein" ? "內用" : "外帶";
  const platform = order.reprintFlag ? `補印 ${platformBase}` : platformBase;
  const externalOrderNumber = order.platformOrderId || visibleOrderNumber(order);
  const shortNumber = externalOrderNumber.slice(-4);
  const options = safe(customizationEntries(item).map((choice) => choice.name).join("/"), 160);
  const rule = "--------------------------------";
  const x = 20;
  const boldX = x + 1;
  const rightX = (width === 40 ? 158 : 238) + 42;
  const qtyX = (width === 40 ? 228 : 308) + 12;
  const productY = 56;
  const customY = productY + 54;
  const labelHeightDots = Math.round(label.heightMm * 8);
  const footerY = labelHeightDots - 38;
  const dividerY = footerY - 32;
  const product = safe(item.name);
  const productText = `TEXT ${x},${productY},"TST24.BF2",0,1,2,"${product}"\r\nTEXT ${boldX},${productY},"TST24.BF2",0,1,2,"${product}"\r\n`;
  const optionWidth = Math.max(8, Math.floor((width * 8 - x - 20) / 12));
  const maxOptionLines = Math.max(0, Math.min(2, Math.floor((dividerY - customY - 24) / 24) + 1));
  const customLines = options ? wrapReceiptLine(options, optionWidth).slice(0, maxOptionLines) : [];
  const customLine = customLines.map((line, index) => {
    const y = customY + index * 24;
    const text = safe(line, 160);
    return `TEXT ${x},${y},"TST24.BF2",0,1,1,"${text}"\r\nTEXT ${boldX},${y},"TST24.BF2",0,1,1,"${text}"\r\n`;
  }).join("");
  return `SIZE ${width} mm,${label.heightMm} mm\r\nGAP 2 mm,0 mm\r\nDIRECTION 1\r\nDENSITY 10\r\nSPEED 4\r\nCLS\r\nTEXT ${x},8,"TST24.BF2",0,1,1,"${safe(platform)}"\r\nTEXT ${rightX},8,"TST24.BF2",0,1,1,"單號:${safe(shortNumber)}"\r\nTEXT ${x},34,"TST24.BF2",0,1,1,"${rule}"\r\n${productText}${customLine}TEXT ${x},${dividerY},"TST24.BF2",0,1,1,"${rule}"\r\nTEXT ${x},${footerY},"TST24.BF2",0,1,1,"${safe(storeName || "橘點門市")}"\r\nTEXT ${qtyX},${footerY},"TST24.BF2",0,1,1,"(${sequence}/${total})"\r\nPRINT 1,1\r\n`;
}
export function printerTarget(printer: PrinterSettings | LabelPrinterSettings, mode: "receipt" | "tspl", paperWidth?: number): PrinterTarget {
  return { connection: printer.connection, mode, fontMode: "traditional-big5", ...(paperWidth ? { paperWidth } : {}),
    ...(printer.connection === "network" ? { host: printer.host.trim(), port: printer.port } : {}),
    ...(printer.connection === "bluetooth-spp" ? { bluetoothAddress: printer.bluetoothAddress } : {}),
    ...(printer.connection === "usb" ? { usbDeviceId: printer.usbDeviceId } : {}) };
}

type SellerBusinessProfile = { sellerName: string; taxId: string; address: string; telephone: string };

function isSelfOrder(order: RemoteOrder) {
  return ["qr_remote", "qr", "online", "wifi_local", "staff_order", "quick_invoice"].includes(String(order.source || "")) && order.serviceMode !== "delivery";
}

function sellerProfileLines(profile?: SellerBusinessProfile) {
  if (!profile) return [];
  return [
    profile.sellerName.trim() ? `營業人：${profile.sellerName.trim()}` : "",
    profile.taxId.trim() ? `營業人統編：${profile.taxId.trim()}` : "",
    profile.address.trim() ? `營業地址：${profile.address.trim()}` : "",
    profile.telephone.trim() ? `營業電話：${profile.telephone.trim()}` : "",
  ].filter(Boolean);
}

function receiptInvoiceDetails(order: RemoteOrder) {
  if (order.invoiceStatus !== "issued") return { invoiceNumber: "", randomCode: "", carrier: "", taxId: "", donationCode: "", invoiceType: "", paperForm: "" };
  const invoice = order.invoice as unknown as Record<string, unknown> | undefined;
  const text = (value: unknown) => typeof value === "string" || typeof value === "number" ? String(value).trim() : "";
  const invoiceType = String(order.invoiceType || "").trim();
  return {
    invoiceNumber: text(invoice?.invoiceNumber) || text(order.invoiceNumber),
    randomCode: text(invoice?.randomCode) || text(invoice?.randomNumber),
    carrier: invoiceType !== "company" && invoiceType !== "donation" && invoiceType !== "paper" ? text(order.carrierId) : "",
    taxId: invoiceType === "company" ? text(order.buyerTaxId) : "",
    donationCode: invoiceType === "donation" ? text(order.donationCode) : "",
    invoiceType,
    paperForm: invoiceType === "paper" ? "紙本發票" : "",
  };
}

function receiptInvoiceLines(order: RemoteOrder) {
  const details = receiptInvoiceDetails(order);
  return [
    details.invoiceNumber ? `發票號碼：${details.invoiceNumber}` : "",
    details.randomCode ? `隨機碼：${details.randomCode}` : "",
    details.carrier ? `載具：${details.carrier}` : "",
    details.donationCode ? `愛心碼：${details.donationCode}` : "",
    details.taxId ? `統編：${details.taxId}` : "",
    details.paperForm ? `發票形式：${details.paperForm}` : "",
  ].filter(Boolean);
}

function categoryMatches(item: RemoteOrder["items"][number], categoryIds: string[] = []) {
  if (!categoryIds.length) return true;
  const routed = item as RemoteOrder["items"][number] & { routeCategoryId?: string; routeMenuCategoryId?: string; routeCategoryName?: string };
  const values = [item.categoryId, item.categoryName, item.category, item.productId, routed.routeCategoryId, routed.routeMenuCategoryId, routed.routeCategoryName].map((value) => String(value || "").trim().toLowerCase()).filter(Boolean);
  return categoryIds.some((id) => values.includes(id.trim().toLowerCase()));
}

type KitchenRouteCategory = { id: string; name: string; sortOrder: number; kitchenKeywords: string; kitchenPrinterProfileId: string };
type KitchenRouteItem = RemoteOrder["items"][number] & { routeCategoryId?: string; routeKitchenPrinterProfileId?: string };

function normalizeRouteName(value: unknown) {
  return String(value || "").replace(/【[^】]*】/gu, "").replace(/[\s\u3000]+/gu, "").trim().toLocaleLowerCase("zh-TW");
}

function splitCategoryKeywords(value: string) {
  const positive: string[] = [];
  const excluded: string[] = [];
  for (const raw of value.split(/[,，、]/u).map((entry) => entry.trim()).filter(Boolean)) {
    const isExcluded = raw.startsWith("-");
    const keyword = normalizeRouteName(isExcluded ? raw.slice(1) : raw);
    if (!keyword) continue;
    (isExcluded ? excluded : positive).push(keyword);
  }
  return { positive, excluded };
}

function resolveKitchenRouteItems(order: RemoteOrder, categories: KitchenRouteCategory[], menuItems: Record<string, unknown>[]): KitchenRouteItem[] {
  const normalizedCategories = [...categories].sort((a, b) => a.sortOrder - b.sortOrder);
  return (order.items || []).map((item) => {
    const itemIds = [item.productId, item.itemId, item.id].map((value) => String(value || "").trim()).filter(Boolean);
    const normalizedName = normalizeRouteName(item.name);
    // Priority 1: an exact menu product id or normalized exact product name.
    const exactMenuItemById = menuItems.find((candidate) => {
      const menuId = String(candidate.id ?? candidate.itemId ?? candidate.productId ?? "").trim();
      return Boolean(menuId && itemIds.includes(menuId));
    });
    const exactMenuItem = exactMenuItemById || menuItems.find((candidate) => normalizedName && normalizeRouteName(candidate.name ?? candidate.productName) === normalizedName);
    let category = exactMenuItem
      ? normalizedCategories.find((candidate) => candidate.id === String(exactMenuItem.categoryId ?? exactMenuItem.category ?? "").trim())
      : undefined;

    // Priority 2: category core-word suffixes (e.g. 湯類 matches 冬瓜排骨湯).
    if (!category && normalizedName) {
      category = normalizedCategories
        .map((candidate) => ({ candidate, core: normalizeRouteName(candidate.name).replace(/類$/u, "") }))
        .filter(({ core }) => core.length > 0 && normalizedName.endsWith(core))
        .sort((a, b) => b.core.length - a.core.length || a.candidate.sortOrder - b.candidate.sortOrder)[0]?.candidate;
    }

    // Priority 3: positive category keywords, with any matching exclusion vetoing that category.
    if (!category && normalizedName) {
      category = normalizedCategories.find((candidate) => {
        const { positive, excluded } = splitCategoryKeywords(candidate.kitchenKeywords);
        return positive.some((keyword) => normalizedName.includes(keyword)) && !excluded.some((keyword) => normalizedName.includes(keyword));
      });
    }

    // Preserve a valid upstream category only when no higher-priority resolver matched.
    if (!category) {
      const existingId = String(item.categoryId || "").trim();
      category = normalizedCategories.find((candidate) => candidate.id === existingId || normalizeRouteName(candidate.name) === normalizeRouteName(item.categoryName || item.category));
    }
    return { ...item, ...(category ? { routeCategoryId: category.id, routeKitchenPrinterProfileId: category.kitchenPrinterProfileId } : {}) };
  });
}

type SmartKitchenRouteItem = RemoteOrder["items"][number] & {
  routeCategoryId?: string; routeMenuCategoryId?: string; routeCategoryName?: string;
  routeKitchenPrinterProfileId?: string; routePrintLabel?: boolean;
};

function routeSmartItem(
  item: RemoteOrder["items"][number], settings: PrinterSettings,
  categories: SmartKitchenRouteCategory[], menuItems: Record<string, unknown>[],
): SmartKitchenRouteItem {
  const route = resolveSmartKitchenRoute(
    item.name,
    [item.id, item.itemId, item.productId].map((value) => String(value || "").trim()).filter(Boolean),
    String(item.categoryId || "").trim(), String(item.categoryName || item.category || "").trim(),
    settings.smartSplit, categories, menuItems,
  );
  return {
    ...item,
    ...route,
    ...(route.routeMenuCategoryId ? { categoryId: route.routeMenuCategoryId } : {}),
    ...(route.routeCategoryName ? { categoryName: route.routeCategoryName } : {}),
  };
}

function splitSmartRouteItems(
  order: RemoteOrder, settings: PrinterSettings, categories: SmartKitchenRouteCategory[], menuItems: Record<string, unknown>[],
): { classified: SmartKitchenRouteItem[]; split: SmartKitchenRouteItem[] } {
  const classified: SmartKitchenRouteItem[] = [];
  const split: SmartKitchenRouteItem[] = [];
  for (const original of order.items || []) {
    const main = routeSmartItem(original, settings, categories, menuItems);
    classified.push(main);

    const rawName = String(original.name || "").trim();
    const nameParts = splitKitchenCombinationName(rawName);
    const comboNameChildren = nameParts.length > 1 ? nameParts.map((name) => ({
      ...original, name,
      ...resolveSmartKitchenRoute(name, [], "", "", settings.smartSplit, categories, menuItems),
    })) : [];
    if (spansDistinctKitchenCategories(comboNameChildren.map((item) => item.routeCategoryId))) {
      comboNameChildren.forEach((child, index) => split.push({
        ...child,
        id: `${String(original.id || original.productId || original.name)}::combo-${index + 1}`,
        name: `${nameParts[index]}（套餐拆單）`,
        options: [], choices: [], modifiers: [], customizations: [],
      }));
      continue;
    }

    const isNamedCombo = /套餐|組合/u.test(rawName);
    if (!isNamedCombo && main.routeCategoryId) { split.push(main); continue; }

    const choices = customizationEntries(original);
    const routedChoices = choices.map((choice) => ({ choice, route: resolveSmartKitchenRoute(choice.name, [], "", "", settings.smartSplit, categories, menuItems) }))
      .map((entry, index) => ({ ...entry, index }))
      .filter((entry) => Boolean(entry.route.routeCategoryId));
    if (!routedChoices.length) { split.push(main); continue; }

    const parentLabel = isNamedCombo ? rawName : "套餐拆單";
    for (const entry of routedChoices) {
      const relatedNotes = choices.map((choice, index) => ({ choice, index }))
        .filter(({ index }) => !routedChoices.some((hit) => hit.index === index))
        .filter(({ index }) => {
          const nearest = routedChoices.reduce((best, hit) => Math.abs(hit.index - index) < Math.abs(best.index - index) ? hit : best, routedChoices[0]);
          return nearest.index === entry.index;
        })
        .map(({ choice }) => ({ group: choice.group, name: choice.name, price: choice.price }));
      const childName = `${entry.choice.name}（${parentLabel}）`;
      const child = routeSmartItem({
        ...original,
        id: `${String(original.id || original.productId || original.name)}::option-${entry.index + 1}`,
        name: childName,
        productId: undefined,
        categoryId: String(entry.route.routeMenuCategoryId || entry.route.routeCategoryId || ""),
        categoryName: String(entry.route.routeCategoryName || ""),
        quantity: original.quantity,
        unitPrice: 0,
        options: [], choices: [], modifiers: [],
        customizations: relatedNotes,
        isOrderExtra: false,
      }, settings, categories, menuItems);
      split.push({ ...child, ...entry.route, routeCategoryId: entry.route.routeCategoryId, routeMenuCategoryId: entry.route.routeMenuCategoryId, routeCategoryName: entry.route.routeCategoryName, routeKitchenPrinterProfileId: entry.route.routeKitchenPrinterProfileId, routePrintLabel: entry.route.routePrintLabel });
    }
  }
  return { classified, split };
}

async function smartRouteOrderItems(order: RemoteOrder, settings: PrinterSettings) {
  try {
    const state = JSON.parse(await OrangePOSNative.getMenuEditorState()) as { menu?: { categories?: Record<string, unknown>[]; items?: Record<string, unknown>[] } };
    const categories = (state.menu?.categories || []).map((entry) => ({
      id: String(entry.id ?? "").trim(), name: String(entry.name ?? "").trim(),
      kitchenKeywords: String(entry.kitchenKeywords ?? ""), kitchenPrinterProfileId: String(entry.kitchenPrinterProfileId ?? "").trim(),
    })).filter((entry) => entry.id && entry.name);
    const menuItems = state.menu?.items || [];
    const smartSplit = normalizeKitchenSmartSplitSettings(settings.smartSplit);
    const enabledKitchenProfileIds = new Set((settings.profiles || []).filter((profile) => profile.enabled && profile.purpose === "kitchen").map((profile) => profile.id));
    const normalizedSettings = {
      ...settings,
      smartSplit: {
        ...smartSplit,
        categories: smartSplit.categories.map((category) => ({
          ...category,
          kitchenPrinterProfileId: enabledKitchenProfileIds.has(category.kitchenPrinterProfileId) ? category.kitchenPrinterProfileId : "",
        })),
      },
    };
    return splitSmartRouteItems(order, normalizedSettings, categories, menuItems);
  } catch {
    const items = (order.items || []).map((item) => ({ ...item } as SmartKitchenRouteItem));
    return { classified: items, split: items };
  }
}

async function savedTemplate(kind: RasterTemplateKind) {
  try {
    const templates = JSON.parse(await OrangePOSNative.getPrintTemplates()) as Record<string, Record<string, unknown>>;
    const template = templates[kind];
    return template && template.enabled !== false ? template : null;
  } catch { return null; }
}

export async function printPrinterTemplateTest(profile: PrinterProfile, storeName: string, engineMode: PrintEngineMode = "auto") {
  const id = `TEMPLATE-TEST-${profile.id}-${Date.now()}`;
  const target = printerTarget(profile, "receipt", profile.paperWidth);
  const now = formatTaipeiDateTime(Date.now());
  const testItem = { name: "印表機測試品項", quantity: 1, unitPrice: 100, options: ["版模測試"], customizations: [{ group: "測試", name: "版模測試", price: 0 }] };
  const isInvoicePrinter = profile.purpose === "invoice";
  const testOrder: RemoteOrder = { id, phone: "", pickupTime: "測試取餐時間", status: "preparing", total: 100, source: "qr_remote", serviceMode: "remote", createdAt: Date.now(), customerName: "版模測試", note: isInvoicePrinter ? "電子發票專用印表機測試（非正式發票）" : "版模測試", items: [testItem] };
  const fallbackPrinter: PrinterSettings = {
    connection: profile.connection, host: profile.host, port: profile.port, bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId,
    paperWidth: profile.paperWidth, autoCut: profile.autoCut, copies: 1, receiptHeader: profile.receiptHeader, receiptFooter: profile.receiptFooter, printEngineMode: engineMode,
  };
  let kind: RasterTemplateKind;
  let document: Record<string, unknown>;
  switch (profile.purpose) {
    case "kitchen":
      kind = "kitchen";
      document = { id, orderNumber: "測試001", serviceLabel: "遠端預約 001", fourLayerKitchen: true, plainQuantity: true, includeTotalQuantity: true, storeName, printerName: profile.printerName || "廚房", createdAt: now, pickupTime: "測試取餐時間", tableNumber: "", note: "版模測試", footerFreeText: storeName, items: [testItem] };
      break;
    case "callNumber":
      kind = "callNumber";
      document = { id, storeName, queueNumber: "001", orderNumber: "001", serviceLabel: "遠端預約 001", createdAt: now, total: 100, items: [testItem], fourLayerCallNumber: true, customerName: "版模測試", pickupName: "版模測試", pickupTime: "測試取餐時間", footerFreeText: profile.receiptFooter || "" };
      break;
    case "label":
      kind = "label";
      document = { id, orderNumber: "測試001", storeName, productName: testItem.name, name: testItem.name, unitPrice: "100", options: testItem.options, footerFreeText: `${storeName || "橘點門市"}・版模測試` };
      break;
    case "invoice":
      kind = "receipt";
      document = { id, orderNumber: "測試001", storeName: storeName || profile.receiptHeader || "橘點門市", createdAt: now, pickupTime: "測試取餐時間", phone: "", customerName: "電子發票機測試", tableNumber: "", total: 100, note: "電子發票專用印表機測試（非正式發票）", footerFreeText: "非正式發票・僅測試列印", items: [testItem] };
      break;
    default:
      kind = "receipt";
      document = { id, orderNumber: "測試001", storeName: storeName || profile.receiptHeader || "橘點門市", createdAt: now, pickupTime: "測試取餐時間", phone: "", customerName: "版模測試", tableNumber: "", total: 100, note: "版模測試", footerFreeText: profile.receiptFooter || "", items: [testItem] };
      break;
  }
  const nativePayload = kind === "kitchen" ? nativeKitchenText(testOrder, profile, storeName)
    : kind === "callNumber" ? nativeCallNumberText("001", testOrder, storeName, profile.paperWidth)
      : kind === "receipt" ? nativeReceiptText(testOrder, fallbackPrinter, storeName || "橘點門市", true) : "";
  if (kind !== "label" && await useNativeBig5(engineMode, nativePayload)) {
    const jobs = [{ id: `${id}-big5-text`, payload: nativePayload, profile: target }];
    if (profile.autoCut) jobs.push({ id: `${id}-cut`, payload: CUT_WITH_FEED, profile: target });
    return printRawBatch(jobs);
  }
  const rendered = await renderTemplateRasterPayload(kind, document, target, id, {
    paperWidthMm: profile.paperWidth,
    labelWidthMm: profile.labelWidthMm,
    labelHeightMm: profile.labelHeightMm,
  });
  if (rendered.ok && rendered.payloadBase64) {
    const results = await printRasterBatch([{ id: rendered.id, payloadBase64: rendered.payloadBase64, profile: target }]);
    if (profile.autoCut) results.push(...await printRawBatch([{ id: `${id}-cut`, payload: CUT_WITH_FEED, profile: target }]));
    return results;
  }
  if (kind !== "label") return [{ id: `${id}-raster-failed`, success: false, error: `包含非 Big5 字元且光柵渲染失敗：${rendered.error || "未知錯誤"}` }];
  let payload: string;
  let fallbackTarget = target;
  const label: LabelPrinterSettings = { connection: profile.connection, host: profile.host, port: profile.port, bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId, widthMm: profile.labelWidthMm, heightMm: profile.labelHeightMm, enabled: true };
  payload = labelText(testOrder, testItem, 1, 1, label, storeName);
  fallbackTarget = printerTarget(label, "tspl");
  const jobs = [{ id: `${id}-text-fallback`, payload, profile: fallbackTarget }];
  const results = await printRawBatch(jobs);
  const warning = `光柵渲染失敗（${rendered.error || "未知錯誤"}），已降級純文字測試單。`;
  if (results.length) results[0].warning = warning;
  return results;
}

function receiptRasterDocument(order: RemoteOrder, storeName: string, printer: PrinterSettings, test: boolean, sellerProfile?: SellerBusinessProfile) {
  const displayNumber = isSelfOrder(order) ? selfOrderDisplayNumber(order, test ? "001" : visibleOrderNumber(order)) : visibleOrderNumber(order);
  const invoiceDetails = receiptInvoiceDetails(order);
  return {
    id: order.id,
    compactSelfOrder: isSelfOrder(order),
    orderNumber: test ? "#001" : displayNumber,
    storeName: storeName || printer.receiptHeader || "橘點門市",
    createdAt: formatTaipeiDateTime(order.createdAt),
    pickupTime: selfOrderPickupDescription(order),
    phone: String(order.phone || ""),
    customerName: String(order.customerName || order.pickupName || order.name || ""),
    tableNumber: String(order.tableNumber || ""),
    total: Number(order.total) || 0,
    ...(isSelfOrder(order) ? {
      paymentStatus: order.paymentStatus || "unpaid",
      paidAmount: Number(order.paidAmount) || 0,
      changeAmount: Number(order.changeAmount) || 0,
      invoiceNumber: invoiceDetails.invoiceNumber,
      randomCode: invoiceDetails.randomCode,
      carrier: invoiceDetails.carrier,
      taxId: invoiceDetails.taxId,
      donationCode: invoiceDetails.donationCode,
      invoiceType: invoiceDetails.invoiceType,
      paperForm: invoiceDetails.paperForm,
      sellerName: sellerProfile?.sellerName.trim() || "",
      sellerTaxId: sellerProfile?.taxId.trim() || "",
      sellerAddress: sellerProfile?.address.trim() || "",
      sellerTelephone: sellerProfile?.telephone.trim() || "",
    } : {}),
    note: cleanSelfOrderNote(order.note || ""),
    footerFreeText: printer.receiptFooter || "",
    items: (order.items || []).map((item) => ({
      name: item.name,
      quantity: item.quantity,
      unitPrice: item.unitPrice,
      options: customizationEntries(item).map((entry) => entry.name),
      customizations: customizationEntries(item).map((entry) => ({ name: entry.name, group: entry.group })),
    })),
  };
}

export async function printInvoiceProof(order: RemoteOrder, settings: PrinterSettings, storeName: string, sellerProfile?: SellerBusinessProfile) {
  const invoice = order.invoice;
  if (!invoice || order.invoiceStatus !== "issued" || !["paper", "company"].includes(String(order.invoiceType))) return [];
  const effectiveSellerProfile = order.sellerProfile || sellerProfile;
  const dedicated = settings.invoicePrinterMode === "dedicated";
  const selected = dedicated
    ? (settings.profiles || []).find((profile) => profile.enabled && profile.purpose === "invoice" && (!settings.invoicePrinterProfileId || profile.id === settings.invoicePrinterProfileId))
    : (settings.profiles || []).find((profile) => profile.enabled && (profile.purpose === "receipt" || profile.purpose === "both"));
  if (dedicated && !selected) return [{ id: `${order.id}-invoice-printer-missing`, success: false, error: "已選專用發票印表機，但找不到啟用中的 invoice profile；未列印證明聯。" }];
  const target = selected ? printerTarget(selected, "receipt", selected.paperWidth) : printerTarget(settings, "receipt", settings.paperWidth);
  const paperWidth = selected?.paperWidth || settings.paperWidth;
  if (invoice.provider !== "amego" && invoice.provider !== "ecpay") {
    return [{ id: `${order.id}-invoice-provider-unknown`, success: false, error: "發票記錄未標示已核實的加值中心，停止送印。" }];
  }
  const configuredSellerTaxId = effectiveSellerProfile?.taxId.trim() || "";
  const issuedSellerTaxId = String(invoice.sellerTaxId || "").trim();
  if (configuredSellerTaxId && issuedSellerTaxId && configuredSellerTaxId !== issuedSellerTaxId) {
    return [{ id: `${order.id}-invoice-seller-mismatch`, success: false, error: "一般設定的營業人統編與服務商已開立發票賣方統編不一致；未輸出證明聯，請核對加值中心憑證。" }];
  }
  try {
    const rendered = invoice.provider === "ecpay"
      ? invoice.invoiceHtml
        ? await OrangePOSNative.renderEcpayInvoiceHtmlRaster(invoice.invoiceHtml, paperWidth)
        : { ok: false, error: invoice.printError || "ECPay 未回傳有效期一小時的官方 InvoiceHtml。" }
      : await OrangePOSNative.renderEInvoiceCertificateRaster(invoice, effectiveSellerProfile?.sellerName.trim() || storeName, paperWidth);
    if (!rendered.ok || !rendered.payloadBase64) {
      return [{ id: `${order.id}-invoice-proof-render`, success: false, error: rendered.error || "服務商證明聯資料無法安全渲染。" }];
    }
    const id = `${order.id}-invoice-proof`;
    const results = await printRasterBatch([{ id, payloadBase64: rendered.payloadBase64, profile: target }]);
    if (!results.length) return [{ id, success: false, error: "列印通道沒有回傳結果，不能確認證明聯已送印。" }];
    if (!results.some((result) => !result.success) && (selected?.autoCut ?? settings.autoCut)) {
      const cutResults = await printRawBatch([{ id: `${id}-cut`, payload: CUT_WITH_FEED, profile: target }]);
      if (!cutResults.length) return [...results, { id: `${id}-cut`, success: false, error: "證明聯資料已送出，但切紙通道沒有回傳結果。" }];
      results.push(...cutResults);
    }
    return results;
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error);
    return [{ id: `${order.id}-invoice-proof`, success: false, error: `證明聯渲染或列印通道異常：${detail}` }];
  }
}

function kitchenText(order: RemoteOrder, profile: PrinterProfile, storeName: string, includeSource = false) {
  const width = profile.paperWidth === 58 ? 32 : 48;
  const lines = ["\u001b@", "\u001ba\u0001", `【${profile.printerName || "廚房"}】`, selfOrderDisplayNumber(order, visibleOrderNumber(order)), "\u001ba\u0000"];
  if (includeSource && orderSourceLabel(order)) lines.push(`來源：${orderSourceLabel(order)}`);
  if (order.tableNumber) lines.push(`桌號：${order.tableNumber}`);
  if (order.createdAt) lines.push(`下單時間：${formatTaipeiDateTime(order.createdAt)}`);
  lines.push("-".repeat(width));
  for (const item of order.items || []) {
    lines.push(...wrapReceiptLine(`${item.name} x${item.quantity}`, width));
    for (const choice of customizationEntries(item)) lines.push(...wrapReceiptLine(`  ${choice.name}`, width));
  }
  const note = cleanSelfOrderNote(order.note || "");
  if (note) lines.push("-".repeat(width), ...wrapReceiptLine(`備註：${note}`, width));
  if (storeName) lines.push("-".repeat(width), ...wrapReceiptLine(storeName, width));
  return lines.join("\n") + "\n\n";
}

function orderServiceLabel(order: RemoteOrder, number: string) {
  if (order.serviceMode === "instore_dinein") {
    const table = String(order.tableNumber || "").trim().replace(/\s*桌\s*$/, "") || "未標桌";
    return `內用 ${table}桌 ${number}`;
  }
  if (order.serviceMode === "instore_takeout") return `現場外帶 ${number}`;
  if (order.source === "qr_remote" || order.serviceMode === "remote") return `遠端預約 ${number}`;
  return `取餐 ${number}`;
}

function orderSourceLabel(order: RemoteOrder) {
  return String(order.sourceLabel || ({ uber: "Uber Eats", foodpanda: "foodpanda", qr_remote: "遠端預約", qr: "現場掃碼", online: "線上點餐", wifi_local: "店內 Wi-Fi" } as Record<string, string>)[String(order.source || "")] || order.source || "").trim();
}

function nativeKitchenText(order: RemoteOrder, profile: PrinterProfile, storeName: string, includeSource = false) {
  const width = profile.paperWidth === 58 ? 32 : 48;
  const qtyWidth = width === 32 ? 4 : 6;
  const nameWidth = width - qtyWidth;
  const itemWidth = Math.floor(width / 2);
  const itemQtyWidth = Math.max(1, Math.floor(qtyWidth / 2));
  const itemNameWidth = Math.max(1, itemWidth - itemQtyWidth);
  const divider = "-".repeat(width);
  const number = visibleOrderNumber(order);
  const modeLine = orderServiceLabel(order, number);
  const lines = ["\u001b@", "\u001b3\x18", "\u001ba\x01", "\u001bE\x01", "\u001d!\x11", ...wrapNativeReceiptLine(`【${profile.printerName || "廚房"}】`, Math.floor(width / 2)).map((line) => padNativeColumns(line, Math.floor(width / 2), "center")), "\u001d!\x00", "\u001d!\x01", ...wrapNativeReceiptLine(modeLine, width), "\u001d!\x00", "\u001ba\x00"];
  if (includeSource && orderSourceLabel(order)) lines.push(...wrapNativeReceiptLine(`來源：${orderSourceLabel(order)}`, width));
  if (order.createdAt) lines.push(...wrapNativeReceiptLine(`下單時間：${formatTaipeiDateTime(order.createdAt)}`, width));
  if (order.pickupTime) lines.push(...wrapNativeReceiptLine(`取餐時間：${String(order.pickupTime)}`, width));
  lines.push(divider, padNativeColumns("商品名稱", nameWidth) + padNativeColumns("數量", qtyWidth, "right"), divider);
  let totalQuantity = 0;
  for (const item of order.items || []) {
    const quantity = Math.max(0, Number(item.quantity) || 0);
    totalQuantity += quantity;
    const nameLines = wrapNativeReceiptLine(item.name, itemNameWidth);
    lines.push("\u001d!\x11", ...nameLines.map((line, index) => padNativeColumns(line, itemNameWidth) + padNativeColumns(index === 0 ? String(quantity) : "", itemQtyWidth, "right")), "\u001d!\x00");
    const choices = customizationEntries(item).map((entry) => entry.name);
    if (choices.length) lines.push("\u001d!\x11", ...wrapNativeWholeTokens(choices, itemWidth - 2).map((line) => `  ${line}`), "\u001d!\x00");
  }
  lines.push(divider, "\u001d!\x01", `總數量：${totalQuantity}`, "\u001d!\x00");
  const note = cleanSelfOrderNote(order.note || "");
  if (note) lines.push(...wrapNativeReceiptLine(`備註：${note}`, width));
  if (storeName) lines.push(divider, ...wrapNativeReceiptLine(storeName, width));
  lines.push("\u001bE\x00", "\u001d!\x00", "\u001b2", "\n\n\n");
  return lines.join("\n") + "\n";
}

function callNumberText(number: string, order: RemoteOrder, storeName: string) {
  return `\u001b@\u001ba\u0001${storeName || "橘點門市"}\n\u001d!\x11\u001bE\x01${number}\n\u001d!\x00\u001bE\x00${order.pickupName || order.customerName || ""}\n\n\n`;
}

function nativeCallNumberText(number: string, order: RemoteOrder, storeName: string, paperWidth: number) {
  const width = paperWidth === 58 ? 32 : 48;
  const half = Math.floor(width / 2);
  const items = order.items || [];
  const total = Math.round(Number(order.total) || 0);
  const units = items.reduce((sum, item) => sum + Math.max(0, Number(item.quantity) || 0), 0);
  const time = formatTaipeiDateTime(order.createdAt);
  const divider = "-".repeat(width);
  const lines = [
    "\u001b@", "\u001ba\x01", "\u001bE\x01", "\u001d!\x11",
    ...wrapNativeReceiptLine(storeName || "橘點門市", half).map((line) => padNativeColumns(line, half, "center")),
    "\u001d!\x00", "\u001d!\x11",
    ...wrapNativeReceiptLine(orderServiceLabel(order, number), half).map((line) => padNativeColumns(line, half, "center")),
    "\u001d!\x00", divider, "\u001d!\x01",
    padNativeColumns(`應收：${total}`, half) + padNativeColumns(`總數：${units}`, width - half, "right"),
    "\u001d!\x00", "\u001ba\x01", ...wrapNativeReceiptLine(`時間：${time}`, width).map((line) => padNativeColumns(line, width, "center")),
    "\u001bE\x00", "\u001d!\x00", "\n\n\n",
  ];
  return lines.join("\n") + "\n";
}

function nativeHoldText(document: Record<string, unknown>, paperWidth: number) {
  const width = paperWidth === 58 ? 32 : 48;
  const items = Array.isArray(document.items) ? document.items as Array<Record<string, unknown>> : [];
  const number = String(document.orderNumber || document.holdNumber || document.id || "");
  const lines = ["\u001b@", "\u001ba\x01", "\u001bE\x01", "\u001d!\x11", ...wrapNativeReceiptLine(String(document.storeName || "橘點門市"), Math.floor(width / 2)).map((line) => padNativeColumns(line, Math.floor(width / 2), "center")), "\u001d!\x00", "\u001d!\x01", ...wrapNativeReceiptLine(`掛單：${number}`, width), "\u001d!\x00"];
  if (document.createdAt) lines.push(...wrapNativeReceiptLine(`時間：${String(document.createdAt)}`, width));
  lines.push("-".repeat(width));
  let totalQuantity = 0;
  for (const item of items) {
    const quantity = Math.max(0, Number(item.quantity) || 0);
    totalQuantity += quantity;
    lines.push(...wrapNativeReceiptLine(`${String(item.name || "")} ${quantity}`, width));
  }
  lines.push("-".repeat(width), "\u001d!\x01", `總數量：${totalQuantity}`, "\u001d!\x00");
  if (String(document.note || "").trim()) lines.push(...wrapNativeReceiptLine(`備註：${String(document.note).trim()}`, width));
  lines.push("\u001d!\x00", "\n\n\n");
  return lines.join("\n") + "\n";
}

export async function printOrder(order: RemoteOrder, printer: PrinterSettings, copies = printer.copies, test = false, storeName = "橘點門市", kitchenStubCopies = false, sellerProfile?: SellerBusinessProfile) {
  const count = Math.max(0, Math.min(5, Math.floor(copies)));
  if (count === 0) return [];
  const effectiveSellerProfile = order.sellerProfile || sellerProfile;
  const profile = printerTarget(printer, "receipt", printer.paperWidth);
  const kitchenStubPrefix = "\u001b@\u001ba\u0001\u001b!\x30\u001bE\x01【廚房／備餐存根聯】\u001bE\x00\u001b!\x00\n";
  if (order.serviceMode !== "delivery") {
    const body = nativeReceiptText(order, printer, storeName, test, effectiveSellerProfile);
    if (await useNativeBig5(printer.printEngineMode, body)) {
      if (!kitchenStubCopies) {
        const jobs: { id: string; payload: string; profile: PrinterTarget }[] = [];
        for (let copy = 1; copy <= count; copy++) {
          jobs.push({ id: `${order.id}-receipt-${copy}`, payload: body, profile });
          if (printer.autoCut) jobs.push({ id: `${order.id}-receipt-cut-${copy}`, payload: CUT_WITH_FEED, profile });
        }
        return printRawBatch(jobs);
      }
      const results: Awaited<ReturnType<typeof printRawBatch>> = [];
      for (let copy = 1; copy <= count; copy++) {
        const jobs = [{ id: `${order.id}-receipt-${copy}`, payload: copy === 1 ? body : `${kitchenStubPrefix}${body}`, profile }];
        if (printer.autoCut) jobs.push({ id: `${order.id}-receipt-cut-${copy}`, payload: CUT_WITH_FEED, profile });
        results.push(...await printRawBatch(jobs));
        if (copy < count) await new Promise((resolve) => setTimeout(resolve, 400));
      }
      return results;
    }

    const results: Awaited<ReturnType<typeof printRasterBatch>> = [];
    const document = receiptRasterDocument(order, storeName, printer, test, effectiveSellerProfile);
    const rendered = await renderTemplateRasterPayload("receipt", document, profile, order.id, { paperWidthMm: printer.paperWidth });
    for (let copy = 1; copy <= count; copy++) {
      if (!rendered.ok || !rendered.payloadBase64) return [{ id: `${order.id}-receipt-raster`, success: false, error: `內容含非 Big5 字元，且光柵渲染失敗：${rendered.error || "未知錯誤"}` }];
      const jobs: { id: string; payload?: string; payloadBase64?: string; profile: PrinterTarget }[] = [];
      if (kitchenStubCopies && copy > 1) jobs.push({ id: `${order.id}-receipt-stub-${copy}`, payload: kitchenStubPrefix, profile });
      jobs.push({ id: `${order.id}-receipt-${copy}`, payloadBase64: rendered.payloadBase64, profile });
      if (printer.autoCut) jobs.push({ id: `${order.id}-receipt-cut-${copy}`, payload: CUT_WITH_FEED, profile });
      results.push(...await printRasterBatch(jobs));
      if (kitchenStubCopies && copy < count) await new Promise((resolve) => setTimeout(resolve, 400));
    }
    return results;
  }
  const body = receiptText(order, printer, storeName, test);
  const jobs: { id: string; payload: string; profile: PrinterTarget }[] = [];
  for (let copy = 1; copy <= count; copy++) {
    jobs.push({ id: `${order.id}-receipt-${copy}`, payload: kitchenStubCopies && copy > 1 ? `${kitchenStubPrefix}${body}` : body, profile });
    if (printer.autoCut) jobs.push({ id: `${order.id}-receipt-cut-${copy}`, payload: CUT_WITH_FEED, profile });
  }
  if (!kitchenStubCopies) return printRawBatch(jobs);
  const results: Awaited<ReturnType<typeof printRawBatch>> = [];
  for (let copy = 1; copy <= count; copy++) {
    const copyJobs = jobs.filter((job) => job.id.endsWith(`-${copy}`) || job.id === `${order.id}-receipt-cut-${copy}`);
    results.push(...await printRawBatch(copyJobs));
    if (copy < count) await new Promise((resolve) => setTimeout(resolve, 400));
  }
  return results;
}

export async function printOrderLabels(order: RemoteOrder, label: LabelPrinterSettings | undefined, storeName: string, routedItems: RemoteOrder["items"] = order.items) {
  if (!label?.enabled) return [];
  const eligible = routedItems.filter((item) => item.printLabel !== false && item.routePrintLabel !== false && !item.isOrderExtra);
  const total = eligible.reduce((sum, item) => sum + Math.max(0, Number(item.quantity) || 0), 0);
  if (!total) return [];
  const profile = printerTarget(label, "tspl"); const jobs: { id: string; payload: string; profile: PrinterTarget }[] = [];
  let sequence = 0;
  for (const item of eligible) for (let qty = 0; qty < Math.max(0, Number(item.quantity) || 0); qty++) {
    sequence++;
    jobs.push({ id: `${order.id}-label-${sequence}`, payload: labelText(order, item, sequence, total, label, storeName), profile });
  }
  return printRawBatch(jobs);
}

async function printKitchenProfile(order: RemoteOrder, profile: PrinterProfile, storeName: string, engineMode: PrintEngineMode = "auto", routedItems?: RemoteOrder["items"], includeSource = false) {
  const items = routedItems || (order.items || []).filter((item) => categoryMatches(item, profile.categoryIds));
  if (!items.length) return [];
  const target = printerTarget({ ...profile, connection: profile.connection }, "receipt", profile.paperWidth);
  const template = await savedTemplate("kitchen");
  let cutMode = profile.cutMode || "whole_order";
  if (template) {
    const configuredMode = String(template.cutMode ?? (template.layout as Record<string, unknown> | undefined)?.cutMode ?? "");
    if (configuredMode === "whole_order" || configuredMode === "per_item") cutMode = configuredMode;
  }
  const batches = cutMode === "per_item" ? items.map((item) => [item]) : [items];
  const allResults: Awaited<ReturnType<typeof printRawBatch>> = [];
  for (let batchIndex = 0; batchIndex < batches.length; batchIndex++) {
    const batch = batches[batchIndex];
    const kitchenOrder = { ...order, items: batch, total: batch.reduce((sum, item) => sum + (Number(item.unitPrice) || 0) * Math.max(0, Number(item.quantity) || 0), 0) };
    const document = {
      id: order.id,
      orderNumber: includeSource && order.serviceMode === "delivery" && orderSourceLabel(order) ? `${orderSourceLabel(order)} ${visibleOrderNumber(order)}` : visibleOrderNumber(order),
      storeName,
      printerName: profile.printerName || "廚房",
      createdAt: formatTaipeiDateTime(order.createdAt),
      pickupTime: String(order.pickupTime || ""),
      tableNumber: String(order.tableNumber || ""),
      serviceLabel: `${includeSource && orderSourceLabel(order) ? `來源：${orderSourceLabel(order)} · ` : ""}${orderServiceLabel(kitchenOrder, visibleOrderNumber(order))}`,
      fourLayerKitchen: order.serviceMode !== "delivery",
      plainQuantity: order.serviceMode !== "delivery",
      includeTotalQuantity: order.serviceMode !== "delivery",
      note: cleanSelfOrderNote(order.note || ""),
      footerFreeText: storeName,
      items: batch.map((item) => ({ ...item, options: customizationEntries(item).map((entry) => entry.name) })),
    };
    const textPayload = order.serviceMode === "delivery" ? kitchenText(kitchenOrder, profile, storeName, includeSource) : nativeKitchenText(kitchenOrder, profile, storeName, includeSource);
    const textId = `${order.id}-${profile.id}-kitchen-${batchIndex + 1}`;
    if (order.serviceMode === "delivery" ? await canPrintNativeBig5(textPayload) : await useNativeBig5(engineMode, textPayload)) {
      const textJobs = [{ id: textId, payload: textPayload, profile: target }];
      if (profile.autoCut) textJobs.push({ id: `${textId}-cut`, payload: CUT_WITH_FEED, profile: target });
      allResults.push(...await printRawBatch(textJobs));
      continue;
    }
    const rendered = await renderTemplateRasterPayload("kitchen", document, target, `${order.id}-${profile.id}-${batchIndex + 1}`, { paperWidthMm: profile.paperWidth });
    if (!rendered.ok || !rendered.payloadBase64) {
      allResults.push({ id: textId, success: false, error: `內容含非 Big5 字元，且光柵渲染失敗：${rendered.error || "未知錯誤"}` });
      continue;
    }
    const ticketJobs: { id: string; payload?: string; payloadBase64?: string; profile: PrinterTarget }[] = [{ id: textId, payloadBase64: rendered.payloadBase64, profile: target }];
      if (profile.autoCut) ticketJobs.push({ id: `${order.id}-${profile.id}-kitchen-cut-${batchIndex + 1}`, payload: CUT_WITH_FEED, profile: target });
    allResults.push(...await printRasterBatch(ticketJobs));
  }
  return allResults;
}

async function printCallNumberProfile(order: RemoteOrder, profile: PrinterProfile, storeName: string, engineMode: PrintEngineMode = "auto") {
  const allocated = order.isTestOrder ? { number: "001" } : await OrangePOSNative.allocateDailyCallNumber(order.id);
  const number = String(allocated.number || "001").padStart(3, "0");
  const target = printerTarget({ ...profile, connection: profile.connection }, "receipt", profile.paperWidth);
  const document = {
    id: order.id,
    storeName,
    queueNumber: number,
    orderNumber: number,
    customerName: order.customerName || order.pickupName || "",
    pickupName: order.pickupName || order.customerName || "",
    pickupTime: String(order.pickupTime || ""),
    serviceLabel: orderServiceLabel(order, number),
    createdAt: formatTaipeiDateTime(order.createdAt),
    total: Number(order.total) || 0,
    items: (order.items || []).map((item) => ({ name: item.name, quantity: item.quantity, unitPrice: item.unitPrice })),
    fourLayerCallNumber: order.serviceMode !== "delivery",
    footerFreeText: profile.receiptFooter || "",
  };
  const textPayload = order.serviceMode === "delivery" ? callNumberText(number, order, storeName) : nativeCallNumberText(number, order, storeName, profile.paperWidth);
  const textId = `${order.id}-${profile.id}-call-number-${number}`;
  if (order.serviceMode === "delivery" ? await canPrintNativeBig5(textPayload) : await useNativeBig5(engineMode, textPayload)) {
    const textJobs = [{ id: textId, payload: textPayload, profile: target }];
    if (profile.autoCut) textJobs.push({ id: `${textId}-cut`, payload: CUT_WITH_FEED, profile: target });
    return printRawBatch(textJobs);
  }
  const rendered = await renderTemplateRasterPayload("callNumber", document, target, `${order.id}-${profile.id}`, { paperWidthMm: profile.paperWidth });
  if (!rendered.ok || !rendered.payloadBase64) return [{ id: textId, success: false, error: `內容含非 Big5 字元，且光柵渲染失敗：${rendered.error || "未知錯誤"}` }];
  const jobs: { id: string; payload?: string; payloadBase64?: string; profile: PrinterTarget }[] = [{ id: textId, payloadBase64: rendered.payloadBase64, profile: target }];
  if (profile.autoCut) jobs.push({ id: `${order.id}-${profile.id}-call-number-cut`, payload: CUT_WITH_FEED, profile: target });
  return printRasterBatch(jobs);
}

export async function printVoidKitchenNotification(order: RemoteOrder, settings: PrinterSettings, storeName: string) {
  const profiles = settings.profiles?.filter((profile) => profile.enabled && profile.purpose === "kitchen") || [];
  const jobs: { id: string; payload: string; profile: PrinterTarget }[] = [];
  for (const profile of profiles) {
    const items = (order.items || []).filter((item) => categoryMatches(item, profile.categoryIds));
    if (!items.length) continue;
    const target = printerTarget(profile, "receipt", profile.paperWidth);
    const width = profile.paperWidth === 58 ? 32 : 48;
    const lines = ["\u001b@", "\u001ba\u0001", "\u001d!\x11\u001bE\x01【反結帳／作廢通知】", "\u001d!\x00\u001bE\x00", `廚房：${profile.printerName || "廚房"}`, `單號：${visibleOrderNumber(order)}`, "請立即停止製作本單。", "-".repeat(width)];
    for (const item of items) lines.push(...wrapReceiptLine(`${item.name} x${item.quantity}`, width));
    lines.push("\n\n");
    jobs.push({ id: `${order.id}-${profile.id}-void-notice`, payload: lines.join("\n"), profile: target });
    if (profile.autoCut) jobs.push({ id: `${order.id}-${profile.id}-void-cut`, payload: CUT_WITH_FEED, profile: target });
  }
  return printRawBatch(jobs);
}

async function printLabelProfile(order: RemoteOrder, profile: PrinterProfile, storeName: string, routedItems: RemoteOrder["items"] = order.items) {
  const items = routedItems.filter((item) => item.printLabel !== false && item.routePrintLabel !== false && !item.isOrderExtra && categoryMatches(item, profile.categoryIds));
  const total = items.reduce((sum, item) => sum + Math.max(0, Number(item.quantity) || 0), 0);
  if (!total) return [];
  const labelSettings: LabelPrinterSettings = { ...profile, widthMm: profile.labelWidthMm, heightMm: profile.labelHeightMm, enabled: true };
  const target = printerTarget(labelSettings, profile.rasterLabel ? "receipt" : "tspl");
  const allResults: Awaited<ReturnType<typeof printRawBatch>> = [];
  let sequence = 0;
  for (const item of items) for (let unit = 0; unit < Math.max(0, Number(item.quantity) || 0); unit++) {
    sequence++;
    const document = {
      id: order.id,
      orderNumber: visibleOrderNumber(order),
      storeName,
      productName: item.name,
      name: item.name,
      unitPrice: String(Math.round(Number(item.unitPrice) || 0)),
      options: customizationEntries(item).map((entry) => entry.name),
      footerFreeText: `${storeName || "橘點門市"} (${sequence}/${total})`,
    };
    if (profile.rasterLabel) {
      const rendered = await renderTemplateRasterPayload("label", document, target, `${order.id}-${profile.id}-${sequence}`, { labelWidthMm: profile.labelWidthMm, labelHeightMm: profile.labelHeightMm });
      if (rendered.ok && rendered.payloadBase64) {
        allResults.push(...await printRasterBatch([{ id: `${order.id}-${profile.id}-label-${sequence}-of-${total}`, payloadBase64: rendered.payloadBase64, profile: target }]));
        continue;
      }
    }
    allResults.push(...await printRawBatch([{ id: `${order.id}-${profile.id}-label-${sequence}-of-${total}`, payload: labelText(order, item, sequence, total, labelSettings, storeName), profile: printerTarget(labelSettings, "tspl") }]));
  }
  return allResults;
}

export async function printConfiguredOrder(order: RemoteOrder, settings: PrinterSettings, storeName: string, receiptCopies?: number, only?: "receipt" | "kitchen" | "callNumber" | "label", kitchenStubCopies = false, sellerProfile?: SellerBusinessProfile) {
  const receiptResults: Awaited<ReturnType<typeof printOrder>> = [];
  const labelResults: Awaited<ReturnType<typeof printOrderLabels>> = [];
  const roleResults: Awaited<ReturnType<typeof printRawBatch>> = [];
  const profiles = settings.profiles?.filter((profile) => profile.enabled && (!only || profile.purpose === only || profile.purpose === "both")) || [];
  let routedKitchenItems: KitchenRouteItem[] | null = null;
  let labelItems: RemoteOrder["items"] = order.items || [];
  if (order.serviceMode !== "delivery" && only !== "receipt" && only !== "callNumber") {
    const routed = await smartRouteOrderItems(order, settings);
    routedKitchenItems = routed.split;
    labelItems = settings.smartSplit?.labelUsesComboSplit === false ? routed.classified : routed.split;
  } else if (order.serviceMode === "delivery" && (!only || only === "kitchen") && profiles.some((profile) => profile.purpose === "kitchen")) {
    try {
      const state = JSON.parse(await OrangePOSNative.getMenuEditorState()) as { menu?: { categories?: Record<string, unknown>[]; items?: Record<string, unknown>[] } };
      const categories = (state.menu?.categories || []).map((entry, index) => ({
        id: String(entry.id ?? "").trim(), name: String(entry.name ?? "").trim(), sortOrder: Number(entry.sortOrder ?? index + 1),
        kitchenKeywords: String(entry.kitchenKeywords ?? ""), kitchenPrinterProfileId: String(entry.kitchenPrinterProfileId ?? "").trim(),
      })).filter((entry) => entry.id && entry.name);
      if (categories.length) routedKitchenItems = resolveKitchenRouteItems(order, categories, state.menu?.items || []);
      labelItems = routedKitchenItems || order.items || [];
    } catch { routedKitchenItems = null; }
  }
  if (!settings.profiles) {
    if (only === "kitchen" || only === "callNumber") {
      const missing = { id: `${order.id}-${only}-printer-unconfigured`, success: false, error: `尚未設定${only === "kitchen" ? "廚房單" : "叫號單"}印表機。` };
      return { receiptResults, labelResults, roleResults, allResults: [missing] };
    }
    const [receipt, labels] = await Promise.all([
      only !== "label" ? printOrder(order, settings, receiptCopies ?? settings.copies, false, storeName, kitchenStubCopies, sellerProfile) : Promise.resolve([]),
      only !== "receipt" && settings.labelPrinter?.enabled ? printOrderLabels(order, settings.labelPrinter, storeName, labelItems) : Promise.resolve([]),
    ]);
    return { receiptResults: receipt, labelResults: labels, roleResults, allResults: [...receipt, ...labels] };
  }
  if (!profiles.length) {
    const missing = { id: `${order.id}-printer-unconfigured`, success: false, error: "尚未啟用任何印表機設定；訂單未送出列印。" };
    return { receiptResults, labelResults, roleResults, allResults: [missing] };
  }
  for (const profile of profiles) {
    if ((!only || only === "receipt") && (profile.purpose === "receipt" || profile.purpose === "both")) {
      const target: PrinterSettings = {
        ...settings, connection: profile.connection, host: profile.host, port: profile.port,
        bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId,
        printerName: profile.printerName, paperWidth: profile.paperWidth, autoCut: profile.autoCut,
        copies: receiptCopies ?? profile.copies, receiptHeader: profile.receiptHeader, receiptFooter: profile.receiptFooter,
      };
      receiptResults.push(...await printOrder(order, target, receiptCopies ?? profile.copies, false, storeName, kitchenStubCopies, sellerProfile));
    }
    if ((!only || only === "label") && (profile.purpose === "label" || profile.purpose === "both")) {
      const label: LabelPrinterSettings = {
        connection: profile.connection, host: profile.host, port: profile.port,
        bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId,
        printerName: profile.printerName, widthMm: profile.labelWidthMm, heightMm: profile.labelHeightMm, enabled: true,
      };
      if (profile.purpose === "label") labelResults.push(...await printLabelProfile(order, profile, storeName, labelItems));
      else labelResults.push(...await printOrderLabels(order, label, storeName, labelItems));
    }
    if ((!only || only === "kitchen") && profile.purpose === "kitchen") {
      const categoryBindingsExist = Boolean(routedKitchenItems?.some((item) => item.routeKitchenPrinterProfileId));
      const receivesCategorySplit = Boolean(categoryBindingsExist && routedKitchenItems?.some((item) => item.routeKitchenPrinterProfileId === profile.id));
      const assignedItems = routedKitchenItems
        ? categoryBindingsExist
          ? routedKitchenItems.filter((item) => item.routeKitchenPrinterProfileId ? item.routeKitchenPrinterProfileId === profile.id : categoryMatches(item, profile.categoryIds))
          : routedKitchenItems.filter((item) => categoryMatches(item, profile.categoryIds))
        : undefined;
      roleResults.push(...await printKitchenProfile(order, profile, storeName, settings.printEngineMode || "auto", assignedItems, receivesCategorySplit));
    }
    if (only === "callNumber" || (!only && !order.reprintFlag)) if (profile.purpose === "callNumber") roleResults.push(...await printCallNumberProfile(order, profile, storeName, settings.printEngineMode || "auto"));
  }
  return { receiptResults, labelResults, roleResults, allResults: [...receiptResults, ...labelResults, ...roleResults] };
}

export function dailyOperationsReportText(summary: DailyOperationsSummary, printer: PrinterSettings, storeName: string, printedAt = new Date()) {
  const width = printer.paperWidth === 58 ? 32 : 48;
  const divider = "-".repeat(width);
  const time = printedAt.toLocaleString("zh-TW", { timeZone: "Asia/Taipei", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false });
  const disclaimer = "※ 本數據僅供門市即時營運參考，實際應收撥款金額（扣除抽成、優惠與調整項）請以外送平台官方結算帳單為準。";
  const lines = [
    "\u001b@\u001ba\u0001",
    ...wrapReceiptLine(storeName || "橘點門市", width),
    ...wrapReceiptLine("今日營運日報", width),
    ...wrapReceiptLine(`日期時間：${time}`, width),
    "\u001ba\u0000",
    divider,
    ...wrapReceiptLine(`Uber Eats：${summary.sources.uber.orderCount} 單　${money(summary.sources.uber.amount)}`, width),
    ...wrapReceiptLine(`foodpanda：${summary.sources.foodpanda.orderCount} 單　${money(summary.sources.foodpanda.amount)}`, width),
    ...wrapReceiptLine(`線上掃碼：${summary.sources.qr.orderCount} 單　${money(summary.sources.qr.amount)}`, width),
    divider,
    ...wrapReceiptLine(`有效總單數：${summary.orderCount} 單`, width),
    ...wrapReceiptLine(`累計預估營收：${money(summary.amount)}`, width),
    divider,
    ...wrapReceiptLine(disclaimer, width),
    "\n\n\n",
  ];
  return lines.join("\n");
}

export async function printDailyOperationsReport(summary: DailyOperationsSummary, settings: PrinterSettings, storeName: string) {
  const profiles = settings.profiles?.filter((profile) => profile.enabled && (profile.purpose === "receipt" || profile.purpose === "both")) || [];
  if (!profiles.length) throw new Error("尚未啟用收據出單機；請至一般設定啟用收據用途的印表機。");
  const jobs = profiles.flatMap((profile) => {
    const receiptSettings: PrinterSettings = {
      ...settings,
      connection: profile.connection,
      host: profile.host,
      port: profile.port,
      bluetoothAddress: profile.bluetoothAddress,
      usbDeviceId: profile.usbDeviceId,
      paperWidth: profile.paperWidth,
      autoCut: profile.autoCut,
      receiptHeader: profile.receiptHeader,
      receiptFooter: profile.receiptFooter,
      printerName: profile.printerName,
    };
    const target = printerTarget(receiptSettings, "receipt", profile.paperWidth);
    const prefix = `daily-report-${summary.date}-${profile.id}-${Date.now()}`;
    const reportJob = { id: `${prefix}-body`, payload: dailyOperationsReportText(summary, receiptSettings, storeName), profile: target };
    return profile.autoCut
      ? [reportJob, { id: `${prefix}-cut`, payload: CUT_WITH_FEED, profile: target }]
      : [reportJob];
  });
  const results = await printRawBatch(jobs);
  const failed = results.find((result) => !result.success);
  if (failed) throw new Error(failed.error || "日報表列印傳輸失敗");
  return { sent: results.length, printers: profiles.length };
}

export async function printReceiptReport(payload: string, settings: PrinterSettings, id: string) {
  const profiles = settings.profiles
    ? settings.profiles.filter((profile) => profile.enabled && (profile.purpose === "receipt" || profile.purpose === "both"))
    : migratePrinterProfiles(settings).filter((profile) => profile.enabled && (profile.purpose === "receipt" || profile.purpose === "both"));
  if (!profiles.length) throw new Error("尚未啟用收據出單機；請至一般設定啟用收據用途的印表機。");
  const jobs = profiles.flatMap((profile) => {
    const receiptSettings: PrinterSettings = {
      ...settings,
      connection: profile.connection,
      host: profile.host,
      port: profile.port,
      bluetoothAddress: profile.bluetoothAddress,
      usbDeviceId: profile.usbDeviceId,
      paperWidth: profile.paperWidth,
      autoCut: profile.autoCut,
      receiptHeader: profile.receiptHeader,
      receiptFooter: profile.receiptFooter,
      printerName: profile.printerName,
    };
    const target = printerTarget(receiptSettings, "receipt", profile.paperWidth);
    const prefix = `${id}-${profile.id}`;
    const reportJob = { id: `${prefix}-body`, payload, profile: target };
    return profile.autoCut ? [reportJob, { id: `${prefix}-cut`, payload: CUT_WITH_FEED, profile: target }] : [reportJob];
  });
  return printRawBatch(jobs);
}
