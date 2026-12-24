import { useEffect, useMemo, useState } from "react";
import { Alert, Modal, Pressable, ScrollView, StyleSheet, Text, TextInput, View } from "react-native";
import * as DocumentPicker from "expo-document-picker";
import * as FileSystem from "expo-file-system/legacy";
import * as Sharing from "expo-sharing";
import { OrangePOSNative, type PrinterProfile } from "@/lib/orangepos/native";
import { excelCsvToMenu, menuToExcelCsv } from "@/lib/orangepos/menu-excel";

type Category = { id: string; name: string; sortOrder: number; kitchenKeywords?: string; kitchenPrinterProfileId?: string };
type MenuOption = { id: string; name: string; price: number };
type ModifierGroup = { id: string; name: string; required: boolean; maxSelect: number | null; options: MenuOption[] };
type MenuItem = {
  id: string; categoryId: string; name: string; price: number; isMarketPrice: boolean;
  kitchenPrinter: string; printLabel: boolean; available: boolean; modifierGroupIds: string[];
};
type MenuDocument = {
  updatedAt: number; updatedBy: "pos" | "hq"; tables: string[]; kitchenPrinters: string[];
  categories: Category[]; items: MenuItem[]; modifierGroups: ModifierGroup[]; addons: Array<{ id: string; name: string; price: number }>;
};
type SyncInfo = { source?: string; sourceLabel?: string; updatedAt?: string; updatedAtMs?: number; syncedAt?: string; syncedAtMs?: number; status?: string; statusLabel?: string; target?: string; error?: string; contentHash?: string };
type Draft = { id?: string; name: string; price: string; categoryId: string; available: boolean; groupId: string; groupName: string; optionsText: string };

