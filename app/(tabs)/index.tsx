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
  Switch,
  Text,
  TextInput,
  Vibration,
  View,
} from "react-native";
import QRCode from "react-native-qrcode-svg";
import { SafeAreaView } from "react-native-safe-area-context";
import { OrangePOSNative, type EngineerConfig, type RemoteOrder } from "@/lib/orangepos/native";
import { buildDeliveryReceipt, buildDeliveryLabels } from "@/lib/orangepos/printTemplates";

const ENGINEER_PASSWORD = "88996688";
const SETUP_KEY = "orange-pos-engineer-setup-complete";

function money(value: number) {
  return new Intl.NumberFormat("zh-TW", { style: "currency", currency: "TWD", maximumFractionDigits: 0 }).format(value || 0);
}

function orderNumber(id: string) {
  return id.slice(-3).toUpperCase();
}

function localDate(date = new Date()) {
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function orderReference(order: RemoteOrder) {
  return order.platformOrderId || orderNumber(order.id);
}

function snapshotForPrint(order: RemoteOrder): RemoteOrder {
  return order.snapshot ? { ...order, ...(order.snapshot as Partial<RemoteOrder>) } : order;
}

export default function HomeScreen() {
  const [ready, setReady] = useState(false);
  const [startupProblem, setStartupProblem] = useState<string | null>(null);
  const [configured, setConfigured] = useState(false);
  const [config, setConfig] = useState<EngineerConfig>({ cloudflareToken: "", folderUri: "", storeName: "橘點門市", publicUrl: "" });
  const [features, setFeatures] = useState({ singleDeviceEnabled: true, dualDeviceEnabled: true, uberEatsEnabled: false, foodpandaEnabled: false });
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
  const [showImportModal, setShowImportModal] = useState(false);
  const [showReportModal, setShowReportModal] = useState(false);
  const [importJson, setImportJson] = useState("");
  const [reportPeriod, setReportPeriod] = useState<"today" | "week" | "fortnight" | "month" | "custom">("today");
  const [reportStart, setReportStart] = useState(localDate());
  const [reportEnd, setReportEnd] = useState(localDate());
  const titleTaps = useRef(0);
  const titleTapTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const alertedOrders = useRef(new Set<string>());

  const refresh = useCallback(async () => {
    try {
      const [loadedOrders, online] = await Promise.all([OrangePOSNative.getOrders(), OrangePOSNative.getServerStatus()]);
      const nextOrders = Array.isArray(loadedOrders)
        ? loadedOrders.filter((order) => order && typeof order === "object" && typeof order.id === "string")
        : [];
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
    let active = true;
    let settled = false;
    const startupTimer = setTimeout(() => {
      if (active && !settled) {
        setStartupProblem("STARTUP_TIMEOUT：初始化超過 15 秒，請截圖回報此畫面。\n裝置：Android " + Platform.Version);
        setReady(true);
      }
    }, 15000);
    (async () => {
      let errorMessage: string | null = null;
      try {
        const isConfigured = (await AsyncStorage.getItem(SETUP_KEY)) === "yes";
        const rawSaved = await OrangePOSNative.getEngineerConfig();
        const saved = { ...rawSaved,
          singleDeviceEnabled: rawSaved.singleDeviceEnabled ?? true,
          dualDeviceEnabled: rawSaved.dualDeviceEnabled ?? true,
          uberEatsEnabled: rawSaved.uberEatsEnabled ?? false,
          foodpandaEnabled: rawSaved.foodpandaEnabled ?? false,
        };
        setConfig(saved);
        setFeatures({ singleDeviceEnabled: saved.singleDeviceEnabled, dualDeviceEnabled: saved.dualDeviceEnabled, uberEatsEnabled: saved.uberEatsEnabled, foodpandaEnabled: saved.foodpandaEnabled });
        setCloudflareToken(saved.cloudflareToken || "");
        setPublicUrl(saved.publicUrl || "");
        setFolderUri(saved.folderUri || "");
        setBackupFolderUri(saved.backupFolderUri || "");
        setStoreName(saved.storeName || "橘點門市");
        setConfigured(isConfigured);
        if (isConfigured) {
          if (saved.singleDeviceEnabled || saved.dualDeviceEnabled) await OrangePOSNative.startServer();
          else await OrangePOSNative.stopServer();
          await refresh();
        }
      } catch (error) {
        errorMessage = error instanceof Error ? `${error.name}: ${error.message}` : String(error);
        console.error("OrangePOS startup failed", error);
      } finally {
        settled = true;
        clearTimeout(startupTimer);
        if (active) {
          setStartupProblem(errorMessage);
          setReady(true);
        }
      }
    })();
    return () => { active = false; clearTimeout(startupTimer); };
  }, [refresh]);

  useEffect(() => {
    let active = true;
    const subscription = AppState.addEventListener("change", (state) => {
      if (state !== "active") return;
      void (async () => {
        try {
          const saved = await OrangePOSNative.getEngineerConfig();
          if (!active) return;
          setFolderUri(saved.folderUri || "");
          setBackupFolderUri(saved.backupFolderUri || "");
        } catch (error) {
          console.warn("OrangePOS config refresh failed", error);
        }
      })();
    });
    return () => { active = false; subscription.remove(); };
  }, []);

  useEffect(() => {
    if (!configured || (!features.singleDeviceEnabled && !features.dualDeviceEnabled)) return;
    const timer = setInterval(refresh, 3000);
    return () => clearInterval(timer);
  }, [configured, features.singleDeviceEnabled, features.dualDeviceEnabled, refresh]);

  const pending = useMemo(() => orders.filter((order) => order.status === "pending"), [orders]);
  const history = useMemo(() => orders.filter((order) => {
    if (order.status !== "preparing" && order.status !== "ready") return false;
    if (!order.createdAt) return false;
    const created = new Date(order.createdAt);
    const now = new Date();
    return created.getFullYear() === now.getFullYear() && created.getMonth() === now.getMonth() && created.getDate() === now.getDate();
  }).slice(0, 12), [orders]);
  const reportRange = useMemo(() => {
    const today = new Date();
    let start = reportStart;
    let end = reportEnd;
    if (reportPeriod === "today") start = end = localDate(today);
    else if (reportPeriod === "week" || reportPeriod === "fortnight") {
      const days = reportPeriod === "week" ? 6 : 13;
      const firstDay = new Date(today);
      firstDay.setDate(firstDay.getDate() - days);
      start = localDate(firstDay);
      end = localDate(today);
    } else if (reportPeriod === "month") {
      start = localDate(new Date(today.getFullYear(), today.getMonth(), 1));
      end = localDate(today);
    }
    if (start > end) [start, end] = [end, start];
    return { start, end };
  }, [reportPeriod, reportStart, reportEnd]);
  const reportOrders = useMemo(() => orders.filter((order) => {
    if (order.source !== "UberEats" && order.source !== "foodpanda") return false;
    if (order.status === "rejected") return false;
    if (!order.createdAt) return false;
    const date = localDate(new Date(order.createdAt));
    return date >= reportRange.start && date <= reportRange.end;
  }), [orders, reportRange]);
  const reportSummary = useMemo(() => ["UberEats", "foodpanda"].map((source) => {
    const rows = reportOrders.filter((order) => order.source === source);
    return { source, count: rows.length, total: rows.reduce((sum, order) => sum + (Number(order.total) || 0), 0) };
  }), [reportOrders]);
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
    try {
      const result = await OrangePOSNative.pickSharedFolder();
      if (result.launched) {
        setFolderUri("selection-pending");
        setFolderTest("請在系統選擇器選取 Download/OrangePOS 資料夾，返回後執行讀取測試。");
      } else setFolderTest(`無法開啟系統資料夾選擇器：${result.error || "未知錯誤"}`);
    } catch (error) {
      setFolderTest(`無法開啟系統資料夾選擇器：${error instanceof Error ? error.message : "未知錯誤"}`);
    }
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
    } catch (error) {
      setFolderTest(`測試失敗：${error instanceof Error ? error.message : "未知錯誤"}`);
    }
    finally { setBusy(false); }
  };

  const chooseUsbFolder = async () => {
    try {
      const result = await OrangePOSNative.pickUsbBackupFolder();
      if (result.launched) {
        setBackupFolderUri("selection-pending");
        setBackupStatus("請在系統選擇器側邊欄選取 USB 隨身碟，再選擇備份資料夾並授權持續存取。");
      } else setBackupStatus(`無法開啟 USB 資料夾選擇器：${result.error || "未知錯誤"}`);
    } catch (error) {
      setBackupStatus(`無法開啟 USB 資料夾選擇器：${error instanceof Error ? error.message : "未知錯誤"}`);
    }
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
          const restoredFeatures = {
            singleDeviceEnabled: result.singleDeviceEnabled ?? features.singleDeviceEnabled,
            dualDeviceEnabled: result.dualDeviceEnabled ?? features.dualDeviceEnabled,
            uberEatsEnabled: result.uberEatsEnabled ?? features.uberEatsEnabled,
            foodpandaEnabled: result.foodpandaEnabled ?? features.foodpandaEnabled,
          };
          setFeatures(restoredFeatures);
          const restoredConfig = {
            cloudflareToken: result.cloudflareToken || "",
            publicUrl: result.publicUrl || "",
            folderUri,
            backupFolderUri: result.backupFolderUri || backupFolderUri,
            storeName: result.storeName || "橘點門市",
            ...restoredFeatures,
          };
          setCloudflareToken(restoredConfig.cloudflareToken);
          setPublicUrl(restoredConfig.publicUrl);
          setStoreName(restoredConfig.storeName);
          setConfig(restoredConfig);
          setBackupFolderUri(restoredConfig.backupFolderUri || "");
          const hostFolder = await OrangePOSNative.testSharedFolder();
          const hasHostFolder = hostFolder.ok && hostFolder.canRead && hostFolder.canWrite;
          if (hasHostFolder || !restoredFeatures.dualDeviceEnabled) {
            if (hasHostFolder) restoredConfig.folderUri = hostFolder.uri || folderUri;
            await OrangePOSNative.saveEngineerConfig(restoredConfig);
            if (restoredFeatures.singleDeviceEnabled || restoredFeatures.dualDeviceEnabled) await OrangePOSNative.startServer();
            else await OrangePOSNative.stopServer();
            await AsyncStorage.setItem(SETUP_KEY, "yes");
            setConfigured(true);
            setFolderUri(restoredConfig.folderUri);
            setShowEngineerPanel(false);
            await refresh();
            setBackupStatus(`還原完成；已載入 ${result.menuCategoryCount || 0} 個菜單分類。`);
            Alert.alert("還原開通完成", restoredFeatures.singleDeviceEnabled || restoredFeatures.dualDeviceEnabled ? "門市設定與接單模式已還原。" : "設定已還原；單機與雙機皆關閉，服務保持停止。");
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

  const importDeliveryOrder = async () => {
    setBusy(true);
    try {
      const parsed = JSON.parse(importJson);
      const result = await OrangePOSNative.importDeliveryOrder(JSON.stringify(parsed));
      if (!result.ok) {
        const messages: Record<string, string> = {
          unsupported_source: "來源只接受 Uber Eats 或 foodpanda。",
          source_disabled: "請先在工程師面板開啟對應平台匯入開關。",
          order_id_required: "訂單資料缺少 platformOrderId。",
          items_required: "訂單資料至少需要一項餐點。",
          invalid_items: "餐點明細格式不正確。",
          total_mismatch: "明細加客製選項金額與訂單總額不一致，請核對後再匯入。",
          duplicate_order_24h: "此平台訂單編號在 24 小時內已匯入，未重複建立。",
        };
        Alert.alert("匯入未完成", messages[result.error || ""] || `資料驗證失敗（${result.error || "未知錯誤"}）。`);
        return;
      }
      setImportJson("");
      setShowImportModal(false);
      await refresh();
      Alert.alert("匯入完成", `訂單 ${result.order?.platformOrderId || ""} 已加入看板；請核對內容後再手動確認送入主機。`);
    } catch (error) {
      Alert.alert("匯入格式錯誤", error instanceof Error ? error.message : "請確認貼上的 JSON 格式。內文不會自動讀取任何外部 App。 ");
    } finally { setBusy(false); }
  };

  const shareReportCsv = async () => {
    const csvCell = (value: unknown) => `"${String(value ?? "").replace(/"/g, '""')}"`;
    const rows = [
      ["報表期間", reportRange.start, reportRange.end, "", "", ""],
      ["日期", "平台", "平台單號", "應收金額", "商品總數", "狀態"],
      ...reportOrders.map((order) => [localDate(new Date(order.createdAt || Date.now())), order.sourceLabel || order.source, order.platformOrderId || order.id, order.total, order.units || 0, order.status]),
    ];
    const csv = `\uFEFF${rows.map((row) => row.map(csvCell).join(",")).join("\r\n")}`;
    await Share.share({ title: "外送對帳 CSV", message: csv });
  };

  const shareReceipt = async (order: RemoteOrder) => {
    const snapshot = snapshotForPrint(order);
    await Share.share({ title: `收據 ${orderReference(snapshot)}`, message: buildDeliveryReceipt(snapshot, config.storeName || "橘點門市") });
  };

  const shareLabels = async (order: RemoteOrder) => {
    const snapshot = snapshotForPrint(order);
    await Share.share({ title: `標籤 ${orderReference(snapshot)}`, message: buildDeliveryLabels(snapshot, config.storeName || "橘點門市") });
  };

  const openBatterySettings = async () => {
    try {
      const opened = await OrangePOSNative.openBatteryOptimizationSettings();
      if (!opened) Alert.alert("無法開啟設定", "請在 Android 系統設定中手動調整電池最佳化。");
    } catch (error) {
      Alert.alert("無法開啟設定", error instanceof Error ? error.message : "請在 Android 系統設定中手動調整電池最佳化。");
    }
  };

  const activate = async () => {
    setBusy(true);
    try {
      let resolvedFolderUri = folderUri;
      if (features.dualDeviceEnabled) {
        const folder = await OrangePOSNative.testSharedFolder();
        if (!folder.ok || !folder.canRead || !folder.canWrite) {
          setFolderTest(`請先授權可讀寫的 Download/OrangePOS 資料夾。${folder.error ? ` ${folder.error}` : ""}`);
          Alert.alert("尚未完成共享資料夾授權", "雙機 POS 拋單需要授權 Download/OrangePOS；關閉雙機即可不要求此權限。");
          return;
        }
        resolvedFolderUri = folder.uri || folderUri;
      }
      const nextConfig = { cloudflareToken: cloudflareToken.trim(), publicUrl: publicUrl.trim(), folderUri: resolvedFolderUri, storeName: storeName.trim() || "橘點門市", ...features };
      await OrangePOSNative.saveEngineerConfig(nextConfig);
      const started = features.singleDeviceEnabled || features.dualDeviceEnabled
        ? await OrangePOSNative.startServer()
        : (await OrangePOSNative.stopServer(), false);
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
      { text: "確認接單", onPress: async () => {
        try {
          const ok = await OrangePOSNative.acceptOrder(order.id);
          if (!ok) Alert.alert("尚未送入", "請檢查共享資料夾權限與 Android 原生服務。");
          await refresh();
        } catch (error) {
          Alert.alert("接單失敗", error instanceof Error ? error.message : "請檢查 Android 原生服務。");
        }
      } },
    ]);
  };

  const reject = (order: RemoteOrder, block: boolean) => {
    Alert.alert(block ? "拒單並封鎖電話" : "拒絕此訂單", block ? `拒單並封鎖 ${order.phone}？` : `確定拒絕訂單 #${orderNumber(order.id)}？`, [
      { text: "返回", style: "cancel" },
      { text: "確認拒單", style: "destructive", onPress: async () => {
        try {
          await OrangePOSNative.rejectOrder(order.id, block);
          await refresh();
        } catch (error) {
          Alert.alert("拒單失敗", error instanceof Error ? error.message : "請檢查 Android 原生服務。");
        }
      } },
    ]);
  };

  const reSend = async (order: RemoteOrder) => {
    try {
      const ok = await OrangePOSNative.acceptOrder(order.id);
      Alert.alert(ok ? "已重新送入主機" : "重新送入失敗", ok ? `訂單 #${orderNumber(order.id)} 已再次寫入共享資料夾。` : "請檢查主機資料夾權限。");
    } catch (error) {
      Alert.alert("重新送入失敗", error instanceof Error ? error.message : "請檢查主機資料夾權限。");
    }
  };

  if (!ready) return <SafeAreaView style={styles.loading}><ActivityIndicator size="large" color="#F06B38" /></SafeAreaView>;

  if (startupProblem) return (
    <SafeAreaView style={styles.safe}>
      <View style={{ flex: 1, justifyContent: "center", padding: 26 }}>
        <Text style={styles.setupTitle}>啟動診斷</Text>
        <Text selectable style={styles.bodyText}>{startupProblem.slice(0, 1200)}</Text>
        <Text style={styles.helpText}>請截圖並回傳這個畫面；關閉 App 後重新開啟可再次嘗試。</Text>
      </View>
    </SafeAreaView>
  );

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
      <EngineerModal visible={showEngineerPanel} onClose={() => setShowEngineerPanel(false)} storeName={storeName} setStoreName={setStoreName} token={cloudflareToken} setToken={setCloudflareToken} publicUrl={publicUrl} setPublicUrl={setPublicUrl} folderUri={folderUri} backupFolderUri={backupFolderUri} folderTest={folderTest} backupStatus={backupStatus} busy={busy} features={features} setFeatures={setFeatures} onChooseFolder={chooseFolder} onTestFolder={testFolder} onChooseBackupFolder={chooseUsbFolder} onExportBackup={exportBackup} onRestoreBackup={restoreBackup} onSave={activate} onOpenBatterySettings={openBatterySettings} />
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
        <View style={styles.toolsRow}>
          <Pressable style={styles.toolButton} onPress={() => setShowImportModal(true)}><Text style={styles.toolButtonText}>匯入外送訂單</Text></Pressable>
          <Pressable style={[styles.toolButton, styles.reportToolButton]} onPress={() => setShowReportModal(true)}><Text style={styles.toolButtonText}>外送對帳報表</Text></Pressable>
        </View>
      </View>
      <ScrollView contentContainerStyle={styles.board}>
        <View style={styles.sectionHeading}><Text style={styles.sectionTitle}>待確認新訂單</Text><View style={styles.badge}><Text style={styles.badgeText}>{pending.length}</Text></View></View>
        {pending.length === 0 ? <View style={styles.emptyCard}><Text style={styles.emptyIcon}>✓</Text><Text style={styles.emptyTitle}>目前沒有待確認新訂單</Text><Text style={styles.emptyText}>新訂單送達時，這裡會立即顯示。</Text></View> : pending.map((order) => <PendingOrder key={order.id} order={order} onAccept={() => accept(order)} onReject={() => reject(order, false)} onBlock={() => reject(order, true)} />)}
        <View style={[styles.sectionHeading, styles.historyHeading]}><Text style={styles.sectionTitle}>今日已送入主機</Text></View>
        {history.length === 0 ? <Text style={styles.historyEmpty}>尚無已接單紀錄</Text> : history.map((order) => <HistoryOrder key={order.id} order={order} onResend={() => reSend(order)} onShareReceipt={() => shareReceipt(order)} onShareLabel={() => shareLabels(order)} />)}
        <Text style={styles.footer}>橘點遠端接單助手・本機資料模式</Text>
      </ScrollView>
      <Modal visible={showEngineerAuth} transparent animationType="fade" onRequestClose={() => setShowEngineerAuth(false)}>
        <View style={styles.modalShade}><View style={styles.modalCard}><Text style={styles.modalTitle}>工程師驗證</Text><Text style={styles.modalText}>請輸入工程師密碼以繼續。</Text><TextInput value={engineerPassword} onChangeText={setEngineerPassword} secureTextEntry keyboardType="number-pad" style={styles.input} placeholder="工程師密碼" /><View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => setShowEngineerAuth(false)}><Text style={styles.secondaryText}>取消</Text></Pressable><Pressable style={styles.primaryCompact} onPress={authorizeEngineer}><Text style={styles.primaryButtonText}>驗證</Text></Pressable></View></View></View>
      </Modal>
      <EngineerModal visible={showEngineerPanel} onClose={() => setShowEngineerPanel(false)} storeName={storeName} setStoreName={setStoreName} token={cloudflareToken} setToken={setCloudflareToken} publicUrl={publicUrl} setPublicUrl={setPublicUrl} folderUri={folderUri} backupFolderUri={backupFolderUri} folderTest={folderTest} backupStatus={backupStatus} busy={busy} features={features} setFeatures={setFeatures} onChooseFolder={chooseFolder} onTestFolder={testFolder} onChooseBackupFolder={chooseUsbFolder} onExportBackup={exportBackup} onRestoreBackup={restoreBackup} onSave={activate} onOpenBatterySettings={openBatterySettings} />
      <Modal visible={showImportModal} transparent animationType="fade" onRequestClose={() => setShowImportModal(false)}>
        <View style={styles.modalShade}><View style={styles.actionModalCard}>
          <Text style={styles.modalTitle}>明確匯入外送訂單</Text>
          <Text style={styles.modalText}>從平台官方匯出資料或店員確認的訂單資料貼上 JSON。匯入只會建立待確認訂單，不會自動接單、列印或讀取其他 App。</Text>
          <TextInput value={importJson} onChangeText={setImportJson} multiline autoCapitalize="none" autoCorrect={false} textAlignVertical="top" style={styles.jsonInput} placeholder={'{\n  "source": "UberEats",\n  "platformOrderId": "UE-12345",\n  "items": [{ "name": "餐點", "quantity": 1, "unitPrice": 120, "customizations": [] }],\n  "total": 120\n}'} />
          <View style={styles.modalActions}>
            <Pressable style={styles.secondaryButton} onPress={() => setShowImportModal(false)}><Text style={styles.secondaryText}>取消</Text></Pressable>
            <Pressable style={[styles.primaryCompact, busy && styles.disabledButton]} onPress={importDeliveryOrder} disabled={busy || !importJson.trim()}><Text style={styles.primaryButtonText}>{busy ? "匯入中…" : "驗證並匯入"}</Text></Pressable>
          </View>
        </View></View>
      </Modal>
      <Modal visible={showReportModal} transparent animationType="fade" onRequestClose={() => setShowReportModal(false)}>
        <View style={styles.modalShade}><View style={styles.actionModalCard}>
          <Text style={styles.modalTitle}>外送對帳報表</Text>
          <View style={styles.periodRow}>
            {([["today", "日報"], ["week", "近 7 日"], ["fortnight", "雙週"], ["month", "本月"], ["custom", "自訂"]] as const).map(([period, label]) => <Pressable key={period} onPress={() => setReportPeriod(period)} style={[styles.periodChip, reportPeriod === period && styles.periodChipActive]}><Text style={[styles.periodChipText, reportPeriod === period && styles.periodChipTextActive]}>{label}</Text></Pressable>)}
          </View>
          {reportPeriod === "custom" ? <View style={styles.dateRangeRow}><TextInput value={reportStart} onChangeText={setReportStart} style={styles.dateInput} placeholder="YYYY-MM-DD" /><Text style={styles.dateDash}>至</Text><TextInput value={reportEnd} onChangeText={setReportEnd} style={styles.dateInput} placeholder="YYYY-MM-DD" /></View> : null}
          <Text style={styles.reportRangeText}>{reportRange.start} 至 {reportRange.end}（拒單不計）</Text>
          {reportSummary.map((entry) => <View key={entry.source} style={styles.reportLine}><Text style={styles.reportSource}>{entry.source === "UberEats" ? "Uber Eats" : "foodpanda"}</Text><Text style={styles.reportAmount}>{entry.count} 單　{money(entry.total)}</Text></View>)}
          <View style={styles.reportTotal}><Text style={styles.reportTotalLabel}>合計</Text><Text style={styles.reportAmount}>{reportSummary.reduce((sum, item) => sum + item.count, 0)} 單　{money(reportSummary.reduce((sum, item) => sum + item.total, 0))}</Text></View>
          <Text style={styles.helpText}>報表直接讀取匯入時保存的本機快照；補分享收據／標籤不會重算營業額。</Text>
          <View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => setShowReportModal(false)}><Text style={styles.secondaryText}>關閉</Text></Pressable><Pressable style={styles.primaryCompact} onPress={shareReportCsv}><Text style={styles.primaryButtonText}>分享 CSV</Text></Pressable></View>
        </View></View>
      </Modal>
      <Modal visible={showSupportQr} transparent animationType="fade" onRequestClose={() => setShowSupportQr(false)}>
        <View style={styles.modalShade}><View style={styles.qrCard}><Text style={styles.modalTitle}>總部支援入口</Text><Text style={styles.modalText}>{config.publicUrl ? "掃描後可開啟此門市的總部管理入口。" : "尚未設定 Tunnel 公開網址，目前 QR 僅指向本機服務。請由工程師在隱藏面板填入公開網址。"}</Text><View style={styles.qrFrame}><QRCode value={supportUrl} size={208} color="#17211d" backgroundColor="#ffffff" /></View><Text selectable style={styles.qrUrl}>{supportUrl}</Text><View style={styles.modalActions}><Pressable style={styles.secondaryButton} onPress={() => setShowSupportQr(false)}><Text style={styles.secondaryText}>關閉</Text></Pressable><Pressable style={styles.primaryCompact} onPress={() => Share.share({ message: supportUrl })}><Text style={styles.primaryButtonText}>分享連結</Text></Pressable></View></View></View>
      </Modal>
    </SafeAreaView>
  );
}

