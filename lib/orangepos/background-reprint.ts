import { ToastAndroid } from "react-native";
import type { DeliveryPrinterSettings, InvoicePrinterSettings, LabelPrinterSettings, PrinterSettings, RemoteOrder } from "./native";
import { OrangePOSNative } from "./native";
import { printConfiguredOrder, printerTarget } from "./printing";
import { printRawBatch } from "./printer";
import { invoicePrintFailure, sendInvoiceProof } from "./invoice-proof";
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

function deliveryOutputSettings(base: PrinterSettings, delivery?: DeliveryPrinterSettings, invoice?: InvoicePrinterSettings, requireDedicated = false): PrinterSettings {
  if (!delivery?.enabled) {
    if (requireDedicated) throw new Error("外送平台實體印表機尚未啟用；為避免外送收據誤送至內部出單機，本次未送印。");
    return base;
  }
  const target = delivery.shareInvoicePrinter ? invoice : delivery;
  if (!target || (delivery.shareInvoicePrinter && !invoice?.enabled)) throw new Error("外送共用電子發票印表機已勾選，但電子發票專用印表機尚未啟用。");
  return { ...base, connection: target.connection, host: target.host, port: target.port, bluetoothAddress: target.bluetoothAddress,
    usbDeviceId: target.usbDeviceId, printerName: target.printerName, paperWidth: "paperWidth" in target ? target.paperWidth : base.paperWidth };
}

const ACTION_TEST_DELIVERY = "com.orangepos.nativehelper.ACTION_TEST_DELIVERY";
const ACTION_PRINT_CAPTURE = "com.orangepos.nativehelper.ACTION_PRINT_CAPTURE";
const ACTION_PRINT_VIRTUAL_TEST = "com.orangepos.nativehelper.ACTION_PRINT_VIRTUAL_TEST";
const ACTION_PRINT_VIRTUAL_FALLBACK = "com.orangepos.nativehelper.ACTION_PRINT_VIRTUAL_FALLBACK";

function notify(message: string) {
  try { ToastAndroid.show(message, ToastAndroid.SHORT); } catch { /* Headless UI feedback is best-effort. */ }
}

