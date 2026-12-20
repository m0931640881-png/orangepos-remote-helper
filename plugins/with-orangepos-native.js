const { createRunOncePlugin, withAndroidManifest, withGradleProperties } = require('@expo/config-plugins');

const PLUGIN_NAME = 'with-orangepos-native';
const PERMISSIONS = [
  'android.permission.INTERNET',
  'android.permission.ACCESS_NETWORK_STATE',
  'android.permission.ACCESS_WIFI_STATE',
  'android.permission.FOREGROUND_SERVICE',
  'android.permission.FOREGROUND_SERVICE_SPECIAL_USE',
  'android.permission.RECEIVE_BOOT_COMPLETED',
  'android.permission.POST_NOTIFICATIONS',
  'android.permission.WAKE_LOCK',
];

function withOrangePOSNative(config) {
  config = withAndroidManifest(config, (mod) => {
    const manifest = mod.modResults.manifest;
    manifest['uses-permission'] = manifest['uses-permission'] || [];
    manifest['uses-permission'] = manifest['uses-permission'].filter((item) => item.$?.['android:name'] !== 'android.permission.SYSTEM_ALERT_WINDOW');
    const existing = new Set((manifest['uses-permission'] || []).map((item) => item.$?.['android:name']));
    for (const permission of PERMISSIONS) {
      if (!existing.has(permission)) manifest['uses-permission'].push({ $: { 'android:name': permission } });
    }
    const application = manifest.application?.[0];
    if (application) {
      application.$['android:usesCleartextTraffic'] = 'true';
    }
    return mod;
  });
  config = withGradleProperties(config, (mod) => {
    const property = mod.modResults.find((item) => item.type === 'property' && item.key === 'expo.useLegacyPackaging');
    if (property) property.value = 'true';
    else mod.modResults.push({ type: 'property', key: 'expo.useLegacyPackaging', value: 'true' });
    const doNotStrip = mod.modResults.find((item) => item.type === 'property' && item.key === 'android.packagingOptions.doNotStrip');
    if (doNotStrip) doNotStrip.value = '**/libcloudflared.so';
    else mod.modResults.push({ type: 'property', key: 'android.packagingOptions.doNotStrip', value: '**/libcloudflared.so' });
    return mod;
  });
  return config;
}

module.exports = createRunOncePlugin(withOrangePOSNative, PLUGIN_NAME, '1.0.1');