const emptyMenu = (): MenuDocument => ({ updatedAt: 0, updatedBy: "hq", tables: [], kitchenPrinters: [], categories: [], items: [], modifierGroups: [], addons: [] });
const id = (prefix: string) => `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;

export function MenuManagementModal({ visible, onClose, printerProfiles = [] }: { visible: boolean; onClose: () => void; printerProfiles?: PrinterProfile[] }) {
  const [menu, setMenu] = useState<MenuDocument>(emptyMenu);
  const [syncInfo, setSyncInfo] = useState<SyncInfo>({});
  const [activeCategoryId, setActiveCategoryId] = useState("");
  const [categoryDraft, setCategoryDraft] = useState("");
  const [categoryKeywordsDraft, setCategoryKeywordsDraft] = useState("");
  const [categoryPrinterDraft, setCategoryPrinterDraft] = useState("");
  const [editingCategoryId, setEditingCategoryId] = useState("");
  const [draft, setDraft] = useState<Draft | null>(null);
  const [notice, setNotice] = useState("");
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);

  const activeCategory = useMemo(() => menu.categories.find((category) => category.id === activeCategoryId) ?? menu.categories[0] ?? null, [menu.categories, activeCategoryId]);
  const visibleItems = useMemo(() => activeCategory ? menu.items.filter((item) => item.categoryId === activeCategory.id) : [], [menu.items, activeCategory]);

  async function loadMenu() {
    setLoading(true);
    setNotice("");
    try {
      const raw = await OrangePOSNative.getMenuEditorState();
      const result = JSON.parse(raw) as { ok?: boolean; menu?: MenuDocument; syncInfo?: SyncInfo; error?: string };
      if (result.ok === false) throw new Error(result.error || "無法載入菜單。");
      const loaded = result.menu ?? emptyMenu();
      setMenu(loaded);
      setSyncInfo(result.syncInfo ?? {});
      setActiveCategoryId((current) => loaded.categories.some((item) => item.id === current) ? current : loaded.categories[0]?.id ?? "");
    } catch (error) {
      setNotice(`菜單讀取失敗：${error instanceof Error ? error.message : String(error)}`);
    } finally { setLoading(false); }
  }

  useEffect(() => { if (visible) void loadMenu(); }, [visible]);

  function saveCategory() {
    const name = categoryDraft.trim();
    if (!name) { setNotice("分類名稱不可空白。"); return; }
    const printerId = categoryPrinterDraft.trim();
    if (printerId && !printerProfiles.some((profile) => profile.id === printerId && profile.enabled && profile.purpose === "kitchen")) {
      setNotice("指定廚房機必須是目前已啟用的廚房印表機。"); return;
    }
    setMenu((current) => {
      const categories = current.categories.map((category) => category.id === editingCategoryId ? { ...category, name, kitchenKeywords: categoryKeywordsDraft.trim(), kitchenPrinterProfileId: printerId } : category);
      if (!editingCategoryId) {
        const created = { id: id("category"), name, sortOrder: categories.length + 1, kitchenKeywords: categoryKeywordsDraft.trim(), kitchenPrinterProfileId: printerId };
        categories.push(created);
        setActiveCategoryId(created.id);
      }
      return { ...current, categories };
    });
    setCategoryDraft(""); setCategoryKeywordsDraft(""); setCategoryPrinterDraft(""); setEditingCategoryId(""); setNotice("分類與廚房分單設定已在本機草稿更新；請按下方「儲存並同步」。");
  }

  function beginEditCategory(category: Category) { setEditingCategoryId(category.id); setCategoryDraft(category.name); setCategoryKeywordsDraft(category.kitchenKeywords || ""); setCategoryPrinterDraft(category.kitchenPrinterProfileId || ""); }

  function removeCategory(category: Category) {
    Alert.alert("刪除分類", `確定刪除「${category.name}」及所屬商品？`, [
      { text: "取消", style: "cancel" },
      { text: "刪除", style: "destructive", onPress: () => {
        setMenu((current) => {
          const removed = new Set(current.items.filter((item) => item.categoryId === category.id).flatMap((item) => item.modifierGroupIds));
          const items = current.items.filter((item) => item.categoryId !== category.id);
          const referenced = new Set(items.flatMap((item) => item.modifierGroupIds));
          const categories = current.categories.filter((item) => item.id !== category.id).map((item, index) => ({ ...item, sortOrder: index + 1 }));
          const next = { ...current, categories, items, modifierGroups: current.modifierGroups.filter((group) => !removed.has(group.id) || referenced.has(group.id)) };
          setActiveCategoryId(categories[0]?.id ?? ""); return next;
        });
        setDraft(null); setNotice("分類與其商品已在本機草稿刪除；請按下方「儲存並同步」。");
      } },
    ]);
  }

  function beginNewItem() {
    if (!activeCategory) { setNotice("請先新增或選擇分類。"); return; }
    setDraft({ name: "", price: "0", categoryId: activeCategory.id, available: true, groupId: "", groupName: "客製化選項", optionsText: "" });
  }

  function beginEditItem(item: MenuItem) {
    const firstGroupId = item.modifierGroupIds[0] ?? "";
    const group = menu.modifierGroups.find((candidate) => candidate.id === firstGroupId);
    setDraft({ id: item.id, name: item.name, price: String(item.price), categoryId: item.categoryId, available: item.available, groupId: firstGroupId, groupName: group?.name ?? "客製化選項", optionsText: group?.options.map((option) => option.price !== 0 ? `${option.name}：${option.price > 0 ? "+" : ""}${option.price}` : option.name).join("、") ?? "" });
  }

  function saveItem() {
    if (!draft) return;
    const name = draft.name.trim();
    const price = Number(draft.price);
    if (!name || !Number.isSafeInteger(price) || price < 0 || !menu.categories.some((category) => category.id === draft.categoryId)) {
      setNotice("商品名稱不可空白；價格須為 0 以上整數，且分類必須有效。"); return;
    }
    const options = [...new Map(draft.optionsText.split(/[、,，\n]/).map((value) => {
      const match = /^(.*?)(?:\s*[:：]\s*([+-]?\d+))?$/.exec(value.trim());
      const name = match?.[1]?.trim() ?? "";
      const price = match?.[2] ? Number(match[2]) : 0;
      return [name, { name, price } as const] as const;
    }).filter(([name, option]) => name && Number.isSafeInteger(option.price) && Math.abs(option.price) <= 100_000))].map(([, option]) => option);
    const itemId = draft.id ?? id("item");
    const next = JSON.parse(JSON.stringify(menu)) as MenuDocument;
    const old = next.items.find((item) => item.id === itemId);
    const oldRefs = old?.modifierGroupIds ?? [];
    let refs = [...oldRefs];
    const selectedGroupId = draft.groupId;
    const oldGroup = next.modifierGroups.find((group) => group.id === selectedGroupId);
    if (selectedGroupId) refs = refs.filter((groupId) => groupId !== selectedGroupId);
    if (options.length > 0) {
      const sharedByOtherItem = selectedGroupId && next.items.some((item) => item.id !== itemId && item.modifierGroupIds.includes(selectedGroupId));
      const groupId = oldGroup && !sharedByOtherItem ? oldGroup.id : id("group");
      const newOptions = options.map((option) => ({ id: oldGroup?.options.find((candidate) => candidate.name === option.name)?.id ?? id("option"), name: option.name, price: option.price }));
      const newGroup: ModifierGroup = { id: groupId, name: draft.groupName.trim() || "客製化選項", required: oldGroup?.required ?? false, maxSelect: oldGroup?.maxSelect ?? null, options: newOptions };
      next.modifierGroups = next.modifierGroups.filter((group) => group.id !== groupId && !(group.id === selectedGroupId && !sharedByOtherItem));
      next.modifierGroups.push(newGroup);
      refs = [groupId, ...refs];
    } else if (selectedGroupId && !next.items.some((item) => item.id !== itemId && item.modifierGroupIds.includes(selectedGroupId))) {
      next.modifierGroups = next.modifierGroups.filter((group) => group.id !== selectedGroupId);
    }
    const updated: MenuItem = { id: itemId, categoryId: draft.categoryId, name, price, isMarketPrice: old?.isMarketPrice ?? false, kitchenPrinter: old?.kitchenPrinter ?? "", printLabel: old?.printLabel ?? true, available: draft.available, modifierGroupIds: refs };
    next.items = old ? next.items.map((item) => item.id === itemId ? updated : item) : [...next.items, updated];
    setMenu(next); setActiveCategoryId(draft.categoryId); setDraft(null); setNotice("商品已在本機草稿更新；請按下方「儲存並同步」。");
  }

  function removeItem(item: MenuItem) {
    Alert.alert("刪除商品", `確定刪除「${item.name}」？`, [
      { text: "取消", style: "cancel" },
      { text: "刪除", style: "destructive", onPress: () => {
        setMenu((current) => {
          const items = current.items.filter((candidate) => candidate.id !== item.id);
          const used = new Set(items.flatMap((candidate) => candidate.modifierGroupIds));
          return { ...current, items, modifierGroups: current.modifierGroups.filter((group) => used.has(group.id)) };
        });
        if (draft?.id === item.id) setDraft(null);
        setNotice("商品已在本機草稿刪除；請按下方「儲存並同步」。");
      } },
    ]);
  }

  async function persistMenu() {
    if (saving) return;
    const badCategory = menu.categories.find((category) => !category.name.trim());
    const badItem = menu.items.find((item) => !item.name.trim() || !menu.categories.some((category) => category.id === item.categoryId) || !Number.isSafeInteger(item.price) || item.price < 0);
    if (badCategory || badItem) { setNotice("請先修正空白分類、商品名稱、分類引用或價格。"); return; }
    setSaving(true); setNotice("正在儲存本機菜單並同步…");
    try {
      const raw = await OrangePOSNative.saveMenuFromHelper(JSON.stringify(menu));
      const result = JSON.parse(raw) as { ok?: boolean; menu?: MenuDocument; syncInfo?: SyncInfo; message?: string; error?: string };
      if (!result.ok) throw new Error(result.error || "菜單儲存失敗。");
      if (result.menu) setMenu(result.menu);
      if (result.syncInfo) setSyncInfo(result.syncInfo);
      setNotice(result.message || "菜單已儲存。");
    } catch (error) {
      setNotice(`儲存失敗：${error instanceof Error ? error.message : String(error)}`);
    } finally { setSaving(false); }
  }

  async function importMenuCsv() {
    try {
      const picked = await DocumentPicker.getDocumentAsync({ type: ["text/csv", "text/comma-separated-values", "application/vnd.ms-excel", "text/plain"], copyToCacheDirectory: true, multiple: false });
      if (picked.canceled || !picked.assets[0]) return;
      const csv = await FileSystem.readAsStringAsync(picked.assets[0].uri, { encoding: FileSystem.EncodingType.UTF8 });
      const imported = excelCsvToMenu(csv) as Partial<MenuDocument>;
      const next: MenuDocument = {
        updatedAt: menu.updatedAt,
        updatedBy: menu.updatedBy,
        categories: imported.categories as Category[] ?? [],
        items: imported.items as MenuItem[] ?? [],
        modifierGroups: imported.modifierGroups as ModifierGroup[] ?? [],
        addons: imported.addons as MenuDocument["addons"] ?? [],
        tables: imported.tables as string[] ?? [],
        kitchenPrinters: imported.kitchenPrinters as string[] ?? [],
      };
      setMenu(next);
      setActiveCategoryId(next.categories[0]?.id ?? "");
      setDraft(null);
      setNotice("CSV 已匯入本機草稿，取代目前草稿；請核對後按「儲存並同步」套用。成本與庫存欄位不在共用格式內。");
    } catch (error) { setNotice(`Excel 菜單匯入失敗：${error instanceof Error ? error.message : String(error)}`); }
  }

  async function exportMenuCsv() {
    try {
      if (!FileSystem.cacheDirectory) throw new Error("此裝置無法使用暫存目錄。");
      const csv = menuToExcelCsv(menu as unknown as Record<string, unknown>);
      const stamp = new Date().toISOString().replace(/[-:]/g, "").replace(/\.\d{3}Z$/, "Z");
      const uri = `${FileSystem.cacheDirectory}OrangePOS-menu-${stamp}.csv`;
      await FileSystem.writeAsStringAsync(uri, csv, { encoding: FileSystem.EncodingType.UTF8 });
      if (!(await Sharing.isAvailableAsync())) throw new Error("此裝置目前沒有可用的分享／儲存目標。");
      await Sharing.shareAsync(uri, { mimeType: "text/csv", UTI: "public.comma-separated-values-text", dialogTitle: "匯出 OrangePOS 共用菜單 CSV" });
      setNotice("已開啟系統分享／儲存選單；請選擇 Excel 或檔案位置。");
    } catch (error) { setNotice(`Excel 菜單匯出失敗：${error instanceof Error ? error.message : String(error)}`); }
  }

  const statusColor = syncInfo.status === "synced" || syncInfo.status === "pending_host_confirmation" || syncInfo.status === "local_only" ? "#146c43" : syncInfo.status === "sync_unavailable" || syncInfo.status === "error" ? "#b42318" : "#667085";

  return <Modal visible={visible} animationType="slide" onRequestClose={onClose}>
    <View style={s.screen}>
      <View style={s.header}><View style={{ flex: 1 }}><Text style={s.title}>菜單設定</Text><Text style={s.subtitle}>分類、商品、價格、客製化選項及上架狀態</Text></View><Pressable accessibilityRole="button" onPress={onClose} style={s.close}><Text style={s.closeText}>關閉</Text></Pressable></View>
      <View style={s.syncCard}><Text style={s.syncTitle}>同步資訊</Text><Text style={s.syncLine}>來源：{syncInfo.sourceLabel || "尚未同步"}</Text><Text style={s.syncLine}>最後更新：{syncInfo.updatedAt || "—"}{syncInfo.updatedAtMs ? `（${syncInfo.updatedAtMs}）` : ""}</Text><Text style={s.syncLine}>最後同步／送出：{syncInfo.syncedAt || "—"}{syncInfo.syncedAtMs ? `（${syncInfo.syncedAtMs}）` : ""}</Text><Text selectable style={s.syncLine}>SHA-256：{syncInfo.contentHash || "尚無"}</Text><Text style={[s.syncLine, { color: statusColor }]}>狀態：{syncInfo.statusLabel || syncInfo.status || "待載入"}{syncInfo.target ? ` · ${syncInfo.target}` : ""}</Text>{syncInfo.error ? <Text style={s.error}>{syncInfo.error}</Text> : null}</View>
      {notice ? <Text style={s.notice}>{notice}</Text> : null}
      <ScrollView style={s.scroll} contentContainerStyle={s.content} keyboardShouldPersistTaps="handled">
        <View style={s.card}><Text style={s.sectionTitle}>分類</Text><View style={s.row}><TextInput value={categoryDraft} onChangeText={setCategoryDraft} style={[s.input, { flex: 1 }]} placeholder={editingCategoryId ? "編輯分類名稱" : "新增分類名稱"} maxLength={120} /><Pressable style={s.smallPrimary} onPress={saveCategory}><Text style={s.smallPrimaryText}>{editingCategoryId ? "儲存" : "新增"}</Text></Pressable>{editingCategoryId ? <Pressable style={s.smallButton} onPress={() => { setEditingCategoryId(""); setCategoryDraft(""); setCategoryKeywordsDraft(""); setCategoryPrinterDraft(""); }}><Text style={s.smallText}>取消</Text></Pressable> : null}</View>
          <Text style={s.label}>分單關鍵字（逗號分隔；前綴 - 表示排除詞）</Text><TextInput value={categoryKeywordsDraft} onChangeText={setCategoryKeywordsDraft} style={s.input} placeholder="例如：冬瓜, 檸檬, -湯" maxLength={500} />
          <Text style={s.label}>指定廚房印表機（未指定不額外分單）</Text><View style={s.chips}><Pressable onPress={() => setCategoryPrinterDraft("")} style={[s.chip, !categoryPrinterDraft && s.chipSelected]}><Text style={[s.chipText, !categoryPrinterDraft && s.chipTextSelected]}>不指定</Text></Pressable>{printerProfiles.filter((profile) => profile.enabled && profile.purpose === "kitchen").map((profile) => <Pressable key={profile.id} onPress={() => setCategoryPrinterDraft(profile.id)} style={[s.chip, categoryPrinterDraft === profile.id && s.chipSelected]}><Text style={[s.chipText, categoryPrinterDraft === profile.id && s.chipTextSelected]}>{profile.printerName || profile.host || profile.bluetoothAddress || profile.usbDeviceId || "廚房機"}</Text></Pressable>)}</View>
          {menu.categories.map((category) => <View key={category.id} style={[s.categoryRow, activeCategory?.id === category.id && s.selectedRow]}><Pressable style={{ flex: 1 }} onPress={() => { setActiveCategoryId(category.id); setDraft(null); }}><Text style={s.itemName}>{category.name}</Text><Text style={s.help}>{category.kitchenKeywords ? `關鍵字：${category.kitchenKeywords}` : "未設關鍵字"} · {category.kitchenPrinterProfileId ? printerProfiles.find((profile) => profile.id === category.kitchenPrinterProfileId)?.printerName || "已指定廚房機" : "未指定廚房機"}</Text></Pressable><Pressable style={s.smallButton} onPress={() => beginEditCategory(category)}><Text style={s.smallText}>編輯</Text></Pressable><Pressable style={s.smallDanger} onPress={() => removeCategory(category)}><Text style={s.dangerText}>刪除</Text></Pressable></View>)}
        </View>
        <View style={s.card}><View style={s.sectionHeader}><Text style={s.sectionTitle}>{activeCategory ? `${activeCategory.name}・商品` : "商品"}</Text><Pressable style={s.smallPrimary} onPress={beginNewItem}><Text style={s.smallPrimaryText}>＋ 新增商品</Text></Pressable></View>
          {!activeCategory ? <Text style={s.help}>請先新增分類。</Text> : visibleItems.length === 0 ? <Text style={s.help}>此分類尚無商品。</Text> : visibleItems.map((item) => <View key={item.id} style={s.productRow}><View style={{ flex: 1 }}><Text style={s.itemName}>{item.name}</Text><Text style={s.help}>NT$ {item.price} · {item.available ? "上架" : "下架"} · 客製選項 {item.modifierGroupIds.length} 組</Text></View><Pressable style={s.smallButton} onPress={() => beginEditItem(item)}><Text style={s.smallText}>編輯</Text></Pressable><Pressable style={s.smallDanger} onPress={() => removeItem(item)}><Text style={s.dangerText}>刪除</Text></Pressable></View>)}
        </View>
        {draft ? <View style={s.card}><Text style={s.sectionTitle}>{draft.id ? "編輯商品" : "新增商品"}</Text><Text style={s.label}>商品名稱</Text><TextInput value={draft.name} onChangeText={(name) => setDraft((current) => current ? { ...current, name } : current)} style={s.input} placeholder="商品名稱" maxLength={120} /><Text style={s.label}>價格（元，非負整數）</Text><TextInput value={draft.price} onChangeText={(price) => setDraft((current) => current ? { ...current, price: price.replace(/[^0-9]/g, "") } : current)} style={s.input} keyboardType="number-pad" placeholder="0" /><Text style={s.label}>分類</Text><View style={s.chips}>{menu.categories.map((category) => <Pressable key={category.id} onPress={() => setDraft((current) => current ? { ...current, categoryId: category.id } : current)} style={[s.chip, draft.categoryId === category.id && s.chipSelected]}><Text style={[s.chipText, draft.categoryId === category.id && s.chipTextSelected]}>{category.name}</Text></Pressable>)}</View><Pressable style={s.toggleRow} onPress={() => setDraft((current) => current ? { ...current, available: !current.available } : current)}><View style={[s.checkbox, draft.available && s.checkboxOn]} /><Text style={s.toggleLabel}>{draft.available ? "上架中" : "已下架"}</Text></Pressable><Text style={s.label}>客製化選項群組名稱</Text><TextInput value={draft.groupName} onChangeText={(groupName) => setDraft((current) => current ? { ...current, groupName } : current)} style={s.input} placeholder="例如：甜度／冰量" maxLength={100} /><Text style={s.label}>選項（以頓號或逗號分隔，可輸入名稱：加價）</Text><TextInput value={draft.optionsText} onChangeText={(optionsText) => setDraft((current) => current ? { ...current, optionsText } : current)} style={[s.input, s.multiline]} multiline placeholder="例如：正常冰、少冰、加珍珠：10" /><Text style={s.help}>如商品已有多個客製化群組，本畫面只編輯第一組；其他群組會保留不變。</Text><View style={s.row}><Pressable style={s.smallPrimary} onPress={saveItem}><Text style={s.smallPrimaryText}>儲存商品草稿</Text></Pressable><Pressable style={s.smallButton} onPress={() => setDraft(null)}><Text style={s.smallText}>取消</Text></Pressable></View></View> : null}
      </ScrollView>
      <View style={s.footer}><View style={s.csvRow}><Pressable style={s.csvButton} disabled={saving || loading} onPress={() => void exportMenuCsv()}><Text style={s.csvText}>匯出 Excel</Text></Pressable><Pressable style={s.csvButton} disabled={saving || loading} onPress={() => void importMenuCsv()}><Text style={s.csvText}>匯入 Excel</Text></Pressable></View><Pressable style={[s.saveButton, (saving || loading) && s.disabled]} disabled={saving || loading} onPress={() => void persistMenu()}><Text style={s.saveText}>{loading ? "載入中…" : saving ? "同步中…" : "儲存並同步菜單"}</Text></Pressable></View>
    </View>
  </Modal>;
}

const s = StyleSheet.create({
  screen: { flex: 1, backgroundColor: "#f6f7f8", paddingTop: 12 },
  header: { flexDirection: "row", alignItems: "center", gap: 10, paddingHorizontal: 16, paddingBottom: 10 },
  title: { fontSize: 22, fontWeight: "900", color: "#17211d" },
  subtitle: { fontSize: 12, color: "#667085", marginTop: 2 },
  close: { paddingHorizontal: 14, paddingVertical: 9, backgroundColor: "#fff", borderRadius: 10, borderWidth: 1, borderColor: "#d0d5dd" },
  closeText: { color: "#344054", fontWeight: "800" },
  syncCard: { marginHorizontal: 14, marginBottom: 8, padding: 12, borderRadius: 12, backgroundColor: "#fff", borderWidth: 1, borderColor: "#e4e7ec" },
  syncTitle: { fontSize: 14, fontWeight: "900", color: "#17211d", marginBottom: 4 },
  syncLine: { fontSize: 12, color: "#475467", lineHeight: 18 },
  error: { color: "#b42318", fontSize: 12, marginTop: 4 },
  notice: { marginHorizontal: 15, marginBottom: 5, color: "#344054", fontSize: 12, lineHeight: 18 },
  scroll: { flex: 1 }, content: { paddingHorizontal: 14, paddingBottom: 12, gap: 10 },
  card: { backgroundColor: "#fff", borderRadius: 13, padding: 13, borderWidth: 1, borderColor: "#e4e7ec" },
  sectionHeader: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", gap: 8, marginBottom: 8 },
  sectionTitle: { fontSize: 16, fontWeight: "900", color: "#17211d", marginBottom: 8 },
  row: { flexDirection: "row", alignItems: "center", gap: 7, marginBottom: 8 },
  input: { minHeight: 42, borderRadius: 9, borderWidth: 1, borderColor: "#d0d5dd", backgroundColor: "#fff", color: "#17211d", paddingHorizontal: 10, paddingVertical: 8, fontSize: 14 },
  label: { color: "#344054", fontSize: 12, fontWeight: "800", marginTop: 7, marginBottom: 4 },
  multiline: { minHeight: 74, textAlignVertical: "top" },
  categoryRow: { flexDirection: "row", alignItems: "center", gap: 6, paddingVertical: 8, paddingHorizontal: 7, borderBottomWidth: 1, borderBottomColor: "#eaecf0" },
  selectedRow: { backgroundColor: "#fff7f1", borderRadius: 8 },
  productRow: { flexDirection: "row", alignItems: "center", gap: 6, paddingVertical: 10, borderBottomWidth: 1, borderBottomColor: "#eaecf0" },
  itemName: { fontSize: 14, fontWeight: "800", color: "#1d2939" },
  help: { fontSize: 11, color: "#667085", marginTop: 3, lineHeight: 16 },
  smallPrimary: { paddingHorizontal: 10, paddingVertical: 8, borderRadius: 8, backgroundColor: "#ef6a24" },
  smallPrimaryText: { color: "#fff", fontSize: 12, fontWeight: "900" },
  smallButton: { paddingHorizontal: 9, paddingVertical: 8, borderRadius: 8, backgroundColor: "#f2f4f7" },
  smallText: { color: "#344054", fontSize: 12, fontWeight: "800" },
  smallDanger: { paddingHorizontal: 9, paddingVertical: 8, borderRadius: 8, backgroundColor: "#fef3f2" },
  dangerText: { color: "#b42318", fontSize: 12, fontWeight: "800" },
  chips: { flexDirection: "row", flexWrap: "wrap", gap: 6 },
  chip: { paddingHorizontal: 10, paddingVertical: 7, borderRadius: 999, backgroundColor: "#f2f4f7", borderWidth: 1, borderColor: "#eaecf0" },
  chipSelected: { backgroundColor: "#fff1e6", borderColor: "#ef6a24" },
  chipText: { color: "#475467", fontSize: 12, fontWeight: "700" },
  chipTextSelected: { color: "#99420f" },
  toggleRow: { flexDirection: "row", alignItems: "center", gap: 8, paddingVertical: 10 },
  checkbox: { width: 19, height: 19, borderWidth: 1, borderColor: "#98a2b3", borderRadius: 5, backgroundColor: "#fff" },
  checkboxOn: { backgroundColor: "#12b76a", borderColor: "#12b76a" },
  toggleLabel: { fontSize: 13, fontWeight: "800", color: "#344054" },
  footer: { padding: 12, backgroundColor: "#fff", borderTopWidth: 1, borderTopColor: "#e4e7ec" },
  csvRow: { flexDirection: "row", gap: 8, marginBottom: 8 },
  csvButton: { flex: 1, minHeight: 38, borderRadius: 9, borderWidth: 1, borderColor: "#ef6a24", alignItems: "center", justifyContent: "center", backgroundColor: "#fff" },
  csvText: { color: "#99420f", fontWeight: "800", fontSize: 13 },
  saveButton: { minHeight: 48, borderRadius: 11, backgroundColor: "#ef6a24", alignItems: "center", justifyContent: "center" },
  saveText: { color: "#fff", fontWeight: "900", fontSize: 15 },
  disabled: { opacity: 0.55 },
});