export async function runBackgroundReprint(taskData?: { action?: string; orderJson?: string }): Promise<void> {
  const native = OrangePOSNative;
  if (taskData?.action === ACTION_PRINT_VIRTUAL_FALLBACK) {
    let capture: { id?: string; platform?: string; platformOrderId?: string; total?: number; amountAvailable?: boolean; items?: RemoteOrder["items"]; note?: string; rawText?: string; sourceLabel?: string };
    try { capture = JSON.parse(taskData.orderJson || "") as typeof capture; }
    catch { throw new Error("虛擬印表機保底收據資料格式無效。"); }
    const config = await native.getEngineerConfig();
    const printer: PrinterSettings = {
      ...DEFAULT_PRINTER,
      ...(config.printer || {}),
      labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(config.printer?.labelPrinter || {}) },
    };
    const outputPrinter = deliveryOutputSettings(printer, config.deliveryPrinter, config.invoicePrinter);
    const items = capture.items || [];
    const validItems = items.length > 0 && items.every((item) => Boolean(item.name?.trim()) && Number.isInteger(item.quantity) && item.quantity >= 1 && item.quantity <= 99);
    if (validItems) {
      const totalFromItems = items.reduce((sum, item) => sum + (Number(item.unitPrice) || 0) * item.quantity, 0);
      const order: RemoteOrder = {
        id: capture.id || `virtual-print-${Date.now()}`,
        phone: "",
        pickupTime: "",
        status: "preparing",
        total: Number.isFinite(capture.total) ? Math.max(0, capture.total as number) : totalFromItems,
        items,
        createdAt: Date.now(),
        source: capture.platform === "uber" || capture.platform === "foodpanda" ? capture.platform : "virtual-printer",
        sourceLabel: capture.sourceLabel || "虛擬印表機保底總單",
        serviceMode: "delivery",
        platformOrderId: capture.platformOrderId || "未辨識",
        note: capture.note || "",
        amountAvailable: capture.amountAvailable === true,
      };
      const results = await printConfiguredOrder(order, outputPrinter, config.storeName || "橘點門市", Math.max(1, outputPrinter.copies));
      const failed = results.allResults.find((result) => !result.success);
      if (failed) throw new Error(failed.error || "虛擬印表機保底總單／標籤傳輸失敗。");
      notify(`未辨識平台的收據已送出總單${results.labelResults.length ? `及 ${results.labelResults.length} 張 TSPL 標籤` : ""}；未建立營業訂單或發票。`);
      return;
    }
    const text = (capture.rawText || "").replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, " ").trim().slice(0, 24_000);
    if (!text) throw new Error("缺少可列印商品明細與純文字內容；未送出空白列印工作。");
    const payload = `\u001b@\u001ba\u0000${text}\n\n\n\u001d\u0056\u0000`;
    const result = await printRawBatch([{ id: capture.id || `virtual-text-${Date.now()}`, payload, profile: printerTarget(outputPrinter, "receipt", outputPrinter.paperWidth) }]);
    const failed = result.find((item) => !item.success);
    if (failed) throw new Error(failed.error || "虛擬印表機純文字總單傳輸失敗。");
    notify("未辨識平台的收據已以純文字總單送出；未建立營業訂單或發票。");
    return;
  }
  if (taskData?.action === ACTION_PRINT_VIRTUAL_TEST) {
    const config = await native.getEngineerConfig();
    const printer: PrinterSettings = {
      ...DEFAULT_PRINTER,
      ...(config.printer || {}),
      labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(config.printer?.labelPrinter || {}) },
    };
    const outputPrinter = deliveryOutputSettings(printer, config.deliveryPrinter, config.invoicePrinter, true);
    const payload = "\u001b@\u001ba\u0001[連線測試成功]\n橘點外送虛擬印表機已就緒\n\n\n\u001d\u0056\u0000";
    const results = await printRawBatch([{ id: `virtual-printer-test-${Date.now()}`, payload, profile: printerTarget(outputPrinter, "receipt", outputPrinter.paperWidth) }]);
    const failed = results.find((result) => !result.success);
    if (failed) throw new Error(failed.error || "外送平台印表機提示條傳輸失敗。");
    notify("連線測試提示條已送至外送平台印表機通道；請確認實際出紙。未建立訂單、營業額或 TSPL 標籤。");
    return;
  }
  if (taskData?.action === ACTION_PRINT_CAPTURE) {
    let captured: { id?: string; nativePrintPending?: boolean; reprintFlag?: boolean; platform?: string; platformOrderId?: string; captureFingerprint?: string; autoCaptureEligible?: boolean; customerName?: string; cutleryRequired?: boolean; historicalReprint?: boolean; total?: number; totalEstimated?: boolean; amountAvailable?: boolean; capturedText?: string; rawAccessibilityNodes?: RemoteOrder["rawAccessibilityNodes"]; items?: RemoteOrder["items"]; note?: string };
    try { captured = JSON.parse(taskData.orderJson || "") as typeof captured; }
    catch { throw new Error("目前畫面訂單資料格式無效。"); }
    const platform = captured.platform;
    const automatic = captured.nativePrintPending === true && Boolean(captured.id) && captured.reprintFlag !== true;
    let automaticPrintSubmitted = false;
    try {
      const items = captured.items || [];
      const total = Number(captured.total);
      const fingerprintFallback = /^[a-f0-9]{64}$/i.test(captured.captureFingerprint || "");
      if (!(platform === "uber" || platform === "foodpanda") || (!captured.platformOrderId && !fingerprintFallback) || items.length === 0 || !Number.isFinite(total) || total < 0) {
        throw new Error("目前外送訂單資料不完整，未送出列印。");
      }
      if (automatic && (captured.autoCaptureEligible !== true ||
        items.some((item) => !item.name?.trim() || !Number.isInteger(item.quantity) || item.quantity < 1))) {
        throw new Error("外送單缺少可用商品名稱或數量；保留本機記錄但不自動列印。");
      }
      const config = await native.getEngineerConfig();
      const printer: PrinterSettings = {
        ...DEFAULT_PRINTER,
        ...(config.printer || {}),
        labelPrinter: { ...DEFAULT_LABEL_PRINTER, ...(config.printer?.labelPrinter || {}) },
      };
      const outputPrinter = deliveryOutputSettings(printer, config.deliveryPrinter, config.invoicePrinter, automatic);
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
        customerName: captured.customerName || "",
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
      const results = await printConfiguredOrder(order, outputPrinter, config.storeName || "橘點門市", Math.max(1, outputPrinter.copies));
      const failed = results.allResults.find((result) => !result.success);
      if (failed) {
        const message = failed.error || "目前外送訂單列印傳輸失敗。";
        // A raw-printer failure can occur after a partial write; do not blindly re-send a whole receipt/label batch.
        if (!automatic) {
          await enqueueFailedPrint({ id: `${order.id}:${Date.now()}`, order, printer: outputPrinter, storeName: config.storeName || "橘點門市", reason: message });
        }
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
        if (config.invoiceAutoIssue === true && config.invoiceModuleEnabled !== false && order.amountAvailable !== true) {
          notify("外送收據與標籤已送出；因沒有解析到實付總計，未自動開立電子發票。");
        } else if (config.invoiceAutoIssue === true && config.invoiceModuleEnabled !== false && total <= 0) {
          notify("外送收據與標籤已送出；金額為零，未自動開立電子發票。");
        } else if (config.invoiceAutoIssue === true && config.invoiceModuleEnabled !== false) {
          try {
            const invoiced = await native.issueDeliveryInvoice(order.id);
            if (invoiced?.invoiceStatus === "issued" && invoiced.invoicePrintStatus === "pending") {
              const invoicePrinter = { enabled: false, connection: "network" as const, host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "", paperWidth: 80 as const,
                ...(config.invoicePrinter || {}) };
              if (!invoicePrinter.enabled) throw new Error("電子發票專用印表機尚未啟用，未送證明聯列印。");
              if (await native.claimInvoiceProofPrint(order.id)) {
                let proofStatus: "submitted" | "failed" = "failed";
                let proofError = "";
                try {
                  const proofResults = await sendInvoiceProof(invoiced, invoicePrinter);
                  proofError = invoicePrintFailure(proofResults) || "";
                  if (!proofError) proofStatus = "submitted";
                } catch (error) { proofError = error instanceof Error ? error.message : String(error); }
                if (!await native.markInvoicePrintResult(order.id, proofStatus, proofError)) {
                  throw new Error(`${proofError ? `${proofError}；` : ""}發票送印結果未能持久保存，請先核對專用印表機紙張。`);
                }
                if (proofStatus !== "submitted") notify(`發票已由服務商開立，但專用印表機送印失敗/結果不明，請先核對紙張後再手動處理：${proofError}`);
              }
            } else if (invoiced?.invoiceStatus && invoiced.invoiceStatus !== "issued") {
              notify(`外送收據與標籤已送出；電子發票未開立：${invoiced.invoiceError || invoiced.invoiceStatus}`);
            }
          } catch (error) {
            notify(`外送收據與標籤已送出；電子發票流程未完成：${error instanceof Error ? error.message : String(error)}`);
          }
        }
        notify("外送新單收據與 TSPL 標籤已送至各設定印表機通道；請核對實際出紙。電子發票依自動開票設定另行處理。");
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
        try {
          if (!await native.markDeliverySnapshotPrintFailed(captured.id)) {
            console.warn(`OrangePOS could not mark automatic delivery print ${captured.id} as failed`);
          }
        } catch (stateError) {
          console.error("OrangePOS could not persist automatic delivery print failure state", stateError);
        }
        notify(`外送新單自動列印失敗或結果不明，已持久記錄；請先核對實際出紙後再人工補印：${message}`);
      } else if (automatic) {
        notify(`外送新單已送至印表機通道，但後續狀態同步失敗：${message}`);
      }
      throw error;
    } finally {
      if (automatic && captured?.id) await native.completeDeliveryCaptureDispatch(captured.id).catch(() => false);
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
