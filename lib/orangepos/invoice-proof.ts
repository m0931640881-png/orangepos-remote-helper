import { create as createQr } from "qrcode/lib/core/qrcode";
import type { InvoicePrinterSettings, RemoteOrder } from "./native";
import type { PrinterResult } from "./printer";

const ESC = 0x1b;
const GS = 0x1d;
const BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

type InvoiceRecord = {
  invoiceNumber?: string;
  issuedAt?: string;
  randomCode?: string;
  sellerTaxId?: string;
  sellerAddress?: string;
  totalAmount?: number;
  salesAmount?: number;
  taxAmount?: number;
  storeName?: string;
  leftQrString?: string;
  rightQrString?: string;
  barcodeString?: string;
  items?: { name?: string; quantity?: number; unitPrice?: number }[];
};

type QrMatrix = { size: number; get(row: number, column: number): number };

function base64(bytes: Uint8Array): string {
  let output = "";
  for (let i = 0; i < bytes.length; i += 3) {
    const a = bytes[i];
    const hasB = i + 1 < bytes.length;
    const hasC = i + 2 < bytes.length;
    const b = hasB ? bytes[i + 1] : 0;
    const c = hasC ? bytes[i + 2] : 0;
    output += BASE64[a >> 2];
    output += BASE64[((a & 3) << 4) | (b >> 4)];
    output += hasB ? BASE64[((b & 15) << 2) | (c >> 6)] : "=";
    output += hasC ? BASE64[c & 63] : "=";
  }
  return output;
}

function bytes(...values: number[]): Uint8Array { return Uint8Array.from(values); }
function concat(...parts: Uint8Array[]): Uint8Array {
  const length = parts.reduce((sum, part) => sum + part.length, 0);
  const output = new Uint8Array(length);
  let offset = 0;
  for (const part of parts) { output.set(part, offset); offset += part.length; }
  return output;
}

function createTaiwanQr(value: string): QrMatrix {
  if (!value.trim()) throw new Error("供應商未提供電子發票 QR 資料；未送印，以免產生無效證明聯。");
  for (let version = 6; version <= 16; version += 1) {
    try {
      const matrix = createQr(value, { version, errorCorrectionLevel: "M" }).modules;
      return { size: matrix.size, get: (row, column) => matrix.get(row, column) };
    } catch { /* try the next supported, larger QR version */ }
  }
  throw new Error("電子發票 QR 資料過長，無法在目前紙寬內維持法規所需尺寸；未送印。");
}

function qrPairRaster(leftValue: string, rightValue: string, paperWidth: 58 | 80): Uint8Array {
  const left = createTaiwanQr(leftValue);
  const right = createTaiwanQr(rightValue);
  const moduleDots = 3;
  const quietModules = 4;
  const qrSide = Math.max(left.size, right.size) + quietModules * 2;
  const sideDots = qrSide * moduleDots;
  const gap = 12;
  const width = sideDots * 2 + gap;
  const maxWidth = paperWidth === 58 ? 384 : 576;
  if (width > maxWidth) throw new Error(`兩個正式 QR 並排需 ${width} 點，超過 ${paperWidth} mm 紙寬可用範圍；未縮小 QR 或送印。請改用 80 mm 專用印表機或請供應商確認資料。`);
  const height = sideDots;
  const bytesPerRow = Math.ceil(width / 8);
  const bitmap = new Uint8Array(bytesPerRow * height);
  const draw = (matrix: QrMatrix, originX: number) => {
    const offset = Math.floor((qrSide - matrix.size) / 2) * moduleDots;
    for (let row = 0; row < matrix.size; row += 1) {
      for (let column = 0; column < matrix.size; column += 1) {
        if (!matrix.get(row, column)) continue;
        const x0 = originX + offset + column * moduleDots;
        const y0 = offset + row * moduleDots;
        for (let dy = 0; dy < moduleDots; dy += 1) {
          for (let dx = 0; dx < moduleDots; dx += 1) {
            const x = x0 + dx;
            const y = y0 + dy;
            bitmap[y * bytesPerRow + (x >> 3)] |= 0x80 >> (x & 7);
          }
        }
      }
    }
  };
  draw(left, 0);
  draw(right, sideDots + gap);
  return concat(bytes(ESC, 0x61, 1), bytes(GS, 0x76, 0x30, 0, bytesPerRow & 0xff, (bytesPerRow >> 8) & 0xff, height & 0xff, (height >> 8) & 0xff), bitmap, bytes(ESC, 0x61, 0));
}

