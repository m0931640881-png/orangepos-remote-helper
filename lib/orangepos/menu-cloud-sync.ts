type MenuRecord = Record<string, unknown>;

export const MENU_WORKER_URL = "https://orangepos-tw.com";
export const MENU_CLOUD_SYNC_INTERVAL_MS = 60 * 60 * 1000;

const MENU_METADATA_FIELDS = [
  "businessHours", "weeklyOpenDays", "announcements", "announcement", "notice", "notices",
  "homeNotice", "simpleNotes", "orderExtras", "addons", "storeName", "logo", "logoUrl",
  "posters", "carouselPosters", "theme", "storeTheme", "store_theme", "stylePack",
] as const;

function asRecord(value: unknown): MenuRecord {
  return value !== null && typeof value === "object" && !Array.isArray(value)
    ? value as MenuRecord
    : {};
}

function asArray(value: unknown): unknown[] {
  return Array.isArray(value) ? value : [];
}

function firstArray(...values: unknown[]): unknown[] {
  const arrays = values.filter(Array.isArray) as unknown[][];
  return arrays.find((value) => value.length > 0) ?? arrays[0] ?? [];
}

function menuMetadata(...records: MenuRecord[]): MenuRecord {
  const metadata: MenuRecord = {};
  for (const key of MENU_METADATA_FIELDS) {
    for (const record of records) {
      if (record[key] !== undefined && record[key] !== null) {
        metadata[key] = record[key];
        break;
      }
    }
  }
  return metadata;
}

export function readMenuTimestamp(value: unknown): number {
  if (typeof value === "number" && Number.isFinite(value) && value > 0) return value;
  if (typeof value !== "string" || !value.trim()) return 0;
  const numeric = Number(value);
  if (Number.isFinite(numeric) && numeric > 0) return numeric;
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
}

/** Read Worker format B, preferring its nested menu values and top-level timestamp. */
export function readWorkerMenuResponse(value: unknown): { updatedAt: number; menu: MenuRecord } {
  const outer = asRecord(value);
  const data = asRecord(outer.data);
  const envelope = { ...outer, ...data };
  const nested = asRecord(envelope.menu);
  const source = Object.keys(nested).length ? nested : envelope;
  const categories = firstArray(source.categories, envelope.categories, outer.categories);
  const products = firstArray(source.products, source.items, envelope.products, envelope.items, outer.products, outer.items);
  const groups = firstArray(source.groups, source.modifierGroups, envelope.groups, envelope.modifierGroups, outer.groups, outer.modifierGroups);
  const tables = firstArray(source.tables, envelope.tables, outer.tables);
  const updatedAt = readMenuTimestamp(outer.updatedAt) || readMenuTimestamp(envelope.updatedAt) || readMenuTimestamp(source.updatedAt);
  const items = products.map((value) => {
    const product = asRecord(value);
    const groupIds = firstArray(product.groupIds, product.modifierGroupIds);
    return { ...product, modifierGroupIds: groupIds, groupIds };
  });
  const modifierGroups = groups.map((value) => {
    const group = asRecord(value);
    const multi = group.multi === true || group.maxSelect === null || Number(group.maxSelect || 0) > 1;
    return { ...group, maxSelect: multi ? null : Number(group.maxSelect || 1) };
  });
  return {
    updatedAt,
    menu: {
      ...source,
      ...menuMetadata(source, envelope, outer),
      updatedAt,
      updatedBy: "hq",
      categories,
      items,
      products: items,
      groups,
      modifierGroups,
      tables,
    },
  };
}

/** Build Worker format B; keep equivalent arrays at the top level and under menu. */
export function buildMenuPostPayload(storeId: string, sourceValue: unknown) {
  const source = asRecord(sourceValue);
  const categories = asArray(source.categories);
  const sourceItems = asArray(source.items).length > 0
    ? asArray(source.items)
    : asArray(source.products);
  const items = sourceItems.map((value) => {
    const item = asRecord(value);
    const groupIds = asArray(item.groupIds).length > 0
      ? asArray(item.groupIds)
      : asArray(item.modifierGroupIds);
    return { ...item, groupIds };
  });
  const sourceGroups = asArray(source.groups).length > 0
    ? asArray(source.groups)
    : asArray(source.modifierGroups);
  const groups = sourceGroups.map((value) => {
    const group = asRecord(value);
    return {
      ...group,
      options: asArray(group.options),
      multi: group.multi === true || group.maxSelect === null || Number(group.maxSelect || 0) > 1,
    };
  });
  const tables = asArray(source.tables);
  const parsedUpdatedAt = Number(source.updatedAt);
  const updatedAt = Number.isSafeInteger(parsedUpdatedAt) && parsedUpdatedAt > 0
    ? parsedUpdatedAt
    : Date.now();
  const metadata = menuMetadata(source);
  const nestedMenu = { ...source, ...metadata, updatedAt, categories, items, products: items, groups, tables };

  return {
    storeId: storeId.trim(),
    updatedAt,
    ...metadata,
    categories,
    items,
    products: items,
    groups,
    tables,
    menu: nestedMenu,
  };
}

/** POST with one retry; callers intentionally do not await this in UI save flows. */
export async function postMenuToWorker(storeId: string, menu: unknown): Promise<boolean> {
  const payload = buildMenuPostPayload(storeId, menu);
  let lastError: unknown;
  for (let attempt = 0; attempt < 2; attempt += 1) {
    try {
      const response = await fetch(`${MENU_WORKER_URL}/api/menu`, {
        method: "POST",
        headers: { "Content-Type": "application/json", Accept: "application/json" },
        body: JSON.stringify(payload),
      });
      if (response.ok) return true;
      lastError = new Error(`HTTP ${response.status}`);
    } catch (error) {
      lastError = error;
    }
    if (attempt === 0) await new Promise((resolve) => setTimeout(resolve, 800));
  }
  console.warn(`OrangePOS menu POST failed for ${storeId} after one retry`, lastError);
  return false;
}
