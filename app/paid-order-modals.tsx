import { useEffect, useMemo, useRef, useState } from "react";
import { Alert, Modal, Pressable, ScrollView, Text, TextInput, View } from "react-native";
import { CameraView, useCameraPermissions } from "expo-camera";
import { OrangePOSNative, type RemoteOrder } from "@/lib/orangepos/native";

type Json = Record<string, any>;
type MenuItem = Json & { id: string; name: string; price: number; categoryId?: string; modifierGroupIds?: string[] };
type MenuCategory = Json & { id: string; name: string };
type Option = Json & { id: string; name: string; price?: number };
type Group = Json & { id: string; name: string; options?: Option[]; choices?: Option[]; required?: boolean; minSelect?: number; maxSelect?: number; multi?: boolean };
type DraftLine = { id: string; name: string; quantity: number; unitPrice: number; customizations: { group: string; groupId: string; name: string; optionId: string; price: number }[] };

const colors = { ink: "#18251F", muted: "#66736C", green: "#126B45", light: "#F3F6F4", border: "#D8E0DB", red: "#B42318" };
const btn = { backgroundColor: colors.green, paddingVertical: 12, paddingHorizontal: 14, borderRadius: 11, alignItems: "center" as const };
const buttonText = { color: "white", fontSize: 15, fontWeight: "800" as const };
const field = { borderWidth: 1, borderColor: colors.border, borderRadius: 10, padding: 11, color: colors.ink, marginTop: 5, marginBottom: 10 };
const chip = (active: boolean) => ({ borderRadius: 18, borderWidth: 1, borderColor: active ? colors.green : colors.border, backgroundColor: active ? "#E5F3EA" : "white", paddingVertical: 8, paddingHorizontal: 12, marginRight: 7, marginBottom: 7 });
const chipText = (active: boolean) => ({ color: active ? colors.green : colors.ink, fontWeight: "700" as const });
const money = (n: number) => `NT$ ${Math.round(n).toLocaleString("zh-TW")}`;
const carrierPattern = /^\/[A-Z0-9.+-]{7}$/;

function isValidTaiwanTaxId(value: string) {
  if (!/^\d{8}$/.test(value)) return false;
  const weights = [1, 2, 1, 2, 1, 2, 4, 1];
  const sum = value.split("").reduce((total, digit, index) => {
    const product = Number(digit) * weights[index];
    return total + Math.floor(product / 10) + product % 10;
  }, 0);
  return sum % 10 === 0 || (value[6] === "7" && (sum + 1) % 10 === 0);
}

function CarrierScanner(props: { visible: boolean; onClose: () => void; onScanned: (value: string) => void }) {
  const [permission, requestPermission] = useCameraPermissions();
  const scanned = useRef(false);

  useEffect(() => {
    if (!props.visible) { scanned.current = false; return; }
    scanned.current = false;
    if (!permission?.granted) void requestPermission().catch(() => undefined);
  }, [props.visible]);

  function handleBarcode(data: string) {
    if (scanned.current) return;
    const value = data.trim().toUpperCase().replace(/\s+/g, "");
    if (!carrierPattern.test(value)) {
      scanned.current = true;
      Alert.alert("不是有效的手機條碼", "請掃描以 / 開頭、共 8 碼的手機載具條碼，或改用手動輸入。", [{ text: "繼續掃描", onPress: () => { scanned.current = false; } }]);
      return;
    }
    scanned.current = true;
    props.onScanned(value);
  }

  return <Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <View style={{ flex: 1, backgroundColor: "#101512", paddingTop: 12 }}>
      <View style={{ flexDirection: "row", alignItems: "center", paddingHorizontal: 16, paddingBottom: 12 }}>
        <Text style={{ flex: 1, color: "white", fontSize: 19, fontWeight: "900" }}>掃描手機載具</Text>
        <Pressable onPress={props.onClose} style={[chip(false), { backgroundColor: "white" }]}><Text style={chipText(false)}>關閉</Text></Pressable>
      </View>
      {!permission ? <Text style={{ color: "white", textAlign: "center", marginTop: 24 }}>正在檢查相機權限…</Text>
        : !permission.granted ? <View style={{ padding: 24, alignItems: "center" }}>
          <Text style={{ color: "white", textAlign: "center", marginBottom: 14 }}>需允許相機權限，才能掃描手機載具條碼。</Text>
          <Pressable onPress={() => void requestPermission()} style={btn}><Text style={buttonText}>允許使用相機</Text></Pressable>
        </View>
        : <>
          <View style={{ flex: 1, marginHorizontal: 12, overflow: "hidden", borderRadius: 16 }}>
            <CameraView style={{ flex: 1 }} facing="back"
              barcodeScannerSettings={{ barcodeTypes: ["qr", "code39"] }}
              onBarcodeScanned={scanned.current ? undefined : ({ data }) => handleBarcode(data)}
              onMountError={({ message }) => Alert.alert("相機啟動失敗", message)} />
          </View>
          <Text style={{ color: "white", textAlign: "center", padding: 18 }}>將手機載具的 QR Code 或 Code39 條碼置於鏡頭範圍內。</Text>
        </>}
    </View>
  </Modal>;
}

