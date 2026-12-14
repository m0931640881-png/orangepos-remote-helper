const { withAndroidManifest } = require('@expo/config-plugins');

module.exports = function withOrangePosPrinter(config) {
  return withAndroidManifest(config, (mod) => {
    const manifest = mod.modResults.manifest;
    const permissions = manifest['uses-permission'] ?? (manifest['uses-permission'] = []);
    const addPermission = (name, maxSdkVersion) => {
      if (permissions.some((item) => item.$['android:name'] === name)) return;
      const item = { $: { 'android:name': name } };
      if (maxSdkVersion) item.$['android:maxSdkVersion'] = String(maxSdkVersion);
      permissions.push(item);
    };
    addPermission('android.permission.INTERNET');
    addPermission('android.permission.ACCESS_NETWORK_STATE');
    addPermission('android.permission.MODIFY_AUDIO_SETTINGS');
    addPermission('android.permission.BLUETOOTH', 30);
    addPermission('android.permission.BLUETOOTH_ADMIN', 30);
    addPermission('android.permission.BLUETOOTH_CONNECT');
    addPermission('android.permission.BLUETOOTH_SCAN');
    addPermission('android.permission.ACCESS_FINE_LOCATION', 30);
    const features = manifest['uses-feature'] ?? (manifest['uses-feature'] = []);
    if (!features.some((item) => item.$['android:name'] === 'android.hardware.usb.host')) {
      features.push({ $: { 'android:name': 'android.hardware.usb.host', 'android:required': 'false' } });
    }
    return mod;
  });
};
