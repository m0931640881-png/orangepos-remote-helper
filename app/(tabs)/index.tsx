import AsyncStorage from "@react-native-async-storage/async-storage";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ActivityIndicator,
  AppState,
  Alert,
  Modal,
  Platform,
  Pressable,
  ScrollView,
  Share,
  StatusBar,
  StyleSheet,
  Text,
  TextInput,
  Vibration,
  View,
} from "react-native";
import QRCode from "react-native-qrcode-svg";
import { SafeAreaView } from "react-native-safe-area-context";
import { OrangePOSNative, type EngineerConfig, type RemoteOrder } from "@/lib/orangepos/native";

const ENGINEER_PASSWORD = "88996688";
const SETUP_KEY = "orange-pos-engineer-setup-complete";

function money(value: number) {
  return new Intl.NumberFormat("zh-TW", { style: "currency", currency: "TWD", maximumFractionDigits: 0 }).format(value || 0);
}

function orderNumber(id: string) {
  return id.slice(-3).toUpperCase();
}

export default function HomeScreen() {
  const [ready, setReady] = useState(false);
  const [configured, setConfigured] = useState(false);
  const [config, setConfig] = useState<EngineerConfig>({ cloudflareToken: "", folderUri: "", storeName: "橘點門市", publicUrl: "" });
  const [serverOnline, setServerOnline] = useState(false);
  const [orders, setOrders] = useState<RemoteOrder[]>([]);
  const [todayCount, setTodayCount] = useState(0);
  const [showEngineerAuth, setShowEngineerAuth] = useState(false);
  const [showEngineerPanel, setShowEngineerPanel] = useState(false);
  const [showSupportQr, setShowSupportQr] = useState(false);
  const [engineerPassword, setEngineerPassword] = useState("");
  const [cloudflareToken, setCloudflareToken] = useState("");
  const [publicUrl, setPublicUrl] = useState("");
  const [folderUri, setFolderUri] = useState("");
  const [backupFolderUri, setBackupFolderUri] = useState("");
  const [storeName, setStoreName] = useState("橘點門市");
  const [folderTest, setFolderTest] = useState("");
  const [backupStatus, setBackupStatus] = useState("");
  const [busy, setBusy] = useState(false);
  const titleTaps = useRef(0);
  const titleTapTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const alertedOrders = useRef(new Set<string>());

  const refresh = useCallback(async () => {
    try {
      const [nextOrders, online] = await Promise.all([OrangePOSNative.getOrders(), OrangePOSNative.getServerStatus()]);
      setOrders(nextOrders);
      setServerOnline(online);
      const today = new Date();
      setTodayCount(nextOrders.filter((item) => {
        if (!item.createdAt) return false;
        const d = new Date(item.createdAt);
        return d.getFullYear() === today.getFullYear() && d.getMonth() === today.getMonth() && d.getDate() === today.getDate();
      }).length);
      for (const order of nextOrders) {
        if (order.status === "pending" && !alertedOrders.current.has(order.id)) {
          alertedOrders.current.add(order.id);
          if (Platform.OS !== "web") Vibration.vibrate([0, 250, 120, 250]);
        }
      }
    } catch (error) {
      console.warn("OrangePOS refresh failed", error);
    }
  }, []);

  useEffect(() => {
    (async () => {
      try {
        const isConfigured = (await AsyncStorage.getItem(SETUP_KEY)) === "yes";
        const saved = await OrangePOSNative.getEngineerConfig();
        setConfig(saved);
        setCloudflareToken(saved.cloudflareToken || "");
        setPublicUrl(saved.publicUrl || "");
        setFolderUri(saved.folderUri || "");
        setBackupFolderUri(saved.backupFolderUri || "");
        setStoreName(saved.storeName || "橘點門市");
        setConfigured(isConfigured);
        if (isConfigured) {
          await OrangePOSNative.startServer();
          await refresh();
        }
      } finally {
        setReady(true);
      }
    })();
  }, [refresh]);

  useEffect(() => {
    const subscription = AppState.addEventListener("change", (state) => {
      if (state !== "active") return;
      void OrangePOSNative.getEngineerConfig().then((saved) => {
        setFolderUri(saved.folderUri || "");
        setBackupFolderUri(saved.backupFolderUri || "");
      });
    });
    return () => subscription.remove();
  }, []);

  useEffect(() => {
    if (!configured) return;
    const timer = setInterval(refresh, 3000);
    return () => clearInterval(timer);
  }, [configured, refresh]);

  const pending = useMemo(() => orders.filter((order) => order.status === "pending"), [orders]);
  const history = useMemo(() => orders.filter((order) => {
    if (order.status !== "preparing" && order.status !== "ready") return false;
    if (!order.createdAt) return false;
    const created = new Date(order.createdAt);
    const now = new Date();
    return created.getFullYear() === now.getFullYear() && created.getMonth() === now.getMonth() && created.getDate() === now.getDate();
  }).slice(0, 12), [orders]);
  const supportUrl = useMemo(() => {
    const host = publicUrl.trim() || (Platform.OS === "web" && typeof window !== "undefined" ? window.location.origin : "http://localhost:8080");
    return `${host.replace(/\/+$/, "")}/hq-orangepos`;
  }, [publicUrl]);

  const handleTitleTap = () => {
    titleTaps.current += 1;
    if (titleTapTimer.current) clearTimeout(titleTapTimer.current);
    if (titleTaps.current >= 5) {
      titleTaps.current = 0;
      setEngineerPassword("");
      setShowEngineerAuth(true);
      return;
    }
    titleTapTimer.current = setTimeout(() => { titleTaps.current = 0; }, 1400);
  };

  const authorizeEngineer = () => {
    if (engineerPassword !== ENGINEER_PASSWORD) {
      Alert.alert("驗證失敗", "工程師密碼錯誤。");
      return;
    }
    setShowEngineerAuth(false);
    setEngineerPassword("");
    setShowEngineerPanel(true);
  };

  const chooseFolder = async () => {
    const result = await OrangePOSNative.pickSharedFolder();
    if (result.launched) {
      setFolderUri("selection-pending");
      setFolderTest("請在系統選擇器選取 Download/OrangePOS 資料夾，返回後執行讀取測試。");
    } else setFolderTest(`無法開啟系統資料夾選擇器：${result.error || "未知錯誤"}`);
  };

  const testFolder = async () => {
    setBusy(true);
    try {
      const result = await OrangePOSNative.testSharedFolder();
      if (result.uri) setFolderUri(result.uri);
      setFolderTest(result.ok
        ? result.menuReadable ? `測試成功：可讀取 ${result.displayName || "OrangePOS"} 中的 menu_sync.json，並可寫入接單檔案。`
          : `資料夾權限正常（${result.displayName || "OrangePOS"}），但目前找不到可讀取的 menu_sync.json。`
        : `測試失敗：${result.error || "資料夾尚未授權"}`);
    }
    finally { setBusy(false); }
  };

  const chooseUsbFolder = async () => {
    const result = await OrangePOSNative.pickUsbBackupFolder();
    if (result.launched) {
      setBackupFolderUri("selection-pending");
      setBackupStatus("請在系統選擇器側邊欄選取 USB 隨身碟，再選擇備份資料夾並授權持續存取。");
    } else setBackupStatus(`無法開啟 USB 資料夾選擇器：${result.error || "未知錯誤"}`);
  };

  const exportBackup = async () => {
    setBusy(true);
    try {
      const result = await OrangePOSNative.exportBackupToUsb();
      if (!result.ok) {
        setBackupStatus(`匯出失敗：${result.error || "USB_FOLDER_NOT_AVAILABLE"}${result.detail ? `（${result.detail}）` : ""}`);
        return;
      }
      if (result.uri) setBackupFolderUri(result.uri);
      setBackupStatus(`備份已寫入 ${result.fileName || "orangepos_helper_backup.json"}；備份包含 Tunnel Token，請妥善保管 USB 隨身碟。`);
    } catch (error) {
      setBackupStatus(`匯出失敗：${error instanceof Error ? error.message : "未知錯誤"}`);
    } finally { setBusy(false); }
  };

  const restoreBackup = () => Alert.alert(
    "從 USB 還原開通設定",
    "這會以 USB 備份覆寫目前的 Tunnel、門市設定、黑名單與菜單。是否繼續？",
    [
      { text: "取消", style: "cancel" },
      { text: "還原備份", style: "destructive", onPress: async () => {
        setBusy(true);
        try {
          const result = await OrangePOSNative.restoreBackupFromUsb();
          if (!result.ok) {
            setBackupStatus(`還原失敗：${result.error || "USB_BACKUP_NOT_AVAILABLE"}${result.detail ? `（${result.detail}）` : ""}`);
            return;
          }
          const restoredConfig = {
            cloudflareToken: result.cloudflareToken || "",
            publicUrl: result.publicUrl || "",
            folderUri,
            backupFolderUri: result.backupFolderUri || backupFolderUri,
            storeName: result.storeName || "橘點門市",
          };
          setCloudflareToken(restoredConfig.cloudflareToken);
          setPublicUrl(restoredConfig.publicUrl);
          setStoreName(restoredConfig.storeName);
          setConfig(restoredConfig);
          setBackupFolderUri(restoredConfig.backupFolderUri || "");
          const hostFolder = await OrangePOSNative.testSharedFolder();
          if (hostFolder.ok && hostFolder.canRead && hostFolder.canWrite) {
            restoredConfig.folderUri = hostFolder.uri || folderUri;
            await OrangePOSNative.saveEngineerConfig(restoredConfig);
            await OrangePOSNative.startServer();
            await AsyncStorage.setItem(SETUP_KEY, "yes");
            setConfigured(true);
            setFolderUri(restoredConfig.folderUri);
            setShowEngineerPanel(false);
            await refresh();
            setBackupStatus(`還原完成並已啟動；已載入 ${result.menuCategoryCount || 0} 個菜單分類。`);
            Alert.alert("還原開通完成", "Tunnel 與門市設定已還原，背景接單服務已啟動。");
          } else {
            setFolderTest("換機還原不會複製舊手機的 SAF 授權。請重新授權 Download/OrangePOS，測試讀取後再按「儲存並啟動」。");
            setBackupStatus(`設定已從 USB 還原（${result.menuCategoryCount || 0} 個菜單分類）；尚需重新授權此手機的 POS 資料夾。`);
          }
        } catch (error) {
          setBackupStatus(`還原失敗：${error instanceof Error ? error.message : "未知錯誤"}`);
        } finally { setBusy(false); }
      } },
    ],
  );

  const activate = async () => {
    setBusy(true);
    try {
      const folder = await OrangePOSNative.testSharedFolder();
      if (!folder.ok || !folder.canRead || !folder.canWrite) {
        setFolderTest(`請先授權可讀寫的 Download/OrangePOS 資料夾。${folder.error ? ` ${folder.error}` : ""}`);
        Alert.alert("尚未完成共享資料夾授權", "選取 Download/OrangePOS 資料夾後，請執行讀取測試再儲存啟動。");
        return;
      }
      const nextConfig = { cloudflareToken: cloudflareToken.trim(), publicUrl: publicUrl.trim(), folderUri: folder.uri || folderUri, storeName: storeName.trim() || "橘點門市" };
      await OrangePOSNative.saveEngineerConfig(nextConfig);
      const started = await OrangePOSNative.startServer();
      setConfig(nextConfig);
      await AsyncStorage.setItem(SETUP_KEY, "yes");
      setConfigured(true);
      setShowEngineerPanel(false);
      await refresh();
      if (!started && Platform.OS === "android") {
        Alert.alert("設定已儲存", "本機畫面已啟動；若目前使用 Expo Go，請安裝含原生模組的 APK 後才能啟用背景服務與 8080 伺服器。");
      }
    } catch (error) {
      Alert.alert("無法啟動", error instanceof Error ? error.message : "請確認原生模組已建置。");
    } finally { setBusy(false); }
  };

  const accept = async (order: RemoteOrder) => {
    Alert.alert("確認接單", `確認將訂單 #${orderNumber(order.id)} 送入主機？此操作不會自動列印。`, [
      { text: "取消", style: "cancel" },
      { text: "確認接單", onPress: async () => { const ok = await OrangePOSNative.acceptOrder(order.id); if (!ok) Alert.alert("尚未送入", "請檢查共享資料夾權限與 Android 原生服務。"); await refresh(); } },
    ]);
  };

  const reject = (order: RemoteOrder, block: boolean) => {
    Alert.alert(block ? "拒單並封鎖電話" : "拒絕此訂單", block ? `拒單並封鎖 ${order.phone}？` : `確定拒絕訂單 #${orderNumber(order.id)}？`, [
      { text: "返回", style: "cancel" },
      { text: "確認拒單", style: "destructive", onPress: async () => { await OrangePOSNative.rejectOrder(order.id, block); await refresh(); } },
    ]);
  };

  const reSend = async (order: RemoteOrder) => {
    const ok = await OrangePOSNative.acceptOrder(order.id);
    Alert.alert(ok ? "已重新送入主機" : "重新送入失敗", ok ? `訂單 #${orderNumber(order.id)} 已再次寫入共享資料夾。` : "請檢查主機資料夾權限。");
  };

  if (!ready) return <SafeAreaView style={styles.loading}><ActivityIndicator size="large" color="#F06B38" /></SafeAreaView>;

  if (!configured) return (
    <SafeAreaView style={styles.safe}>
      <StatusBar barStyle="dark-content" />
      <ScrollView contentContainerStyle={styles.setupPage} keyboardShouldPersistTaps="handled">
        <View style={styles.brandMark}><Text style={styles.brandMarkText}>橘</Text></View>
        <Text style={styles.eyebrow}>ORANGEPOS REMOTE HELPER</Text>
        <Text style={styles.setupTitle}>工程師專屬開通驗證</Text>
        <Text style={styles.bodyText}>本 App 與橘點 POS 主系統分離，僅在本機處理資料。請由工程師完成一次性開通。</Text>
        <Text style={styles.label}>工程師密碼</Text>
        <TextInput value={engineerPassword} onChangeText={setEngineerPassword} secureTextEntry keyboardType="number-pad" maxLength={16} placeholder="輸入工程師開通密碼" style={styles.input} accessibilityLabel="工程師開通密碼" />
        <Pressable style={styles.primaryButton} onPress={() => {
          if (engineerPassword !== ENGINEER_PASSWORD) { Alert.alert("驗證失敗", "工程師密碼錯誤。"); return; }
          setEngineerPassword("");
          setShowEngineerPanel(true);
        }}><Text style={styles.primaryButtonText}>驗證並設定裝置</Text></Pressable>
        <Text style={styles.privacyNote}>店家端無帳號、無設定入口。完成開通後，工程師面板將隱藏。</Text>
      </ScrollView>
      <EngineerModal visible={showEngineerPanel} onClose={() => setShowEngineerPanel(false)} storeName={storeName} setStoreName={setStoreName} token={cloudflareToken} setToken={setCloudflareToken} publicUrl={publicUrl} setPublicUrl={setPublicUrl} folderUri={folderUri} backupFolderUri={backupFolderUri} folderTest={folderTest} backupStatus={backupStatus} busy={busy} onChooseFolder={chooseFolder} onTestFolder={testFolder} onChooseBackupFolder={chooseUsbFolder} onExportBackup={exportBackup} onRestoreBackup={restoreBackup} onSave={activate} />
    </SafeAreaView>
  );

  return (
    <SafeAreaView style={styles.safe} edges={["top", "left", "right"]}>
      <StatusBar barStyle="dark-content" />
      <View style={styles.header}>
        <Pressable onPress={handleTitleTap} onLongPress={handleTitleTap} style={styles.titleTapArea} accessibilityLabel="門市標題">
          <Text style={styles.storeTitle} numberOfLines={1}>{config.storeName || "橘點門市"}</Text>
        </Pressable>
        <View style={styles.headerRow}>
          <View style={styles.statusWrap}><View style={[styles.led, serverOnline ? styles.ledOn : styles.ledOff]} /><Text style={styles.statusText}>{serverOnline ? "連線正常" : "服務未連線"}</Text></View>
          <Text style={styles.countText}>今日線上訂單 <Text style={styles.countNumber}>{todayCount}</Text></Text>
        </View>
        <Pressable style={styles.qrButton} onPress={() => setShowSupportQr(true)}><Text style={styles.qrButtonText}>▦　產生總部支援 QR Code</Text></Pressable>
      </View>
      <ScrollView contentContainerStyle={styles.board}>
        <View style={styles.sectionHeading}><Text style={styles.sectionTitle}>待確認新訂單</Text><View style={styles.badge}><Text style={styles.badgeText}>{pending.length}</Text></View></View>
        {pending.length === 0 ? <View style={styles.emptyCard}><Text style={styles.emptyIcon}>✓</Text><Text style={styles.emptyTitle}>目前沒有待確認新訂單</Text><Text style={styles.emptyText}>新訂單送達時，這裡會立即顯示。</Text></View> : pending.map((order) => <PendingOrder key={order.id} order={order} onAccept={() => accept(order)} onReject={() => reject(order, false)} onBlock={() => reject(order, true)} />)}
        <View style={[styles.sectionHeading, styles.historyHeading]}><Text style={styles.sectionTitle}>今日已送入主機</Text></View>
        {history.length === 0 ? <Text style={styles.historyEmpty}>尚無已接單紀錄</Text> : history.map((order) => <HistoryOrder key={order.id} order={order} onResend={() => reSend(order)} />)}
        <Text style={styles.footer}>橘點遠端接單助手・本機資料模式</Text>
      </ScrollView>
      <Modal visible={showEngineerAuth} transparent animationType="fade" onRequestClose={() => setShowEngineerAuth(false)}>
        <View style={styles.modalShade}><View style={styles.modalCard}><Text style={styles.modalTitle}>工程師驗證</Text><Text style={styles.modalText}>請輸入工程師密碼以繼續。</Text><TextInput value={engineerPassword} onChangeText={setEngineerPassword} secureTextEntry keyboardType="number-pad" style={styles.input} placeholder="工程師密碼" /><View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => setShowEngineerAuth(false)}><Text style={styles.secondaryText}>取消</Text></Pressable><Pressable style={styles.primaryCompact} onPress={authorizeEngineer}><Text style={styles.primaryButtonText}>驗證</Text></Pressable></View></View></View>
      </Modal>
      <EngineerModal visible={showEngineerPanel} onClose={() => setShowEngineerPanel(false)} storeName={storeName} setStoreName={setStoreName} token={cloudflareToken} setToken={setCloudflareToken} publicUrl={publicUrl} setPublicUrl={setPublicUrl} folderUri={folderUri} backupFolderUri={backupFolderUri} folderTest={folderTest} backupStatus={backupStatus} busy={busy} onChooseFolder={chooseFolder} onTestFolder={testFolder} onChooseBackupFolder={chooseUsbFolder} onExportBackup={exportBackup} onRestoreBackup={restoreBackup} onSave={activate} />
      <Modal visible={showSupportQr} transparent animationType="fade" onRequestClose={() => setShowSupportQr(false)}>
        <View style={styles.modalShade}><View style={styles.qrCard}><Text style={styles.modalTitle}>總部支援入口</Text><Text style={styles.modalText}>{config.publicUrl ? "掃描後可開啟此門市的總部管理入口。" : "尚未設定 Tunnel 公開網址，目前 QR 僅指向本機服務。請由工程師在隱藏面板填入公開網址。"}</Text><View style={styles.qrFrame}><QRCode value={supportUrl} size={208} color="#17211d" backgroundColor="#ffffff" /></View><Text selectable style={styles.qrUrl}>{supportUrl}</Text><View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => setShowSupportQr(false)}><Text style={styles.secondaryText}>關閉</Text></Pressable><Pressable style={styles.primaryCompact} onPress={() => Share.share({ message: supportUrl })}><Text style={styles.primaryButtonText}>分享連結</Text></Pressable></View></View></View>
      </Modal>
    </SafeAreaView>
  );
}

