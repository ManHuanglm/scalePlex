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
