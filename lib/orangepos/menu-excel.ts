export const MENU_EXCEL_HEADERS = [
  "資料列類型", "分類代碼", "分類名稱", "商品代碼", "商品名稱", "售價", "商品狀態", "商品價格類型", "出單機代碼", "列印貼紙",
  "客製化群組代碼", "客製化群組名稱", "群組必選", "群組最多選", "選項代碼", "選項名稱", "加減價符號", "加減價金額",
  "整單選項代碼", "整單選項名稱", "整單加減價符號", "整單加減價金額", "桌號設定（JSON）", "廚房印表機設定（JSON）", "廚房分單關鍵字", "指定廚房機 Profile 代碼",
] as const;
const LEGACY_MENU_EXCEL_HEADERS = MENU_EXCEL_HEADERS.slice(0, 24);

const asArray = (value: unknown): Record<string, unknown>[] => Array.isArray(value) ? value.filter((entry): entry is Record<string, unknown> => !!entry && typeof entry === "object" && !Array.isArray(entry)) : [];
const text = (value: unknown) => value == null ? "" : String(value);
const makeId = (prefix: string) => `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
const csvCell = (value: unknown) => {
  const raw = text(value);
  return /[",\r\n]/.test(raw) ? `"${raw.replace(/"/g, '""')}"` : raw;
};
const signedPrice = (value: unknown) => {
  const amount = Number(value ?? 0);
  if (!Number.isSafeInteger(amount) || Math.abs(amount) > 100_000) throw new Error("客製化選項加減價須為 -100000 至 100000 的整數。");
  return [amount > 0 ? "+" : amount < 0 ? "-" : "0", Math.abs(amount)];
};

function groupsFor(item: Record<string, unknown>, byId: Map<string, Record<string, unknown>>) {
  const direct = asArray(item.options ?? item.modifierGroups ?? item.customizations);
  if (direct.length) return direct;
  const refs = Array.isArray(item.modifierGroupIds) ? item.modifierGroupIds.map(String) : [];
  return refs.map((id) => byId.get(id)).filter((group): group is Record<string, unknown> => !!group);
}

