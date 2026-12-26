const nativeModule = globalThis.expo?.modules?.OrangePOSNative;

function callNative(name, ...args) {
  const fn = nativeModule?.[name];
  if (typeof fn !== "function") {
    return Promise.reject(new Error(`OrangePOSNative.${name} is unavailable. Build the Android app with the local module enabled.`));
  }
  try {
    return Promise.resolve(fn(...args));
  } catch (error) {
    return Promise.reject(error);
  }
}

export const startServer = () => callNative("startServer");
export const stopServer = () => callNative("stopServer");
export const getPendingOrders = () => callNative("getPendingOrders");
export const getOrderHistory = () => callNative("getOrderHistory");
export const importDeliveryOrder = (rawJson) => callNative("importDeliveryOrder", rawJson);
export const acceptOrder = (id) => callNative("acceptOrder", id);
export const rejectOrder = (id, blockPhone = false) => callNative("rejectOrder", id, blockPhone);
export const setOrderStatus = (id, status) => callNative("setOrderStatus", id, status);
export const pickSharedFolder = () => callNative("pickSharedFolder");
export const testSharedFolder = () => callNative("testSharedFolder");
export const syncSharedFolderMenu = () => callNative("syncSharedFolderMenu");
export const saveEngineerConfig = (config) => callNative("saveEngineerConfig", config);
export const getEngineerConfig = () => callNative("getEngineerConfig");
export const getServerStatus = () => callNative("getServerStatus");
export const openBatteryOptimizationSettings = () => callNative("openBatteryOptimizationSettings");
