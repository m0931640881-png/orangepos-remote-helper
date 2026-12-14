import { Component, Fragment, createContext, useContext, type ErrorInfo, type ReactNode } from "react";
import type { ErrorBoundaryProps } from "expo-router";
import { Pressable, ScrollView, StyleSheet, Text, View } from "react-native";

const RuntimeErrorContext = createContext<(error: unknown) => void>(() => {});

export function useReportRuntimeError() {
  return useContext(RuntimeErrorContext);
}

function normalizeError(value: unknown): Error {
  if (value instanceof Error) return value;
  try {
    return new Error(typeof value === "string" ? value : JSON.stringify(value));
  } catch {
    return new Error(String(value));
  }
}

export function ErrorFallback({
  error,
  stack,
  onRetry,
}: {
  error: Error;
  stack?: string;
  onRetry?: () => void;
}) {
  return (
    <View style={styles.page}>
      <Text style={styles.heading}>應用程式發生錯誤</Text>
      <Text style={styles.label}>Error Message</Text>
      <Text selectable style={styles.message}>{error.message || String(error)}</Text>
      <Text style={styles.label}>Stack</Text>
      <ScrollView style={styles.stackBox} contentContainerStyle={styles.stackContent}>
        <Text selectable style={styles.stack}>{stack || error.stack || "（沒有 Stack 資訊）"}</Text>
      </ScrollView>
      {onRetry ? (
        <Pressable accessibilityRole="button" onPress={onRetry} style={styles.retryButton}>
          <Text style={styles.retryText}>重新載入畫面</Text>
        </Pressable>
      ) : null}
    </View>
  );
}

type BoundaryState = { error: Error | null; stack: string; resetKey: number };
type GlobalHandler = (error: unknown, isFatal?: boolean) => void;

export class GlobalErrorBoundary extends Component<{ children: ReactNode }, BoundaryState> {
  state: BoundaryState = { error: null, stack: "", resetKey: 0 };
  private runtime: any;
  private errorUtils: any;
  private previousGlobalHandler?: GlobalHandler;

  static getDerivedStateFromError(error: Error): BoundaryState {
    return { error, stack: error.stack || "", resetKey: 0 };
  }

  componentDidMount() {
    this.runtime = globalThis as any;
    this.errorUtils = this.runtime.ErrorUtils;
    if (typeof this.errorUtils?.setGlobalHandler === "function") {
      this.previousGlobalHandler = this.errorUtils.getGlobalHandler?.();
      this.errorUtils.setGlobalHandler((error: unknown, isFatal?: boolean) => {
        this.reportError(error);
        // Keep the app alive long enough to render the in-app diagnostic for fatal JS errors.
        if (!isFatal) this.previousGlobalHandler?.(error, isFatal);
      });
    }
    this.runtime.addEventListener?.("unhandledrejection", this.onUnhandledRejection);
  }

  componentWillUnmount() {
    if (this.previousGlobalHandler && typeof this.errorUtils?.setGlobalHandler === "function") {
      this.errorUtils.setGlobalHandler(this.previousGlobalHandler);
    }
    this.runtime?.removeEventListener?.("unhandledrejection", this.onUnhandledRejection);
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("OrangePOS global render error", error, info.componentStack);
    this.setState({
      error,
      stack: [error.stack, info.componentStack].filter(Boolean).join("\n\n"),
    });
  }

  private reportError = (value: unknown) => {
    const error = normalizeError(value);
    this.setState({ error, stack: error.stack || String(value) });
  };

  private onUnhandledRejection = (event: any) => {
    this.reportError(event?.reason ?? event);
    event?.preventDefault?.();
  };

  private retry = () => {
    this.setState((previous) => ({ error: null, stack: "", resetKey: previous.resetKey + 1 }));
  };

  render() {
    return (
      <RuntimeErrorContext.Provider value={this.reportError}>
        {this.state.error ? (
          <ErrorFallback error={this.state.error} stack={this.state.stack} onRetry={this.retry} />
        ) : (
          <Fragment key={this.state.resetKey}>{this.props.children}</Fragment>
        )}
      </RuntimeErrorContext.Provider>
    );
  }
}

export function RouterErrorFallback({ error, retry }: ErrorBoundaryProps) {
  return <ErrorFallback error={error} onRetry={() => { void retry(); }} />;
}

const styles = StyleSheet.create({
  page: { flex: 1, backgroundColor: "#FFF4F4", paddingHorizontal: 22, paddingTop: 38, paddingBottom: 22 },
  heading: { color: "#B42318", fontSize: 24, fontWeight: "800", marginBottom: 4 },
  label: { color: "#B42318", fontSize: 15, fontWeight: "800", marginTop: 15, marginBottom: 6 },
  message: { color: "#B42318", backgroundColor: "#FFE5E5", borderRadius: 10, padding: 12, fontSize: 15, lineHeight: 22 },
  stackBox: { flexGrow: 0, maxHeight: 360, backgroundColor: "#FFF0F0", borderRadius: 10 },
  stackContent: { padding: 12 },
  stack: { color: "#9F1D17", fontSize: 12, lineHeight: 18 },
  retryButton: { minHeight: 48, marginTop: 18, borderRadius: 12, backgroundColor: "#B42318", alignItems: "center", justifyContent: "center" },
  retryText: { color: "white", fontWeight: "800", fontSize: 15 },
});
