import type { KitchenSmartSplitCategory, KitchenSmartSplitSettings } from "./native";

const BUILTIN_CATEGORIES: KitchenSmartSplitCategory[] = [
  { id: "preset-rice", name: "飯類 / 主食", kitchenKeywords: "飯, 丼, 便當, 燴飯, 炒飯, 粥, 滷肉, 控肉, 雞腿, 排骨, 咖哩", kitchenPrinterProfileId: "", printLabel: true },
  { id: "preset-noodles", name: "麵類", kitchenKeywords: "麵, 粉, 河粉, 烏龍, 意麵, 冬粉, 麵線, 板條, 粄條, 拉麵, 義大利麵, 炒麵", kitchenPrinterProfileId: "", printLabel: true },
  { id: "preset-soup", name: "湯類 / 鍋物", kitchenKeywords: "湯, 羹, 鍋, 味噌, 貢丸, 魚丸, 蛤蜊, 四神", kitchenPrinterProfileId: "", printLabel: true },
  { id: "preset-fried", name: "炸物 / 點心", kitchenKeywords: "炸, 酥, 雞排, 薯條, 甜不辣, 鹽酥, 雞塊, 雞翅, 煎餃, 鍋貼, 蘿蔔糕, 蛋餅, 吐司, 漢堡, 三明治, 抓餅", kitchenPrinterProfileId: "", printLabel: true },
  { id: "preset-drinks", name: "飲品 / 飲料", kitchenKeywords: "茶, 奶, 咖啡, 飲, 汁, 檸檬, 冬瓜, 可樂, 汽水, 冰沙, 豆漿, 拿鐵, 美式, 綠茶, 紅茶, 烏龍茶, 奶茶, -湯, -鍋", kitchenPrinterProfileId: "", printLabel: true },
  { id: "preset-sides", name: "小菜 / 青菜", kitchenKeywords: "菜, 豆腐, 豆干, 海帶, 滷味, 皮蛋, 小菜, 沙拉", kitchenPrinterProfileId: "", printLabel: true },
];

export function createDefaultKitchenSmartSplitSettings(): KitchenSmartSplitSettings {
  return { labelUsesComboSplit: true, categories: BUILTIN_CATEGORIES.map((category) => ({ ...category })) };
}

export function normalizeKitchenSmartSplitSettings(value: unknown): KitchenSmartSplitSettings {
  const source = value && typeof value === "object" ? value as Partial<KitchenSmartSplitSettings> : {};
  const savedCategories = Array.isArray(source.categories) ? source.categories : [];
  const byId = new Map(savedCategories.filter((entry): entry is KitchenSmartSplitCategory => !!entry && typeof entry === "object" && typeof entry.id === "string").map((entry) => [entry.id, entry]));
  const presets = BUILTIN_CATEGORIES.map((base) => {
    const saved = byId.get(base.id);
    return {
      ...base,
      ...(saved || {}),
      id: base.id,
      name: typeof saved?.name === "string" && saved.name.trim() ? saved.name.trim() : base.name,
      kitchenKeywords: typeof saved?.kitchenKeywords === "string" ? saved.kitchenKeywords : base.kitchenKeywords,
      kitchenPrinterProfileId: typeof saved?.kitchenPrinterProfileId === "string" ? saved.kitchenPrinterProfileId : "",
      printLabel: typeof saved?.printLabel === "boolean" ? saved.printLabel : true,
    };
  });
  const custom = savedCategories
    .filter((entry): entry is KitchenSmartSplitCategory => !!entry && typeof entry === "object" && typeof entry.id === "string" && !BUILTIN_CATEGORIES.some((base) => base.id === entry.id))
    .map((entry) => ({
      id: entry.id.trim(),
      name: String(entry.name || "自訂分類").trim() || "自訂分類",
      kitchenKeywords: String(entry.kitchenKeywords || ""),
      kitchenPrinterProfileId: String(entry.kitchenPrinterProfileId || ""),
      printLabel: entry.printLabel !== false,
    }))
    .filter((entry) => entry.id);
  return { labelUsesComboSplit: source.labelUsesComboSplit !== false, categories: [...presets, ...custom] };
}

export function isKitchenSmartSplitCustomized(value: unknown): boolean {
  const settings = normalizeKitchenSmartSplitSettings(value);
  if (!settings.labelUsesComboSplit || settings.categories.length !== BUILTIN_CATEGORIES.length) return true;
  return settings.categories.some((category, index) => {
    const base = BUILTIN_CATEGORIES[index];
    return category.name !== base.name || category.kitchenKeywords !== base.kitchenKeywords || !!category.kitchenPrinterProfileId || !category.printLabel;
  });
}

export type KitchenRouteCategory = {
  id: string;
  name: string;
  kitchenKeywords?: string;
  kitchenPrinterProfileId?: string;
  printLabel?: boolean;
  menuCategoryId?: string;
};

export type KitchenRouteResult = {
  routeCategoryId?: string;
  routeMenuCategoryId?: string;
  routeCategoryName?: string;
  routeKitchenPrinterProfileId?: string;
  routePrintLabel?: boolean;
};

export function normalizeKitchenRouteName(value: unknown): string {
  return String(value || "").replace(/【[^】]*】/gu, "").replace(/[\s\u3000]+/gu, "").trim().toLocaleLowerCase("zh-TW");
}

function categoryAliases(category: Pick<KitchenRouteCategory, "name">): string[] {
  const parts = String(category.name || "").split(/[\/／]/u).map((part) => normalizeKitchenRouteName(part)).filter(Boolean);
  return Array.from(new Set(parts.flatMap((part) => [part, part.replace(/類$/u, "")]).filter(Boolean)));
}

