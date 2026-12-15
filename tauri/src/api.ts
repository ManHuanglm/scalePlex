import { invoke } from "@tauri-apps/api/core";
import type {
  AppInfo,
  BrandInfo,
  DeviceDownloadResult,
  LogEntry,
  PluItem,
  ScaleDevice,
  ScaleStatus,
  SnapshotMeta,
  TradeRecord,
  UploadResult,
} from "./types";

/** Tauri 窗口里才有的 invoke；纯浏览器打开时给出明确提示。 */
function call<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  if (!("__TAURI_INTERNALS__" in window) && !("__TAURI__" in window)) {
    return Promise.reject(
      new Error("请在 Tauri 应用窗口中运行（npm run tauri dev），不能直接在浏览器里打开"),
    );
  }
  return invoke<T>(cmd, args);
}

export const api = {
  appInfo: () => call<AppInfo>("app_info"),
  supportedBrands: () => call<BrandInfo[]>("supported_brands"),

  listDevices: () => call<ScaleDevice[]>("list_devices"),
  saveDevice: (device: ScaleDevice) => call<ScaleDevice>("save_device", { device }),
  deleteDevice: (id: number) => call<void>("delete_device", { id }),
  checkDevice: (id: number) => call<ScaleStatus>("check_device", { id }),

  listPlus: () => call<PluItem[]>("list_plus"),
  savePlu: (plu: PluItem) => call<number>("save_plu", { plu }),
  deletePlu: (pluNo: number) => call<void>("delete_plu", { pluNo }),

  downloadPlus: (deviceIds: number[], pluNos?: number[]) =>
    call<DeviceDownloadResult[]>("download_plus", {
      deviceIds,
      pluNos: pluNos && pluNos.length ? pluNos : null,
    }),
  uploadPlu: (deviceId: number) => call<UploadResult>("upload_plu", { deviceId }),
  syncTime: (deviceId: number) => call<void>("sync_time", { deviceId }),
  readTrades: (deviceId: number) => call<TradeRecord[]>("read_trades", { deviceId }),
  listTrades: (deviceId: number | null, limit = 500) =>
    call<TradeRecord[]>("list_trades", { deviceId, limit }),

  listLogs: (limit = 200) => call<LogEntry[]>("list_logs", { limit }),
  listSnapshots: (deviceId: number | null) => call<SnapshotMeta[]>("list_snapshots", { deviceId }),
};