function PendingOrder({ order, onAccept, onReject, onBlock }: { order: RemoteOrder; onAccept: () => void; onReject: () => void; onBlock: () => void }) {
  return <View style={styles.orderCard}>
    <View style={styles.orderTop}><Text style={styles.orderNumber}>{order.sourceLabel ? `${order.sourceLabel} 外送單` : "新訂單"}　#{orderReference(order)}</Text><Text style={styles.orderTime}>{order.pickupTime || "待確認取餐時間"}</Text></View>
    {order.phone ? <Text style={styles.phone}>{order.phone}</Text> : <Text style={styles.importedNote}>店員明確匯入 · 請核對內容後再確認</Text>}
    <View style={styles.dashLine} />
    {(Array.isArray(order.items) ? order.items : []).filter((line) => line && typeof line === "object").map((line, index) => {
      const lineOptions = Array.isArray(line.options) ? line.options.filter((option): option is string => typeof option === "string") : [];
      const customizations = Array.isArray(line.customizations) ? line.customizations.filter((item) => item && typeof item === "object") : [];
      const options = lineOptions.length ? lineOptions : customizations.map((item) => `${item.group ?? ""}：${item.name ?? ""}`);
      return <View key={`${line.itemId}-${index}`} style={styles.lineRow}><Text style={styles.lineName}>{line.name}{options.length ? `（${options.join("、")}）` : ""}</Text><Text style={styles.lineQuantity}>× {line.quantity}</Text></View>;
    })}
    <View style={styles.totalRow}><Text style={styles.totalLabel}>訂單金額</Text><Text style={styles.totalValue}>{money(order.total)}</Text></View>
    <Pressable style={styles.acceptButton} onPress={onAccept}><Text style={styles.acceptText}>✓　確認接單（送入主機）</Text></Pressable>
    <View style={styles.rejectRow}><Pressable style={styles.rejectButton} onPress={onReject}><Text style={styles.rejectText}>拒單</Text></Pressable><Pressable style={styles.blockButton} onPress={onBlock}><Text style={styles.blockText}>拒單並封鎖電話</Text></Pressable></View>
    <Text style={styles.noPrint}>確認接單後送入主機；目前提供收據／標籤文字分享，未連接實體印表機。</Text>
  </View>;
}

