import { useEffect, useState } from "react";
import { listen } from "@tauri-apps/api/event";
import { api } from "../api";
import type {
  BplusModules,
  DigiFirmwarePackage,
  FlashOutcome,
  FirmwareProgress,
} from "../types";
import { errText, type ToastFn } from "../util";

type Sub = "mettler_udp" | "bplus" | "digi";

const SUBS: { id: Sub; label: string; hint: string }[] = [
  { id: "mettler_udp", label: "托利多 UDP 5001（bCom / RL00）", hint: "二进制 .dat 固件，逐块 1KB，整片约 60~90 秒" },
  { id: "bplus", label: "托利多 bPlus（ARTS 3001）", hint: "原厂 zip 整包或 .mot：配置 → 固件 → 国家配置 → 镜像版本" },
  { id: "digi", label: "寺冈 DIGI（升级模式 FTP）", hint: "SM100 端口 1021 / SM101 等 1321；支持原厂包与 .hey/.hex 内置转换" },
];

const DIGI_MODELS = ["SM100", "SM101", "SM120", "RM40", "RM50", "RM60", "SM-110N", "SM-5100", "SM-110P"];

function ProgressBar({ p }: { p: FirmwareProgress | null }) {
  const pct = Math.max(0, Math.min(100, p?.percent ?? 0));
  return (
    <div className="progress">
      <div className="progress-track">
        <div
          className={`progress-fill ${p?.stage === "done" ? "done" : ""}`}
          style={{ width: `${pct}%` }}
        />
        <div className="progress-text">{pct}%</div>
      </div>
      <div className="meta" style={{ fontSize: 11.5, marginTop: 4 }}>
        {p
          ? `${p.stage}${p.file ? ` · ${p.file}` : ""}${
              p.size > 0 ? ` · ${(p.sent / 1024).toFixed(0)}/${(p.size / 1024).toFixed(0)} KB` : ""
            }${p.total > 0 ? ` · 帧 ${p.seq + 1}/${p.total}` : ""}`
          : "等待开始…"}
      </div>
    </div>
  );
}

function OutcomeCard({ r }: { r: FlashOutcome | null }) {
  if (!r) return null;
  return (
    <div className="card" style={{ marginTop: 8 }}>
      <div className="row">
        <span className={`tag ${r.ok ? "ok" : "err"}`}>{r.ok ? "刷写成功" : "刷写失败"}</span>
        {r.elapsedMs > 0 && <span className="meta">耗时 {(r.elapsedMs / 1000).toFixed(1)} s</span>}
        {r.frames > 0 && <span className="meta">帧数 {r.frames}</span>}
        {r.bytes > 0 && <span className="meta">固件 {(r.bytes / 1024).toFixed(0)} KB</span>}
        {r.written > 0 && <span className="meta">已写 {r.written} 个文件</span>}
        {r.failed > 0 && <span className="meta">失败 {r.failed}</span>}
        {r.version && <span className="meta">回读版本 {r.version}</span>}
        {r.imageVersion && <span className="meta">镜像版本 {r.imageVersion}</span>}
      </div>
      {r.error && (
        <div className="mono" style={{ marginTop: 8, fontSize: 12, color: "var(--err)", whiteSpace: "pre-wrap" }}>
          {r.error}
        </div>
      )}
    </div>
  );
}

