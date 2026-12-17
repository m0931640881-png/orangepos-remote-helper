import { unzipSync } from "fflate";

export type MenuSyncCategory = { id: string; name: string; sortOrder: number };
export type MenuSyncItem = {
  id: string;
  categoryId: string;
  name: string;
  price: number;
  isMarketPrice: boolean;
  kitchenPrinter: string;
  printLabel: boolean;
  available: boolean;
  modifierGroupIds: string[];
};
export type MenuSyncGroup = {
  id: string;
  name: string;
  required: boolean;
  maxSelect: number;
  options: { id: string; name: string; price: number }[];
};
export type MenuSyncAddon = { id: string; name: string; price: number };
export type MenuSyncDocument = {
  updatedAt: number;
  updatedBy: "hq";
  tables: string[];
  kitchenPrinters: string[];
  categories: MenuSyncCategory[];
  items: MenuSyncItem[];
  modifierGroups: MenuSyncGroup[];
  addons: MenuSyncAddon[];
};

type ExistingMenu = Partial<MenuSyncDocument> & { orderExtras?: MenuSyncAddon[] };

function normalizedName(value: string): string { return value.normalize("NFC").trim().toLocaleLowerCase(); }

function mergeImportedMenu(imported: MenuSyncDocument, existing: ExistingMenu): MenuSyncDocument {
  const categories = (existing.categories ?? []).map((row) => ({ ...row }));
  const items = (existing.items ?? []).map((row) => ({ ...row, modifierGroupIds: [...(row.modifierGroupIds ?? [])] }));
  const modifierGroups = (existing.modifierGroups ?? []).map((group) => ({ ...group, options: group.options.map((option) => ({ ...option })) }));
  const categoryByName = new Map(categories.map((row) => [normalizedName(row.name), row]));
  const categoryIds = new Map<string, string>();
  imported.categories.forEach((row) => {
    const nameKey = normalizedName(row.name);
    let target = categoryByName.get(nameKey);
    if (!target) {
      target = { ...row, sortOrder: categories.length + 1 };
      categories.push(target); categoryByName.set(nameKey, target);
    }
    categoryIds.set(row.id, target.id);
  });
  const itemByKey = new Map(items.map((item) => [`${item.categoryId}\u0000${normalizedName(item.name)}`, item]));
  const groupById = new Map(modifierGroups.map((group) => [group.id, group]));
  imported.items.forEach((row) => {
    const categoryId = categoryIds.get(row.categoryId);
    if (!categoryId) return;
    const key = `${categoryId}\u0000${normalizedName(row.name)}`;
    let targetItem = itemByKey.get(key);
    if (!targetItem) {
      targetItem = { ...row, categoryId, modifierGroupIds: [] };
      items.push(targetItem); itemByKey.set(key, targetItem);
    } else {
      targetItem.price = row.price;
      targetItem.available = row.available;
    }
    row.modifierGroupIds.forEach((sourceId) => {
      const sourceGroup = imported.modifierGroups.find((group) => group.id === sourceId);
      if (!sourceGroup) return;
      const matchedGroupId = targetItem!.modifierGroupIds.find((id) => normalizedName(groupById.get(id)?.name ?? "") === normalizedName(sourceGroup.name));
      let targetGroup = matchedGroupId ? groupById.get(matchedGroupId) : undefined;
      if (!targetGroup) {
        const copy = { ...sourceGroup, options: sourceGroup.options.map((option) => ({ ...option })) };
        while (groupById.has(copy.id)) copy.id = newId("group");
        modifierGroups.push(copy); groupById.set(copy.id, copy); targetItem!.modifierGroupIds.push(copy.id);
        targetGroup = copy;
      } else {
        targetGroup.required = sourceGroup.required;
        targetGroup.maxSelect = sourceGroup.maxSelect;
        sourceGroup.options.forEach((sourceOption) => {
          const existingOption = targetGroup!.options.find((option) => normalizedName(option.name) === normalizedName(sourceOption.name));
          if (existingOption) existingOption.price = sourceOption.price;
          else {
            const option = { ...sourceOption };
            if (modifierGroups.some((group) => group.options.some((entry) => entry.id === option.id))) option.id = newId("option");
            targetGroup!.options.push(option);
          }
        });
      }
    });
  });
  return {
    updatedAt: Date.now(), updatedBy: "hq",
    tables: [...(existing.tables ?? imported.tables)],
    kitchenPrinters: [...(existing.kitchenPrinters ?? imported.kitchenPrinters)],
    categories, items, modifierGroups,
    addons: (existing.addons ?? existing.orderExtras ?? imported.addons).map((addon) => ({ ...addon })),
  };
}

