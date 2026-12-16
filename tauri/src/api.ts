import { invoke } from "@tauri-apps/api/core";
import type {
  AppInfo,
  CaptureHandleInfo,
  CapturedFrame,
  BplusModules,
  BrandInfo,
  DetectedDevice,
  DeviceDownloadResult,
  DigiFirmwarePackage,
  FlashOutcome,
  LabelTemplate,
  ImportReport,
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
  saveSnapshot: (deviceId: number, reason: string, plus: PluItem[]) =>
    call<number>("save_snapshot", { deviceId, reason, plus }),
  snapshotItems: (id: number) => call<PluItem[]>("snapshot_items", { id }),
  restoreSnapshot: (id: number) => call<number>("restore_snapshot", { id }),

  exportPlusCsv: () => call<string>("export_plus_csv"),
  importPlusCsv: (text: string) => call<ImportReport>("import_plus_csv", { text }),
  saveExportFile: (fileName: string, content: string) =>
    call<string>("save_export_file", { fileName, content }),

  // ---- 固件刷写 ----
  mettlerUdpProbe: (ip: string, port: number) => call<string>("mettler_udp_probe", { ip, port }),
  flashMettlerUdp: (ip: string, port: number, filePath: string) =>
    call<FlashOutcome>("flash_mettler_udp", { ip, port, filePath }),
  flashMettlerArts: (ip: string, port: number, filePath: string, verifyVersion: boolean) =>
    call<FlashOutcome>("flash_mettler_arts", { ip, port, filePath, verifyVersion }),
  mettlerArtsModules: (ip: string, port: number) =>
    call<BplusModules>("mettler_arts_modules", { ip, port }),
  digiFirmwareGroups: (root: string) => call<string[]>("digi_firmware_groups", { root }),
  digiFirmwarePackages: (root: string) =>
    call<DigiFirmwarePackage[]>("digi_firmware_packages", { root }),
  digiFirmwarePackage: (path: string) => call<DigiFirmwarePackage>("digi_firmware_package", { path }),
  digiFirmwareProbe: (ip: string, model: string) =>
    call<string>("digi_firmware_probe", { ip, model }),
  flashDigi: (
    ip: string,
    model: string,
    pkg: DigiFirmwarePackage,
    skipBoot: boolean,
    allowHey: boolean,
  ) =>
    call<FlashOutcome>("flash_digi", {
      ip,
      model,
      package: pkg,
      skipBoot,
      allowHey,
    }),

  // ---- 自动识别 / 网段扫描 ----
  detectDevice: (ip: string) => call<DetectedDevice | null>("detect_device", { ip }),
  scanNetwork: (prefix: string, start: number, end: number) =>
    call<DetectedDevice[]>("scan_network", { prefix, start, end }),

  // ---- 抓包调试 ----
  captureStartUdp: (port: number) => call<CaptureHandleInfo>("capture_start_udp", { port }),
  captureStartRelay: (localPort: number, targetIp: string, targetPort: number) =>
    call<CaptureHandleInfo>("capture_start_relay", { localPort, targetIp, targetPort }),
  captureStop: (id: number) => call<boolean>("capture_stop", { id }),
  captureActive: () => call<CaptureHandleInfo[]>("capture_active"),
  captureFrames: (sinceId: number) => call<CapturedFrame[]>("capture_frames", { sinceId }),
  captureClear: () => call<void>("capture_clear"),

  // ---- 标签模板 ----
  listLabelTemplates: () => call<LabelTemplate[]>("list_label_templates"),
  saveLabelTemplate: (template: LabelTemplate) => call<number>("save_label_template", { template }),
  deleteLabelTemplate: (id: number) => call<void>("delete_label_template", { id }),
};
