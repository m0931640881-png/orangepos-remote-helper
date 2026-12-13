import { useState, useSyncExternalStore } from "react";
import { Stack } from "expo-router";
import type { ErrorBoundaryProps } from "expo-router";
import { StatusBar } from "expo-status-bar";
import { GestureHandlerRootView } from "react-native-gesture-handler";
import { Pressable, Text, View } from "react-native";
import "react-native-reanimated";

type GlobalErrorHandler = (error: unknown, isFatal?: boolean) => void;
type GlobalErrorUtils = {
  setGlobalHandler?: (handler: GlobalErrorHandler) => void;
  getGlobalHandler?: () => GlobalErrorHandler | undefined;
};
type RuntimeError = { message: string; isFatal: boolean };

const subscribers = new Set<() => void>();
let runtimeError: RuntimeError | null = null;

function getRuntimeError() {
  return runtimeError;
}

function subscribeToRuntimeError(subscriber: () => void) {
  subscribers.add(subscriber);
  return () => { subscribers.delete(subscriber); };
}

function publishRuntimeError(error: RuntimeError | null) {
  runtimeError = error;
  subscribers.forEach((subscriber) => subscriber());
}

function describeError(error: unknown) {
  if (error instanceof Error) return `${error.name}: ${error.message}${error.stack ? `\n\n${error.stack}` : ""}`;
  return String(error);
}

// Install before the Router tree mounts so uncaught JS exceptions can be shown in-app.
const globalObject = globalThis as typeof globalThis & {
  ErrorUtils?: GlobalErrorUtils;
  __orangeposGlobalErrorHandlerInstalled?: boolean;
};
const errorUtils = globalObject.ErrorUtils;
if (!globalObject.__orangeposGlobalErrorHandlerInstalled && errorUtils?.setGlobalHandler) {
  const previousHandler = errorUtils.getGlobalHandler?.();
  errorUtils.setGlobalHandler((error, isFatal = false) => {
    publishRuntimeError({ message: describeError(error), isFatal });
    // Keep the standard development redbox; in Release prefer the visible recovery screen.
    if (__DEV__) previousHandler?.(error, isFatal);
  });
  globalObject.__orangeposGlobalErrorHandlerInstalled = true;
}

function StartupErrorScreen({ message, onRetry }: { message: string; onRetry: () => void }) {
  return (
    <View style={{ flex: 1, backgroundColor: "#F5F6F4", justifyContent: "center", padding: 24 }}>
      <Text style={{ color: "#17211D", fontSize: 22, fontWeight: "800", marginBottom: 12 }}>畫面啟動失敗</Text>
      <Text selectable style={{ color: "#39463F", fontSize: 14, lineHeight: 21 }}>{message.slice(0, 3000)}</Text>
      <Pressable onPress={onRetry} style={{ marginTop: 22, backgroundColor: "#EF6A3C", borderRadius: 12, padding: 14, alignItems: "center" }}>
        <Text style={{ color: "white", fontWeight: "800" }}>重試</Text>
      </Pressable>
    </View>
  );
}

export default function RootLayout() {
  const error = useSyncExternalStore(subscribeToRuntimeError, getRuntimeError, getRuntimeError);
  const [mountKey, setMountKey] = useState(0);
  const retry = () => {
    publishRuntimeError(null);
    setMountKey((key) => key + 1);
  };

  return (
    <GestureHandlerRootView style={{ flex: 1, backgroundColor: "#F5F6F4" }}>
      <StatusBar style="dark" />
      {error ? (
        <StartupErrorScreen message={`${error.isFatal ? "未捕捉的致命 JavaScript 錯誤" : "未捕捉的 JavaScript 錯誤"}\n\n${error.message}`} onRetry={retry} />
      ) : (
        <Stack key={mountKey} screenOptions={{ headerShown: false }}>
          <Stack.Screen name="(tabs)" />
        </Stack>
      )}
    </GestureHandlerRootView>
  );
}

export function ErrorBoundary({ error, retry }: ErrorBoundaryProps) {
  return <StartupErrorScreen message={describeError(error)} onRetry={() => void retry()} />;
}