function sameCategoryName(left: KitchenRouteCategory, right: KitchenRouteCategory): boolean {
  const leftAliases = categoryAliases(left);
  const rightAliases = categoryAliases(right);
  return leftAliases.some((alias) => rightAliases.includes(alias));
}

function buildRouteCategories(settings: KitchenSmartSplitSettings, menuCategories: KitchenRouteCategory[]): KitchenRouteCategory[] {
  const routed: KitchenRouteCategory[] = settings.categories.map((category) => {
    const legacy = menuCategories.find((candidate) => candidate.id === category.id || sameCategoryName(category, candidate));
    return {
      ...category,
      menuCategoryId: legacy?.id,
      kitchenPrinterProfileId: category.kitchenPrinterProfileId || legacy?.kitchenPrinterProfileId || "",
    };
  });
  for (const legacy of menuCategories) {
    if (!routed.some((category) => category.id === legacy.id || sameCategoryName(category, legacy))) routed.push({ ...legacy, printLabel: true });
  }
  return routed;
}

function findMenuProduct(name: string, itemIds: string[], menuItems: Record<string, unknown>[]): Record<string, unknown> | undefined {
  const byId = menuItems.find((candidate) => {
    const id = String(candidate.id ?? candidate.itemId ?? candidate.productId ?? "").trim();
    return !!id && itemIds.includes(id);
  });
  if (byId) return byId;
  const normalizedName = normalizeKitchenRouteName(name);
  return normalizedName ? menuItems.find((candidate) => normalizeKitchenRouteName(candidate.name ?? candidate.productName) === normalizedName) : undefined;
}

function mapMenuCategory(categoryId: string, categoryName: string, categories: KitchenRouteCategory[]): KitchenRouteCategory | undefined {
  const normalizedName = normalizeKitchenRouteName(categoryName);
  return categories.find((candidate) => candidate.id === categoryId || candidate.menuCategoryId === categoryId || (normalizedName && categoryAliases(candidate).includes(normalizedName)));
}

function routeForCategory(category: KitchenRouteCategory | undefined): KitchenRouteResult {
  if (!category) return {};
  return {
    routeCategoryId: category.id,
    ...(category.menuCategoryId ? { routeMenuCategoryId: category.menuCategoryId } : {}),
    routeCategoryName: category.name,
    ...(category.kitchenPrinterProfileId ? { routeKitchenPrinterProfileId: category.kitchenPrinterProfileId } : {}),
    routePrintLabel: category.printLabel !== false,
  };
}

function splitKeywords(value: string): { positive: string[]; excluded: string[] } {
  const positive: string[] = [];
  const excluded: string[] = [];
  for (const raw of String(value || "").split(/[,，、]/u).map((entry) => entry.trim()).filter(Boolean)) {
    const isExcluded = raw.startsWith("-");
    const keyword = normalizeKitchenRouteName(isExcluded ? raw.slice(1) : raw);
    if (keyword) (isExcluded ? excluded : positive).push(keyword);
  }
  return { positive, excluded };
}

export function splitKitchenCombinationName(value: string): string[] {
  return String(value || "").split(/\s*(?:\+|＋|加|附|&|／|\/)\s*/u).map((part) => part.trim()).filter(Boolean);
}

export function spansDistinctKitchenCategories(categoryIds: Array<string | undefined>): boolean {
  const ids = categoryIds.filter((id): id is string => Boolean(id));
  return ids.length > 1 && ids.length === categoryIds.length && new Set(ids).size > 1;
}

export function resolveKitchenRoute(
  name: string,
  itemIds: string[],
  upstreamCategoryId: string,
  upstreamCategoryName: string,
  settingsValue: unknown,
  menuCategories: KitchenRouteCategory[],
  menuItems: Record<string, unknown>[],
): KitchenRouteResult {
  const settings = normalizeKitchenSmartSplitSettings(settingsValue);
  const categories = buildRouteCategories(settings, menuCategories);
  const normalizedName = normalizeKitchenRouteName(name);
  const exactProduct = findMenuProduct(name, itemIds, menuItems);

  // Priority 1: exact menu product ID/name, then its exact known category.
  if (exactProduct) {
    const exactCategory = mapMenuCategory(String(exactProduct.categoryId ?? exactProduct.category ?? "").trim(), String(exactProduct.categoryName ?? ""), categories);
    if (exactCategory) return routeForCategory(exactCategory);
  }

  // Priority 2: longest matching category core suffix; slash-separated preset names provide aliases.
  const suffixMatch = categories.flatMap((category) => categoryAliases(category).map((core) => ({ category, core })))
    .filter(({ core }) => core && normalizedName.endsWith(core))
    .sort((a, b) => b.core.length - a.core.length)[0]?.category;
  if (suffixMatch) return routeForCategory(suffixMatch);

  // Priority 3: positive keywords; any matching -exclusion vetoes that category.
  for (const category of categories) {
    const { positive, excluded } = splitKeywords(category.kitchenKeywords || "");
    if (positive.some((keyword) => normalizedName.includes(keyword)) && !excluded.some((keyword) => normalizedName.includes(keyword))) return routeForCategory(category);
  }

  // If no classifier matched, retain a valid upstream category/profile, but do not invent a route.
  const upstream = mapMenuCategory(upstreamCategoryId, upstreamCategoryName, categories);
  return routeForCategory(upstream);
}