function HistoryOrder({ order, onResend, onShareReceipt, onShareLabel }: { order: RemoteOrder; onResend: () => void; onShareReceipt: () => void; onShareLabel: () => void }) {
  const ready = order.status === "ready";
  return <View style={styles.historyCard}><View style={styles.historyMain}><Text style={styles.historyOrderId}>{order.sourceLabel ? `${order.sourceLabel}　` : ""}#{orderReference(order)}　{order.phone}</Text><Text style={[styles.historyStatus, ready ? styles.readyStatus : styles.preparingStatus]}>{ready ? "已通知取餐" : "製作中"}</Text><View style={styles.printActions}><Pressable onPress={onShareReceipt} style={styles.resendButton}><Text style={styles.resendText}>收據格式</Text></Pressable><Pressable onPress={onShareLabel} style={styles.resendButton}><Text style={styles.resendText}>標籤格式</Text></Pressable><Pressable onPress={onResend} style={styles.resendButton}><Text style={styles.resendText}>重新送入</Text></Pressable></View></View></View>;
}

function FeatureToggle({ title, description, value, onValueChange }: { title: string; description: string; value: boolean; onValueChange: (value: boolean) => void }) {
  return <View style={styles.toggleRow}><View style={styles.toggleCopy}><Text style={styles.toggleTitle}>{title}</Text><Text style={styles.toggleDescription}>{description}</Text></View><Switch value={value} onValueChange={onValueChange} trackColor={{ false: "#CDD4CF", true: "#A6D9BC" }} thumbColor={value ? "#159557" : "#F8FAF8"} accessibilityLabel={title} /></View>;
}

