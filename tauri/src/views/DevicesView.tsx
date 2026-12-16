import { useEffect, useState } from "react";
import { api } from "../api";
import type { BrandInfo, DetectedDevice, ScaleDevice } from "../types";
import { errText, type ToastFn } from "../util";

const EMPTY: ScaleDevice = {
  id: 0,
  name: "",
  brand: "dahua",
  model: "",
  commType: "tcp",
  ip: "",
  port: 4001,
  serialPort: "COM1",
  baud: 9600,
  dataBits: 8,
  parity: 0,
  stopBits: 1,
  connectTimeout: 3000,
  readTimeout: 2000,
  retries: 3,
  groupId: 0,
  enabled: true,
  note: "",
};

export default function DevicesView({ brands, toast }: { brands: BrandInfo[]; toast: ToastFn }) {
  const [devices, setDevices] = useState<ScaleDevice[]>([]);
  const [editing, setEditing] = useState<ScaleDevice | null>(null);
  const [checked, setChecked] = useState<Set<number>>(new Set());
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<Record<number, string>>({});
  const [detecting, setDetecting] = useState(false);
  const [detectMsg, setDetectMsg] = useState("");
  const [scanOpen, setScanOpen] = useState(false);
  const [scanPrefix, setScanPrefix] = useState("192.168.0");
  const [scanStart, setScanStart] = useState(1);
  const [scanEnd, setScanEnd] = useState(60);
  const [scanning, setScanning] = useState(false);
  const [scanResults, setScanResults] = useState<DetectedDevice[]>([]);

  const load = async () => {
    try {
      setDevices(await api.listDevices());
    } catch (e) {
      toast("err", errText(e));
    }
  };

  useEffect(() => {
    void load();
  }, []);

  const brandInfo = (id: string) => brands.find((b) => b.id === id);

  const brandName = (id: string) => brands.find((b) => b.id === id)?.name ?? id;

  const detectNow = async () => {
    if (!editing || !editing.ip.trim()) {
      toast("err", "请先填写 IP 地址");
      return;
    }
    setDetecting(true);
    setDetectMsg("");
    try {
      const r = await api.detectDevice(editing.ip.trim());
      if (!r) {
        setDetectMsg("未识别到已知品牌（请检查 IP/网络，或手动选择品牌与端口）");
        toast("err", "未识别到已知品牌");
      } else {
        setEditing({
          ...editing,
          brand: r.brand,
          model: r.model,
          commType: r.commType,
          port: r.port,
          note: editing.note || r.detail,
        });
        setDetectMsg(`识别为 ${brandName(r.brand)} ${r.model || ""} · ${r.commType.toUpperCase()} ${r.port}（${r.detail}）`);
        toast("ok", `识别为 ${brandName(r.brand)} ${r.model || ""}`);
      }
    } catch (e) {
      toast("err", errText(e));
    } finally {
      setDetecting(false);
    }
  };

  const scan = async () => {
    if (!scanPrefix.trim()) {
      toast("err", "请填写网段前缀，如 192.168.0");
      return;
    }
    setScanning(true);
    setScanResults([]);
    try {
      const list = await api.scanNetwork(scanPrefix.trim(), scanStart, scanEnd);
      setScanResults(list);
      toast(list.length ? "ok" : "err", list.length ? `发现 ${list.length} 台秤` : "该网段内未发现可识别的秤");
    } catch (e) {
      toast("err", errText(e));
    } finally {
      setScanning(false);
    }
  };

  const addDetected = async (d: DetectedDevice) => {
    try {
      const saved = await api.saveDevice({
        ...EMPTY,
        name: `${brandName(d.brand)}-${d.ip.split(".").pop()}`,
        brand: d.brand,
        model: d.model,
        commType: d.commType,
        ip: d.ip,
        port: d.port,
        note: d.detail,
      });
      toast("ok", `已添加设备：${saved.name}（${saved.ip}:${saved.port}）`);
      setScanResults((list) => list.filter((x) => x.ip !== d.ip));
      await load();
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const save = async () => {
    if (!editing) return;
    try {
      const saved = await api.saveDevice(editing);
      toast("ok", `已保存：${saved.name} (${saved.ip}:${saved.port})`);
      setEditing(null);
      await load();
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const remove = async (d: ScaleDevice) => {
    if (!confirm(`确定删除设备「${d.name}」？`)) return;
    try {
      await api.deleteDevice(d.id);
      await load();
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const check = async (d: ScaleDevice) => {
    setStatus((s) => ({ ...s, [d.id]: "检测中…" }));
    try {
      const r = await api.checkDevice(d.id);
      setStatus((s) => ({ ...s, [d.id]: `在线 · ${r.channel} · ${r.channelDetail}` }));
      toast("ok", `${d.name} 在线（${r.channel}）`);
    } catch (e) {
      setStatus((s) => ({ ...s, [d.id]: `离线：${errText(e)}` }));
      toast("err", `${d.name}：${errText(e)}`);
    }
  };

  const syncTime = async (d: ScaleDevice) => {
    try {
      await api.syncTime(d.id);
      toast("ok", `${d.name} 时间同步成功`);
    } catch (e) {
      toast("err", `${d.name} 时间同步失败：${errText(e)}`);
    }
  };

  const uploadPlu = async (d: ScaleDevice) => {
    setBusy(true);
    try {
      const r = await api.uploadPlu(d.id);
      setStatus((s) => ({ ...s, [d.id]: `回收 ${r.items.length} 条 PLU` }));
      toast("ok", `${d.name} 回收完成：${r.items.length} 条（未入库，仅展示）`);
    } catch (e) {
      toast("err", `${d.name} 回收失败：${errText(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const downloadAll = async () => {
    const ids = [...checked];
    if (ids.length === 0) {
      toast("err", "请先勾选要下发的设备");
      return;
    }
    setBusy(true);
    try {
      const rs = await api.downloadPlus(ids);
      const lines = rs.map((r) => {
        const ok = r.result.failed === 0;
        return `${ok ? "✓" : "✗"} ${r.deviceName || r.deviceId}：成功 ${r.result.success}/${r.result.total}，校时=${r.clock}${
          r.result.errors[0] ? `（${r.result.errors[0].message}）` : ""
        }`;
      });
      toast(rs.every((r) => r.result.failed === 0) ? "ok" : "err", lines.join("\n"));
      await load();
    } catch (e) {
      toast("err", errText(e));
    } finally {
      setBusy(false);
    }
  };

  const toggle = (id: number) => {
    setChecked((s) => {
      const n = new Set(s);
      if (n.has(id)) n.delete(id);
      else n.add(id);
      return n;
    });
  };

  return (
    <>
      <div className="card">
        <div className="row" style={{ justifyContent: "space-between" }}>
          <div className="row">
            <button className="btn primary" onClick={() => setEditing({ ...EMPTY })}>
              ＋ 添加设备
            </button>
            <button className="btn" disabled={busy || checked.size === 0} onClick={downloadAll}>
              下发全部 PLU 到勾选设备（{checked.size}）
            </button>
            <button className="btn" onClick={() => setScanOpen((v) => !v)}>
              {scanOpen ? "收起网段扫描" : "网段扫描"}
            </button>
            <span className="meta" style={{ color: "var(--muted)" }}>
              已迁移驱动：{brands.filter((b) => b.driverReady).map((b) => b.name).join("、") || "无"}
            </span>
          </div>
        </div>
      </div>

      {scanOpen && (
        <div className="card">
          <h2>网段批量发现（仅列出完成协议握手/端口指纹匹配的秤）</h2>
          <div className="row">
            <div className="field">
              <label>网段前缀</label>
              <input value={scanPrefix} onChange={(e) => setScanPrefix(e.target.value)} placeholder="192.168.0" />
            </div>
            <div className="field">
              <label>起始尾段</label>
              <input
                type="number"
                value={scanStart}
                onChange={(e) => setScanStart(Number(e.target.value) || 1)}
                style={{ width: 90 }}
              />
            </div>
            <div className="field">
              <label>结束尾段</label>
              <input
                type="number"
                value={scanEnd}
                onChange={(e) => setScanEnd(Number(e.target.value) || 254)}
                style={{ width: 90 }}
              />
            </div>
            <button className="btn primary" style={{ alignSelf: "flex-end" }} disabled={scanning} onClick={scan}>
              {scanning ? "扫描中…" : "开始扫描"}
            </button>
          </div>
          {scanResults.length > 0 && (
            <table style={{ marginTop: 10 }}>
              <thead>
                <tr>
                  <th>IP</th>
                  <th>识别品牌</th>
                  <th>型号</th>
                  <th>通道</th>
                  <th>依据</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {scanResults.map((d) => (
                  <tr key={d.ip}>
                    <td className="mono">{d.ip}</td>
                    <td>{brandName(d.brand)}</td>
                    <td>{d.model || "-"}</td>
                    <td>
                      {d.commType.toUpperCase()} {d.port}
                    </td>
                    <td style={{ fontSize: 11.5 }}>{d.detail}</td>
                    <td>
                      <button className="btn small primary" onClick={() => addDetected(d)}>
                        ＋ 添加
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      )}

      {editing && (
        <div className="card">
          <h2>{editing.id ? `编辑设备 #${editing.id}` : "添加设备"}</h2>
          <div className="form-grid">
            <div className="field">
              <label>名称</label>
              <input
                value={editing.name}
                onChange={(e) => setEditing({ ...editing, name: e.target.value })}
                placeholder="如 大华150"
              />
            </div>
            <div className="field">
              <label>品牌</label>
              <select
                value={editing.brand}
                onChange={(e) => {
                  const b = brandInfo(e.target.value);
                  setEditing({
                    ...editing,
                    brand: e.target.value as ScaleDevice["brand"],
                    port: b?.defaultPort ?? editing.port,
                  });
                }}
              >
                {brands.map((b) => (
                  <option key={b.id} value={b.id}>
                    {b.name}
                    {b.driverReady ? "" : "（未迁移）"}
                  </option>
                ))}
              </select>
            </div>
            <div className="field">
              <label>型号</label>
              {brandInfo(editing.brand)?.models.length ? (
                <select
                  value={editing.model}
                  onChange={(e) => setEditing({ ...editing, model: e.target.value })}
                >
                  <option value="">（未指定）</option>
                  {brandInfo(editing.brand)?.models.map((m) => (
                    <option key={m}>{m}</option>
                  ))}
                </select>
              ) : (
                <input
                  value={editing.model}
                  onChange={(e) => setEditing({ ...editing, model: e.target.value })}
                />
              )}
            </div>
            <div className="field">
              <label>通讯方式</label>
              <select
                value={editing.commType}
                onChange={(e) =>
                  setEditing({ ...editing, commType: e.target.value as ScaleDevice["commType"] })
                }
              >
                <option value="tcp">TCP</option>
                <option value="udp">UDP</option>
                <option value="serial">串口</option>
              </select>
            </div>
            <div className="field">
              <label>IP 地址</label>
              <div className="row" style={{ gap: 6, flexWrap: "nowrap" }}>
                <input
                  value={editing.ip}
                  onChange={(e) => setEditing({ ...editing, ip: e.target.value })}
                  placeholder="192.168.0.150"
                />
                <button className="btn small" disabled={detecting} onClick={detectNow} title="按端口指纹与协议握手识别品牌/型号">
                  {detecting ? "识别中…" : "自动识别"}
                </button>
              </div>
            </div>
            <div className="field">
              <label>端口</label>
              <input
                type="number"
                value={editing.port}
                onChange={(e) => setEditing({ ...editing, port: Number(e.target.value) || 0 })}
              />
            </div>
            <div className="field">
              <label>备注</label>
              <input
                value={editing.note}
                onChange={(e) => setEditing({ ...editing, note: e.target.value })}
              />
            </div>
          </div>
          {detectMsg && (
            <div className="meta" style={{ marginTop: 8, color: "var(--primary)" }}>
              {detectMsg}
            </div>
          )}
          <div className="row" style={{ marginTop: 12 }}>
            <button className="btn primary" onClick={save}>
              保存
            </button>
            <button className="btn" onClick={() => setEditing(null)}>
              取消
            </button>
          </div>
        </div>
      )}

      <div className="card">
        <table>
          <thead>
            <tr>
              <th style={{ width: 28 }} />
              <th>名称</th>
              <th>品牌</th>
              <th>型号</th>
              <th>地址</th>
              <th>通道</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {devices.map((d) => {
              const ready = brandInfo(d.brand)?.driverReady ?? false;
              return (
                <tr key={d.id}>
                  <td>
                    <input
                      type="checkbox"
                      checked={checked.has(d.id)}
                      onChange={() => toggle(d.id)}
                    />
                  </td>
                  <td>
                    <b>{d.name}</b>
                    {!d.enabled && <span className="tag" style={{ marginLeft: 6 }}>停用</span>}
                  </td>
                  <td>{brandInfo(d.brand)?.name ?? d.brand}</td>
                  <td>{d.model || "-"}</td>
                  <td className="mono">
                    {d.ip}:{d.port}
                  </td>
                  <td>{d.commType.toUpperCase()}</td>
                  <td>
                    {status[d.id] ? (
                      <span className={status[d.id].startsWith("离线") ? "tag err" : "tag ok"}>
                        {status[d.id]}
                      </span>
                    ) : (
                      <span className="tag">未检测</span>
                    )}
                  </td>
                  <td>
                    <div className="row" style={{ gap: 4 }}>
                      <button className="btn small" disabled={!ready} onClick={() => check(d)}>
                        检测
                      </button>
                      <button className="btn small" disabled={!ready} onClick={() => syncTime(d)}>
                        校时
                      </button>
                      <button className="btn small" disabled={!ready || busy} onClick={() => uploadPlu(d)}>
                        回收
                      </button>
                      <button className="btn small" onClick={() => setEditing({ ...d })}>
                        编辑
                      </button>
                      <button className="btn small danger" onClick={() => remove(d)}>
                        删除
                      </button>
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
        {devices.length === 0 && (
          <div className="empty">还没有设备：点「添加设备」，大华秤默认端口 4001</div>
        )}
      </div>
    </>
  );
}