const CODE39: Record<string, string> = {
  "0": "nnnwwnwnn", "1": "wnnwnnnnw", "2": "nnwwnnnnw", "3": "wnwwnnnnn", "4": "nnnwwnnnw",
  "5": "wnnwwnnnn", "6": "nnwwwnnnn", "7": "nnnwnnwnw", "8": "wnnwnnwnn", "9": "nnwwnnwnn",
  A: "wnnnnwnnw", B: "nnwnnwnnw", C: "wnwnnwnnn", D: "nnnnwwnnw", E: "wnnnwwnnn",
  F: "nnwnwwnnn", G: "nnnnnwwnw", H: "wnnnnwwnn", I: "nnwnnwwnn", J: "nnnnwwwnn",
  K: "wnnnnnnww", L: "nnwnnnnww", M: "wnwnnnnwn", N: "nnnnwnnww", O: "wnnnwnnwn",
  P: "nnwnwnnwn", Q: "nnnnnnwww", R: "wnnnnnwwn", S: "nnwnnnwwn", T: "nnnnwnwwn",
  U: "wwnnnnnnw", V: "nwwnnnnnw", W: "wwwnnnnnn", X: "nwnnwnnnw", Y: "wwnnwnnnn",
  Z: "nwwnwnnnn", "-": "nwnnnnwnw", ".": "wwnnnnwnn", " ": "nwwnnnwnn", "$": "nwnwnwnnn",
  "/": "nwnwnnnwn", "+": "nwnnnwnwn", "%": "nnnwnwnwn", "*": "nwnnwnwnn",
};

function deriveBarcode(invoice: InvoiceRecord): string {
  const supplied = (invoice.barcodeString || "").replace(/^\*|\*$/g, "").toUpperCase();
  if (/^[A-Z0-9-]{19}$/.test(supplied)) return supplied;
  const number = (invoice.invoiceNumber || "").toUpperCase();
  const random = (invoice.randomCode || "").replace(/\D/g, "");
  const match = /^(\d{4})[-/]?(\d{2})[-/]?(\d{2})/.exec(invoice.issuedAt || "");
  const invoiceDigits = /^[A-Z]{2}\d{8}$/.test(number);
  if (!match || !invoiceDigits || !/^\d{4}$/.test(random)) throw new Error("發票條碼資料不完整（期別／發票號碼／隨機碼）；未送印。");
  const year = String((Number(match[1]) - 1911 + 1000) % 1000).padStart(3, "0");
  const month = Number(match[2]);
  if (month < 1 || month > 12) throw new Error("發票日期格式不正確；未送印。");
  const period = String(Math.ceil(month / 2)).padStart(2, "0");
  return `${year}${period}${number}${random}`;
}

function code39Raster(value: string, paperWidth: 58 | 80): Uint8Array {
  const encoded = `*${value}*`;
  if (![...encoded].every((char) => CODE39[char])) throw new Error("發票條碼包含 Code 39 不支援字元；未送印。");
  const narrow = 1;
  const wide = 2;
  const height = 80;
  const patterns: number[] = [];
  for (let index = 0; index < encoded.length; index += 1) {
    const pattern = CODE39[encoded[index]];
    for (let element = 0; element < pattern.length; element += 1) {
      const width = pattern[element] === "w" ? wide : narrow;
      patterns.push(element % 2 === 0 ? width : -width);
    }
    if (index < encoded.length - 1) patterns.push(-narrow);
  }
  const totalWidth = patterns.reduce((sum, item) => sum + Math.abs(item), 0);
  const paperDots = paperWidth === 58 ? 384 : 576;
  if (totalWidth + 16 > paperDots) throw new Error("發票一維條碼超出紙寬；未送印。");
  const width = paperDots;
  const bytesPerRow = Math.ceil(width / 8);
  const bitmap = new Uint8Array(bytesPerRow * height);
  let x = Math.floor((width - totalWidth) / 2);
  for (const segment of patterns) {
    const segmentWidth = Math.abs(segment);
    if (segment > 0) {
      for (let y = 0; y < height; y += 1) for (let dx = 0; dx < segmentWidth; dx += 1) {
        const at = y * bytesPerRow + ((x + dx) >> 3);
        bitmap[at] |= 0x80 >> ((x + dx) & 7);
      }
    }
    x += segmentWidth;
  }
  return concat(bytes(ESC, 0x61, 1), bytes(GS, 0x76, 0x30, 0, bytesPerRow & 0xff, (bytesPerRow >> 8) & 0xff, height & 0xff, (height >> 8) & 0xff), bitmap, bytes(ESC, 0x61, 0));
}

function money(value: number): string { return `NT$ ${Math.round(value).toLocaleString("en-US")}`; }
function certificateText(invoice: InvoiceRecord): string {
  const number = invoice.invoiceNumber || "";
  const issueDate = invoice.issuedAt || "";
  const random = invoice.randomCode || "";
  const total = Number(invoice.totalAmount);
  const items = (invoice.items || []).map((item) => {
    const quantity = Number(item.quantity);
    const unitPrice = Number(item.unitPrice);
    const name = item.name || "品項";
    if (!Number.isFinite(quantity) || quantity <= 0 || !Number.isFinite(unitPrice) || unitPrice < 0) throw new Error("發票品項名稱、數量或單價不完整；未送印。");
    return `${name}  x${quantity}  ${money(unitPrice * quantity)}`;
  });
  return `\x1b@\x1ba\u0001電子發票證明聯\n\x1ba\u0000${invoice.storeName || ""}\n營業人地址：${invoice.sellerAddress || ""}\n統一編號：${invoice.sellerTaxId || ""}\n發票號碼：${number}\n開立時間：${issueDate}\n隨機碼：${random}\n--------------------------------\n${items.join("\n")}\n--------------------------------\n銷售額：${money(Number(invoice.salesAmount) || 0)}\n營業稅：${money(Number(invoice.taxAmount) || 0)}\n總計：${Number.isFinite(total) ? money(total) : ""}\n\n`;
}

