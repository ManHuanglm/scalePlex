import { useEffect, useState } from "react";
import { api } from "../api";
import type { ScaleDevice, TradeRecord } from "../types";
import { errText, yuan, type ToastFn } from "../util";

export default function TradesView({ toast }: { toast: ToastFn }) {
  const [devices, setDevices] = useState<ScaleDevice[]>([]);
  const [deviceId, setDeviceId] = useState<number>(0);
  const [trades, setTrades] = useState<TradeRecord[]>([]);
  const [busy, setBusy] = useState(false);

  const load = async (id: number) => {
    try {
      setTrades(await api.listTrades(id || null, 500));
    } catch (e) {
      toast("err", errText(e));
    }
  };

  useEffect(() => {
    void (async () => {
      try {
        const d = await api.listDevices();
        setDevices(d);
        if (d.length) {
          setDeviceId(d[0].id);
          await load(d[0].id);
        } else {
          await load(0);
        }
      } catch (e) {
        toast("err", errText(e));
      }
    })();
  }, []);

  const readFromScale = async () => {
    if (!deviceId) {
      toast("err", "请先选择设备");
      return;
    }
    setBusy(true);
    try {
      const list = await api.readTrades(deviceId);
      setTrades(list);
      toast("ok", `已读取并入库 ${list.length} 条流水`);
    } catch (e) {
      toast("err", `读取流水失败：${errText(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const totalAmount = trades.reduce((a, t) => a + (t.amount || 0), 0);

  return (
    <>
      <div className="card">
        <div className="row">
          <span>设备：</span>
          <select
            value={deviceId}
            onChange={(e) => {
              const id = Number(e.target.value);
              setDeviceId(id);
              void load(id);
            }}
          >
            <option value={0}>全部设备（本地缓存）</option>
            {devices.map((d) => (
              <option key={d.id} value={d.id}>
                {d.name}（{d.ip}）
              </option>
            ))}
          </select>
          <button className="btn primary" disabled={busy || !deviceId} onClick={readFromScale}>
            {busy ? "读取中…" : "从秤读取流水"}
          </button>
          <span style={{ color: "var(--muted)" }}>
            共 {trades.length} 条，合计 ¥{yuan(totalAmount)}
          </span>
        </div>
      </div>

      <div className="card">
        <table>
          <thead>
            <tr>
              <th>时间</th>
              <th className="num">记录号</th>
              <th className="num">PLU</th>
              <th className="num">重量(g)</th>
              <th className="num">单价</th>
              <th className="num">金额</th>
              <th>操作员</th>
            </tr>
          </thead>
          <tbody>
            {trades.map((t) => (
              <tr key={t.id}>
                <td className="mono">{(t.ts ?? "-").replace("T", " ")}</td>
                <td className="num">{t.recordNo}</td>
                <td className="num mono">{t.pluNo}</td>
                <td className="num">{t.weight}</td>
                <td className="num">{yuan(t.unitPrice)}</td>
                <td className="num">{yuan(t.amount)}</td>
                <td>{t.operator || "-"}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {trades.length === 0 && (
          <div className="empty">暂无流水：选设备后点「从秤读取流水」（当前仅大华驱动已迁移）</div>
        )}
      </div>
    </>
  );
}
