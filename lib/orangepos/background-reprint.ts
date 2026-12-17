import { ToastAndroid } from "react-native";
import type { DeliveryPrinterSettings, InvoicePrinterSettings, LabelPrinterSettings, PrinterSettings, RemoteOrder } from "./native";
import { OrangePOSNative } from "./native";
import { printConfiguredOrder } from "./printing";
import { cacheOrderHistory } from "./order-history-cache";
import { enqueueFailedPrint } from "./print-queue";

const DEFAULT_LABEL_PRINTER: LabelPrinterSettings = {
  connection: "network", host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "",
  widthMm: 40, heightMm: 30, enabled: false,
};

const DEFAULT_PRINTER: PrinterSettings = {
  connection: "network", host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "",
  paperWidth: 80, autoCut: true, copies: 1, receiptHeader: "", receiptFooter: "謝謝光臨，歡迎再次蒞臨！",
  labelPrinter: DEFAULT_LABEL_PRINTER,
};

function deliveryOutputSettings(base: PrinterSettings, delivery?: DeliveryPrinterSettings, invoice?: InvoicePrinterSettings): PrinterSettings {
  if (!delivery?.enabled) return base;
  const target = delivery.shareInvoicePrinter ? invoice : delivery;
  if (!target || (delivery.shareInvoicePrinter && !invoice?.enabled)) throw new Error("外送共用電子發票印表機已勾選，但電子發票專用印表機尚未啟用。");
  return { ...base, connection: target.connection, host: target.host, port: target.port, bluetoothAddress: target.bluetoothAddress,
    usbDeviceId: target.usbDeviceId, printerName: target.printerName, paperWidth: "paperWidth" in target ? target.paperWidth : base.paperWidth };
}

const ACTION_TEST_DELIVERY = "com.orangepos.nativehelper.ACTION_TEST_DELIVERY";
const ACTION_PRINT_CAPTURE = "com.orangepos.nativehelper.ACTION_PRINT_CAPTURE";

function notify(message: string) {
  try { ToastAndroid.show(message, ToastAndroid.SHORT); } catch { /* Headless UI feedback is best-effort. */ }
}