export function menuToExcelCsv(menu: Record<string, unknown>): string {
  const categories = asArray(menu.categories);
  const globalItems = asArray(menu.items ?? menu.products);
  const globalGroups = asArray(menu.modifierGroups ?? menu.groups);
  const groupsById = new Map<string, Record<string, unknown>>();
  for (const group of globalGroups) { const groupId = text(group.id ?? group.groupId); if (groupId) groupsById.set(groupId, group); }
  const items: Record<string, unknown>[] = globalItems.length ? globalItems : categories.flatMap((category) => asArray(category.items ?? category.products ?? category.menuItems).map((item) => ({ ...item, categoryId: item.categoryId ?? category.id ?? category.categoryId })));
  const rows: unknown[][] = [];
  const row = (...values: unknown[]) => rows.push(Array.from({ length: MENU_EXCEL_HEADERS.length }, (_, index) => values[index] ?? ""));

  categories.forEach((category, index) => row("分類", category.id ?? category.categoryId ?? `category-${index + 1}`, category.name ?? category.label ?? "", ...Array(21).fill(""), category.kitchenKeywords ?? "", category.kitchenPrinterProfileId ?? ""));
  for (const item of items) {
    const itemId = text(item.id ?? item.itemId ?? item.productId ?? item.code);
    const categoryId = text(item.categoryId ?? item.category);
    const category = categories.find((candidate) => text(candidate.id ?? candidate.categoryId) === categoryId || text(candidate.name ?? candidate.label) === categoryId);
    const actualCategoryId = text(category?.id ?? category?.categoryId ?? categoryId);
    const categoryName = text(category?.name ?? category?.label ?? item.categoryName ?? (typeof item.category === "string" ? item.category : ""));
    const basePrice = Number(item.price ?? item.unitPrice ?? 0);
    if (!itemId || !text(item.name ?? item.productName).trim() || !Number.isSafeInteger(basePrice) || basePrice < 0) throw new Error("匯出失敗：商品代碼／名稱或售價無效。");
    const status = item.available === false || item.active === false || item.soldOut === true || item.unavailable === true ? "下架" : "上架";
    const priceMode = item.isMarketPrice === true || item.isVariablePrice === true || item.timePrice === true ? "時價" : "一般";
    const base = ["商品", actualCategoryId, categoryName, itemId, item.name ?? item.productName, basePrice, status, priceMode, item.kitchenPrinter ?? item.kitchenStation ?? item.kitchen ?? "", (item.printLabel ?? item.printLabels ?? item.printSticker) === false ? "否" : "是"];
    const groups = groupsFor(item, groupsById);
    if (!groups.length) { row(...base); continue; }
    for (const group of groups) {
      const groupId = text(group.id ?? group.groupId);
      const groupName = text(group.name ?? group.title ?? group.label);
      if (!groupId || !groupName.trim()) throw new Error("匯出失敗：客製化群組代碼或名稱為空白。");
      const options = asArray(group.options ?? group.choices ?? group.items);
      const required = group.required === true || Number(group.min ?? group.minSelect ?? 0) > 0;
      const max = group.maxSelect ?? group.max ?? group.maxSelections ?? "";
      const groupBase = [...base, groupId, groupName, required ? "是" : "否", max == null || Number(max) <= 0 ? "" : max];
      if (!options.length) { row(...groupBase); continue; }
      for (const option of options) {
        const optionId = text(option.id ?? option.optionId ?? option.choiceId);
        const optionName = text(option.name ?? option.label ?? option.title);
        if (!optionId || !optionName.trim()) throw new Error("匯出失敗：客製化選項代碼或名稱為空白。");
        const [sign, amount] = signedPrice(option.price ?? option.extraPrice ?? option.addPrice);
        row(...groupBase, optionId, optionName, sign, amount);
      }
    }
  }
  for (const extra of asArray(menu.addons ?? menu.orderExtras)) {
    const extraId = text(extra.id ?? extra.orderExtraId);
    const name = text(extra.name ?? extra.label);
    const [sign, amount] = signedPrice(extra.price ?? 0);
    if (!extraId || !name.trim() || sign === "-") throw new Error("整單選項需有代碼與名稱，且價格不可為負數。");
    row("整單選項", ...Array(17).fill(""), extraId, name, sign, amount);
  }
  const tables = JSON.stringify(Array.isArray(menu.tables) ? menu.tables : []);
  const printers = JSON.stringify(Array.isArray(menu.kitchenPrinters) ? menu.kitchenPrinters : []);
  row("菜單設定", ...Array(21).fill(""), tables, printers);
  return `\uFEFF${[MENU_EXCEL_HEADERS, ...rows].map((cells) => cells.map(csvCell).join(",")).join("\r\n")}\r\n`;
}

function parseCsv(source: string): string[][] {
  const input = source.replace(/^\uFEFF/, "");
  const rows: string[][] = [];
  let row: string[] = [], cell = "", quoted = false;
  for (let i = 0; i < input.length; i++) {
    const char = input[i];
    if (quoted) {
      if (char === '"' && input[i + 1] === '"') { cell += '"'; i++; }
      else if (char === '"') quoted = false;
      else cell += char;
    } else if (char === '"' && cell === "") quoted = true;
    else if (char === ",") { row.push(cell); cell = ""; }
    else if (char === "\n") { row.push(cell.replace(/\r$/, "")); rows.push(row); row = []; cell = ""; }
    else cell += char;
  }
  if (quoted) throw new Error("CSV 引號未成對，請使用此頁匯出的範本格式。");
  if (cell.length || row.length) { row.push(cell.replace(/\r$/, "")); rows.push(row); }
  return rows.filter((cells) => cells.some((value) => value.trim() !== ""));
}