function EngineerModal(props: {
  visible: boolean; onClose: () => void; storeName: string; setStoreName: (v: string) => void; token: string; setToken: (v: string) => void;
  publicUrl: string; setPublicUrl: (v: string) => void; folderUri: string; backupFolderUri: string; folderTest: string; backupStatus: string; busy: boolean;
  features: { singleDeviceEnabled: boolean; dualDeviceEnabled: boolean; uberEatsEnabled: boolean; foodpandaEnabled: boolean };
  setFeatures: (features: { singleDeviceEnabled: boolean; dualDeviceEnabled: boolean; uberEatsEnabled: boolean; foodpandaEnabled: boolean }) => void;
  onChooseFolder: () => void; onTestFolder: () => void; onChooseBackupFolder: () => void; onExportBackup: () => void; onRestoreBackup: () => void; onSave: () => void; onOpenBatterySettings: () => void;
}) {
  return <Modal visible={props.visible} animationType="slide" onRequestClose={props.onClose}>
    <SafeAreaView style={styles.safe}>
      <ScrollView contentContainerStyle={styles.engineerPage} keyboardShouldPersistTaps="handled">
        <Text style={styles.eyebrow}>ENGINEER ONLY</Text><Text style={styles.setupTitle}>工程師開通面板</Text><Text style={styles.bodyText}>完成設定後立即鎖定回店員看板。請勿將此面板交由店員使用。</Text>
        <View style={styles.settingsCard}>
          <Text style={styles.settingsHeading}>接單模式與來源</Text>
          <FeatureToggle title="單機接單服務" description="使用本機 8080 服務；有 Tunnel Token 時一併啟動 Tunnel。" value={props.features.singleDeviceEnabled} onValueChange={(value) => props.setFeatures({ ...props.features, singleDeviceEnabled: value })} />
          <FeatureToggle title="雙機 POS 拋單" description="店員確認後，將訂單寫入已授權的 POS 共享資料夾。" value={props.features.dualDeviceEnabled} onValueChange={(value) => props.setFeatures({ ...props.features, dualDeviceEnabled: value })} />
          <FeatureToggle title="Uber Eats 匯入" description="啟用店員明確匯入；官方 API 尚未設定，不會讀取其他 App 畫面。" value={props.features.uberEatsEnabled} onValueChange={(value) => props.setFeatures({ ...props.features, uberEatsEnabled: value })} />
          <FeatureToggle title="foodpanda 匯入" description="啟用店員明確匯入；官方 API 尚未設定，不會讀取其他 App 畫面。" value={props.features.foodpandaEnabled} onValueChange={(value) => props.setFeatures({ ...props.features, foodpandaEnabled: value })} />
          {!props.features.singleDeviceEnabled && !props.features.dualDeviceEnabled ? <Text style={styles.disabledServiceNote}>單機與雙機皆關閉時，儲存後會停止本機服務與 Tunnel。</Text> : null}
        </View>
        <Pressable style={styles.secondaryWide} onPress={props.onOpenBatterySettings}><Text style={styles.secondaryText}>開啟 Android 電池最佳化設定</Text></Pressable>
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
  toolsRow: { flexDirection: "row", gap: 9, marginTop: 9 }, toolButton: { flex: 1, minHeight: 42, borderRadius: 11, backgroundColor: "#EEF6F1", borderWidth: 1, borderColor: "#D6E8DC", alignItems: "center", justifyContent: "center" }, reportToolButton: { backgroundColor: "#F3F3F0", borderColor: "#E4E6E1" }, toolButtonText: { color: "#315B43", fontWeight: "800", fontSize: 13 },
  importedNote: { color: "#66736B", fontSize: 14, fontWeight: "700", marginTop: 10 }, printActions: { flexDirection: "row", flexWrap: "wrap", gap: 7, marginTop: 9 },
  actionModalCard: { backgroundColor: "white", borderRadius: 20, padding: 21, width: "100%", maxWidth: 460, maxHeight: "90%" }, jsonInput: { minHeight: 190, maxHeight: 330, borderWidth: 1, borderColor: "#D9DFDB", borderRadius: 12, backgroundColor: "#FBFCFB", padding: 12, color: "#28332D", fontSize: 13, fontFamily: Platform.OS === "ios" ? "Menlo" : "monospace" }, periodRow: { flexDirection: "row", flexWrap: "wrap", gap: 7, marginTop: 10 }, periodChip: { borderRadius: 999, borderWidth: 1, borderColor: "#DFE5E0", paddingHorizontal: 11, paddingVertical: 7 }, periodChipActive: { backgroundColor: "#1E8553", borderColor: "#1E8553" }, periodChipText: { color: "#5D6862", fontSize: 12, fontWeight: "700" }, periodChipTextActive: { color: "white" }, dateRangeRow: { flexDirection: "row", alignItems: "center", gap: 6, marginTop: 12 }, dateInput: { flex: 1, height: 42, borderWidth: 1, borderColor: "#D9DFDB", borderRadius: 10, paddingHorizontal: 9, fontSize: 13, color: "#28332D" }, dateDash: { color: "#77827B" }, reportRangeText: { color: "#758078", fontSize: 12, marginTop: 14, marginBottom: 8 }, reportLine: { flexDirection: "row", justifyContent: "space-between", paddingVertical: 12, borderBottomWidth: 1, borderBottomColor: "#EEF0EE" }, reportSource: { color: "#3F4C44", fontWeight: "700" }, reportAmount: { color: "#17211D", fontWeight: "800" }, reportTotal: { flexDirection: "row", justifyContent: "space-between", paddingTop: 14 }, reportTotalLabel: { color: "#17211D", fontWeight: "900" },
  settingsCard: { backgroundColor: "white", borderRadius: 15, paddingHorizontal: 14, paddingVertical: 8, borderWidth: 1, borderColor: "#E4EAE5", marginBottom: 5 }, settingsHeading: { color: "#17211D", fontSize: 15, fontWeight: "800", paddingVertical: 8 }, toggleRow: { flexDirection: "row", alignItems: "center", gap: 12, paddingVertical: 11, borderTopWidth: 1, borderTopColor: "#EEF1EE" }, toggleCopy: { flex: 1 }, toggleTitle: { color: "#28332D", fontSize: 14, fontWeight: "800" }, toggleDescription: { color: "#7A857E", fontSize: 11, lineHeight: 16, marginTop: 3 }, disabledServiceNote: { color: "#A04E3A", fontSize: 12, lineHeight: 18, marginTop: 6, marginBottom: 8 },
});