export async function runBackgroundReprint(taskData?: { action?: string; orderJson?: string }): Promise<void> {
  const native = OrangePOSNative;
  if (taskData?.action === ACTION_PRINT_CAPTURE) {
    let captured: { id?: string; nativePrintPending?: boolean; reprintFlag?: boolean; platform?: string; platformOrderId?: string; cutleryRequired?: boolean; historicalReprint?: boolean; total?: number; totalEstimated?: boolean; amountAvailable?: boolean; capturedText?: string; rawAccessibilityNodes?: RemoteOrder["rawAccessibilityNodes"]; items?: RemoteOrder["items"]; note?: string };
    try { captured = JSON.parse(taskData.orderJson || "") as typeof captured; }
    catch { throw new Error("目前畫面訂單資料格式無效。"); }
    const platform = captured.platform;
    const automatic = captured.nativePrintPending === true && Boolean(captured.id) && captured.reprintFlag !== true;
    let retryOrder: RemoteOrder | null = null;
    let retryPrinter = DEFAULT_PRINTER;
    let retryStoreName = "橘點門市";
    let failureQueued = false;
    let automaticPrintSubmitted = false;
    try {
      const items = captured.items || [];
      const total = Number(captured.total);
      if (!(platform === "uber" || platform === "foodpanda") || !captured.platformOrderId || items.length === 0 || !Number.isFinite(total) || total < 0) {
        throw new Error("目前外送訂單資料不完整，未送出列印。");
      }
      const config = await native.getEngineerConfig();
      const printer: PrinterSettings = {
        ...DEFAULT_PRINTER,
        ...(config.printer || {}),
        labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(config.printer?.labelPrinter || {}) },
      };
      const outputPrinter = deliveryOutputSettings(printer, config.deliveryPrinter, config.invoicePrinter);
      retryPrinter = outputPrinter;
      retryStoreName = config.storeName || "橘點門市";
      const order: RemoteOrder = {
        id: automatic ? captured.id! : `manual-capture-reprint-${Date.now()}`,
        phone: "",
        pickupTime: "",
        status: "preparing",
        total,
        items,
        createdAt: Date.now(),
        source: platform,
        sourceLabel: automatic ? (platform === "uber" ? "Uber Eats 外送" : "foodpanda 外送") : "外送訂單【補印／歷史補單】",
        serviceMode: "delivery",
        platformOrderId: captured.platformOrderId,
        cutleryRequired: captured.cutleryRequired === true,
        note: captured.note || "",
        reprintFlag: !automatic,
        historicalReprint: !automatic,
        totalEstimated: captured.totalEstimated === true,
        amountAvailable: captured.amountAvailable === true,
        capturedText: captured.capturedText || "",
        rawAccessibilityNodes: captured.rawAccessibilityNodes || [],
      };
      retryOrder = order;
      const results = await printConfiguredOrder(order, outputPrinter, config.storeName || "橘點門市", Math.max(1, outputPrinter.copies));
      const failed = results.allResults.find((result) => !result.success);
      if (failed) {
        const message = failed.error || "目前外送訂單列印傳輸失敗。";
        await enqueueFailedPrint({ id: `${order.id}:${Date.now()}`, order, printer: outputPrinter, storeName: config.storeName || "橘點門市", reason: message });
        failureQueued = true;
        throw new Error(message);
      }
      if (automatic) {
        if (!await native.markDeliverySnapshotPrintSubmitted(order.id)) {
          throw new Error("背景列印已完成傳輸，但列印狀態回寫失敗。");
        }
        automaticPrintSubmitted = true;
        const latestOrders = await native.getOrders();
        const savedOrder = latestOrders.find((item) => item.id === order.id) || { ...order, printSubmitted: true, nativePrintPending: false };
        await cacheOrderHistory(latestOrders, savedOrder);
        notify("外送新單收據與標籤已送出列印。");
        return;
      }
      const savedOrder = await native.recordPrintedDeliveryOrder({ ...order, reprintFlag: true, historicalReprint: true });
      if (!savedOrder) {
        notify("列印已送出，但真實訂單保存失敗；請檢查本機儲存。");
        throw new Error("列印成功後，訂單歷史／補印快取未能保存。");
      }
      await cacheOrderHistory(await native.getOrders(), savedOrder);
      notify("目前訂單已送出列印。");
      return;
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      if (automatic && captured.id && !automaticPrintSubmitted) {
        if (retryOrder && !failureQueued) {
          try {
            await enqueueFailedPrint({ id: `${retryOrder.id}:${Date.now()}`, order: retryOrder, printer: retryPrinter, storeName: retryStoreName, reason: message });
            failureQueued = true;
          } catch (queueError) {
            console.error("OrangePOS could not persist the automatic delivery print retry", queueError);
          }
        }
        try {
          if (!await native.markDeliverySnapshotPrintFailed(captured.id)) {
            console.warn(`OrangePOS could not mark automatic delivery print ${captured.id} as failed`);
          }
        } catch (stateError) {
          console.error("OrangePOS could not persist automatic delivery print failure state", stateError);
        }
        notify(`外送新單自動列印失敗，已記錄補印狀態${failureQueued ? "並加入待補印佇列" : ""}：${message}`);
      } else if (automatic) {
        notify(`外送新單已送至印表機通道，但後續狀態同步失敗：${message}`);
      }
      throw error;
    }
  }
  if (taskData?.action === ACTION_TEST_DELIVERY) {
    const config = await native.getEngineerConfig();
    const printer: PrinterSettings = {
      ...DEFAULT_PRINTER,
      ...(config.printer || {}),
      labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(config.printer?.labelPrinter || {}) },
    };
    const outputPrinter = deliveryOutputSettings(printer, config.deliveryPrinter, config.invoicePrinter);
    try { await native.previewDeliveryTestAlert(); } catch (error) { console.warn("Delivery test voice alert was unavailable; continuing to print.", error); }
    const id = `delivery-test-${Date.now()}`;
    const items = Array.from({ length: 8 }, (_, index) => ({
      id: `${id}-item-${index + 1}`,
      itemId: `test-item-${index + 1}`,
      name: `外送測試商品 ${index + 1}`,
      quantity: 1,
      unitPrice: 100,
      printLabel: true,
    }));
    const testOrder: RemoteOrder = {
      id, phone: "", pickupTime: "", status: "preparing", total: 800, items,
      createdAt: Date.now(), source: "uber", sourceLabel: "外送測試單", serviceMode: "delivery", platformOrderId: "TEST-001",
    };
    const results = await printConfiguredOrder(testOrder, outputPrinter, config.storeName || "橘點門市", 1);
    const failed = results.allResults.find((result) => !result.success);
    if (failed) {
      const message = failed.error || "測試單印表機傳輸失敗。";
      notify(`測試列印失敗：${message}`);
      throw new Error(message);
    }
    const cached = await native.recordPrintedTestOrder(testOrder);
    if (!cached) {
      notify("測試單已送出列印，但補印快取寫入失敗。請查看設定後重試。");
      throw new Error("測試單快取寫入失敗。");
    }
    await cacheOrderHistory(await native.getOrders(), {
      ...testOrder,
      isTestOrder: true,
      reprintFlag: true,
      printSubmitted: true,
    });
    notify("測試單 TEST-001 收據與標籤已送出列印。請確認實際出紙。");
    console.info("OrangePOS delivery test data submitted and cached for reprint; no sales or invoice was written.");
    return;
  }
  const snapshot = await native.claimLatestPrintedDeliverySnapshot();
  if (!snapshot) {
    notify("沒有可補印的歷史外送訂單。");
    console.warn("OrangePOS background reprint: no eligible printed delivery snapshot");
    return;
  }
  const claimId = snapshot.reprintClaimId || "";
  try {
    const isTestOrder = Boolean(snapshot.isTestOrder && snapshot.platformOrderId === "TEST-001");
    if (!snapshot.items?.length || !snapshot.printSubmitted || (snapshot.platformOrderId?.toUpperCase().startsWith("TEST") && !isTestOrder)) {
      throw new Error("找不到符合補印條件的已送印外送快照。");
    }
    const config = await native.getEngineerConfig();
    const printer: PrinterSettings = {
      ...DEFAULT_PRINTER,
      ...(config.printer || {}),
      labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(config.printer?.labelPrinter || {}) },
    };
    const outputPrinter = deliveryOutputSettings(printer, config.deliveryPrinter, config.invoicePrinter);
    const order: RemoteOrder = {
      id: snapshot.orderId,
      phone: "",
      pickupTime: "",
      status: "preparing",
      total: snapshot.total,
      items: snapshot.items,
      createdAt: snapshot.capturedAt,
      source: snapshot.platform,
      sourceLabel: "補印最後一單",
      serviceMode: "delivery",
      platformOrderId: snapshot.platformOrderId,
      cutleryRequired: snapshot.cutleryRequired === true,
      note: snapshot.note || "",
      reprintFlag: true,
      historicalReprint: true,
      totalEstimated: snapshot.totalEstimated === true,
      amountAvailable: snapshot.amountAvailable === true,
    };
    const results = await printConfiguredOrder(order, outputPrinter, config.storeName || "橘點門市", Math.max(1, outputPrinter.copies));
    const failed = results.allResults.find((result) => !result.success);
    if (failed) {
      const message = failed.error || "印表機傳輸失敗。";
      await enqueueFailedPrint({ id: `${order.id}:${Date.now()}`, order, printer: outputPrinter, storeName: config.storeName || "橘點門市", reason: message });
      throw new Error(message);
    }
    notify("最後一筆歷史外送訂單已送出補印。請確認實際出紙。");
    console.info(`OrangePOS background reprint submitted for ${snapshot.orderId}; no sales or invoice mutation.`);
  } catch (error) {
    console.error("OrangePOS background reprint failed", error);
    notify(`補印失敗：${error instanceof Error ? error.message : String(error)}`);
    throw error;
  } finally {
    if (claimId) await native.releaseLatestPrintedDeliverySnapshotClaim(claimId);
  }
}