function PendingOrder({ order, onAccept, onReject, onBlock }: { order: RemoteOrder; onAccept: () => void; onReject: () => void; onBlock: () => void }) {
  return <View style={styles.orderCard}>
    <View style={styles.orderTop}><Text style={styles.orderNumber}>新訂單　#{orderNumber(order.id)}</Text><Text style={styles.orderTime}>{order.pickupTime || "待確認取餐時間"}</Text></View>
    <Text style={styles.phone}>{order.phone}</Text>
    <View style={styles.dashLine} />
    {(order.items || []).map((line, index) => {
      const options = line.options?.length ? line.options : (line.customizations || []).map((item) => `${item.group}：${item.name}`);
      return <View key={`${line.itemId}-${index}`} style={styles.lineRow}><Text style={styles.lineName}>{line.name}{options.length ? `（${options.join("、")}）` : ""}</Text><Text style={styles.lineQuantity}>× {line.quantity}</Text></View>;
    })}
    <View style={styles.totalRow}><Text style={styles.totalLabel}>訂單金額</Text><Text style={styles.totalValue}>{money(order.total)}</Text></View>
    <Pressable style={styles.acceptButton} onPress={onAccept}><Text style={styles.acceptText}>✓　確認接單（送入主機）</Text></Pressable>
    <View style={styles.rejectRow}><Pressable style={styles.rejectButton} onPress={onReject}><Text style={styles.rejectText}>拒單</Text></Pressable><Pressable style={styles.blockButton} onPress={onBlock}><Text style={styles.blockText}>拒單並封鎖電話</Text></Pressable></View>
    <Text style={styles.noPrint}>確認接單後送入主機，不會自動列印</Text>
  </View>;
}

