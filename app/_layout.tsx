import { Stack } from "expo-router";
import { StatusBar } from "expo-status-bar";
import { GestureHandlerRootView } from "react-native-gesture-handler";
import "react-native-reanimated";
import { GlobalErrorBoundary, RouterErrorFallback } from "@/lib/GlobalErrorBoundary";
import type { ErrorBoundaryProps } from "expo-router";

// Expo Router route-level fallback; GlobalErrorBoundary also reports runtime,
// unhandled-rejection, and render errors with stacks and a retry action.
export function ErrorBoundary(props: ErrorBoundaryProps) {
  return <RouterErrorFallback {...props} />;
}

export default function RootLayout() {
  return (
    <GlobalErrorBoundary>
      <GestureHandlerRootView style={{ flex: 1, backgroundColor: "#F5F6F4" }}>
        <Stack screenOptions={{ headerShown: false }}>
          <Stack.Screen name="index" options={{ headerShown: false }} />
        </Stack>
        <StatusBar style="dark" />
      </GestureHandlerRootView>
    </GlobalErrorBoundary>
  );
}
