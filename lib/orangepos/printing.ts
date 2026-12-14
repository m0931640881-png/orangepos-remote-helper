import type { LabelPrinterSettings, PrinterSettings, RemoteOrder } from "./native";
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

function receiptRow(name: string, quantity: string, amount: string, width: number) {
  const nameWidth = width === 32 ? 15 : 25; const qtyWidth = 6; const amountWidth = width - nameWidth - qtyWidth;
  const names = wrapReceiptLine(name, nameWidth);
  return names.map((line, index) => `${padColumns(line, nameWidth)}${padColumns(index === 0 ? quantity : "", qtyWidth, "center")}${index === 0 ? padColumns(amount, amountWidth, "right") : " ".repeat(amountWidth)}`);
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
  const divider = "-".repeat(width);
  const deliveryPlatform = order.source === "uber" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : "";
  const mode = order.serviceMode === "delivery" ? deliveryPlatform : order.serviceMode === "instore_dinein" ? `內用 ${order.tableNumber || "未標桌"}` : order.serviceMode === "instore_takeout" ? "外帶" : "遠端";
  const isDelivery = order.serviceMode === "delivery";
  const number = test ? "001" : visibleOrderNumber(order);
  const time = order.createdAt ? new Date(order.createdAt).toLocaleString("zh-TW", { timeZone: "Asia/Taipei", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false }) : new Date().toLocaleString("zh-TW", { timeZone: "Asia/Taipei", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false });
  const lines = ["\u001b@", "\u001ba\u0001", "\u001b!\x30", ...wrapReceiptLine(order.serviceMode === "delivery" ? deliveryPlatform : storeName || printer.receiptHeader.trim() || "橘點門市", width / 2),
    ...wrapReceiptLine(order.serviceMode === "delivery" ? `單號：${order.platformOrderId || number}` : `${mode} ${number}`, width / 2),
    ...(isDelivery && order.customerName?.trim() ? wrapReceiptLine(`顧客：${order.customerName.trim()}`, width / 2) : []),
    "\u001b!\x00", "\u001ba\u0000", `時間：${time}`,
    ...(order.reprintFlag ? [isDelivery ? "【補印／歷史補單】" : "【補印】"] : []), ...(order.pickupTime ? [`取餐：${order.pickupTime}`] : []), ...(order.sourceLabel?.includes("追加") || order.isAdditionalOrder ? ["【追加訂單】"] : []),
    ...(order.phone ? [`電話：${order.phone}`] : []), divider,
    isDelivery
      ? `${padColumns("商品名稱", Math.round((width * 0.68) / 2) * 2)}數量`
      : `${padColumns("商品名稱", width === 32 ? 15 : 25)}${padColumns("數量", 6, "center")}${padColumns("金額", width - (width === 32 ? 21 : 31), "right")}`,
    divider];
  for (const item of order.items || []) {
    const qty = Math.max(0, Number(item.quantity) || 0); const lineTotal = (Number(item.unitPrice) || 0) * qty;
    lines.push(isDelivery ? "\u001d!\x11\u001bE\x01" : "\u001b!\x10");
    lines.push(...(isDelivery ? deliveryReceiptRow(item.name, `x${qty}`, width) : receiptRow(item.name, String(qty), money(lineTotal), width)));
    lines.push(isDelivery ? "\u001bE\x00\u001d!\x00" : "\u001b!\x00");
    for (const choice of item.customizations || []) {
      lines.push("\u001b!\x00", ...wrapReceiptLine(`  ${choice.group ? `${choice.group}：` : ""}${choice.name}${!isDelivery && choice.price ? ` (+${money(choice.price)})` : ""}`, width));
    }
  }
  const units = (order.items || []).reduce((sum, item) => sum + Math.max(0, Number(item.quantity) || 0), 0);
  const statLeft = `應收金額：${isDelivery && order.amountAvailable === false ? "未顯示" : money(order.total)}`; const statRight = `商品總數：${units}`;
  const statColumns = charColumns(statLeft) + charColumns(statRight);
  const statRows = isDelivery
    ? statColumns <= width
      ? [statLeft + " ".repeat(width - statColumns) + statRight]
      : [...wrapReceiptLine(statLeft, width), ...wrapReceiptLine(statRight, width)]
    : [statLeft + " ".repeat(Math.max(1, width - statColumns)) + statRight];
  lines.push(divider, "\u001bE\x01", ...statRows, "\u001bE\x00", divider);
  if (order.note?.trim()) {
    if (isDelivery) {
      const noteText = `備註：${order.note.trim()}`;
      lines.push("\u001d!\x11\u001bE\x01", ...wrapReceiptLine(noteText, Math.floor(width / 2)), "\u001bE\x00\u001d!\x00");
    } else {
      const noteText = `★★★ 客人備註：${order.note.trim()} ★★★`;
      const innerWidth = width - 4;
      const border = `+${"-".repeat(width - 2)}+`;
      lines.push("\u001b!\x30", border, ...wrapReceiptLine(noteText, innerWidth).map((line) => `| ${padColumns(line, innerWidth)} |`), border, "\u001b!\x00");
    }
  }
  if (isDelivery) {
    const cutleryText = order.cutleryRequired ? "【要附餐具】" : "不用餐具";
    lines.push("\u001d!\x11\u001bE\x01", ...wrapReceiptLine(cutleryText, Math.floor(width / 2)), "\u001bE\x00\u001d!\x00");
  }
  if (printer.receiptFooter.trim()) lines.push(...wrapReceiptLine(printer.receiptFooter.trim(), width));
  lines.push("\n\n\n");
  return lines.join("\n") + "\n";
}