function InvoiceFields(props: { type: string; selectType: (value: string) => void; carrier: string; setCarrier: (value: string) => void; taxId: string; setTaxId: (value: string) => void; donation: string; setDonation: (value: string) => void; onScan: () => void }) {
  return <View style={{ borderTopWidth: 1, borderColor: colors.border, paddingTop: 12, marginTop: 8 }}>
    <Text style={{ color: colors.ink, fontWeight: "800", marginBottom: 8 }}>發票／載具（可選）</Text>
    <View style={{ flexDirection: "row", flexWrap: "wrap" }}>
      {[["paper", "紙本"], ["mobile_carrier", "手機載具"], ["company", "公司統編"], ["donation", "愛心碼"]].map(([value, label]) => <Pressable key={value} onPress={() => props.selectType(value)} style={chip(props.type === value)}><Text style={chipText(props.type === value)}>{label}</Text></Pressable>)}
    </View>
    {props.type === "mobile_carrier" ? <View style={{ flexDirection: "row", alignItems: "center", marginTop: 5, marginBottom: 10 }}>
      <TextInput value={props.carrier} onChangeText={(v) => props.setCarrier(v.toUpperCase().replace(/[^A-Z0-9.+/-]/g, "").replace(/(?!^)\//g, "").slice(0, 8))} autoCapitalize="characters" autoCorrect={false} keyboardType="visible-password" maxLength={8} style={[field, { flex: 1, marginTop: 0, marginBottom: 0 }]} placeholder="手機條碼，例如 /ABC1234" />
      <Pressable onPress={props.onScan} style={[chip(false), { marginBottom: 0, marginLeft: 8 }]}><Text style={chipText(false)}>📷 掃描</Text></Pressable>
    </View> : null}
    {props.type === "company" ? <TextInput value={props.taxId} onChangeText={(v) => props.setTaxId(v.replace(/\D/g, "").slice(0, 8))} keyboardType="number-pad" maxLength={8} style={field} placeholder="公司統一編號（8 碼，含檢核碼）" /> : null}
    {props.type === "donation" ? <TextInput value={props.donation} onChangeText={(v) => props.setDonation(v.replace(/\D/g, "").slice(0, 7))} keyboardType="number-pad" maxLength={7} style={field} placeholder="愛心碼（3–7 碼）" /> : null}
  </View>;
}

export function CheckoutModal(props: {
  visible: boolean; order: RemoteOrder | null; onClose: () => void; invoiceEnabled: boolean;
  invoiceProvider: "amego" | "ecpay"; onPaid: (payment: Record<string, unknown>) => Promise<void>;
}) {
  const [tender, setTender] = useState("");
  const [invoiceType, setInvoiceType] = useState("paper");
  const [carrier, setCarrier] = useState("");
  const [taxId, setTaxId] = useState("");
  const [donation, setDonation] = useState("");
  const [buyerName, setBuyerName] = useState("");
  const [buyerAddress, setBuyerAddress] = useState("");
  const [buyerPhone, setBuyerPhone] = useState("");
  const [buyerEmail, setBuyerEmail] = useState("");
  const [scannerVisible, setScannerVisible] = useState(false);
  const [saving, setSaving] = useState(false);
  const submitLock = useRef(false);
  const total = Math.max(0, Math.round(Number(props.order?.total) || 0));
  const tenderNumber = Number(tender) || 0;
  const change = Math.max(0, tenderNumber - total);

  useEffect(() => {
    if (!props.visible || !props.order) return;
    setTender(String(total));
    setInvoiceType(props.order.invoiceType || "paper");
    setCarrier((props.order.carrierId || "").trim().toUpperCase());
    setTaxId(props.order.buyerTaxId || "");
    setDonation(props.order.donationCode || "");
    setBuyerName(props.order.buyerName || "");
    setBuyerAddress(props.order.buyerAddress || "");
    setBuyerPhone(props.order.buyerPhone || "");
    setBuyerEmail(props.order.buyerEmail || "");
  }, [props.visible, props.order?.id]);

  function chooseInvoiceType(value: string) {
    setInvoiceType(value);
    if (value === "mobile_carrier" && !carrierPattern.test(carrier)) setScannerVisible(true);
  }

  function setCashShortcut(step: number) {
    setTender(String(step === 0 ? total : Math.ceil(total / step) * step));
  }

  function appendDigit(value: string) {
    if (value === "clear") { setTender(""); return; }
    if (value === "back") { setTender((current) => current.slice(0, -1)); return; }
    setTender((current) => `${current}${value}`.replace(/^0+(?=\d)/, "").slice(0, 10));
  }

  async function submit() {
    if (!props.order || saving || submitLock.current) return;
    if (!Number.isSafeInteger(tenderNumber) || tenderNumber < total || tenderNumber > 1_000_000_000) {
      Alert.alert("實收金額不足", `應收 ${money(total)}，請輸入實收金額。`); return;
    }
    if (props.invoiceEnabled) {
      if (invoiceType === "mobile_carrier" && !carrierPattern.test(carrier)) { Alert.alert("載具格式無效", "手機條碼需為 / 開頭共 8 碼，請掃描或手動輸入。"); return; }
      if (invoiceType === "company" && !isValidTaiwanTaxId(taxId)) { Alert.alert("統編格式無效", "請輸入通過檢核的 8 碼台灣統一編號。"); return; }
      if (invoiceType === "donation" && !/^\d{3,7}$/.test(donation)) { Alert.alert("愛心碼格式無效", "愛心碼需為 3 至 7 碼。"); return; }
      if (props.invoiceProvider === "ecpay" && invoiceType === "company") {
        if (!buyerName.trim() || !buyerAddress.trim()) { Alert.alert("ECPay 統編資料未完成", "使用 ECPay 開立統編發票時，請填買方姓名與地址。"); return; }
        if (!buyerPhone.replace(/\D/g, "") && !buyerEmail.trim()) { Alert.alert("聯絡資料未完成", "依 ECPay 規格，請填電話或電子郵件其中一項。"); return; }
      }
    }
    submitLock.current = true;
    setSaving(true);
    try {
      await props.onPaid({
        paidAmount: tenderNumber,
        invoiceType: props.invoiceEnabled ? invoiceType : (props.order.invoiceType || "paper"),
        carrierId: props.invoiceEnabled && invoiceType === "mobile_carrier" ? carrier.trim().toUpperCase() : props.order.carrierId || "",
        buyerTaxId: props.invoiceEnabled && invoiceType === "company" ? taxId : props.order.buyerTaxId || "",
        donationCode: props.invoiceEnabled && invoiceType === "donation" ? donation : props.order.donationCode || "",
        ...(invoiceType === "company" && buyerName.trim() ? { buyerName: buyerName.trim() } : {}),
        ...(invoiceType === "company" && buyerAddress.trim() ? { buyerAddress: buyerAddress.trim() } : {}),
        ...(invoiceType === "company" && buyerPhone.trim() ? { buyerPhone: buyerPhone.trim() } : {}),
        ...(invoiceType === "company" && buyerEmail.trim() ? { buyerEmail: buyerEmail.trim() } : {}),
      });
    } catch (error) { Alert.alert("收款失敗", error instanceof Error ? error.message : String(error)); }
    finally { submitLock.current = false; setSaving(false); }
  }

  return <><Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <View style={{ flex: 1, backgroundColor: "white", paddingTop: 12 }}>
      <View style={{ flexDirection: "row", alignItems: "center", paddingHorizontal: 16, paddingBottom: 10 }}><View style={{ flex: 1 }}><Text style={{ color: colors.ink, fontSize: 22, fontWeight: "900" }}>收款結帳</Text><Text style={{ color: colors.muted, marginTop: 3 }}>{props.order ? `訂單 ${props.order.ticketNumber || props.order.orderNumber || props.order.id}` : ""}</Text></View><Pressable onPress={props.onClose} style={chip(false)}><Text style={chipText(false)}>關閉</Text></Pressable></View>
      <ScrollView contentContainerStyle={{ padding: 16, paddingBottom: 32 }} keyboardShouldPersistTaps="handled">
        <View style={{ backgroundColor: colors.light, borderRadius: 14, padding: 16 }}><Text style={{ color: colors.muted, fontWeight: "700" }}>應收金額</Text><Text style={{ color: colors.ink, fontSize: 32, fontWeight: "900", marginTop: 2 }}>{money(total)}</Text></View>
        <Text style={{ color: colors.ink, fontWeight: "800", marginTop: 14 }}>快捷實收金額</Text>
        <View style={{ flexDirection: "row", flexWrap: "wrap", marginTop: 7 }}>
          {[[0, "剛好"], [100, "$100"], [500, "$500"], [1000, "$1000"]].map(([step, label]) => <Pressable key={String(step)} onPress={() => setCashShortcut(Number(step))} style={chip(false)}><Text style={chipText(false)}>{label}</Text></Pressable>)}
        </View>
        <Text style={{ color: colors.ink, fontWeight: "800", marginTop: 8 }}>實收</Text>
        <TextInput value={tender} onChangeText={(value) => setTender(value.replace(/\D/g, "").slice(0, 10))} keyboardType="number-pad" style={[field, { fontSize: 25, fontWeight: "800" }]} placeholder="輸入實收金額" />
        <View style={{ backgroundColor: change > 0 ? "#E5F3EA" : colors.light, borderRadius: 11, padding: 12, marginBottom: 10 }}><Text style={{ color: colors.ink, fontSize: 18, fontWeight: "900" }}>找零：{money(change)}</Text>{tenderNumber < total ? <Text style={{ color: colors.red, marginTop: 3 }}>尚差 {money(total - tenderNumber)}</Text> : null}</View>
        <View style={{ flexDirection: "row", flexWrap: "wrap", justifyContent: "center" }}>{["7", "8", "9", "4", "5", "6", "1", "2", "3", "clear", "0", "back"].map((key) => <Pressable key={key} onPress={() => appendDigit(key)} style={[chip(false), { width: "29%", alignItems: "center", paddingVertical: 12 }]}><Text style={chipText(false)}>{key === "clear" ? "清除" : key === "back" ? "⌫" : key}</Text></Pressable>)}</View>
        {props.invoiceEnabled ? <>
          <InvoiceFields type={invoiceType} selectType={chooseInvoiceType} carrier={carrier} setCarrier={setCarrier} taxId={taxId} setTaxId={setTaxId} donation={donation} setDonation={setDonation} onScan={() => setScannerVisible(true)} />
          {invoiceType === "company" ? <View style={{ borderTopWidth: 1, borderColor: colors.border, paddingTop: 10, marginTop: 8 }}>
            <Text style={{ color: colors.ink, fontWeight: "800" }}>{props.invoiceProvider === "ecpay" ? "ECPay 統編發票買方資料" : "統編發票買方資料（選填）"}</Text>
            <TextInput value={buyerName} onChangeText={setBuyerName} style={field} maxLength={100} placeholder="買方姓名" />
            <TextInput value={buyerAddress} onChangeText={setBuyerAddress} style={field} maxLength={200} placeholder="買方地址" />
            <TextInput value={buyerPhone} onChangeText={(value) => setBuyerPhone(value.replace(/[^\d+()-]/g, "").slice(0, 20))} keyboardType="phone-pad" style={field} maxLength={20} placeholder="電話（或填電子郵件）" />
            <TextInput value={buyerEmail} onChangeText={setBuyerEmail} keyboardType="email-address" autoCapitalize="none" style={field} maxLength={100} placeholder="電子郵件（或填電話）" />
          </View> : null}
        </> : <Text style={{ color: colors.muted, marginTop: 12 }}>電子發票模組 C 未授權；本次只保存收款，不呼叫開票服務。</Text>}
        <Pressable disabled={saving || tenderNumber < total} onPress={() => void submit()} style={[btn, { marginTop: 14, opacity: saving || tenderNumber < total ? 0.55 : 1 }]}><Text style={buttonText}>{saving ? "正在保存收款並處理發票…" : "確認收款並結帳"}</Text></Pressable>
      </ScrollView>
    </View>
  </Modal><CarrierScanner visible={scannerVisible} onClose={() => setScannerVisible(false)} onScanned={(value) => { setCarrier(value); setInvoiceType("mobile_carrier"); setScannerVisible(false); }} /></>;
}

export function StaffOrderModal(props: { visible: boolean; menuRevision: number; onClose: () => void; onCreated: (order: RemoteOrder) => void }) {
  const [menu, setMenu] = useState<Json>({});
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const submitLock = useRef(false);
  const [categoryId, setCategoryId] = useState("");
  const [serviceMode, setServiceMode] = useState<"instore_takeout" | "instore_dinein">("instore_takeout");
  const [tableNumber, setTableNumber] = useState("");
  const [cart, setCart] = useState<DraftLine[]>([]);
  const [activeItem, setActiveItem] = useState<MenuItem | null>(null);
  const [picked, setPicked] = useState<Record<string, string[]>>({});
  const [invoiceType, setInvoiceType] = useState("paper");
  const [carrier, setCarrier] = useState("");
  const [taxId, setTaxId] = useState("");
  const [donation, setDonation] = useState("");
  const [scannerVisible, setScannerVisible] = useState(false);

  const categories: MenuCategory[] = Array.isArray(menu.categories) ? menu.categories : [];
  const groups: Group[] = Array.isArray(menu.modifierGroups) ? menu.modifierGroups : [];
  const allItems: MenuItem[] = useMemo(() => {
    const root = Array.isArray(menu.items) ? menu.items as MenuItem[] : [];
    if (root.length) return root;
    return categories.flatMap((category) => (Array.isArray((category as Json).items) ? (category as Json).items : []).map((item: Json) => ({ ...item, categoryId: item.categoryId || category.id })) as MenuItem[]);
  }, [menu.items, menu.categories]);
  const shownItems = allItems.filter((item) => item.categoryId === categoryId && item.available !== false && item.active !== false && item.soldOut !== true);
  const tables: string[] = Array.isArray(menu.tables) && menu.tables.length ? menu.tables.map(String) : Array.from({ length: 20 }, (_, i) => String(i + 1));
  const total = cart.reduce((sum, line) => sum + (line.unitPrice + line.customizations.reduce((v, c) => v + c.price, 0)) * line.quantity, 0);

  function selectInvoiceType(value: string) {
    setInvoiceType(value);
    if (value === "mobile_carrier" && !carrierPattern.test(carrier)) setScannerVisible(true);
  }

  useEffect(() => {
    if (!props.visible) return;
    let live = true;
    setLoading(true);
    void (async () => {
      try {
        const raw = await OrangePOSNative.getMenuEditorState();
        const result = JSON.parse(raw) as { ok?: boolean; menu?: Json; error?: string };
        if (!result.ok || !result.menu) throw new Error(result.error || "本機菜單不可用");
        if (!live) return;
        setMenu(result.menu);
        setCategoryId((current) => result.menu!.categories?.some((category: Json) => String(category.id) === current) ? current : result.menu!.categories?.[0]?.id || "");
      } catch (error) {
        if (live) Alert.alert("無法載入本機菜單", error instanceof Error ? error.message : String(error));
      } finally { if (live) setLoading(false); }
    })();
    return () => { live = false; };
  }, [props.visible, props.menuRevision]);

  function groupsFor(item: MenuItem): Group[] {
    const ids = Array.isArray(item.modifierGroupIds) ? item.modifierGroupIds.map(String) : [];
    return groups.filter((group) => ids.includes(String(group.id)));
  }
  function addPlain(item: MenuItem, customizations: DraftLine["customizations"] = []) {
    setCart((current) => [...current, { id: String(item.id), name: String(item.name), quantity: 1, unitPrice: Number(item.price) || 0, customizations }]);
  }
  function tapItem(item: MenuItem) {
    const itemGroups = groupsFor(item);
    if (!itemGroups.length) { addPlain(item); return; }
    setActiveItem(item);
    setPicked({});
  }
  function addCustomized() {
    if (!activeItem) return;
    const itemGroups = groupsFor(activeItem);
    const customizations: DraftLine["customizations"] = [];
    for (const group of itemGroups) {
      const options = (group.options || group.choices || []) as Option[];
      const chosen = picked[String(group.id)] || [];
      const min = Number(group.minSelect ?? (group.required ? 1 : 0));
      if (chosen.length < min) { Alert.alert("客製化尚未完成", `「${group.name}」至少選擇 ${min} 項。`); return; }
      for (const optionId of chosen) {
        const option = options.find((candidate) => String(candidate.id) === optionId);
        if (!option) continue;
        customizations.push({ group: String(group.name), groupId: String(group.id), name: String(option.name || option.label), optionId, price: Number(option.price) || 0 });
      }
    }
    addPlain(activeItem, customizations);
    setActiveItem(null);
  }
  function toggleOption(group: Group, option: Option) {
    const key = String(group.id); const id = String(option.id); const multi = group.multi === true || Number(group.maxSelect) > 1;
    setPicked((current) => {
      const old = current[key] || [];
      const next = old.includes(id) ? old.filter((v) => v !== id) : multi ? [...old, id] : [id];
      return { ...current, [key]: next };
    });
  }
  async function submit() {
    if (saving || submitLock.current) return;
    if (!cart.length) { Alert.alert("尚未選擇商品", "請先從本機菜單加入至少一項商品。"); return; }
    if (serviceMode === "instore_dinein" && !tableNumber) { Alert.alert("請選擇桌號", "內用代點需要指定桌號。"); return; }
    if (invoiceType === "mobile_carrier" && !carrierPattern.test(carrier)) { Alert.alert("載具格式無效", "手機條碼需為 / 開頭共 8 碼，請掃描或手動輸入。"); return; }
    if (invoiceType === "company" && !isValidTaiwanTaxId(taxId)) { Alert.alert("統編格式無效", "請輸入通過檢核的 8 碼台灣統一編號。"); return; }
    const requestId = `staff-${Date.now()}`;
    const payload = {
      deviceId: "orangepos-staff-app", clientRequestId: requestId, serviceMode, tableNumber: serviceMode === "instore_dinein" ? tableNumber : "",
      phone: "", customerName: "現場代點", pickupName: "現場代點", note: "", invoiceType,
      carrierId: invoiceType === "mobile_carrier" ? carrier : "", buyerTaxId: invoiceType === "company" ? taxId : "", donationCode: invoiceType === "donation" ? donation : "",
      items: cart.map((line) => ({ productId: line.id, name: line.name, quantity: line.quantity, customizations: line.customizations })),
    };
    submitLock.current = true;
    setSaving(true);
    try {
      const raw = await OrangePOSNative.createStaffOrder(JSON.stringify(payload));
      const result = JSON.parse(raw) as { ok?: boolean; order?: RemoteOrder; error?: string };
      if (!result.ok || !result.order) throw new Error(result.error || "本機代點訂單建立失敗");
      setCart([]); setTableNumber(""); setActiveItem(null); props.onCreated(result.order);
    } catch (error) { Alert.alert("代點送出失敗", error instanceof Error ? error.message : String(error)); }
    finally { submitLock.current = false; setSaving(false); }
  }

  return <><Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <View style={{ flex: 1, backgroundColor: "white", paddingTop: 10 }}>
      <View style={{ flexDirection: "row", alignItems: "center", paddingHorizontal: 16, paddingBottom: 10 }}><View style={{ flex: 1 }}><Text style={{ fontSize: 22, color: colors.ink, fontWeight: "900" }}>店員代客點餐</Text><Text style={{ color: colors.muted, marginTop: 3 }}>直接寫入本機訂單資料庫；不需要網路，訂單標記為未收款。</Text></View><Pressable onPress={props.onClose} style={chip(false)}><Text style={chipText(false)}>關閉</Text></Pressable></View>
      <ScrollView contentContainerStyle={{ padding: 15, paddingBottom: 32 }} keyboardShouldPersistTaps="handled">
        <View style={{ flexDirection: "row", flexWrap: "wrap" }}>{([ ["instore_takeout", "外帶"], ["instore_dinein", "內用桌號"] ] as const).map(([value, label]) => <Pressable key={value} onPress={() => setServiceMode(value)} style={chip(serviceMode === value)}><Text style={chipText(serviceMode === value)}>{label}</Text></Pressable>)}</View>
        {serviceMode === "instore_dinein" ? <><Text style={{ color: colors.ink, fontWeight: "800", marginBottom: 7 }}>桌號</Text><View style={{ flexDirection: "row", flexWrap: "wrap" }}>{tables.map((table) => <Pressable key={table} onPress={() => setTableNumber(table)} style={chip(tableNumber === table)}><Text style={chipText(tableNumber === table)}>{table}</Text></Pressable>)}</View></> : null}
        <Text style={{ color: colors.ink, fontWeight: "900", marginVertical: 8 }}>分類</Text><ScrollView horizontal showsHorizontalScrollIndicator={false}>{categories.map((category) => <Pressable key={category.id} onPress={() => setCategoryId(String(category.id))} style={chip(categoryId === category.id)}><Text style={chipText(categoryId === category.id)}>{category.name}</Text></Pressable>)}</ScrollView>
        {loading ? <Text style={{ color: colors.muted, paddingVertical: 15 }}>載入本機菜單…</Text> : shownItems.length ? shownItems.map((item) => <Pressable key={item.id} onPress={() => tapItem(item)} style={{ flexDirection: "row", justifyContent: "space-between", alignItems: "center", padding: 12, backgroundColor: colors.light, borderRadius: 11, marginTop: 7 }}><View style={{ flex: 1 }}><Text style={{ color: colors.ink, fontWeight: "800" }}>{item.name}</Text>{groupsFor(item).length ? <Text style={{ color: colors.muted, fontSize: 12 }}>含 {groupsFor(item).length} 組客製化選項</Text> : null}</View><Text style={{ color: colors.green, fontWeight: "900" }}>{money(Number(item.price) || 0)}　＋</Text></Pressable>) : <Text style={{ color: colors.muted, paddingVertical: 14 }}>此分類沒有可販售商品，或尚未同步菜單。</Text>}
        {activeItem ? <View style={{ borderWidth: 1, borderColor: colors.border, borderRadius: 13, padding: 12, marginTop: 12 }}><Text style={{ color: colors.ink, fontSize: 17, fontWeight: "900" }}>{activeItem.name}・客製化</Text>{groupsFor(activeItem).map((group) => <View key={group.id} style={{ marginTop: 10 }}><Text style={{ color: colors.ink, fontWeight: "800" }}>{group.name}{group.required ? "（必選）" : "（選填）"}</Text><View style={{ flexDirection: "row", flexWrap: "wrap", marginTop: 5 }}>{(group.options || group.choices || []).map((option) => { const active = (picked[String(group.id)] || []).includes(String(option.id)); return <Pressable key={option.id} onPress={() => toggleOption(group, option)} style={chip(active)}><Text style={chipText(active)}>{option.name || option.label}{Number(option.price) ? ` +${money(Number(option.price))}` : ""}</Text></Pressable>; })}</View></View>)}<View style={{ flexDirection: "row", marginTop: 10 }}><Pressable onPress={() => setActiveItem(null)} style={[chip(false), { justifyContent: "center" }]}><Text style={chipText(false)}>取消</Text></Pressable><Pressable onPress={addCustomized} style={[btn, { flex: 1 }]}><Text style={buttonText}>加入清單</Text></Pressable></View></View> : null}
        <View style={{ backgroundColor: colors.light, borderRadius: 13, padding: 12, marginTop: 14 }}><Text style={{ color: colors.ink, fontWeight: "900", fontSize: 17 }}>代點清單</Text>{cart.length ? cart.map((line, index) => <View key={`${line.id}-${index}`} style={{ flexDirection: "row", alignItems: "center", paddingVertical: 8, borderBottomWidth: 1, borderColor: colors.border }}><View style={{ flex: 1 }}><Text style={{ color: colors.ink, fontWeight: "700" }}>{line.name}</Text>{line.customizations.map((v, i) => <Text key={i} style={{ color: colors.muted, fontSize: 12 }}>{v.group}：{v.name}{v.price ? ` +${v.price}` : ""}</Text>)}<Text style={{ color: colors.muted, fontSize: 12 }}>{money(line.unitPrice + line.customizations.reduce((sum, value) => sum + value.price, 0))}</Text></View><Pressable onPress={() => setCart((current) => current.filter((_, i) => i !== index))} style={chip(false)}><Text style={chipText(false)}>移除</Text></Pressable></View>) : <Text style={{ color: colors.muted, marginTop: 7 }}>尚未選擇商品</Text>}<Text style={{ color: colors.ink, fontWeight: "900", textAlign: "right", marginTop: 9 }}>合計 {money(total)}</Text></View>
        <InvoiceFields type={invoiceType} selectType={selectInvoiceType} carrier={carrier} setCarrier={setCarrier} taxId={taxId} setTaxId={setTaxId} donation={donation} setDonation={setDonation} onScan={() => setScannerVisible(true)} />
        <Text style={{ color: colors.muted, fontSize: 12, marginVertical: 8 }}>可使用相機掃描 QR／Code39，也可手動輸入或使用外接掃碼槍。</Text>
        <Pressable disabled={saving || loading} onPress={() => void submit()} style={[btn, { marginTop: 10, opacity: saving || loading ? 0.55 : 1 }]}><Text style={buttonText}>{saving ? "正在保存並列印…" : "建立本機未收款代點單"}</Text></Pressable>
      </ScrollView>
    </View>
  </Modal><CarrierScanner visible={scannerVisible} onClose={() => setScannerVisible(false)} onScanned={(value) => { setCarrier(value); setInvoiceType("mobile_carrier"); setScannerVisible(false); }} /></>;
}

export function QuickInvoiceModal(props: { visible: boolean; onClose: () => void; onCreated: (order: RemoteOrder) => void }) {
  const [amount, setAmount] = useState("");
  const [memo, setMemo] = useState("");
  const [saving, setSaving] = useState(false);
  const submitLock = useRef(false);
  const [invoiceType, setInvoiceType] = useState("paper");
  const [carrier, setCarrier] = useState("");
  const [taxId, setTaxId] = useState("");
  const [donation, setDonation] = useState("");
  const [scannerVisible, setScannerVisible] = useState(false);

  function selectInvoiceType(value: string) {
    setInvoiceType(value);
    if (value === "mobile_carrier" && !carrierPattern.test(carrier)) setScannerVisible(true);
  }

  async function submit() {
    if (saving || submitLock.current) return;
    const value = Number(amount);
    if (!Number.isSafeInteger(value) || value <= 0 || value > 1_000_000) { Alert.alert("金額無效", "請輸入 1 至 1,000,000 的整數金額。"); return; }
    if (invoiceType === "mobile_carrier" && !carrierPattern.test(carrier)) { Alert.alert("載具格式無效", "手機條碼需為 / 開頭共 8 碼，請掃描或手動輸入。"); return; }
    if (invoiceType === "company" && !isValidTaiwanTaxId(taxId)) { Alert.alert("統編格式無效", "請輸入通過檢核的 8 碼台灣統一編號。"); return; }
    if (invoiceType === "donation" && !/^\d{3,7}$/.test(donation)) { Alert.alert("愛心碼格式無效", "愛心碼需為 3 至 7 碼。"); return; }
    submitLock.current = true;
    setSaving(true);
    try {
      const payload = { deviceId: "orangepos-quick-invoice", clientRequestId: `quick-${Date.now()}`, serviceMode: "instore_takeout", customerName: "現場顧客", invoiceType, carrierId: invoiceType === "mobile_carrier" ? carrier : "", buyerTaxId: invoiceType === "company" ? taxId : "", donationCode: invoiceType === "donation" ? donation : "", note: memo.trim(), items: [{ name: memo.trim() || "快速金額", quantity: 1, unitPrice: value }] };
      const raw = await OrangePOSNative.createQuickInvoice(JSON.stringify(payload));
      const result = JSON.parse(raw) as { ok?: boolean; order?: RemoteOrder; error?: string };
      if (!result.ok || !result.order) throw new Error(result.error || "快速金額單建立失敗");
      setAmount(""); setMemo(""); props.onCreated(result.order);
    } catch (error) { Alert.alert("建立失敗", error instanceof Error ? error.message : String(error)); }
    finally { submitLock.current = false; setSaving(false); }
  }

  return <><Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <View style={{ flex: 1, backgroundColor: "white", padding: 16, paddingTop: 20 }}>
      <View style={{ flexDirection: "row", alignItems: "center" }}><View style={{ flex: 1 }}><Text style={{ fontSize: 22, fontWeight: "900", color: colors.ink }}>快速金額開票</Text><Text style={{ color: colors.muted, marginTop: 3 }}>本機建立未收款金額單；實際收款與開票依後續收款流程執行。</Text></View><Pressable onPress={props.onClose} style={chip(false)}><Text style={chipText(false)}>關閉</Text></Pressable></View>
      <ScrollView keyboardShouldPersistTaps="handled" contentContainerStyle={{ paddingBottom: 30 }}>
        <Text style={{ color: colors.ink, fontWeight: "800", marginTop: 18 }}>金額（元）</Text>
        <TextInput value={amount} onChangeText={(v) => setAmount(v.replace(/\D/g, "").slice(0, 7))} keyboardType="number-pad" style={[field, { fontSize: 22 }]} placeholder="輸入金額" />
        <Text style={{ color: colors.ink, fontWeight: "800" }}>品名／備註（選填）</Text>
        <TextInput value={memo} onChangeText={setMemo} style={field} maxLength={60} placeholder="例如：現場消費" />
        <InvoiceFields type={invoiceType} selectType={selectInvoiceType} carrier={carrier} setCarrier={setCarrier} taxId={taxId} setTaxId={setTaxId} donation={donation} setDonation={setDonation} onScan={() => setScannerVisible(true)} />
        <Text style={{ color: colors.muted, fontSize: 12, marginVertical: 10 }}>可掃描 QR／Code39、手動輸入或使用外接掃碼槍。電子發票開立／作廢僅在模組 C 授權且後續收款流程執行時啟用。</Text>
        <Pressable disabled={saving} onPress={() => void submit()} style={[btn, { marginTop: 8, opacity: saving ? 0.55 : 1 }]}><Text style={buttonText}>{saving ? "正在保存並列印…" : "建立本機未收款金額單"}</Text></Pressable>
      </ScrollView>
    </View>
  </Modal><CarrierScanner visible={scannerVisible} onClose={() => setScannerVisible(false)} onScanned={(value) => { setCarrier(value); setInvoiceType("mobile_carrier"); setScannerVisible(false); }} /></>;
}