function HistoryOrder({ order, onResend }: { order: RemoteOrder; onResend: () => void }) {
  const ready = order.status === "ready";
  return <View style={styles.historyCard}><View style={styles.historyMain}><Text style={styles.historyOrderId}>#{orderNumber(order.id)}　{order.phone}</Text><Text style={[styles.historyStatus, ready ? styles.readyStatus : styles.preparingStatus]}>{ready ? "已通知取餐" : "製作中"}</Text></View><Pressable onPress={onResend} style={styles.resendButton}><Text style={styles.resendText}>重新送入主機</Text></Pressable></View>;
}

function EngineerModal(props: {
  visible: boolean; onClose: () => void; storeName: string; setStoreName: (v: string) => void; token: string; setToken: (v: string) => void;
  publicUrl: string; setPublicUrl: (v: string) => void; folderUri: string; backupFolderUri: string; folderTest: string; backupStatus: string; busy: boolean;
  onChooseFolder: () => void; onTestFolder: () => void; onChooseBackupFolder: () => void; onExportBackup: () => void; onRestoreBackup: () => void; onSave: () => void;
}) {
  return <Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <SafeAreaView style={styles.safe}>
      <ScrollView contentContainerStyle={styles.engineerPage} keyboardShouldPersistTaps="handled">
        <Text style={styles.eyebrow}>ENGINEER ONLY</Text><Text style={styles.setupTitle}>工程師開通面板</Text><Text style={styles.bodyText}>完成設定後立即鎖定回店員看板。請勿將此面板交由店員使用。</Text>
        <Text style={styles.label}>門市名稱</Text><TextInput style={styles.input} value={props.storeName} onChangeText={props.setStoreName} placeholder="例如：橘點台北店" />
        <Text style={styles.label}>Cloudflare Tunnel Token</Text><TextInput style={styles.input} value={props.token} onChangeText={props.setToken} secureTextEntry autoCapitalize="none" placeholder="貼上 Tunnel Token" />
        <Text style={styles.label}>Tunnel 公開網址</Text><TextInput style={styles.input} value={props.publicUrl} onChangeText={props.setPublicUrl} autoCapitalize="none" keyboardType="url" placeholder="https://shop.example.com" />
        <Text style={styles.helpText}>公開網址用於總部支援 QR Code，請填 Cloudflare Tunnel 對外主機名稱。</Text>
        <Text style={styles.helpText}>APK 會嘗試啟動 Cloudflare 官方 Linux ARM64 cloudflared；Cloudflare 未列 Android 為支援平台，請在目標機型實測 Tunnel 連線。</Text>
        <Text style={styles.label}>主系統共享資料夾</Text><Pressable style={styles.outlineButton} onPress={props.onChooseFolder}><Text style={styles.outlineButtonText}>{props.folderUri ? "已授權資料夾・重新選擇" : "授權 Download/OrangePOS 資料夾"}</Text></Pressable>
        {props.folderUri ? <Text numberOfLines={2} style={styles.uriText}>{props.folderUri}</Text> : null}
        <Pressable style={[styles.secondaryWide, !props.folderUri && styles.disabledButton]} onPress={props.onTestFolder} disabled={!props.folderUri || props.busy}><Text style={styles.secondaryText}>{props.busy ? "測試中…" : "一鍵測試讀取主系統菜單檔"}</Text></Pressable>
        {props.folderTest ? <Text style={styles.testResult}>{props.folderTest}</Text> : null}
        <Text style={styles.label}>USB 隨身碟備份與換機還原</Text>
        <Pressable style={styles.outlineButton} onPress={props.onChooseBackupFolder}><Text style={styles.outlineButtonText}>{props.backupFolderUri && props.backupFolderUri !== "selection-pending" ? "已記住 USB 資料夾・重新選擇" : "選擇 USB 隨身碟資料夾"}</Text></Pressable>
        {props.backupFolderUri && props.backupFolderUri !== "selection-pending" ? <Text numberOfLines={2} style={styles.uriText}>{props.backupFolderUri}</Text> : null}
        <Text style={styles.helpText}>備份檔含 Tunnel Token 明文及最新本機菜單。舊手機的 POS 資料夾授權不會移轉，換機後需重新選取。</Text>
        <Pressable style={[styles.secondaryWide, (!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy) && styles.disabledButton]} onPress={props.onExportBackup} disabled={!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy}><Text style={styles.secondaryText}>{props.busy ? "處理中…" : "匯出設定備份至 USB 隨身碟"}</Text></Pressable>
        <Pressable style={[styles.secondaryWide, (!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy) && styles.disabledButton]} onPress={props.onRestoreBackup} disabled={!props.backupFolderUri || props.backupFolderUri === "selection-pending" || props.busy}><Text style={styles.secondaryText}>從 USB 隨身碟一鍵還原開通</Text></Pressable>
        {props.backupStatus ? <Text style={styles.testResult}>{props.backupStatus}</Text> : null}
        <View style={styles.engineerActions}><Pressable style={styles.secondaryButton} onPress={props.onClose}><Text style={styles.secondaryText}>取消</Text></Pressable><Pressable style={styles.primaryCompact} onPress={props.onSave} disabled={props.busy}><Text style={styles.primaryButtonText}>{props.busy ? "啟動中…" : "儲存並啟動"}</Text></Pressable></View>
      </ScrollView>
    </SafeAreaView>
  </Modal>;
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: "#F5F6F4" }, loading: { flex: 1, alignItems: "center", justifyContent: "center", backgroundColor: "#F5F6F4" },
  setupPage: { flexGrow: 1, justifyContent: "center", padding: 26, paddingTop: 50 }, brandMark: { width: 62, height: 62, borderRadius: 19, backgroundColor: "#F26A3D", alignItems: "center", justifyContent: "center", marginBottom: 24 }, brandMarkText: { color: "white", fontSize: 31, fontWeight: "900" }, eyebrow: { color: "#E16A43", fontWeight: "800", letterSpacing: 1.7, fontSize: 11, marginBottom: 10 }, setupTitle: { color: "#17211D", fontSize: 28, fontWeight: "800", marginBottom: 12 }, bodyText: { color: "#67716C", fontSize: 15, lineHeight: 23, marginBottom: 26 }, label: { color: "#28332D", fontWeight: "700", fontSize: 14, marginBottom: 8, marginTop: 15 }, input: { height: 52, borderRadius: 13, borderWidth: 1, borderColor: "#D9DFDB", backgroundColor: "white", paddingHorizontal: 15, color: "#17211D", fontSize: 16 }, primaryButton: { minHeight: 56, borderRadius: 15, backgroundColor: "#EF6A3C", alignItems: "center", justifyContent: "center", marginTop: 18 }, primaryButtonText: { color: "white", fontSize: 16, fontWeight: "800" }, privacyNote: { marginTop: 25, textAlign: "center", color: "#87918B", fontSize: 12, lineHeight: 18 },
  header: { backgroundColor: "white", paddingHorizontal: 20, paddingTop: 12, paddingBottom: 16, borderBottomWidth: 1, borderBottomColor: "#E8ECE9" }, titleTapArea: { alignSelf: "flex-start", maxWidth: "100%" }, storeTitle: { color: "#17211D", fontSize: 22, fontWeight: "800" }, headerRow: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", marginTop: 10 }, statusWrap: { flexDirection: "row", alignItems: "center", gap: 8 }, led: { width: 10, height: 10, borderRadius: 5 }, ledOn: { backgroundColor: "#1FA96B" }, ledOff: { backgroundColor: "#E0A341" }, statusText: { color: "#5D6862", fontSize: 13, fontWeight: "600" }, countText: { color: "#647069", fontSize: 13 }, countNumber: { color: "#17211D", fontSize: 18, fontWeight: "800" }, qrButton: { height: 44, marginTop: 14, borderRadius: 12, backgroundColor: "#FFF4EE", borderWidth: 1, borderColor: "#F7D8CA", alignItems: "center", justifyContent: "center" }, qrButtonText: { color: "#C95731", fontWeight: "800", fontSize: 14 },
  board: { padding: 17, paddingBottom: 36 }, sectionHeading: { flexDirection: "row", alignItems: "center", gap: 9, marginBottom: 12, marginTop: 4 }, sectionTitle: { fontSize: 19, fontWeight: "800", color: "#17211D" }, badge: { minWidth: 25, height: 25, borderRadius: 13, backgroundColor: "#FCE8DF", alignItems: "center", justifyContent: "center", paddingHorizontal: 7 }, badgeText: { color: "#C95731", fontWeight: "800", fontSize: 13 }, emptyCard: { backgroundColor: "white", borderRadius: 17, padding: 26, alignItems: "center", borderWidth: 1, borderColor: "#E9EEEA" }, emptyIcon: { height: 44, width: 44, borderRadius: 22, backgroundColor: "#E8F7EF", color: "#1A9B60", fontSize: 24, lineHeight: 44, textAlign: "center", fontWeight: "800", marginBottom: 12 }, emptyTitle: { color: "#25312B", fontSize: 16, fontWeight: "800" }, emptyText: { marginTop: 7, color: "#839089", fontSize: 13 },
  orderCard: { backgroundColor: "white", borderRadius: 18, padding: 16, marginBottom: 14, borderWidth: 1, borderColor: "#E6EBE7", shadowColor: "#21382B", shadowOpacity: 0.05, shadowRadius: 10, elevation: 1 }, orderTop: { flexDirection: "row", justifyContent: "space-between", alignItems: "center" }, orderNumber: { color: "#D35F38", fontSize: 15, fontWeight: "800" }, orderTime: { color: "#657169", fontSize: 13, fontWeight: "700" }, phone: { color: "#17211D", fontSize: 23, fontWeight: "800", marginTop: 10, letterSpacing: 0.4 }, dashLine: { borderBottomWidth: 1, borderBottomColor: "#EDF0EE", borderStyle: "dashed", marginVertical: 13 }, lineRow: { flexDirection: "row", justifyContent: "space-between", gap: 10, paddingVertical: 4 }, lineName: { flex: 1, color: "#39463F", fontSize: 15 }, lineQuantity: { color: "#5B675F", fontSize: 15, fontWeight: "700" }, totalRow: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", borderTopWidth: 1, borderTopColor: "#EDF0EE", marginTop: 10, paddingTop: 12, marginBottom: 12 }, totalLabel: { color: "#68736D", fontSize: 14 }, totalValue: { color: "#17211D", fontSize: 21, fontWeight: "900" }, acceptButton: { minHeight: 64, borderRadius: 15, backgroundColor: "#1EA765", alignItems: "center", justifyContent: "center" }, acceptText: { color: "white", fontSize: 19, fontWeight: "900" }, rejectRow: { flexDirection: "row", gap: 9, marginTop: 10 }, rejectButton: { flex: 1, minHeight: 49, borderRadius: 13, backgroundColor: "#FFF0EF", alignItems: "center", justifyContent: "center", borderWidth: 1, borderColor: "#F8D7D4" }, rejectText: { color: "#C5453D", fontWeight: "800", fontSize: 15 }, blockButton: { flex: 1.5, minHeight: 49, borderRadius: 13, backgroundColor: "#FCE5E3", alignItems: "center", justifyContent: "center" }, blockText: { color: "#B93632", fontWeight: "800", fontSize: 14 }, noPrint: { textAlign: "center", fontSize: 11, color: "#909A94", marginTop: 10 },
  historyHeading: { marginTop: 24 }, historyEmpty: { color: "#859089", fontSize: 14, paddingHorizontal: 3, paddingVertical: 5 }, historyCard: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 10, backgroundColor: "white", padding: 14, borderRadius: 14, borderWidth: 1, borderColor: "#E9EEEA", marginBottom: 9 }, historyMain: { flex: 1 }, historyOrderId: { color: "#344139", fontWeight: "700", fontSize: 14 }, historyStatus: { marginTop: 5, fontSize: 13, fontWeight: "700" }, preparingStatus: { color: "#3375C6" }, readyStatus: { color: "#149553" }, resendButton: { borderWidth: 1, borderColor: "#DDE4DF", borderRadius: 10, paddingHorizontal: 12, paddingVertical: 9 }, resendText: { color: "#59665E", fontSize: 12, fontWeight: "700" }, footer: { textAlign: "center", color: "#ADB5B0", fontSize: 11, marginTop: 18 },
  modalShade: { flex: 1, backgroundColor: "rgba(17,29,22,0.48)", alignItems: "center", justifyContent: "center", padding: 22 }, modalCard: { backgroundColor: "white", borderRadius: 20, padding: 21, width: "100%", maxWidth: 440 }, modalTitle: { fontSize: 21, fontWeight: "800", color: "#17211D" }, modalText: { color: "#6A756F", fontSize: 14, lineHeight: 21, marginTop: 8, marginBottom: 12 }, modalActions: { flexDirection: "row", justifyContent: "flex-end", gap: 9, marginTop: 16 }, primaryCompact: { minHeight: 45, paddingHorizontal: 19, borderRadius: 12, backgroundColor: "#EF6A3C", alignItems: "center", justifyContent: "center" }, secondaryButton: { minHeight: 45, paddingHorizontal: 17, borderRadius: 12, backgroundColor: "#F1F3F1", alignItems: "center", justifyContent: "center" }, secondaryText: { color: "#46534A", fontSize: 14, fontWeight: "800" }, engineerPage: { padding: 24, paddingBottom: 45 }, helpText: { color: "#8B948F", fontSize: 12, lineHeight: 18, marginTop: 8 }, outlineButton: { minHeight: 50, borderWidth: 1, borderColor: "#E2B9A9", backgroundColor: "#FFF8F4", borderRadius: 12, justifyContent: "center", alignItems: "center" }, outlineButtonText: { color: "#C95731", fontSize: 14, fontWeight: "800" }, uriText: { color: "#89938D", fontSize: 11, marginTop: 6 }, secondaryWide: { minHeight: 47, backgroundColor: "#EFF2EF", borderRadius: 12, justifyContent: "center", alignItems: "center", marginTop: 10 }, disabledButton: { opacity: 0.45 }, testResult: { color: "#39775A", fontSize: 13, lineHeight: 19, marginTop: 9 }, engineerActions: { flexDirection: "row", justifyContent: "flex-end", gap: 10, marginTop: 27 }, qrCard: { backgroundColor: "white", borderRadius: 20, padding: 22, width: "100%", maxWidth: 390, alignItems: "center" }, qrFrame: { backgroundColor: "white", padding: 8, borderRadius: 14, marginVertical: 14 }, qrUrl: { color: "#67716C", fontSize: 12, textAlign: "center" },
});