export type InvoicePrintSettings = InvoicePrinterSettings;
export function invoiceProofJobs(order: RemoteOrder, settings: InvoicePrintSettings): { id: string; payload?: string; payloadBase64?: string; profile: { connection: InvoicePrintSettings["connection"]; host?: string; port?: number; bluetoothAddress?: string; usbDeviceId?: string; paperWidth: number; fontMode?: "traditional-big5" | "raster" } }[] {
  const invoice = order.invoice as InvoiceRecord | undefined;
  if (!invoice || order.invoiceStatus !== "issued") throw new Error("找不到已由供應商確認開立的發票，未送印。");
  const required = [invoice.invoiceNumber, invoice.issuedAt, invoice.randomCode, invoice.sellerTaxId, invoice.sellerAddress, invoice.leftQrString, invoice.rightQrString];
  if (required.some((value) => !String(value || "").trim())) throw new Error("服務商未提供完整正式證明聯資料（含雙 QR）；未送印，不會以樣張取代真實發票。");
  if (!/^\d{8}$/.test(invoice.sellerTaxId || "")) throw new Error("賣方統一編號資料不完整；未送印。");
  const barcode = deriveBarcode(invoice);
  if (settings.paperWidth !== 58 && settings.paperWidth !== 80) throw new Error("電子發票專用印表機紙寬僅支援 58 或 80 mm；未送印。");
  const endpoint = settings.connection === "network" ? settings.host : settings.connection === "usb" ? settings.usbDeviceId : settings.bluetoothAddress;
  if (!settings.enabled || !endpoint) throw new Error("電子發票專用印表機尚未啟用或未設定端點；不會改送至一般出單機。");
  if (settings.connection === "network") {
    const octets = (settings.host || "").split(".").map(Number);
    const validIpv4 = octets.length === 4 && octets.every((part) => Number.isInteger(part) && part >= 0 && part <= 255);
    const localAddress = validIpv4 && (octets[0] === 10 || (octets[0] === 172 && octets[1] >= 16 && octets[1] <= 31) || (octets[0] === 192 && octets[1] === 168));
    if (!localAddress || !Number.isInteger(settings.port) || settings.port < 1 || settings.port > 65535) throw new Error("網口印表機需使用有效的私有區網 IPv4 位址與 1–65535 Port；未送印。");
  } else if (settings.connection === "bluetooth-spp" && !/^([0-9A-F]{2}:){5}[0-9A-F]{2}$/i.test(settings.bluetoothAddress || "")) {
    throw new Error("電子發票專用藍牙印表機尚未選取有效的 SPP 裝置；未送印。");
  }
  if (!Number.isFinite(Number(invoice.totalAmount)) || Number(invoice.totalAmount) <= 0 || !(invoice.items?.length)) throw new Error("發票總額或品項資料不完整；未送印。");
  const profile = { connection: settings.connection, host: settings.host, port: settings.port || 9100, bluetoothAddress: settings.bluetoothAddress, usbDeviceId: settings.usbDeviceId, paperWidth: settings.paperWidth, fontMode: "traditional-big5" as const };
  const rasterProfile = { ...profile, fontMode: "raster" as const };
  const qr = qrPairRaster(invoice.leftQrString!, invoice.rightQrString!, settings.paperWidth);
  const code39 = code39Raster(barcode, settings.paperWidth);
  const tailFeed = bytes(10, 10, 10, 10, 10);
  return [
    { id: `invoice-${order.id}-text`, payload: certificateText(invoice), profile },
    { id: `invoice-${order.id}-qr`, payloadBase64: base64(qr), profile: rasterProfile },
    { id: `invoice-${order.id}-code39`, payloadBase64: base64(code39), profile: rasterProfile },
    { id: `invoice-${order.id}-feed`, payloadBase64: base64(tailFeed), profile },
    { id: `invoice-${order.id}-cut`, payloadBase64: base64(bytes(GS, 0x56, 0)), profile: rasterProfile },
  ];
}

export async function sendInvoiceProof(order: RemoteOrder, settings: InvoicePrintSettings) {
  const { printRawBatch } = await import("./printer");
  return printRawBatch(invoiceProofJobs(order, settings) as Parameters<typeof printRawBatch>[0]);
}

export function invoicePrintFailure(results: PrinterResult[]): string | null {
  const failed = results.find((result) => !result.success);
  return failed ? failed.error || "印表機傳輸失敗" : null;
}