const integer = (value: string, label: string, allowBlank = false) => {
  if (allowBlank && value.trim() === "") return null;
  if (!/^-?\d+$/.test(value.trim())) throw new Error(`${label}必須是整數。`);
  const result = Number(value);
  if (!Number.isSafeInteger(result)) throw new Error(`${label}超出可用範圍。`);
  return result;
};
const priceFrom = (sign: string, amountText: string, label: string, max = 100_000) => {
  const amount = integer(amountText, label);
  if (amount == null || amount < 0 || amount > max) throw new Error(`${label}須為 0 至 ${max} 的整數。`);
  const normalizedSign = sign.trim();
  if (!["+", "-", "0", ""].includes(normalizedSign)) throw new Error(`${label}符號只能是 +、- 或 0。`);
  if ((normalizedSign === "0" || normalizedSign === "") && amount !== 0) throw new Error(`${label}有金額時必須標示 + 或 -。`);
  return normalizedSign === "-" ? -amount : amount;
};
const parseJsonList = (value: string, label: string): unknown[] => {
  if (!value.trim()) return [];
  try { const result = JSON.parse(value); if (!Array.isArray(result)) throw new Error(); return result; }
  catch { throw new Error(`${label}必須是 JSON 陣列。`); }
};

export function excelCsvToMenu(source: string): Record<string, unknown> {
  const rows = parseCsv(source);
  const isLegacy = rows.length > 0 && rows[0].length === LEGACY_MENU_EXCEL_HEADERS.length && LEGACY_MENU_EXCEL_HEADERS.every((header, index) => rows[0][index]?.trim() === header);
  if (!rows.length || (!isLegacy && (rows[0].length !== MENU_EXCEL_HEADERS.length || MENU_EXCEL_HEADERS.some((header, index) => rows[0][index]?.trim() !== header)))) throw new Error("欄位標題不符 OrangePOS 共用 Excel 菜單格式；請使用匯出的範本，不要加入成本／庫存欄位。");
  const categories = new Map<string, { id: string; name: string; sortOrder: number; kitchenKeywords: string; kitchenPrinterProfileId: string }>();
  const items = new Map<string, Record<string, unknown> & { modifierGroupIds: string[] }>();
  const groups = new Map<string, { id: string; name: string; required: boolean; maxSelect: number | null; options: Array<{ id: string; name: string; price: number }> }>();
  const extras = new Map<string, { id: string; name: string; price: number }>();
  let tables: unknown[] = [], kitchenPrinters: unknown[] = [], settingsSeen = false;
  const read = (cells: string[]) => Array.from({ length: MENU_EXCEL_HEADERS.length }, (_, index) => cells[index] ?? "");
  for (const cells of rows.slice(1)) {
    const [kind, categoryIdRaw, categoryNameRaw, itemIdRaw, itemNameRaw, priceRaw, status, priceMode, kitchenPrinter, printLabel, groupIdRaw, groupNameRaw, requiredRaw, maxRaw, optionIdRaw, optionNameRaw, sign, amountRaw, extraIdRaw, extraNameRaw, extraSign, extraAmountRaw, tablesRaw, printersRaw] = read(cells);
    if (kind === "分類") {
      const id = categoryIdRaw.trim(), name = categoryNameRaw.trim();
      if (!id || !name || categories.has(id)) throw new Error("分類列的代碼／名稱不可空白，分類代碼不可重複。");
      categories.set(id, { id, name, sortOrder: categories.size + 1, kitchenKeywords: cells[24]?.trim() || "", kitchenPrinterProfileId: cells[25]?.trim() || "" });
    } else if (kind === "商品") {
      const categoryId = categoryIdRaw.trim(), itemId = itemIdRaw.trim(), name = itemNameRaw.trim();
      const category = categories.get(categoryId);
      if (!category || !itemId || !name) throw new Error("商品列必須引用已存在的分類，並填寫商品代碼及商品名稱。");
      const price = integer(priceRaw, "售價");
      if (price == null || price < 0) throw new Error("商品售價須為 0 以上整數。");
      if (!["上架", "下架"].includes(status.trim()) || !["一般", "時價"].includes(priceMode.trim()) || !["是", "否"].includes(printLabel.trim())) throw new Error("商品狀態／價格類型／列印貼紙欄位格式無效。");
      const current = items.get(itemId);
      if (current && (current.categoryId !== categoryId || current.name !== name || current.price !== price || current.available !== (status.trim() === "上架") || current.isMarketPrice !== (priceMode.trim() === "時價") || current.kitchenPrinter !== kitchenPrinter || current.printLabel !== (printLabel.trim() === "是"))) throw new Error(`商品代碼「${itemId}」的重複列資料不一致。`);
      const item = current ?? { id: itemId, categoryId, name, price, available: status.trim() === "上架", isMarketPrice: priceMode.trim() === "時價", kitchenPrinter, printLabel: printLabel.trim() === "是", modifierGroupIds: [] };
      items.set(itemId, item);
      const groupId = groupIdRaw.trim(), groupName = groupNameRaw.trim();
      if (groupId || groupName || optionIdRaw.trim() || optionNameRaw.trim()) {
        if (!groupId || !groupName) throw new Error("客製化群組代碼與名稱必須同時填寫。");
        const required = requiredRaw.trim() === "是";
        if (!["是", "否", ""].includes(requiredRaw.trim())) throw new Error("群組必選欄位只能填是或否。");
        const maxSelect = integer(maxRaw, "群組最多選", true);
        if (maxSelect != null && maxSelect < 1) throw new Error("群組最多選須為正整數或留白表示不限。");
        let group = groups.get(groupId);
        if (!group) { group = { id: groupId, name: groupName, required, maxSelect, options: [] }; groups.set(groupId, group); }
        else if (group.name !== groupName || group.required !== required || group.maxSelect !== maxSelect) throw new Error(`群組代碼「${groupId}」的設定不一致。`);
        if (!item.modifierGroupIds.includes(groupId)) item.modifierGroupIds.push(groupId);
        if (optionIdRaw.trim() || optionNameRaw.trim() || amountRaw.trim() || sign.trim()) {
          const optionId = optionIdRaw.trim(), optionName = optionNameRaw.trim();
          if (!optionId || !optionName) throw new Error("選項代碼與選項名稱必須同時填寫。");
          const optionPrice = priceFrom(sign, amountRaw, "客製化加減價");
          const previous = group.options.find((option) => option.id === optionId);
          if (previous && (previous.name !== optionName || previous.price !== optionPrice)) throw new Error(`選項代碼「${optionId}」的重複列資料不一致。`);
          if (!previous) group.options.push({ id: optionId, name: optionName, price: optionPrice });
        }
      }
    } else if (kind === "整單選項") {
      const id = extraIdRaw.trim(), name = extraNameRaw.trim();
      if (!id || !name) throw new Error("整單選項必須有代碼及名稱。");
      const price = priceFrom(extraSign, extraAmountRaw, "整單選項價格");
      if (price < 0) throw new Error("整單選項價格不可為負數。");
      if (extras.has(id)) throw new Error(`整單選項代碼「${id}」不可重複。`);
      extras.set(id, { id, name, price });
    } else if (kind === "菜單設定") {
      if (settingsSeen) throw new Error("菜單設定列不可重複。");
      tables = parseJsonList(tablesRaw, "桌號設定");
      kitchenPrinters = parseJsonList(printersRaw, "廚房印表機設定");
      settingsSeen = true;
    } else {
      throw new Error(`無法辨識的資料列類型「${kind}」。`);
    }
  }
  if (!categories.size) throw new Error("菜單至少要有一個分類列。");
  const itemsOut = [...items.values()];
  const categoryIds = new Set(categories.keys());
  if (itemsOut.some((item) => !categoryIds.has(String(item.categoryId)))) throw new Error("存在無法對應分類的商品。");
  return { updatedAt: Date.now(), updatedBy: "hq", tables, kitchenPrinters, categories: [...categories.values()], items: itemsOut, modifierGroups: [...groups.values()], addons: [...extras.values()] };
}
