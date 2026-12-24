import { useState } from "react";
import { Modal, Pressable, ScrollView, StyleSheet, Text, TextInput, View } from "react-native";
import type { KitchenSmartSplitCategory, KitchenSmartSplitSettings, PrinterProfile } from "@/lib/orangepos/native";

export function SmartSplitSettingsModal(props: {
  visible: boolean;
  value: KitchenSmartSplitSettings;
  profiles: PrinterProfile[];
  onChange: (value: KitchenSmartSplitSettings) => void;
  onClose: () => void;
  onSave: () => Promise<boolean>;
}) {
  const [expandedKeywords, setExpandedKeywords] = useState<Record<string, boolean>>({});
  const [newCategoryName, setNewCategoryName] = useState("");
  const [saving, setSaving] = useState(false);
  const [status, setStatus] = useState("");
  const kitchens = props.profiles.filter((profile) => profile.enabled && profile.purpose === "kitchen");

  const updateCategory = (id: string, patch: Partial<KitchenSmartSplitCategory>) => {
    props.onChange({ ...props.value, categories: props.value.categories.map((category) => category.id === id ? { ...category, ...patch } : category) });
    setStatus("");
  };

  const addCategory = () => {
    const name = newCategoryName.trim();
    if (!name) return;
    const id = `custom-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
    props.onChange({ ...props.value, categories: [...props.value.categories, { id, name, kitchenKeywords: "", kitchenPrinterProfileId: "", printLabel: true }] });
    setNewCategoryName("");
  };

  const save = async () => {
    setSaving(true);
    setStatus("");
    try {
      if (await props.onSave()) {
        setStatus("設定已保存；覆蓋更新後仍保留。");
        props.onClose();
      } else setStatus("設定未能保存，請重試。");
    } catch (error) {
      setStatus(`設定保存失敗：${error instanceof Error ? error.message : String(error)}`);
    } finally { setSaving(false); }
  };

  return <Modal visible={props.visible} transparent animationType="fade" onRequestClose={props.onClose}>
    <View style={styles.shade}>
      <View style={styles.dialog}>
        <Text style={styles.eyebrow}>列印設定</Text>
        <Text style={styles.title}>廚房智慧分單與標籤分類</Text>
        <ScrollView style={styles.scroll} contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">
          <Pressable accessibilityRole="switch" accessibilityState={{ checked: props.value.labelUsesComboSplit }} onPress={() => props.onChange({ ...props.value, labelUsesComboSplit: !props.value.labelUsesComboSplit })} style={styles.comboToggle}>
            <Text style={styles.checkbox}>{props.value.labelUsesComboSplit ? "☑" : "□"}</Text>
            <View style={{ flex: 1 }}>
              <Text style={styles.comboTitle}>標籤貼紙機同步套用套餐拆單</Text>
              <Text style={styles.help}>例如 A 套餐拆成漢堡、薯條、紅茶各自列印一張貼紙。預設開啟。</Text>
            </View>
          </Pressable>

          {props.value.categories.map((category) => {
            const expanded = expandedKeywords[category.id] === true;
            const isPreset = category.id.startsWith("preset-");
            return <View key={category.id} style={styles.categoryCard}>
              <View style={styles.categoryHeader}>
                {isPreset ? <Text style={styles.categoryTitle}>{category.name}</Text> : <TextInput value={category.name} onChangeText={(name) => updateCategory(category.id, { name })} style={styles.categoryNameInput} placeholder="自訂分類名稱" />}
                {!isPreset ? <Pressable accessibilityRole="button" onPress={() => props.onChange({ ...props.value, categories: props.value.categories.filter((item) => item.id !== category.id) })} style={styles.removeButton}><Text style={styles.removeText}>移除</Text></Pressable> : null}
              </View>
              <View style={styles.controlsRow}>
                <View style={styles.controlColumn}>
                  <Text style={styles.controlLabel}>廚房印表機</Text>
                  <View style={styles.choices}>
                    <Pressable onPress={() => updateCategory(category.id, { kitchenPrinterProfileId: "" })} style={[styles.choice, !category.kitchenPrinterProfileId && styles.choiceActive]}><Text style={[styles.choiceText, !category.kitchenPrinterProfileId && styles.choiceTextActive]}>不指定</Text></Pressable>
                    {kitchens.map((profile) => {
                      const selected = category.kitchenPrinterProfileId === profile.id;
                      const label = profile.printerName || profile.host || profile.bluetoothAddress || profile.usbDeviceId || "廚房機";
                      return <Pressable key={profile.id} onPress={() => updateCategory(category.id, { kitchenPrinterProfileId: profile.id })} style={[styles.choice, selected && styles.choiceActive]}><Text numberOfLines={1} style={[styles.choiceText, selected && styles.choiceTextActive]}>{label}</Text></Pressable>;
                    })}
                  </View>
                </View>
                <Pressable accessibilityRole="checkbox" accessibilityState={{ checked: category.printLabel }} onPress={() => updateCategory(category.id, { printLabel: !category.printLabel })} style={styles.labelToggle}>
                  <Text style={styles.checkbox}>{category.printLabel ? "☑" : "□"}</Text>
                  <Text style={[styles.labelToggleText, !category.printLabel && styles.disabledLabel]}>出標籤貼紙</Text>
                </Pressable>
              </View>
              <Pressable accessibilityRole="button" onPress={() => setExpandedKeywords((current) => ({ ...current, [category.id]: !expanded }))} style={styles.expandButton}>
                <Text style={styles.expandText}>{expanded ? "收合關鍵字" : "展開檢視／微調關鍵字"}</Text>
              </Pressable>
              {expanded ? <>
                <Text style={styles.help}>逗號分隔；前綴 - 表示排除詞，例如：冬瓜, 檸檬, -湯</Text>
                <TextInput value={category.kitchenKeywords} onChangeText={(kitchenKeywords) => updateCategory(category.id, { kitchenKeywords })} style={styles.input} multiline placeholder="輸入分類關鍵字" textAlignVertical="top" />
              </> : <Text numberOfLines={2} style={styles.collapsedKeywords}>內建關鍵字已收合；點上方可檢視或微調。</Text>}
            </View>;
          })}

          <View style={styles.addRow}>
            <TextInput value={newCategoryName} onChangeText={setNewCategoryName} style={[styles.input, { flex: 1, marginTop: 0 }]} placeholder="新增自訂分類" maxLength={60} />
            <Pressable onPress={addCategory} disabled={!newCategoryName.trim()} style={[styles.addButton, !newCategoryName.trim() && styles.disabledButton]}><Text style={styles.addButtonText}>新增</Text></Pressable>
          </View>
          {!kitchens.length ? <Text style={styles.help}>目前沒有已啟用的廚房印表機；可先選「不指定」，或返回列印設定新增／啟用廚房機。</Text> : null}
          {status ? <Text style={styles.status}>{status}</Text> : null}
        </ScrollView>
        <View style={styles.actions}>
          <Pressable onPress={props.onClose} style={styles.cancelButton}><Text style={styles.cancelText}>返回</Text></Pressable>
          <Pressable onPress={() => void save()} disabled={saving} style={[styles.saveButton, saving && styles.disabledButton]}><Text style={styles.saveText}>{saving ? "保存中…" : "儲存設定"}</Text></Pressable>
        </View>
      </View>
    </View>
  </Modal>;
}

const styles = StyleSheet.create({
  shade: { flex: 1, backgroundColor: "rgba(10,18,14,0.56)", justifyContent: "center", alignItems: "center", padding: 14 },
  dialog: { width: "100%", maxWidth: 560, maxHeight: "94%", backgroundColor: "#FFFFFF", borderRadius: 18, padding: 18, borderWidth: 1, borderColor: "#E4EAE5" },
  eyebrow: { color: "#B74E2D", fontSize: 11, fontWeight: "900", letterSpacing: 1 },
  title: { color: "#17211D", fontSize: 20, fontWeight: "900", marginTop: 3, marginBottom: 10 },
  scroll: { flexShrink: 1 },
  content: { paddingBottom: 8, gap: 10 },
  comboToggle: { flexDirection: "row", gap: 10, alignItems: "flex-start", borderRadius: 12, borderWidth: 1, borderColor: "#CFE4D7", backgroundColor: "#F4FAF6", padding: 12 },
  checkbox: { color: "#177447", fontSize: 20, fontWeight: "900", lineHeight: 24 },
  comboTitle: { color: "#17211D", fontSize: 14, lineHeight: 19, fontWeight: "900" },
  help: { color: "#657169", fontSize: 12, lineHeight: 17, marginTop: 3 },
  categoryCard: { borderRadius: 12, borderWidth: 1, borderColor: "#E2E8E3", backgroundColor: "#FBFCFB", padding: 11, gap: 8 },
  categoryHeader: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 8 },
  categoryTitle: { color: "#17211D", fontSize: 15, fontWeight: "900", flex: 1 },
  categoryNameInput: { color: "#17211D", fontSize: 15, fontWeight: "900", flex: 1, minHeight: 40, borderRadius: 8, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "#FFFFFF", paddingHorizontal: 9 },
  removeButton: { borderRadius: 8, backgroundColor: "#FDECEC", paddingVertical: 7, paddingHorizontal: 10 },
  removeText: { color: "#B42318", fontSize: 12, fontWeight: "800" },
  controlsRow: { flexDirection: "row", alignItems: "flex-start", gap: 9 },
  controlColumn: { flex: 1, minWidth: 0 },
  controlLabel: { color: "#4D5B52", fontSize: 12, fontWeight: "800", marginBottom: 5 },
  choices: { flexDirection: "row", flexWrap: "wrap", gap: 5 },
  choice: { borderRadius: 8, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "#FFFFFF", paddingVertical: 6, paddingHorizontal: 8, maxWidth: "100%" },
  choiceActive: { backgroundColor: "#E8F5EC", borderColor: "#67AE82" },
  choiceText: { color: "#56645A", fontSize: 11, fontWeight: "700" },
  choiceTextActive: { color: "#17663F", fontWeight: "900" },
  labelToggle: { minWidth: 112, alignSelf: "stretch", flexDirection: "row", alignItems: "center", justifyContent: "center", gap: 4, borderRadius: 10, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "#FFFFFF", paddingHorizontal: 8 },
  labelToggleText: { color: "#17663F", fontSize: 12, lineHeight: 16, fontWeight: "900" },
  disabledLabel: { color: "#8B9690" },
  expandButton: { alignSelf: "flex-start", paddingVertical: 3 },
  expandText: { color: "#B74E2D", fontSize: 12, fontWeight: "800" },
  collapsedKeywords: { color: "#87918B", fontSize: 11, lineHeight: 15 },
  input: { color: "#17211D", minHeight: 62, borderRadius: 9, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "#FFFFFF", padding: 9, fontSize: 13, marginTop: 5 },
  addRow: { flexDirection: "row", alignItems: "center", gap: 8 },
  addButton: { backgroundColor: "#177447", borderRadius: 9, paddingVertical: 11, paddingHorizontal: 15 },
  addButtonText: { color: "#FFFFFF", fontWeight: "900", fontSize: 13 },
  disabledButton: { opacity: 0.55 },
  status: { color: "#17663F", fontSize: 12, fontWeight: "800" },
  actions: { flexDirection: "row", justifyContent: "flex-end", gap: 8, paddingTop: 11, borderTopWidth: 1, borderTopColor: "#E7ECE8", marginTop: 8 },
  cancelButton: { minWidth: 80, alignItems: "center", justifyContent: "center", borderRadius: 10, backgroundColor: "#F2F5F3", paddingVertical: 11, paddingHorizontal: 14 },
  cancelText: { color: "#46544A", fontWeight: "800" },
  saveButton: { minWidth: 120, alignItems: "center", justifyContent: "center", borderRadius: 10, backgroundColor: "#177447", paddingVertical: 11, paddingHorizontal: 15 },
  saveText: { color: "#FFFFFF", fontWeight: "900" },
});
