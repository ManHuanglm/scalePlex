import { useEffect, useState } from "react";
import { api } from "../api";
import type { LogEntry } from "../types";
import { errText, fmtTime, type ToastFn } from "../util";

export default function LogsView({ toast }: { toast: ToastFn }) {
  const [logs, setLogs] = useState<LogEntry[]>([]);

  const load = async () => {
    try {
      setLogs(await api.listLogs(300));
    } catch (e) {
      toast("err", errText(e));
    }
  };

  useEffect(() => {
    void load();
  }, []);

  return (
    <div className="card">
      <div className="row" style={{ marginBottom: 10 }}>
        <button className="btn" onClick={() => void load()}>
          刷新
        </button>
        <span style={{ color: "var(--muted)" }}>最近 {logs.length} 条操作审计</span>
      </div>
      <table>
        <thead>
          <tr>
            <th>时间</th>
            <th>动作</th>
            <th className="num">设备</th>
            <th>详情</th>
            <th>结果</th>
          </tr>
        </thead>
        <tbody>
          {logs.map((l) => (
            <tr key={l.id}>
              <td className="mono">{fmtTime(l.ts)}</td>
              <td className="mono">{l.action}</td>
              <td className="num">{l.deviceId ?? "-"}</td>
              <td style={{ whiteSpace: "pre-wrap", wordBreak: "break-all" }}>{l.detail}</td>
              <td>
                <span className={l.success ? "tag ok" : "tag err"}>{l.success ? "成功" : "失败"}</span>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {logs.length === 0 && <div className="empty">暂无操作记录</div>}
    </div>
  );
}