export function labelText(order: RemoteOrder, item: RemoteOrder["items"][number], sequence: number, total: number, label: LabelPrinterSettings, storeName: string) {
  const safe = (value: string) => value.replace(/[\u0000-\u001f\u007f"\\]/g, " ").replace(/\s+/g, " ").slice(0, 36);
  const width = label.widthMm;
  const platformBase = order.source === "uber" ? "Uber Eats" : order.source === "foodpanda" ? "foodpanda" : order.serviceMode === "instore_dinein" ? "內用" : "外帶";
  const platform = order.reprintFlag ? `補印 ${platformBase}` : platformBase;
  const externalOrderNumber = order.platformOrderId || visibleOrderNumber(order);
  const shortNumber = externalOrderNumber.slice(-4);
  const options = safe((item.customizations || []).map((choice) => choice.name).join("/"));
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
  const customLine = options
    ? `TEXT ${x},${customY},"TST16.BF2",0,1,1,"${options}"\r\nTEXT ${boldX},${customY},"TST16.BF2",0,1,1,"${options}"\r\n`
    : "";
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
  const body = receiptText(order, printer, storeName, test);
  const jobs: { id: string; payload: string; profile: PrinterTarget }[] = [];
  for (let copy = 1; copy <= count; copy++) {
    jobs.push({ id: `${order.id}-receipt-${copy}`, payload: body, profile });
    if (printer.autoCut) jobs.push({ id: `${order.id}-receipt-cut-${copy}`, payload: "\n\u001d\u0056\u0000", profile });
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
  const receiptResults: Awaited<ReturnType<typeof printOrder>> = [];
  const labelResults: Awaited<ReturnType<typeof printOrderLabels>> = [];
  const profiles = settings.profiles?.filter((profile) => profile.enabled && (!only || profile.purpose === only || profile.purpose === "both")) || [];
  if (!settings.profiles) {
    const [receipt, labels] = await Promise.all([
      only !== "label" ? printOrder(order, settings, receiptCopies ?? settings.copies, false, storeName) : Promise.resolve([]),
      only !== "receipt" && settings.labelPrinter?.enabled ? printOrderLabels(order, settings.labelPrinter, storeName) : Promise.resolve([]),
    ]);
    return { receiptResults: receipt, labelResults: labels, allResults: [...receipt, ...labels] };
  }
  if (!profiles.length) {
    const missing = { id: `${order.id}-printer-unconfigured`, success: false, error: "尚未啟用任何印表機設定；訂單未送出列印。" };
    return { receiptResults, labelResults, allResults: [missing] };
  }
  for (const profile of profiles) {
    if (profile.purpose === "receipt" || profile.purpose === "both") {
      const target: PrinterSettings = {
        ...settings, connection: profile.connection, host: profile.host, port: profile.port,
        bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId,
        printerName: profile.printerName, paperWidth: profile.paperWidth, autoCut: profile.autoCut,
        copies: receiptCopies ?? profile.copies, receiptHeader: profile.receiptHeader, receiptFooter: profile.receiptFooter,
      };
      receiptResults.push(...await printOrder(order, target, receiptCopies ?? profile.copies, false, storeName));
    }
    if (profile.purpose === "label" || profile.purpose === "both") {
      const label: LabelPrinterSettings = {
        connection: profile.connection, host: profile.host, port: profile.port,
        bluetoothAddress: profile.bluetoothAddress, usbDeviceId: profile.usbDeviceId,
        printerName: profile.printerName, widthMm: profile.labelWidthMm, heightMm: profile.labelHeightMm, enabled: true,
      };
      labelResults.push(...await printOrderLabels(order, label, storeName));
    }
  }
  return { receiptResults, labelResults, allResults: [...receiptResults, ...labelResults] };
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
