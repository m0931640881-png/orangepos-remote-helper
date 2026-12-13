import { Stack } from "expo-router";
import type { ErrorBoundaryProps } from "expo-router";
import { StatusBar } from "expo-status-bar";
import { GestureHandlerRootView } from "react-native-gesture-handler";
import { Pressable, Text, View } from "react-native";
import "react-native-reanimated";

export default function RootLayout() {
  return (
    <GestureHandlerRootView style={{ flex: 1, backgroundColor: "#F5F6F4" }}>
      <Stack screenOptions={{ headerShown: false }}>
        <Stack.Screen name="(tabs)" />
      </Stack>
      <StatusBar style="dark" />
    </GestureHandlerRootView>
  );
}

export function ErrorBoundary({ error, retry }: ErrorBoundaryProps) {
  return (
    <View style={{ flex: 1, backgroundColor: "#F5F6F4", justifyContent: "center", padding: 24 }}>
      <Text style={{ color: "#17211D", fontSize: 22, fontWeight: "800", marginBottom: 12 }}>畫面啟動失敗</Text>
      <Text selectable style={{ color: "#39463F", fontSize: 14, lineHeight: 21 }}>{String(error?.message || error).slice(0, 1200)}</Text>
      <Pressable onPress={() => void retry()} style={{ marginTop: 22, backgroundColor: "#EF6A3C", borderRadius: 12, padding: 14, alignItems: "center" }}>
        <Text style={{ color: "white", fontWeight: "800" }}>重新載入畫面</Text>
      </Pressable>
    </View>
  );
}
