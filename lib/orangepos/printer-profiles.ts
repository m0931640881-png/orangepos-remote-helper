import type { PrinterProfile, PrinterSettings } from "./native";

export function emptyPrinterProfiles(): PrinterProfile[] {
  return [
    { id: "bluetooth", connection: "bluetooth-spp", purpose: "receipt", enabled: false, host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "", paperWidth: 80, autoCut: true, copies: 1, receiptHeader: "", receiptFooter: "謝謝光臨，歡迎再次蒞臨！", categoryIds: [], cutMode: "whole_order", labelWidthMm: 40, labelHeightMm: 30 },
    { id: "network", connection: "network", purpose: "receipt", enabled: false, host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "", paperWidth: 80, autoCut: true, copies: 1, receiptHeader: "", receiptFooter: "謝謝光臨，歡迎再次蒞臨！", categoryIds: [], cutMode: "whole_order", labelWidthMm: 40, labelHeightMm: 30 },
    { id: "usb", connection: "usb", purpose: "receipt", enabled: false, host: "", port: 9100, bluetoothAddress: "", usbDeviceId: "", paperWidth: 80, autoCut: true, copies: 1, receiptHeader: "", receiptFooter: "謝謝光臨，歡迎再次蒞臨！", categoryIds: [], cutMode: "whole_order", labelWidthMm: 40, labelHeightMm: 30 },
  ];
}

export function createPrinterProfile(connection: PrinterProfile["connection"]): PrinterProfile {
  return {
    id: `printer-${connection}-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
    connection,
    purpose: "receipt",
    enabled: false,
    host: "",
    port: 9100,
    bluetoothAddress: "",
    usbDeviceId: "",
    paperWidth: 80,
    autoCut: true,
    copies: 1,
    receiptHeader: "",
    receiptFooter: "謝謝光臨，歡迎再次蒞臨！",
    categoryIds: [],
    cutMode: "whole_order",
    rasterLabel: false,
    labelWidthMm: 40,
    labelHeightMm: 30,
  };
}

export function migratePrinterProfiles(settings: PrinterSettings): PrinterProfile[] {
  const profiles = emptyPrinterProfiles();
  const profileId = (connection: PrinterProfile["connection"]): PrinterProfile["id"] => connection === "network" ? "network" : connection === "usb" ? "usb" : "bluetooth";
  const receiptId = profileId(settings.connection);
  const receipt = profiles.find((profile) => profile.id === receiptId)!;
  const receiptEndpoint = settings.connection === "network" ? settings.host : settings.connection === "usb" ? settings.usbDeviceId : settings.bluetoothAddress;
  Object.assign(receipt, settings, { id: receiptId, purpose: "receipt", enabled: Boolean(settings.printerName || receiptEndpoint) });
  const label = settings.labelPrinter;
  if (label?.enabled) {
    const labelId = profileId(label.connection);
    const target = profiles.find((profile) => profile.id === labelId)!;
    const labelEndpoint = label.connection === "network" ? label.host : label.connection === "usb" ? label.usbDeviceId : label.bluetoothAddress;
    const sameEndpoint = label.connection === settings.connection && labelEndpoint === receiptEndpoint && (label.connection !== "network" || label.port === settings.port);
    if (sameEndpoint && target.enabled) {
      Object.assign(target, { purpose: "both", labelWidthMm: label.widthMm, labelHeightMm: label.heightMm });
    } else if (!target.enabled) {
      Object.assign(target, label, { id: labelId, purpose: "label", enabled: true, labelWidthMm: label.widthMm, labelHeightMm: label.heightMm });
    }
  }
  return profiles;
}
