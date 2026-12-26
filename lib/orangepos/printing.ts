import { OrangePOSNative, type LabelPrinterSettings, type PrinterSettings, type ReceiptMenuCatalog, type RemoteOrder } from "./native";
import { printRawBatch, type PrinterTarget } from "./printer";
import type { DailyOperationsSummary } from "./daily-report";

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

function receiptColumns(width: number, deliveryFormat = false) {
  if (deliveryFormat && width <= 30) return { name: 20, quantity: 0, amount: 10 };
  return width <= 30
    ? { name: 16, quantity: 5, amount: Math.max(1, width - 21) }
    : { name: 34, quantity: 0, amount: 12 };
}

function cleanReceiptText(value: unknown) {
  return String(value ?? "").replace(/[\u0000-\u001f\u007f]/g, " ").replace(/\s+/g, " ").trim();
}

function receiptAmount(value: number, maxColumns: number) {
  const amount = Math.round(Number.isFinite(value) ? value : 0);
  const grouped = amount.toLocaleString("en-US");
  if (charColumns(grouped) <= maxColumns) return grouped;
  const plain = String(amount);
  return charColumns(plain) <= maxColumns ? plain : maxColumns >= 2 ? "超額" : "+".repeat(Math.max(0, maxColumns));
}

function cleanReceiptNote(value: unknown) {
  return cleanReceiptText(value)
    .replace(/\bWorker\s*#\s*[A-Za-z0-9._:-]+\b/gi, " ")
    .replace(/[\s;；,，]+/g, " ").trim();
}

function receiptItems(order: RemoteOrder) {
  const source = (order.items || []).map((item) => ({ ...item, customizations: [...(item.customizations || [])] }));
  const regular = source.filter((item) => !item.isPaidCustomization && !item.isOrderExtra);
  const independent = source.filter((item) => !item.isPaidCustomization && !item.isOrderExtra);
  const idFor = (item: RemoteOrder["items"][number]) => String(item.productId || item.itemId || item.id || "").trim();
  for (const addon of source.filter((item) => item.isPaidCustomization)) {
    const parentId = String(addon.sourceProductId || "").trim();
    const parent = regular.find((item) => parentId && idFor(item) === parentId);
    if (!parent) { independent.push(addon); continue; }
    parent.customizations = [...(parent.customizations || []), { group: String(addon.customizationGroup || ""), name: addon.name, price: Number(addon.unitPrice) || 0 }];
  }
  for (const addon of source.filter((item) => item.isOrderExtra)) {
    const parentId = String(addon.sourceProductId || "").trim();
    const parent = (parentId ? regular.find((item) => idFor(item) === parentId) : undefined) || regular[regular.length - 1];
    if (!parent) { independent.push(addon); continue; }
    const quantity = Math.max(1, Math.floor(Number(addon.quantity) || 1));
    const label = quantity > 1 ? `${addon.name}×${quantity}` : addon.name;
    parent.customizations = [...(parent.customizations || []), { group: "", name: label, price: Number(addon.unitPrice) || 0 }];
  }
  return independent;
}

function categorizedReceiptItems(order: RemoteOrder, catalog: ReceiptMenuCatalog) {
  const categories = [...(catalog.categories || [])].sort((a, b) => a.sortOrder - b.sortOrder);
  const categoryById = new Map(categories.filter((item) => item.id).map((item) => [item.id, item]));
  const productById = new Map<string, ReceiptMenuCatalog["products"][number]>();
  const productByName = new Map<string, ReceiptMenuCatalog["products"][number]>();
  for (const product of catalog.products || []) {
    for (const key of [product.id]) if (key) productById.set(key, product);
    if (product.name) productByName.set(product.name.trim().toLocaleLowerCase(), product);
  }
  const unrankedCategories = new Map<string, number>();
  const rows = receiptItems(order).map((item, index) => {
    const product = productById.get(String(item.productId || item.itemId || item.id || "").trim())
      || productByName.get(cleanReceiptText(item.name).toLocaleLowerCase());
    const categoryId = String((item as typeof item & { categoryId?: string }).categoryId || product?.categoryId || "").trim();
    const categoryName = String((item as typeof item & { categoryName?: string }).categoryName || product?.categoryName || categoryById.get(categoryId)?.name || "").trim();
    const category = categoryById.get(categoryId) || categories.find((entry) => entry.name.trim() === categoryName);
    const resolvedCategoryId = category?.id || categoryId;
    const unrankedKey = resolvedCategoryId || categoryName || `item:${index}`;
    if (!category && !unrankedCategories.has(unrankedKey)) unrankedCategories.set(unrankedKey, unrankedCategories.size);
    return { item, index, categoryId: resolvedCategoryId, categoryName, categoryOrder: category?.sortOrder ?? Number.MAX_SAFE_INTEGER, unrankedOrder: unrankedCategories.get(unrankedKey) ?? -1 };
  });
  return rows.sort((a, b) => a.categoryOrder - b.categoryOrder || (a.categoryOrder === Number.MAX_SAFE_INTEGER ? a.unrankedOrder - b.unrankedOrder : 0) || a.index - b.index);
}

function receiptHeaderRow(width: number) {
  const columns = receiptColumns(width);
  if (columns.quantity) return `${padColumns("商品名稱", columns.name)}${padColumns("數量", columns.quantity, "right")}${padColumns("金額", columns.amount, "right")}`;
  return `${padColumns("商品名稱", columns.name)}${padColumns("金額", columns.amount, "right")}`;
}

function receiptLargeItemRows(name: string, amount: string, width: number) {
  const largeWidth = Math.max(2, Math.floor(width / 2));
  const amountText = fitColumns(amount, Math.max(1, largeWidth - 2)).text;
  const nameWidth = Math.max(1, largeWidth - charColumns(amountText));
  return wrapReceiptLine(name, nameWidth).map((line, index) =>
    `${padColumns(line, nameWidth)}${padColumns(index === 0 ? amountText : "", largeWidth - nameWidth, "right")}`);
}

function receiptItemRows(name: string, quantity: number, amount: string, width: number) {
  const columns = receiptColumns(width);
  if (!columns.quantity) return receiptLargeItemRows(`${name}${quantity > 1 ? ` x${quantity}` : ""}`, amount, width);
  return wrapReceiptLine(name, columns.name).map((line, index) =>
    `${padColumns(line, columns.name)}${padColumns(index === 0 ? String(quantity) : "", columns.quantity, "right")}${padColumns(index === 0 ? amount : "", columns.amount, "right")}`);
}

function receiptTableAmount(value: number, maxColumns: number) {
  return receiptAmount(value, maxColumns);
}

function readOrderAmount(order: RemoteOrder, keys: string[]) {
  const fields = order as unknown as Record<string, unknown>;
  for (const key of keys) {
    const raw = fields[key];
    if (typeof raw === "string" && !raw.trim()) continue;
    const value = typeof raw === "string" ? Number(raw.replace(/[,$]/g, "")) : Number(raw);
    if (raw !== undefined && raw !== null && Number.isFinite(value) && value >= 0) return value;
  }
  return undefined;
}

function settlementRows(order: RemoteOrder, width: number, units: number) {
  const axis = width <= 30 ? 16 : 30;
  const leftWidth = axis;
  const rightWidth = width - axis;
  const due = Math.max(0, Number(order.total) || 0);
  const explicitChange = readOrderAmount(order, ["changeAmount", "changeDue", "change"]);
  const entered = readOrderAmount(order, ["cashReceived", "cashTendered", "tenderedAmount", "amountTendered", "receivedAmount", "amountReceived"]);
  const received = entered ?? (explicitChange === undefined ? due : due + explicitChange);
  const change = explicitChange ?? Math.max(0, received - due);
  const line = (leftLabel: string, leftAmount: number, rightText: string) => {
    const leftPrefixWidth = charColumns(leftLabel);
    const left = `${leftLabel}${receiptAmount(leftAmount, Math.max(0, leftWidth - leftPrefixWidth))}`;
    return `${padColumns(left, leftWidth)}${padColumns(rightText, rightWidth)}`;
  };
  return [
    line("應收：", due, `總數：${units}`),
    line("實收：", received, `找零：${receiptAmount(change, Math.max(0, rightWidth - charColumns("找零：")))}`),
  ];
}

function receiptCustomizationBlock(text: string, width: number, font = "\u001d!\x01") {
  const wrapped = wrapReceiptLine(text, width);
  return wrapped.map((line, index) => `${index === 0 ? font : ""}${line}${index === wrapped.length - 1 ? font : ""}`);
}

function receiptOrderNoteBlock(text: string, width: number, label = "客人備註：", font = "\u001d!\x11") {
  const note = `${label}${text}`;
  const doubled = font === "\u001d!\x11";
  const wrapped = wrapReceiptLine(note, doubled ? Math.max(1, Math.floor(width / 2)) : width);
  return wrapped.map((line, index) => `${index === 0 ? font : ""}${line}${index === wrapped.length - 1 ? (doubled ? "\u001d!\x01" : font) : ""}`);
}

function receiptMetadataRow(left: string, right: string, width: number) {
  const rightWidth = Math.floor(width / 2);
  return `${padColumns(left, width - rightWidth)}${padColumns(right, rightWidth, "right")}`;
}

function customizationText(item: RemoteOrder["items"][number], maxColumns: number) {
  return customizationEntries(item).map((choice) => {
    const group = cleanReceiptText(choice.group);
    const escapedGroup = group.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    const prefix = escapedGroup ? new RegExp(`^${escapedGroup}\\s*[：:]\\s*`) : /^(?:辣度|甜度|糖度|冰塊|冰量)\s*[：:]\s*/;
    const name = cleanReceiptText(choice.name).replace(prefix, "");
    return name ? `${name}${choice.price ? `(${receiptAmount(choice.price, maxColumns)})` : ""}` : "";
  }).filter(Boolean).join("、");
}

export function receiptText(order: RemoteOrder, printer: PrinterSettings, storeName: string, test = false, catalog: ReceiptMenuCatalog = { categories: [], products: [] }) {
  const fullWidth = printer.paperWidth === 58 ? 31 : 48;
  const width = fullWidth - 2;
  const leftMarginDots = printer.paperWidth === 58 ? 16 : 24;
  const initialize = `\u001b@\u001dL${String.fromCharCode(leftMarginDots, 0)}\u001b3\x10`;
  const divider = "-".repeat(width);
  const deliveryPlatform = order.source === "uber" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : "";
  const mode = order.serviceMode === "delivery" ? deliveryPlatform : order.serviceMode === "instore_dinein" ? `內用 ${order.tableNumber || "未標桌"}` : order.serviceMode === "instore_takeout" ? "外帶" : "遠端";
  const title = cleanReceiptText(storeName || printer.receiptHeader.trim() || "橘點門市");
  const number = test ? "001" : visibleOrderNumber(order);
  const headerWidth = width <= 30 ? width : Math.floor(width / 2);
  const headerFont = width <= 30 ? "\u001d!\x00" : "\u001d!\x11";
  const headerRows = [...wrapReceiptLine(title, headerWidth), ...wrapReceiptLine(`${mode} ${number}`, headerWidth)];
  const time = order.createdAt ? new Date(order.createdAt).toLocaleString("zh-TW", { timeZone: "Asia/Taipei", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false }) : new Date().toLocaleString("zh-TW", { timeZone: "Asia/Taipei", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false });
  const pickup = cleanReceiptText(order.pickupTime);
  const rightMeta = order.serviceMode === "instore_dinein" ? `內用 ${cleanReceiptText(order.tableNumber || "未標桌")}`
    : order.serviceMode === "instore_takeout" ? `外帶${pickup ? ` 取餐 ${pickup}` : ""}`
      : pickup ? `取餐 ${pickup}` : order.serviceMode === "delivery" ? "外送" : "";
  const metaRows = [receiptMetadataRow(`時間：${time}`, rightMeta, width),
    ...(order.reprintFlag ? ["【補印】"] : []),
    ...(order.sourceLabel?.includes("追加") || order.isAdditionalOrder ? ["【追加訂單】"] : []),
    ...(order.phone ? [`電話：${cleanReceiptText(order.phone)}`] : []),
  ].flatMap((line) => wrapReceiptLine(cleanReceiptText(line), width));
  const lines = [`${initialize}\u001ba\u0001\u001bE\x01${headerFont}${headerRows[0]}`];
  for (let index = 1; index < headerRows.length; index += 1) lines.push(`${headerRows[index]}${index === headerRows.length - 1 ? "\u001d!\x01" : ""}`);
  const standardFont = width <= 30 ? "\u001d!\x00" : "\u001d!\x01";
  lines.push("\u001b2", `\u001ba\u0000${standardFont}${metaRows[0]}`, ...metaRows.slice(1).map((line) => `${standardFont}${line}`), divider, `${standardFont}${receiptHeaderRow(width)}`, divider);
  const rows = categorizedReceiptItems(order, catalog);
  let previousCategory = "";
  for (const { item, categoryId, categoryName } of rows) {
    const categoryKey = categoryId || categoryName;
    if (categoryKey && categoryKey !== previousCategory && printer.showReceiptCategoryHeadings !== false && categoryName) {
      lines.push(`\u001bE\x01${standardFont}【${fitColumns(categoryName, width).text}】${standardFont}`);
    }
    previousCategory = categoryKey;
    const quantity = Math.max(0, Math.floor(Number(item.quantity) || 0));
    const amount = receiptTableAmount((Number(item.unitPrice) || 0) * quantity, receiptColumns(width).amount);
    const itemRows = receiptItemRows(cleanReceiptText(item.name), quantity, amount, width);
    itemRows.forEach((line, index) => lines.push(`${index === 0 ? (width <= 30 ? "\u001d!\x00" : "\u001d!\x11") : ""}${line}${index === itemRows.length - 1 ? standardFont : ""}`));
    const optionLine = customizationText(item, width - 2);
    if (optionLine) lines.push(...receiptCustomizationBlock(`  ${optionLine}`, width, standardFont));
    const itemNote = cleanReceiptNote(item.note);
    if (itemNote) lines.push(...receiptCustomizationBlock(`  單品備註：${itemNote}`, width, standardFont));
    lines.push("\u001bJ\x08");
  }
  const units = (order.items || []).filter((item) => !item.isPaidCustomization)
    .reduce((sum, item) => sum + Math.max(0, Number(item.quantity) || 0), 0);
  const note = cleanReceiptNote(order.note);
  const totals = settlementRows(order, width, units);
  lines.push(divider, `${standardFont}${totals[0]}`, `${standardFont}${totals[1]}`, divider);
  if (note) lines.push(...receiptOrderNoteBlock(note, width, "客人備註：", width <= 30 ? "\u001d!\x00" : "\u001d!\x11"));
  const footer = cleanReceiptText(printer.receiptFooter);
  if (footer) lines.push(...wrapReceiptLine(footer, width));
  return lines.join("\n") + "\n\n\n\n\n\n";
}

function compactDeliveryReceiptText(order: RemoteOrder, printer: PrinterSettings, catalog: ReceiptMenuCatalog) {
  const fullWidth = printer.paperWidth === 58 ? 32 : 48;
  const width = fullWidth - 2;
  const divider = "-".repeat(width);
  const platform = order.source === "uber" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : cleanReceiptText(order.sourceLabel).replace(/\s*外送$/, "") || "外送平台";
  const number = cleanReceiptText(order.platformOrderId || visibleOrderNumber(order)) || visibleOrderNumber(order);
  const rows = categorizedReceiptItems(order, catalog);
  const units = (order.items || []).filter((item) => !item.isPaidCustomization)
    .reduce((sum, item) => sum + Math.max(0, Math.floor(Number(item.quantity) || 0)), 0);
  const headerWidth = width === 30 ? width : Math.floor(width / 2);
  const headerFont = width === 30 ? "\u001d!\x01" : "\u001d!\x11";
  const headerRows = [...wrapReceiptLine(platform, headerWidth), ...wrapReceiptLine(`單號：${number}`, headerWidth)];
  const lines = [`\u001b@\u001dL\x18\x00\u001b3\x10\u001ba\u0001\u001bE\x01${headerFont}${headerRows[0]}`];
  for (let index = 1; index < headerRows.length; index += 1) lines.push(`${headerRows[index]}${index === headerRows.length - 1 ? "\u001d!\x01" : ""}`);
  lines.push("\u001b2", `\u001ba\u0000\u001d!\x01${divider}`, `\u001d!\x01共 ${units} 件商品\u001d!\x01`, divider);
  let previousCategory = "";
  for (const { item, categoryId, categoryName } of rows) {
    const categoryKey = categoryId || categoryName;
    if (categoryKey && categoryKey !== previousCategory && printer.showReceiptCategoryHeadings !== false && categoryName) {
      lines.push(`\u001bE\x01\u001d!\x01【${fitColumns(categoryName, width).text}】\u001d!\x01\u001bE\x00`);
    }
    previousCategory = categoryKey;
    const quantity = Math.max(0, Math.floor(Number(item.quantity) || 0));
    const amount = order.amountAvailable === false ? "" : receiptTableAmount((Number(item.unitPrice) || 0) * quantity, receiptColumns(width, true).amount);
    const productLabel = `${cleanReceiptText(item.name)}${quantity > 1 ? ` x${quantity}` : ""}`;
    const itemRows = receiptLargeItemRows(productLabel, amount, width);
    itemRows.forEach((line, index) => lines.push(`${index === 0 ? "\u001d!\x11" : ""}${line}${index === itemRows.length - 1 ? "\u001d!\x01" : ""}`));
    const optionLine = customizationText(item, width - 2);
    if (optionLine) lines.push(...receiptCustomizationBlock(`  ${optionLine}`, width));
    const itemNote = cleanReceiptNote(item.note);
    if (itemNote) lines.push(...receiptCustomizationBlock(`  單品備註：${itemNote}`, width));
    lines.push("\u001bJ\x08");
  }
  const note = cleanReceiptNote(order.note).replace(/取得協助|get\s+help|help\s+center/gi, "").trim();
  if (note) lines.push(...receiptOrderNoteBlock(note, width, "整單備註："));
  const totalLabel = "總金額：";
  const total = order.amountAvailable === false ? `${totalLabel}未取得` : `${totalLabel}${receiptTableAmount(order.total, width - charColumns(totalLabel))}`;
  lines.push(divider, `\u001d!\x01${padColumns(total, width, "right")}\u001d!\x01`);
  return lines.join("\n") + "\n\n\n\n\n\n";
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

export async function printOrder(order: RemoteOrder, printer: PrinterSettings, copies = printer.copies, test = false, storeName = "橘點門市") {
  const count = Math.max(0, Math.min(5, Math.floor(copies)));
  if (count === 0) return [];
  const profile = printerTarget(printer, "receipt", printer.paperWidth);
  const catalog = await OrangePOSNative.getReceiptMenuCatalog();
  const body = order.serviceMode === "delivery"
    ? compactDeliveryReceiptText(order, printer, catalog)
    : receiptText(order, printer, storeName, test, catalog);
  const jobs: { id: string; payload: string; profile: PrinterTarget }[] = [];
  for (let copy = 1; copy <= count; copy++) {
    jobs.push({ id: `${order.id}-receipt-${copy}`, payload: body, profile });
    if (printer.autoCut) jobs.push({ id: `${order.id}-receipt-cut-${copy}`, payload: "\u001d\u0056\u0000", profile });
  }
  return printRawBatch(jobs);
}

function kitchenTicketText(order: RemoteOrder, printer: PrinterSettings, storeName: string, catalog: ReceiptMenuCatalog) {
  const width = printer.paperWidth === 58 ? 29 : 46;
  const divider = "-".repeat(width);
  const mode = order.serviceMode === "delivery"
    ? order.source === "uber" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : "外送"
    : order.serviceMode === "instore_dinein" ? `內用 ${order.tableNumber || "未標桌"}`
      : order.serviceMode === "instore_takeout" ? "外帶" : "線上訂單";
  const title = cleanReceiptText("廚房單");
  const number = cleanReceiptText(visibleOrderNumber(order));
  const time = order.createdAt
    ? new Date(order.createdAt).toLocaleString("zh-TW", { timeZone: "Asia/Taipei", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false })
    : new Date().toLocaleString("zh-TW", { timeZone: "Asia/Taipei", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false });
  const nameWidth = width - 6;
  const standardFont = "\u001d!\x00";
  const titleFont = width <= 30 ? standardFont : "\u001d!\x01";
  const modeFont = width <= 30 ? standardFont : "\u001d!\x11";
  const titleRows = wrapReceiptLine(title, width);
  const lines = [`\u001b@\u001dL\x10\x00\u001b3\x10\u001ba\u0001\u001bE\x01${titleFont}${titleRows[0]}`,
    ...titleRows.slice(1).map((line) => `${line}${standardFont}`), `${modeFont}${mode} ${number}${standardFont}`,
    `${standardFont}時間：${time}`, divider, `${standardFont}${padColumns("商品名稱", nameWidth)}${padColumns("數量", 6, "right")}`, divider];
  let previousCategory = "";
  let totalQuantity = 0;
  for (const { item, categoryId, categoryName } of categorizedReceiptItems(order, catalog)) {
    const categoryKey = categoryId || categoryName;
    if (categoryName && categoryKey !== previousCategory && printer.showReceiptCategoryHeadings !== false) {
      lines.push(`\u001bE\x01${standardFont}【${fitColumns(categoryName, width).text}】\u001bE\x00${standardFont}`);
    }
    previousCategory = categoryKey;
    const quantity = Math.max(0, Math.floor(Number(item.quantity) || 0));
    totalQuantity += quantity;
    wrapReceiptLine(cleanReceiptText(item.name), nameWidth).forEach((line, index) =>
      lines.push(`${standardFont}${padColumns(line, nameWidth)}${padColumns(index === 0 ? String(quantity) : "", 6, "right")}`));
    const options = customizationText(item, width - 2);
    if (options) lines.push(...receiptCustomizationBlock(`  ${options}`, width, standardFont));
    const note = cleanReceiptNote(item.note);
    if (note) lines.push(...receiptCustomizationBlock(`  備註：${note}`, width, standardFont));
  }
  lines.push(divider, `${standardFont}總數量：${totalQuantity}`);
  const orderNote = cleanReceiptNote(order.note);
  if (orderNote) lines.push(...wrapReceiptLine(`備註：${orderNote}`, width).map((line) => `${standardFont}${line}`));
  const footer = cleanReceiptText(storeName);
  if (footer) lines.push(...wrapReceiptLine(footer, width).map((line) => `${standardFont}${line}`));
  return lines.join("\n") + "\n";
}

export async function printKitchenOrder(order: RemoteOrder, printer: PrinterSettings, copies = printer.copies, storeName = "橘點門市") {
  const count = Math.max(0, Math.min(5, Math.floor(copies)));
  if (count === 0) return [];
  const catalog = await OrangePOSNative.getReceiptMenuCatalog();
  const profile = printerTarget(printer, "receipt", printer.paperWidth);
  const body = kitchenTicketText(order, printer, storeName, catalog);
  const jobs: { id: string; payload: string; profile: PrinterTarget }[] = [];
  for (let copy = 1; copy <= count; copy++) {
    jobs.push({ id: `${order.id}-kitchen-${copy}`, payload: body, profile });
    if (printer.autoCut) jobs.push({ id: `${order.id}-kitchen-cut-${copy}`, payload: "\u001d\u0056\u0000", profile });
  }
  return printRawBatch(jobs);
}

export async function printOrderLabels(order: RemoteOrder, label: LabelPrinterSettings | undefined, storeName: string) {
  if (!label?.enabled) return [];
  const eligible = (order.items || []).filter((item) => item.printLabel !== false && !item.isOrderExtra);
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

export async function printConfiguredOrder(order: RemoteOrder, settings: PrinterSettings, storeName: string, receiptCopies?: number, only?: "receipt" | "label") {
  const kitchenResults: Awaited<ReturnType<typeof printOrder>> = [];
  const receiptResults: Awaited<ReturnType<typeof printOrder>> = [];
  const labelResults: Awaited<ReturnType<typeof printOrderLabels>> = [];
  const isDeliveryOrder = order.serviceMode === "delivery" || order.source === "uber" || order.source === "foodpanda";
  const printKitchen = only !== "label" && !order.isTestOrder;
  const printReceipt = only !== "label";
  const printLabels = only !== "receipt";
  const receiptTarget = (profile: NonNullable<PrinterSettings["profiles"]>[number]): PrinterSettings => ({
    ...settings, connection: profile.connection, host: profile.host, port: profile.port,
    bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId,
    printerName: profile.printerName, paperWidth: profile.paperWidth, autoCut: profile.autoCut,
    copies: receiptCopies ?? profile.copies, receiptHeader: profile.receiptHeader, receiptFooter: profile.receiptFooter,
  });
  const labelTarget = (profile: NonNullable<PrinterSettings["profiles"]>[number]): LabelPrinterSettings => ({
    connection: profile.connection, host: profile.host, port: profile.port,
    bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId,
    printerName: profile.printerName, widthMm: profile.labelWidthMm, heightMm: profile.labelHeightMm, enabled: true,
  });
  const receiptProfiles = settings.profiles?.filter((profile) => profile.enabled && (profile.purpose === "receipt" || profile.purpose === "both")) || [];
  const labelProfiles = settings.profiles?.filter((profile) => profile.enabled && (profile.purpose === "label" || profile.purpose === "both")) || [];

  if (isDeliveryOrder) {
    if (printKitchen) kitchenResults.push(...await printKitchenOrder(order, settings, receiptCopies ?? settings.copies, storeName));
    if (printReceipt) receiptResults.push(...await printOrder(order, settings, receiptCopies ?? settings.copies, false, storeName));
    if (printLabels) {
      if (settings.profiles) {
        for (const profile of labelProfiles) labelResults.push(...await printOrderLabels(order, labelTarget(profile), storeName));
        if (only === "label" && labelProfiles.length === 0) {
          const missing = { id: `${order.id}-printer-unconfigured`, success: false, error: "尚未啟用標籤機設定；訂單未送出列印。" };
          return { kitchenResults, receiptResults, labelResults, allResults: [missing] };
        }
      } else if (settings.labelPrinter?.enabled) {
        labelResults.push(...await printOrderLabels(order, settings.labelPrinter, storeName));
      }
    }
    return { kitchenResults, receiptResults, labelResults, allResults: [...kitchenResults, ...receiptResults, ...labelResults] };
  }

  if (!settings.profiles) {
    if (printKitchen) kitchenResults.push(...await printKitchenOrder(order, settings, receiptCopies ?? settings.copies, storeName));
    if (printReceipt) receiptResults.push(...await printOrder(order, settings, receiptCopies ?? settings.copies, false, storeName));
    if (printLabels && settings.labelPrinter?.enabled) labelResults.push(...await printOrderLabels(order, settings.labelPrinter, storeName));
    return { kitchenResults, receiptResults, labelResults, allResults: [...kitchenResults, ...receiptResults, ...labelResults] };
  }

  const noRequestedProfile = only === "receipt" ? receiptProfiles.length === 0
    : only === "label" ? labelProfiles.length === 0
      : receiptProfiles.length === 0 && labelProfiles.length === 0;
  if (noRequestedProfile) {
    const missing = { id: `${order.id}-printer-unconfigured`, success: false, error: only === "label" ? "尚未啟用標籤機設定；訂單未送出列印。" : "尚未啟用任何收據印表機設定；訂單未送出列印。" };
    return { kitchenResults, receiptResults, labelResults, allResults: [missing] };
  }
  if (printKitchen) {
    for (const profile of receiptProfiles) {
      const target = receiptTarget(profile);
      kitchenResults.push(...await printKitchenOrder(order, target, receiptCopies ?? profile.copies, storeName));
    }
  }
  if (printReceipt) {
    for (const profile of receiptProfiles) {
      const target = receiptTarget(profile);
      receiptResults.push(...await printOrder(order, target, receiptCopies ?? profile.copies, false, storeName));
    }
  }
  if (printLabels) {
    for (const profile of labelProfiles) labelResults.push(...await printOrderLabels(order, labelTarget(profile), storeName));
  }
  return { kitchenResults, receiptResults, labelResults, allResults: [...kitchenResults, ...receiptResults, ...labelResults] };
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
      ? [reportJob, { id: `${prefix}-cut`, payload: "\n\u001d\u0056\u0000", profile: target }]
      : [reportJob];
  });
  const results = await printRawBatch(jobs);
  const failed = results.find((result) => !result.success);
  if (failed) throw new Error(failed.error || "日報表列印傳輸失敗");
  return { sent: results.length, printers: profiles.length };
}