export default function FirmwareView({ toast }: { toast: ToastFn }) {
  const [sub, setSub] = useState<Sub>("mettler_udp");
  const [ip, setIp] = useState("192.168.0.233");
  const [port, setPort] = useState(5001);
  const [filePath, setFilePath] = useState("");
  const [verifyVersion, setVerifyVersion] = useState(true);
  const [modules, setModules] = useState<BplusModules | null>(null);

  // 寺冈
  const [root, setRoot] = useState("");
  const [groups, setGroups] = useState<string[]>([]);
  const [packages, setPackages] = useState<DigiFirmwarePackage[]>([]);
  const [selected, setSelected] = useState<DigiFirmwarePackage | null>(null);
  const [digiModel, setDigiModel] = useState("SM101");
  const [skipBoot, setSkipBoot] = useState(false);
  const [allowHey, setAllowHey] = useState(false);

  const [busy, setBusy] = useState(false);
  const [prog, setProg] = useState<FirmwareProgress | null>(null);
  const [outcome, setOutcome] = useState<FlashOutcome | null>(null);

  useEffect(() => {
    let un: (() => void) | undefined;
    listen<FirmwareProgress>("flash-progress", (e) => setProg(e.payload))
      .then((f) => {
        un = f;
      })
      .catch(() => undefined);
    return () => {
      if (un) un();
    };
  }, []);

  const switchSub = (s: Sub) => {
    setSub(s);
    setOutcome(null);
    setProg(null);
    setModules(null);
    setPort(s === "bplus" ? 3001 : s === "mettler_udp" ? 5001 : 0);
  };

  const runFlash = async (fn: () => Promise<FlashOutcome>, label: string) => {
    setBusy(true);
    setOutcome(null);
    setProg(null);
    try {
      const r = await fn();
      setOutcome(r);
      if (r.ok) toast("ok", `${label}成功${r.elapsedMs > 0 ? `，耗时 ${(r.elapsedMs / 1000).toFixed(1)} 秒` : ""}`);
      else toast("err", `${label}失败：${r.error}`);
    } catch (e) {
      toast("err", `${label}失败：${errText(e)}`);
    } finally {
      setBusy(false);
    }
  };

  // ---- 托利多 UDP ----
  const doUdpProbe = async () => {
    try {
      const msg = await api.mettlerUdpProbe(ip, port || 5001);
      toast("ok", `UDP 探测成功：${msg}`);
    } catch (e) {
      toast("err", `UDP 探测失败：${errText(e)}`);
    }
  };
  const doUdpFlash = () => {
    if (!filePath.trim()) {
      toast("err", "请填写 .dat 固件完整路径");
      return;
    }
    void runFlash(() => api.flashMettlerUdp(ip, port || 5001, filePath.trim()), "托利多 UDP 刷写");
  };

  // ---- bPlus ----
  const doReadModules = async () => {
    try {
      const m = await api.mettlerArtsModules(ip, port || 3001);
      setModules(m);
      toast("ok", `机型 ${m.deviceType || "?"} · 版本 ${m.softwareVersion || "?"} · 镜像 ${m.imageVersion || "?"}`);
    } catch (e) {
      setModules(null);
      toast("err", `读版本失败：${errText(e)}`);
    }
  };
  const doArtsFlash = () => {
    if (!filePath.trim()) {
      toast("err", "请填写原厂 zip 整包或 .mot 的完整路径");
      return;
    }
    void runFlash(
      () => api.flashMettlerArts(ip, port || 3001, filePath.trim(), verifyVersion),
      "bPlus 刷写",
    );
  };

  // ---- 寺冈 ----
  const doScan = async () => {
    if (!root.trim()) {
      toast("err", "请填写寺冈升级文件根目录");
      return;
    }
    try {
      const gs = await api.digiFirmwareGroups(root.trim());
      setGroups(gs);
      const scanRoot = gs[0] || root.trim();
      const pkgs = await api.digiFirmwarePackages(scanRoot);
      setPackages(pkgs);
      setSelected(pkgs[0] ?? null);
      if (pkgs.length === 0) toast("err", `未在 ${scanRoot} 发现可识别的寺冈固件包`);
      else toast("ok", `发现 ${pkgs.length} 个升级包（扫描根：${scanRoot}）`);
    } catch (e) {
      toast("err", `扫描失败：${errText(e)}`);
    }
  };
  const doParseSingle = async () => {
    if (!filePath.trim()) {
      toast("err", "请填写单个固件文件路径（.hey/.hex/.bin/.txb/.bap/.zip）");
      return;
    }
    try {
      const pkg = await api.digiFirmwarePackage(filePath.trim());
      setPackages([pkg]);
      setSelected(pkg);
      toast("ok", `已解析：${pkg.name}（${pkg.files.length} 个文件）`);
    } catch (e) {
      toast("err", errText(e));
    }
  };
  const doDigiProbe = async () => {
    try {
      const msg = await api.digiFirmwareProbe(ip, digiModel);
      toast("ok", `FTP 自检成功：${msg}`);
    } catch (e) {
      toast("err", `FTP 自检失败：${errText(e)}`);
    }
  };
  const doDigiFlash = () => {
    if (!selected) {
      toast("err", "请先选择/解析一个升级包");
      return;
    }
    if (allowHey) {
      if (!confirm("将把 .hey/.hex 主程序逐行校验后转换为 Fast Format 镜像再写入秤（SM101 1024K / SM100 主程序 640K）。确认刷写？")) {
        return;
      }
    }
    void runFlash(
      () => api.flashDigi(ip, digiModel, selected, skipBoot, allowHey),
      "寺冈固件刷写",
    );
  };

  return (
    <>
      <div className="card">
        <div className="row">
          {SUBS.map((s) => (
            <button
              key={s.id}
              className={`btn ${sub === s.id ? "primary" : ""}`}
              disabled={busy}
              onClick={() => switchSub(s.id)}
            >
              {s.label}
            </button>
          ))}
        </div>
        <div className="meta" style={{ marginTop: 8, color: "var(--muted)" }}>
          {SUBS.find((s) => s.id === sub)?.hint}
        </div>
      </div>

      <div className="card">
        <div className="form-grid">
          <div className="field">
            <label>秤 IP 地址</label>
            <input value={ip} onChange={(e) => setIp(e.target.value)} placeholder="192.168.0.233" disabled={busy} />
          </div>
          <div className="field">
            <label>{sub === "mettler_udp" ? "UDP 端口" : sub === "bplus" ? "ARTS 端口" : "机型"}</label>
            {sub === "digi" ? (
              <select value={digiModel} onChange={(e) => setDigiModel(e.target.value)} disabled={busy}>
                {DIGI_MODELS.map((m) => (
                  <option key={m}>{m}</option>
                ))}
              </select>
            ) : (
              <input
                type="number"
                value={port}
                onChange={(e) => setPort(Number(e.target.value) || 0)}
                disabled={busy}
              />
            )}
          </div>

          {sub !== "digi" ? (
            <div className="field" style={{ gridColumn: "span 2" }}>
              <label>{sub === "mettler_udp" ? "固件文件完整路径（.dat）" : "固件包完整路径（原厂 zip 或 .mot）"}</label>
              <input
                value={filePath}
                onChange={(e) => setFilePath(e.target.value)}
                disabled={busy}
                placeholder={
                  sub === "mettler_udp"
                    ? "D:\\电子秤软件\\托利多\\...\\bCom230.dat"
                    : "D:\\电子秤软件\\托利多\\...\\bplus通用1.3.zip"
                }
              />
            </div>
          ) : (
            <>
              <div className="field" style={{ gridColumn: "span 2" }}>
                <label>升级文件根目录（含 SM100升级文件 / SM101升级文件 等）</label>
                <input
                  value={root}
                  onChange={(e) => setRoot(e.target.value)}
                  disabled={busy}
                  placeholder="D:\\电子秤软件\\寺冈\\升级文件"
                />
              </div>
              <div className="field">
                <label>或单个固件文件（.hey/.hex/.txb/.bin/.bap/.zip）</label>
                <input
                  value={filePath}
                  onChange={(e) => setFilePath(e.target.value)}
                  disabled={busy}
                  placeholder="D:\\...\\SM100const_CN_v216.txb"
                />
              </div>
            </>
          )}
        </div>

        <div className="row" style={{ marginTop: 12 }}>
          {sub === "mettler_udp" && (
            <>
              <button className="btn" disabled={busy} onClick={doUdpProbe}>
                探测（UDP 5001）
              </button>
              <button className="btn primary" disabled={busy} onClick={doUdpFlash}>
                {busy ? "刷写中…" : "开始刷写"}
              </button>
            </>
          )}
          {sub === "bplus" && (
            <>
              <button className="btn" disabled={busy} onClick={doReadModules}>
                读版本（ARTS）
              </button>
              <label className="row" style={{ gap: 4 }}>
                <input
                  type="checkbox"
                  checked={verifyVersion}
                  onChange={(e) => setVerifyVersion(e.target.checked)}
                  disabled={busy}
                />
                刷完回读版本
              </label>
              <button className="btn primary" disabled={busy} onClick={doArtsFlash}>
                {busy ? "刷写中…" : "开始刷写"}
              </button>
            </>
          )}
          {sub === "digi" && (
            <>
              <button className="btn" disabled={busy} onClick={doScan}>
                扫描升级包
              </button>
              <button className="btn" disabled={busy} onClick={doParseSingle}>
                解析单文件
              </button>
              <button className="btn" disabled={busy} onClick={doDigiProbe}>
                FTP 自检
              </button>
              <label className="row" style={{ gap: 4 }}>
                <input
                  type="checkbox"
                  checked={skipBoot}
                  onChange={(e) => setSkipBoot(e.target.checked)}
                  disabled={busy}
                />
                跳过 BOOT
              </label>
              <label className="row" style={{ gap: 4 }}>
                <input
                  type="checkbox"
                  checked={allowHey}
                  onChange={(e) => setAllowHey(e.target.checked)}
                  disabled={busy}
                />
                允许内置转换 .hey/.hex 主程序
              </label>
              <button className="btn primary" disabled={busy || !selected} onClick={doDigiFlash}>
                {busy ? "刷写中…" : "开始刷写"}
              </button>
            </>
          )}
        </div>

        {(busy || prog) && (
          <div style={{ marginTop: 12 }}>
            <ProgressBar p={prog} />
          </div>
        )}
      </div>

      {modules && sub === "bplus" && (
        <div className="card">
          <h2>秤模块信息</h2>
          <div className="form-grid">
            <div>机型：<b>{modules.deviceType || "-"}</b></div>
            <div>固件版本：<b>{modules.softwareVersion || "-"}</b></div>
            <div>镜像版本：<b>{modules.imageVersion || "-"}</b></div>
            <div>国家：<b>{modules.countryCode || "-"}</b></div>
            <div>序列号：<b className="mono">{modules.serial || "-"}</b></div>
          </div>
        </div>
      )}

      <OutcomeCard r={outcome} />

      {sub === "digi" && (
        <div className="card">
          <h2>发现/解析的升级包（{packages.length}）</h2>
          {groups.length > 0 && (
            <div className="meta" style={{ marginBottom: 8 }}>
              可选择扫描根：{" "}
              {groups.map((g) => (
                <button
                  key={g}
                  className="btn small"
                  style={{ marginRight: 6 }}
                  disabled={busy}
                  onClick={async () => {
                    setPackages(await api.digiFirmwarePackages(g));
                    setSelected(null);
                  }}
                >
                  {g}
                </button>
              ))}
            </div>
          )}
          {packages.length === 0 ? (
            <div className="empty">填好根目录后点「扫描升级包」，或填单个文件路径后点「解析单文件」</div>
          ) : (
            <table>
              <thead>
                <tr>
                  <th />
                  <th>升级包</th>
                  <th>机型</th>
                  <th>版本</th>
                  <th className="num">文件数</th>
                  <th className="num">大小</th>
                  <th>完整</th>
                  <th>告警</th>
                </tr>
              </thead>
              <tbody>
                {packages.map((p) => (
                  <tr key={p.location}>
                    <td>
                      <input
                        type="radio"
                        name="digi-pkg"
                        checked={selected?.location === p.location}
                        onChange={() => setSelected(p)}
                        disabled={busy}
                      />
                    </td>
                    <td>
                      <b>{p.name}</b>
                      <div className="meta mono" style={{ fontSize: 11, wordBreak: "break-all" }}>
                        {p.location}
                      </div>
                    </td>
                    <td>{p.model || "-"}</td>
                    <td>{p.version || "-"}</td>
                    <td className="num">{p.files.length}</td>
                    <td className="num">{(p.files.reduce((s, f) => s + f.size, 0) / 1024).toFixed(0)} KB</td>
                    <td>
                      <span className={`tag ${p.complete ? "ok" : "warn"}`}>
                        {p.complete ? "完整" : "不完整"}
                      </span>
                    </td>
                    <td style={{ fontSize: 11.5 }}>
                      {p.warnings.length ? p.warnings.join("；") : "-"}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          {selected && (
            <div style={{ marginTop: 12 }}>
              <h2>
                包内文件：{selected.name}（模型 {selected.model || "?"} · 版本 {selected.version || "?"}
                {selected.files.some((f) => f.kind === "main" && f.path.toLowerCase().endsWith(".hey")) ||
                selected.files.some((f) => f.kind === "main" && f.path.toLowerCase().endsWith(".hex"))
                  ? " · 含 S-record 主程序"
                  : ""}）
              </h2>
              <table>
                <thead>
                  <tr>
                    <th>类型</th>
                    <th>文件名</th>
                    <th className="num">大小</th>
                    <th>地址区间</th>
                    <th>标签</th>
                    <th>校验</th>
                    <th>备注</th>
                  </tr>
                </thead>
                <tbody>
                  {selected.files.map((f) => (
                    <tr key={f.path}>
                      <td>
                        <span className="tag blue">{f.kind}</span>
                      </td>
                      <td>{f.name}</td>
                      <td className="num">{(f.size / 1024).toFixed(0)} KB</td>
                      <td className="mono">
                        {f.startAddr >= 0 && f.endAddr >= f.startAddr
                          ? `0x${f.startAddr.toString(16).toUpperCase()}-0x${f.endAddr.toString(16).toUpperCase()}`
                          : "-"}
                      </td>
                      <td>{f.tag || "-"}</td>
                      <td>
                        <span className={`tag ${f.valid ? "ok" : "err"}`}>{f.valid ? "通过" : "异常"}</span>
                      </td>
                      <td style={{ fontSize: 11.5 }}>{f.note || "-"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}
    </>
  );
}
