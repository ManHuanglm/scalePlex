// 与 Rust serde(camelCase) 对齐的前端类型

export type ScaleBrand =
  | "digi"
  | "dahua"
  | "yousheng"
  | "hihong"
  | "mettler_toledo"
  | "cas"
  | "rongta"
  | "dingtop"
  | "bailunsi"
  | "ishida"
  | "bizerba"
  | "generic";

export type CommType = "tcp" | "udp" | "serial";

export interface ScaleDevice {
  id: number;
  name: string;
  brand: ScaleBrand;
  model: string;
  commType: CommType;
  ip: string;
  port: number;
  serialPort: string;
  baud: number;
  dataBits: number;
  parity: number;
  stopBits: number;
  connectTimeout: number;
  readTimeout: number;
  retries: number;
  groupId: number;
  enabled: boolean;
  note: string;
}

export interface PluTextLine {
  font_no?: number;
  text?: string;
}

export interface PluItem {
  id?: number;
  pluNo: number;
  name?: string;
  nameEn?: string;
  weightFlag?: number;
  unit?: number;
  mainGroup?: number;
  unitPrice?: number;
  memberPrice?: number;
  specialPrice?: number;
  cost?: number;
  tare?: number;
  qty?: number;
  barcodeType?: number;
  barcodeFormat?: number;
  flagData?: string;
  barRightDataType?: number;
  eanCode?: string;
  multiBarcode?: string;
  usedByDate?: number;
  shelfLifeUnit?: number;
  sellByDate?: number;
  packedDate?: number;
  allowMarkdown?: boolean;
  allowDiscount?: boolean;
  tarePriceFlag?: boolean;
  extraTextNo?: number;
  packedDatePrintFlag?: boolean;
  packedDateUnit?: number;
  printPackedDate?: boolean;
  shelfLifePrintFlag?: boolean;
  printShelfLifeDate?: boolean;
  label1Format?: number;
  label2Format?: number;
  placeNo?: number;
  taxRateNo?: number;
  commodityLines?: PluTextLine[];
  ingredientLines?: PluTextLine[];
  specialMsgLines?: PluTextLine[];
  labelTemplateId?: number | null;
  hotKey?: number;
  enabled?: boolean;
  updatedAt?: number;
}

export interface TradeRecord {
  id: number;
  deviceId: number;
  recordNo: number;
  ts: string | null;
  pluNo: number;
  pluName: string;
  weight: number;
  unitPrice: number;
  amount: number;
  operator: string;
}

export interface BatchError {
  deviceId: number;
  pluNo: number | null;
  message: string;
}

export interface BatchResult {
  total: number;
  success: number;
  failed: number;
  errors: BatchError[];
}

export interface DeviceDownloadResult {
  deviceId: number;
  deviceName: string;
  result: BatchResult;
  clock: string;
  error?: string;
}

export interface UploadResult {
  deviceId: number;
  items: PluItem[];
}

export interface ScaleStatus {
  online: boolean;
  model: string;
  channel: string;
  channelDetail: string;
  version: string;
}

export interface BrandInfo {
  id: ScaleBrand;
  name: string;
  defaultPort: number;
  models: string[];
  driverReady: boolean;
}

export interface LogEntry {
  id: number;
  ts: number;
  actor: string;
  action: string;
  deviceId: number | null;
  detail: string;
  success: boolean;
}

export interface SnapshotMeta {
  id: number;
  deviceId: number;
  ts: number;
  reason: string;
  pluCount: number;
}

export interface AppInfo {
  name: string;
  version: string;
  dataDir: string;
  migratedBrands: string[];
}

// ---- 固件刷写 ----
export interface FirmwareProgress {
  kind: string;
  percent: number;
  seq: number;
  total: number;
  file: string;
  sent: number;
  size: number;
  stage: string;
}

export interface FlashOutcome {
  ok: boolean;
  error: string;
  elapsedMs: number;
  frames: number;
  bytes: number;
  version: string;
  imageVersion: string;
  written: number;
  failed: number;
}

export interface BplusModules {
  deviceType: string;
  softwareVersion: string;
  imageVersion: string;
  countryCode: string;
  serial: string;
}

export type FirmwareFileKind = "main" | "boot" | "font" | "setting" | "bmap" | "unknown";

export interface DigiFirmwareFile {
  path: string;
  name: string;
  kind: FirmwareFileKind;
  model: string;
  version: string;
  size: number;
  startAddr: number;
  endAddr: number;
  payloadLen: number;
  tag: string;
  valid: boolean;
  note: string;
}

export interface DigiFirmwarePackage {
  name: string;
  location: string;
  model: string;
  version: string;
  files: DigiFirmwareFile[];
  complete: boolean;
  warnings: string[];
}

export interface ImportReport {
  ok: number;
  errors: string[];
}

export interface DetectedDevice {
  ip: string;
  brand: ScaleBrand;
  model: string;
  commType: CommType;
  port: number;
  detail: string;
}

export interface CaptureHandleInfo {
  id: number;
  kind: string;
  label: string;
}

export interface CapturedFrame {
  id: number;
  ts: number;
  kind: string;
  direction: string;
  peer: string;
  len: number;
  hex: string;
}

export interface LabelElement {
  id?: string;
  kind: string;
  x?: number;
  y?: number;
  width?: number;
  height?: number;
  fontSize?: number;
  text?: string;
  align?: string;
  bold?: boolean;
}

export interface LabelTemplate {
  id?: number;
  name: string;
  widthMm?: number;
  heightMm?: number;
  elements?: LabelElement[];
  note?: string;
}