export const MENU_CSV_TEMPLATE = "\uFEFF分類名稱,商品名稱,價格,客製化群組,是否必選(是/否),選擇方式(單選/多選),最多可選數量,選項名稱,加價金額\r\n" +
  "飲料,紅茶,35,,,,,,\r\n" +
  "飲料,珍珠奶茶,55,甜度,否,單選,1,半糖,0\r\n" +
  "飲料,珍珠奶茶,55,加料,否,多選,3,加珍珠,10\r\n";

function newId(prefix: string): string {
  const random = globalThis.crypto?.randomUUID?.() ?? `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
  return `${prefix}-${random.replace(/[^A-Za-z0-9_-]/g, "")}`;
}

export function parseCsvRows(input: string): string[][] {
  const text = input.replace(/^\uFEFF/, "");
  const rows: string[][] = [];
  let row: string[] = [];
  let field = "";
  let quoted = false;
  for (let index = 0; index < text.length; index += 1) {
    const char = text[index];
    if (quoted) {
      if (char === '"' && text[index + 1] === '"') { field += '"'; index += 1; }
      else if (char === '"') quoted = false;
      else field += char;
    } else if (char === '"' && field.length === 0) quoted = true;
    else if (char === ",") { row.push(field); field = ""; }
    else if (char === "\n" || char === "\r") {
      if (char === "\r" && text[index + 1] === "\n") index += 1;
      row.push(field); field = "";
      if (row.some((cell) => cell.trim() !== "")) rows.push(row);
      row = [];
    } else field += char;
  }
  if (quoted) throw new Error("CSV 有未結束的雙引號，請檢查欄位內的逗號或換行。");
  row.push(field);
  if (row.some((cell) => cell.trim() !== "")) rows.push(row);
  return rows;
}

function xmlDecode(value: string): string {
  return value.replace(/&(#x[0-9a-f]+|#\d+|amp|lt|gt|quot|apos);/gi, (entity, code: string) => {
    const lower = code.toLowerCase();
    if (lower === "amp") return "&";
    if (lower === "lt") return "<";
    if (lower === "gt") return ">";
    if (lower === "quot") return '"';
    if (lower === "apos") return "'";
    const numeric = lower.startsWith("#x") ? Number.parseInt(lower.slice(2), 16) : Number.parseInt(lower.slice(1), 10);
    return Number.isFinite(numeric) && numeric >= 0 && numeric <= 0x10ffff ? String.fromCodePoint(numeric) : entity;
  });
}

function xmlAttribute(attributes: string, name: string): string | undefined {
  const escaped = name.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const match = new RegExp(`(?:^|\\s)${escaped}\\s*=\\s*([\"'])(.*?)\\1`).exec(attributes);
  return match ? xmlDecode(match[2]) : undefined;
}

function columnNumber(cellRef: string): number {
  const letters = /^([A-Z]+)/i.exec(cellRef)?.[1]?.toUpperCase();
  if (!letters) throw new Error(`Excel 儲存格位置無效：${cellRef}`);
  let number = 0;
  for (const char of letters) number = number * 26 + char.charCodeAt(0) - 64;
  return number - 1;
}

function decodeUtf8(bytes: Uint8Array): string {
  try { return new TextDecoder("utf-8", { fatal: true }).decode(bytes); }
  catch { return new TextDecoder("utf-8").decode(bytes); }
}

export function parseXlsxRows(bytes: Uint8Array): string[][] {
  if (bytes.byteLength === 0 || bytes.byteLength > 10 * 1024 * 1024) throw new Error("Excel 檔案為空或超過 10 MB，無法安全匯入。");
  let files: Record<string, Uint8Array>;
  try { files = unzipSync(bytes); }
  catch { throw new Error("無法讀取 .xlsx 檔案；請確認它是 Excel 活頁簿而非舊版 .xls。"); }
  const workbookBytes = files["xl/workbook.xml"];
  if (!workbookBytes) throw new Error("Excel 檔案缺少工作表目錄。");
  const workbook = decodeUtf8(workbookBytes);
  const sheetTag = /<sheet\b([^>]*?)\/?\s*>/i.exec(workbook)?.[1];
  const relationshipId = sheetTag && xmlAttribute(sheetTag, "r:id");
  let sheetPath = "xl/worksheets/sheet1.xml";
  if (relationshipId) {
    const rels = files["xl/_rels/workbook.xml.rels"];
    if (rels) {
      const relationXml = decodeUtf8(rels);
      const relation = [...relationXml.matchAll(/<Relationship\b([^>]*?)\/?\s*>/gi)]
        .map((match) => match[1])
        .find((attrs) => xmlAttribute(attrs, "Id") === relationshipId);
      const target = relation && xmlAttribute(relation, "Target");
      if (target) sheetPath = target.startsWith("/") ? target.slice(1) : target.startsWith("xl/") ? target : `xl/${target}`;
    }
  }
  const sheetBytes = files[sheetPath] ?? files["xl/worksheets/sheet1.xml"];
  if (!sheetBytes) throw new Error("Excel 活頁簿沒有可讀取的第一張工作表。");
  const sharedStrings = files["xl/sharedStrings.xml"] ? [...decodeUtf8(files["xl/sharedStrings.xml"]).matchAll(/<si\b[^>]*>([\s\S]*?)<\/si>/gi)].map((entry) =>
    [...entry[1].matchAll(/<t\b[^>]*>([\s\S]*?)<\/t>/gi)].map((text) => xmlDecode(text[1])).join("")) : [];
  const sheet = decodeUtf8(sheetBytes);
  const rows: string[][] = [];
  for (const rowMatch of sheet.matchAll(/<row\b[^>]*>([\s\S]*?)<\/row>/gi)) {
    const row: string[] = [];
    const cellPattern = /<c\b([^>]*?)(?:\/>|>([\s\S]*?)<\/c>)/gi;
    for (const cellMatch of rowMatch[1].matchAll(cellPattern)) {
      const attrs = cellMatch[1];
      const reference = xmlAttribute(attrs, "r");
      if (!reference) continue;
      const type = xmlAttribute(attrs, "t");
      const column = columnNumber(reference);
      const body = cellMatch[2] ?? "";
      let value = "";
      if (type === "inlineStr") value = [...body.matchAll(/<t\b[^>]*>([\s\S]*?)<\/t>/gi)].map((text) => xmlDecode(text[1])).join("");
      else {
        const raw = /<v\b[^>]*>([\s\S]*?)<\/v>/i.exec(body)?.[1] ?? "";
        value = type === "s" ? (sharedStrings[Number(raw)] ?? "") : xmlDecode(raw);
      }
      row[column] = value;
    }
    rows.push(Array.from({ length: row.length }, (_, index) => row[index] ?? ""));
  }
  if (!rows.length) throw new Error("Excel 第一張工作表沒有資料。");
  return rows;
}

function normalizeHeader(value: string): string { return value.trim().replace(/^\uFEFF/, ""); }
function parseMoney(value: string, label: string, rowIndex: number): number {
  const normalized = value.trim().replace(/[,$，\s]/g, "");
  if (!normalized) throw new Error(`第 ${rowIndex} 列「${label}」不可空白。`);
  const number = Number(normalized);
  if (!Number.isFinite(number) || number < 0) throw new Error(`第 ${rowIndex} 列「${label}」須為 0 或以上的有效數字。`);
  return number;
}
function parseRequired(value: string, rowIndex: number): boolean {
  const text = value.trim().toLowerCase();
  if (!text || ["否", "非必選", "no", "false", "0"].includes(text)) return false;
  if (["是", "必選", "yes", "true", "1"].includes(text)) return true;
  throw new Error(`第 ${rowIndex} 列「是否必選」請填「是」或「否」。`);
}
function parseMode(value: string, rowIndex: number): "single" | "multiple" {
  const text = value.trim().toLowerCase();
  if (!text || ["單選", "single", "1"].includes(text)) return "single";
  if (["多選", "multiple", "multi"].includes(text)) return "multiple";
  throw new Error(`第 ${rowIndex} 列「選擇方式」請填「單選」或「多選」。`);
}

export function menuFromRows(rows: string[][], existing: ExistingMenu = {}): MenuSyncDocument {
  if (!rows.length) throw new Error("匯入檔沒有表頭與資料。");
  const headers = rows[0].map(normalizeHeader);
  const requiredHeaders = ["分類名稱", "商品名稱", "價格", "客製化群組", "是否必選(是/否)", "選擇方式(單選/多選)", "最多可選數量", "選項名稱", "加價金額"];
  const indexes = requiredHeaders.map((header) => headers.indexOf(header));
  const missing = requiredHeaders.filter((_, index) => indexes[index] < 0);
  if (missing.length) throw new Error(`範本欄位不完整：${missing.join("、")}。請先下載本頁提供的 CSV 範本。`);

  const categories: MenuSyncCategory[] = [];
  const items: MenuSyncItem[] = [];
  const groups: MenuSyncGroup[] = [];
  const categoryByName = new Map<string, MenuSyncCategory>();
  const itemByKey = new Map<string, MenuSyncItem>();
  const groupByKey = new Map<string, MenuSyncGroup>();
  const itemOrder = new Map<string, number>();
  const categoryItemPrices = new Map<string, number>();
  const get = (row: string[], header: string) => row[indexes[requiredHeaders.indexOf(header)] ]?.trim() ?? "";

  for (let rowIndex = 1; rowIndex < rows.length; rowIndex += 1) {
    const row = rows[rowIndex];
    if (!row.some((value) => value.trim() !== "")) continue;
    const categoryName = get(row, "分類名稱");
    const productName = get(row, "商品名稱");
    if (!categoryName || !productName) throw new Error(`第 ${rowIndex + 1} 列必須填寫分類名稱與商品名稱。`);
    const price = parseMoney(get(row, "價格"), "價格", rowIndex + 1);
    const categoryKey = categoryName.normalize("NFC").toLocaleLowerCase();
    let category = categoryByName.get(categoryKey);
    if (!category) {
      category = { id: newId("category"), name: categoryName, sortOrder: categories.length + 1 };
      categoryByName.set(categoryKey, category); categories.push(category);
    }
    const productKey = `${category.id}\u0000${productName.normalize("NFC").toLocaleLowerCase()}`;
    let item = itemByKey.get(productKey);
    if (!item) {
      item = { id: newId("item"), categoryId: category.id, name: productName, price, isMarketPrice: false, kitchenPrinter: "", printLabel: true, available: true, modifierGroupIds: [] };
      itemByKey.set(productKey, item); items.push(item); itemOrder.set(productKey, items.length);
      categoryItemPrices.set(productKey, price);
    } else if (categoryItemPrices.get(productKey) !== price) {
      throw new Error(`第 ${rowIndex + 1} 列的商品「${productName}」價格與同分類前列不一致。`);
    }

    const groupName = get(row, "客製化群組");
    const optionName = get(row, "選項名稱");
    if (!groupName && !optionName) continue;
    if (!groupName || !optionName) throw new Error(`第 ${rowIndex + 1} 列有客製化選項時，群組名稱與選項名稱都必須填寫。`);
    const required = parseRequired(get(row, "是否必選(是/否)"), rowIndex + 1);
    const mode = parseMode(get(row, "選擇方式(單選/多選)"), rowIndex + 1);
    const maxText = get(row, "最多可選數量");
    const maxSelect = maxText ? Number(maxText) : mode === "single" ? 1 : 0;
    if (!Number.isSafeInteger(maxSelect) || maxSelect < 0 || (mode === "single" && maxSelect !== 1)) {
      throw new Error(`第 ${rowIndex + 1} 列最多可選數量不正確；單選填 1，多選填 0（不限）或正整數。`);
    }
    const groupKey = `${item.id}\u0000${groupName.normalize("NFC").toLocaleLowerCase()}`;
    let group = groupByKey.get(groupKey);
    if (!group) {
      group = { id: newId("group"), name: groupName, required, maxSelect: mode === "multiple" ? maxSelect : 1, options: [] };
      groupByKey.set(groupKey, group); groups.push(group); item.modifierGroupIds.push(group.id);
    } else if (group.required !== required || group.maxSelect !== (mode === "multiple" ? maxSelect : 1)) {
      throw new Error(`第 ${rowIndex + 1} 列客製化群組「${groupName}」的必選或選擇限制與前列不一致。`);
    }
    const optionPrice = parseMoney(get(row, "加價金額") || "0", "加價金額", rowIndex + 1);
    const sameName = group.options.find((option) => option.name.normalize("NFC").toLocaleLowerCase() === optionName.normalize("NFC").toLocaleLowerCase());
    if (sameName && sameName.price !== optionPrice) throw new Error(`第 ${rowIndex + 1} 列選項「${optionName}」重複但加價不同。`);
    if (!sameName) group.options.push({ id: newId("option"), name: optionName, price: optionPrice });
  }

  if (!categories.length || !items.length) throw new Error("匯入資料至少需要一個分類與一項商品。");
  const duplicateGroupWithoutOptions = groups.find((group) => group.options.length === 0);
  if (duplicateGroupWithoutOptions) throw new Error(`客製化群組「${duplicateGroupWithoutOptions.name}」沒有選項。`);
  return mergeImportedMenu({
    updatedAt: Date.now(),
    updatedBy: "hq",
    tables: [...(existing.tables ?? [])],
    kitchenPrinters: [...(existing.kitchenPrinters ?? [])],
    categories,
    items,
    modifierGroups: groups,
    addons: (existing.addons ?? existing.orderExtras ?? []).map((addon) => ({ id: addon.id, name: addon.name, price: Number(addon.price) || 0 })),
  }, existing);
}

export function menuFromCsv(text: string, existing: ExistingMenu = {}): MenuSyncDocument {
  return menuFromRows(parseCsvRows(text), existing);
}

export function menuFromXlsx(bytes: Uint8Array, existing: ExistingMenu = {}): MenuSyncDocument {
  return menuFromRows(parseXlsxRows(bytes), existing);
}

export function base64ToBytes(base64: string): Uint8Array {
  const clean = base64.replace(/\s/g, "");
  if (clean.length % 4 !== 0 || clean.length > 15 * 1024 * 1024) throw new Error("Excel 檔案編碼不正確或超過安全大小限制。");
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  const lookup = new Int16Array(128).fill(-1);
  for (let index = 0; index < alphabet.length; index += 1) lookup[alphabet.charCodeAt(index)] = index;
  const output = new Uint8Array(Math.floor(clean.length * 3 / 4) - (clean.endsWith("==") ? 2 : clean.endsWith("=") ? 1 : 0));
  let out = 0;
  for (let index = 0; index < clean.length; index += 4) {
    const a = lookup[clean.charCodeAt(index)] ?? -1;
    const b = lookup[clean.charCodeAt(index + 1)] ?? -1;
    const c = clean[index + 2] === "=" ? 0 : lookup[clean.charCodeAt(index + 2)] ?? -1;
    const d = clean[index + 3] === "=" ? 0 : lookup[clean.charCodeAt(index + 3)] ?? -1;
    if (a < 0 || b < 0 || c < 0 || d < 0) throw new Error("Excel 檔案含有無效的 Base64 字元。");
    const bits = (a << 18) | (b << 12) | (c << 6) | d;
    if (out < output.length) output[out++] = (bits >> 16) & 255;
    if (out < output.length) output[out++] = (bits >> 8) & 255;
    if (out < output.length) output[out++] = bits & 255;
  }
  return output;
}
