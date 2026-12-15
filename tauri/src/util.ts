export type ToastFn = (kind: "ok" | "err", text: string) => void;

export function fmtTime(ms: number): string {
  const d = new Date(ms);
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getMonth() + 1}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

/** 金额：分 → 元字符串 */
export function yuan(cents: number | undefined | null): string {
  if (cents === undefined || cents === null) return "0.00";
  return (cents / 100).toFixed(2);
}

export function errText(e: unknown): string {
  if (typeof e === "string") return e;
  if (e && typeof e === "object" && "message" in e) {
    return String((e as { message?: unknown }).message);
  }
  return String(e);
}
