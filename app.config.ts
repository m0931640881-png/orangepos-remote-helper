import type { ExpoConfig } from "expo/config";

const releaseVersionCode = Number(process.env.ORANGEPOS_ANDROID_VERSION_CODE);
const androidVersionCode = Number.isSafeInteger(releaseVersionCode) && releaseVersionCode > 29 ? releaseVersionCode : 1120;

const config: ExpoConfig = {
  name: "橘點遠端接單助手",
  slug: "orangepos",
  version: "8.9.22",
  scheme: "orangepos",
  orientation: "portrait",
  android: {
    package: "com.orangepos.remotehelper",
    versionCode: androidVersionCode,
    blockedPermissions: ["android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE"],
    permissions: [
      "INTERNET",
      "POST_NOTIFICATIONS",
      "RECEIVE_BOOT_COMPLETED",
      "FOREGROUND_SERVICE",
      "FOREGROUND_SERVICE_SPECIAL_USE",
      "WAKE_LOCK",
    ],
    adaptiveIcon: {
      backgroundColor: "#FFF4EE",
      foregroundImage: "./assets/images/android-icon-foreground.png",
      monochromeImage: "./assets/images/android-icon-monochrome.png",
    },
  },
  ios: { supportsTablet: false, bundleIdentifier: "com.orangepos.remotehelper" },
  web: { bundler: "metro", output: "static", favicon: "./assets/images/favicon.png" },
  plugins: [
    "expo-router",
    "expo-status-bar",
    "expo-sharing",
    ["expo-camera", {
      cameraPermission: "橘點遠端接單助手需要使用相機掃描手機載具條碼。",
      recordAudioAndroid: false,
      barcodeScannerEnabled: true,
    }],
    ["expo-build-properties", {
      android: {
        minSdkVersion: 30,
        buildArchs: ["arm64-v8a"],
        enableMinifyInReleaseBuilds: false,
        enableShrinkResourcesInReleaseBuilds: false,
        extraProguardRules: [
          "-keep class com.facebook.react.bridge.** { *; }",
          "-keep class com.facebook.react.turbomodule.** { *; }",
          "-keep class expo.modules.** { *; }",
          "-keep class com.orangepos.nativehelper.** { *; }",
          "-keep class com.orangepos.printer.** { *; }",
          "-keep class **.DeliveryOrderAccessibilityService { *; }",
        ].join("\n"),
      },
    }],
    "./plugins/with-orangepos-native",
    "./plugins/withOrangePosPrinter.js",
  ],
  experiments: { typedRoutes: true },
};

export default config;
