declare module "qrcode/lib/core/qrcode" {
  export type QrOptions = {
    version?: number;
    errorCorrectionLevel?: "L" | "M" | "Q" | "H";
  };
  export type QrMatrix = {
    size: number;
    get(row: number, column: number): number;
  };
  export function create(value: string, options?: QrOptions): { modules: QrMatrix };
}
