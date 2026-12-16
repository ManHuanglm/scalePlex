import { useEffect, useState } from "react";
import { api } from "./api";
import type { AppInfo, BrandInfo } from "./types";
import { errText } from "./util";
import CaptureView from "./views/CaptureView";
import DevicesView from "./views/DevicesView";
import FirmwareView from "./views/FirmwareView";
import LabelView from "./views/LabelView";
import LogsView from "./views/LogsView";
import PlusView from "./views/PlusView";
import TradesView from "./views/TradesView";

type Tab = "devices" | "plus" | "trades" | "firmware" | "labels" | "capture" | "logs";

const TABS: { id: Tab; label: string; icon: string }[] = [
  { id: "devices", label: "设备管理", icon: "▤" },
  { id: "plus", label: "商品资料", icon: "◫" },
  { id: "trades", label: "交易流水", icon: "▦" },
  { id: "firmware", label: "固件刷写", icon: "⎔" },
  { id: "labels", label: "标签模板", icon: "▣" },
  { id: "capture", label: "抓包调试", icon: "◉" },
  { id: "logs", label: "审计日志", icon: "◷" },
];

export default function App() {
  const [tab, setTab] = useState<Tab>("devices");
  const [info, setInfo] = useState<AppInfo | null>(null);
  const [brands, setBrands] = useState<BrandInfo[]>([]);
  const [toast, setToast] = useState<{ kind: "ok" | "err"; text: string } | null>(null);

  const showToast = (kind: "ok" | "err", text: string) => {
    setToast({ kind, text });
    window.clearTimeout((showToast as unknown as { t?: number }).t);
    (showToast as unknown as { t?: number }).t = window.setTimeout(() => setToast(null), 6000);
  };

  useEffect(() => {
    api
      .appInfo()
      .then(setInfo)
      .catch((e) => showToast("err", errText(e)));
    api
      .supportedBrands()
      .then(setBrands)
      .catch(() => undefined);
  }, []);

  const current = TABS.find((t) => t.id === tab)!;

  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          ScalePlex
          <small>Tauri v2 · Rust</small>
        </div>
        {TABS.map((t) => (
          <button
            key={t.id}
            className={`nav-item ${tab === t.id ? "active" : ""}`}
            onClick={() => setTab(t.id)}
          >
            <span style={{ width: 16, textAlign: "center" }}>{t.icon}</span>
            {t.label}
          </button>
        ))}
        <div className="foot">
          {info ? (
            <>
              v{info.version}
              <br />
              {info.dataDir}
            </>
          ) : (
            "未连接后端"
          )}
        </div>
      </aside>

      <div className="main">
        <div className="topbar">
          <h1>{current.label}</h1>
          <div className="meta">
            {info ? `后端 Rust · 数据目录 ${info.dataDir}` : "正在连接…"}
          </div>
        </div>
        <div className="content">
          {tab === "devices" && <DevicesView brands={brands} toast={showToast} />}
          {tab === "plus" && <PlusView toast={showToast} />}
          {tab === "trades" && <TradesView toast={showToast} />}
          {tab === "firmware" && <FirmwareView toast={showToast} />}
          {tab === "labels" && <LabelView toast={showToast} />}
          {tab === "capture" && <CaptureView toast={showToast} />}
          {tab === "logs" && <LogsView toast={showToast} />}
        </div>
      </div>

      {toast && <div className={`toast ${toast.kind}`}>{toast.text}</div>}
    </div>
  );
}
