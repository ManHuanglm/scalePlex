import { useEffect, useRef, useState } from "react";
import { api } from "../api";
import type { CaptureHandleInfo, CapturedFrame } from "../types";
import { errText, type ToastFn } from "../util";

function hexToBytes(hex: string): Uint8Array {
  const n = Math.floor(hex.length / 2);
  const out = new Uint8Array(n);
  for (let i = 0; i < n; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  return out;
}

function asciiPreview(hex: string, max = 64): string {
  const bytes = hexToBytes(hex.slice(0, max * 2));
  let s = "";
  for (const b of bytes) s += b >= 0x20 && b <= 0x7e ? String.fromCharCode(b) : ".";
  return s;
}

function hexDump(hex: string): string {
  const bytes = hexToBytes(hex);
  const lines: string[] = [];
  for (let off = 0; off < bytes.length; off += 16) {
    const row = bytes.slice(off, off + 16);
    const hexPart = Array.from(row, (b) => b.toString(16).padStart(2, "0")).join(" ").padEnd(47, " ");
    let asc = "";
    for (const b of row) asc += b >= 0x20 && b <= 0x7e ? String.fromCharCode(b) : ".";
    lines.push(`${off.toString(16).padStart(6, "0")}  ${hexPart}  ${asc}`);
  }
  return lines.join("\n");
}

function fmtTs(ts: number): string {
  const d = new Date(ts);
  const p = (n: number, w = 2) => String(n).padStart(w, "0");
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}.${p(d.getMilliseconds(), 3)}`;
}

export default function CaptureView({ toast }: { toast: ToastFn }) {
  const [udpPort, setUdpPort] = useState(2305);
  const [relayLocal, setRelayLocal] = useState(2306);
  const [relayIp, setRelayIp] = useState("");
  const [relayPort, setRelayPort] = useState(2305);
  const [active, setActive] = useState<CaptureHandleInfo[]>([]);
  const [frames, setFrames] = useState<CapturedFrame[]>([]);
  const [filter, setFilter] = useState("");
  const [paused, setPaused] = useState(false);
  const [selected, setSelected] = useState<CapturedFrame | null>(null);
  const sinceRef = useRef(0);
  const pausedRef = useRef(false);

  useEffect(() => {
    pausedRef.current = paused;
  }, [paused]);

  useEffect(() => {
    let alive = true;
    const tick = async () => {
      try {
        const act = await api.captureActive();
        if (!alive) return;
        setActive(act);
        if (!pausedRef.current) {
          const fs = await api.captureFrames(sinceRef.current);
          if (fs.length > 0) {
            sinceRef.current = fs[fs.length - 1].id;
            setFrames((prev) => {
              const merged = prev.concat(fs);
              return merged.length > 800 ? merged.slice(merged.length - 800) : merged;
            });
          }
        }
      } catch {
        /* 忽略轮询错误 */
      }
    };
    void tick();
    const t = window.setInterval(tick, 600);
    return () => {
      alive = false;
      window.clearInterval(t);
    };
  }, []);

  const startUdp = async () => {
    try {
      const h = await api.captureStartUdp(udpPort);
      toast("ok", `已开始监听 UDP :${udpPort}`);
      setActive((a) => [...a, h]);
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const startRelay = async () => {
    if (!relayIp.trim()) {
      toast("err", "请填写目标秤 IP");
      return;
    }
    try {
      const h = await api.captureStartRelay(relayLocal, relayIp.trim(), relayPort);
      toast("ok", `TCP 中继已启动：本机 :${relayLocal} → ${relayIp}:${relayPort}\n把秤的上位机地址临时改成本机 IP 即可抓完整会话`);
      setActive((a) => [...a, h]);
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const stop = async (id: number) => {
    try {
      await api.captureStop(id);
      setActive((a) => a.filter((h) => h.id !== id));
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const clear = async () => {
    try {
      await api.captureClear();
      sinceRef.current = 0;
      setFrames([]);
      setSelected(null);
      toast("ok", "已清空捕获帧");
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const exportJsonl = async () => {
    if (frames.length === 0) {
      toast("err", "没有可导出的帧");
      return;
    }
    const stamp = new Date().toISOString().replace(/[-:T]/g, "").slice(0, 14);
    const content = frames.map((f) => JSON.stringify(f)).join("\n") + "\n";
    try {
      const path = await api.saveExportFile(`capture_${stamp}.jsonl`, content);
      toast("ok", `已导出 ${frames.length} 帧到：\n${path}`);
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const shown = frames.filter((f) => {
    if (!filter.trim()) return true;
    const kw = filter.trim().toLowerCase();
    return (
      f.direction.includes(kw) ||
      f.kind.toLowerCase().includes(kw) ||
      f.peer.toLowerCase().includes(kw) ||
      f.hex.includes(kw) ||
      asciiPreview(f.hex, 256).toLowerCase().includes(kw)
    );
  });

  return (
    <>
      <div className="card">
        <h2>UDP 监听（抓秤端主动推送；如托利多 2305、佰伦斯 5002）</h2>
        <div className="row">
          <div className="field">
            <label>本机监听端口</label>
            <input
              type="number"
              style={{ width: 110 }}
              value={udpPort}
              onChange={(e) => setUdpPort(Number(e.target.value) || 0)}
            />
          </div>
          <button className="btn primary" style={{ alignSelf: "flex-end" }} onClick={startUdp}>
            开始监听 UDP
          </button>
        </div>
      </div>

      <div className="card">
        <h2>TCP 中继（本机端口 → 秤 IP:端口，双向录制；无需管理员权限 / pcap）</h2>
        <div className="row">
          <div className="field">
            <label>本机监听端口</label>
            <input
              type="number"
              style={{ width: 100 }}
              value={relayLocal}
              onChange={(e) => setRelayLocal(Number(e.target.value) || 0)}
            />
          </div>
          <div className="field">
            <label>目标秤 IP</label>
            <input
              style={{ width: 140 }}
              value={relayIp}
              onChange={(e) => setRelayIp(e.target.value)}
              placeholder="192.168.0.66"
            />
          </div>
          <div className="field">
            <label>目标端口</label>
            <input
              type="number"
              style={{ width: 100 }}
              value={relayPort}
              onChange={(e) => setRelayPort(Number(e.target.value) || 0)}
            />
          </div>
          <button className="btn primary" style={{ alignSelf: "flex-end" }} onClick={startRelay}>
            开始 TCP 中继
          </button>
        </div>
        <div className="meta" style={{ marginTop: 6, color: "var(--muted)" }}>
          用法：启动后把秤的「上位机/服务器 IP」临时改为本机 IP，端口填上面的本机监听端口，原厂工具或本软件走本机端口即可双向抓帧。
        </div>
      </div>

      {active.length > 0 && (
        <div className="card">
          <h2>运行中的捕获（{active.length}）</h2>
          <table>
            <thead>
              <tr>
                <th className="num">#</th>
                <th>类型</th>
                <th>说明</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {active.map((h) => (
                <tr key={h.id}>
                  <td className="num mono">{h.id}</td>
                  <td>
                    <span className="tag blue">{h.kind}</span>
                  </td>
                  <td>{h.label}</td>
                  <td>
                    <button className="btn small danger" onClick={() => stop(h.id)}>
                      停止
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      <div className="card">
        <div className="row" style={{ marginBottom: 8 }}>
          <b>捕获帧（{shown.length}/{frames.length}）</b>
          <input
            placeholder="筛选：方向 / 类型 / 对端 IP / 十六进制 / ASCII"
            style={{ width: 300 }}
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
          />
          <button className="btn" onClick={() => setPaused((p) => !p)}>
            {paused ? "继续" : "暂停"}
          </button>
          <button className="btn" onClick={clear}>
            清空
          </button>
          <button className="btn" onClick={exportJsonl}>
            导出 JSONL
          </button>
          <span className="meta" style={{ color: "var(--muted)" }}>
            共 {frames.reduce((s, f) => s + f.len, 0)} 字节
          </span>
        </div>

        <div className="capture-grid">
          <div style={{ maxHeight: 420, overflow: "auto" }}>
            <table>
              <thead>
                <tr>
                  <th className="num">#</th>
                  <th>时间</th>
                  <th>方向</th>
                  <th>来源</th>
                  <th>对端</th>
                  <th className="num">长度</th>
                  <th>预览（ASCII / HEX）</th>
                </tr>
              </thead>
              <tbody>
                {shown.map((f) => (
                  <tr
                    key={f.id}
                    onClick={() => setSelected(f)}
                    style={{ cursor: "pointer", background: selected?.id === f.id ? "var(--primary-soft)" : undefined }}
                  >
                    <td className="num mono">{f.id}</td>
                    <td className="mono">{fmtTs(f.ts)}</td>
                    <td>
                      <span className={`tag ${f.direction === "tx" ? "blue" : "ok"}`}>{f.direction}</span>
                    </td>
                    <td>{f.kind}</td>
                    <td className="mono" style={{ fontSize: 11.5 }}>
                      {f.peer}
                    </td>
                    <td className="num mono">{f.len}</td>
                    <td className="mono" style={{ fontSize: 11.5 }}>
                      {asciiPreview(f.hex, 32)}
                      <div style={{ color: "var(--muted)" }}>{f.hex.slice(0, 64)}</div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
            {shown.length === 0 && (
              <div className="empty">暂无捕获帧：启动 UDP 监听或 TCP 中继后，让秤/工具收发数据</div>
            )}
          </div>

          {selected && (
            <div className="capture-detail">
              <h2 style={{ marginTop: 0 }}>
                帧 #{selected.id} · {selected.direction} · {selected.len} B
              </h2>
              <div className="meta mono" style={{ marginBottom: 6 }}>
                {fmtTs(selected.ts)} · {selected.kind} · {selected.peer}
              </div>
              <pre className="hex-dump">{hexDump(selected.hex)}</pre>
            </div>
          )}
        </div>
      </div>
    </>
  );
}
