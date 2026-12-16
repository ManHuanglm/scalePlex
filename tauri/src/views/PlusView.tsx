import { useEffect, useRef, useState } from "react";
import { api } from "../api";
import type { PluItem, ScaleDevice, SnapshotMeta } from "../types";
import { errText, yuan, type ToastFn } from "../util";

interface Draft {
  pluNo: number;
  name: string;
  priceYuan: string;
  weightFlag: number;
  eanCode: string;
  usedByDate: number;
}

const EMPTY: Draft = {
  pluNo: 1,
  name: "",
  priceYuan: "0.00",
  weightFlag: 0,
  eanCode: "",
  usedByDate: 0,
};

export default function PlusView({ toast }: { toast: ToastFn }) {
  const [plus, setPlus] = useState<PluItem[]>([]);
  const [devices, setDevices] = useState<ScaleDevice[]>([]);
  const [draft, setDraft] = useState<Draft | null>(null);
  const [target, setTarget] = useState<number>(0);
  const [busy, setBusy] = useState(false);
  const [snapshots, setSnapshots] = useState<SnapshotMeta[]>([]);
  const fileRef = useRef<HTMLInputElement | null>(null);

  const load = async () => {
    try {
      const [p, d, snaps] = await Promise.all([
        api.listPlus(),
        api.listDevices(),
        api.listSnapshots(null).catch(() => [] as SnapshotMeta[]),
      ]);
      setPlus(p);
      setDevices(d);
      setSnapshots(snaps);
      if (!target && d.length) setTarget(d[0].id);
    } catch (e) {
      toast("err", errText(e));
    }
  };

  useEffect(() => {
    void load();
  }, []);

  const save = async () => {
    if (!draft) return;
    try {
      const price = Math.round(Number(draft.priceYuan || "0") * 100);
      await api.savePlu({
        pluNo: draft.pluNo,
        name: draft.name,
        unitPrice: price,
        weightFlag: draft.weightFlag,
        eanCode: draft.eanCode,
        usedByDate: draft.usedByDate,
      });
      toast("ok", `已保存 PLU ${draft.pluNo} ${draft.name}`);
      setDraft(null);
      await load();
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const remove = async (p: PluItem) => {
    if (!confirm(`确定删除 PLU ${p.pluNo}「${p.name ?? ""}」？`)) return;
    try {
      await api.deletePlu(p.pluNo);
      await load();
    } catch (e) {
      toast("err", errText(e));
    }
  };

  const download = async () => {
    if (!target) {
      toast("err", "没有可用设备，请先在「设备管理」添加");
      return;
    }
    setBusy(true);
    try {
      // 下发前自动保存秤端 PLU 快照（尽力而为：回收/保存失败不阻断下发）
      try {
        const up = await api.uploadPlu(target);
        if (up.items.length > 0) {
          await api.saveSnapshot(target, "下发前自动快照", up.items);
        }
      } catch {
        /* 机型不支持回收或当前离线，忽略 */
      }
      const rs = await api.downloadPlus([target]);
      const r = rs[0];
      const ok = r && r.result.failed === 0;
      toast(
        ok ? "ok" : "err",
        `${r?.deviceName || target}：成功 ${r?.result.success ?? 0}/${r?.result.total ?? 0}，校时=${r?.clock}${
          r?.result.errors?.[0] ? `\n${r.result.errors[0].message}` : ""
        }`,
      );
    } catch (e) {
      toast("err", errText(e));
    } finally {
      setBusy(false);
    }
  };

  const exportCsv = async () => {
    try {
      const csv = await api.exportPlusCsv();
      const stamp = new Date().toISOString().replace(/[-:T]/g, "").slice(0, 14);
      const path = await api.saveExportFile(`PLU_${stamp}.csv`, csv);
      toast("ok", `已导出 ${plus.length} 条 PLU 到：\n${path}`);
    } catch (e) {
      toast("err", `导出失败：${errText(e)}`);
    }
  };

  const importCsv = async (file: File) => {
    setBusy(true);
    try {
      const text = await file.text();
      const r = await api.importPlusCsv(text);
      toast(
        r.errors.length ? "err" : "ok",
        `导入完成：成功 ${r.ok} 条` + (r.errors.length ? `，失败 ${r.errors.length} 条\n${r.errors.slice(0, 5).join("\n")}` : ""),
      );
      await load();
    } catch (e) {
      toast("err", `导入失败：${errText(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const captureSnapshot = async () => {
    if (!target) {
      toast("err", "请先选择设备");
      return;
    }
    setBusy(true);
    try {
      const up = await api.uploadPlu(target);
      const id = await api.saveSnapshot(target, "手动回收快照", up.items);
      toast("ok", `已把秤端 ${up.items.length} 条 PLU 保存为快照 #${id}`);
      await load();
    } catch (e) {
      toast("err", `保存快照失败：${errText(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const restoreSnapshot = async (s: SnapshotMeta) => {
    if (!confirm(`确定把快照 #${s.id}（${s.pluCount} 条）恢复到本地 PLU 表？（同号覆盖）`)) return;
    try {
      const n = await api.restoreSnapshot(s.id);
      toast("ok", `已从快照 #${s.id} 恢复 ${n} 条 PLU 到本地`);
      await load();
    } catch (e) {
      toast("err", `恢复失败：${errText(e)}`);
    }
  };

  const fmtTime = (ts: number) => {
    const d = new Date(ts);
    const p = (n: number) => String(n).padStart(2, "0");
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
  };

  return (
    <>
      <div className="card">
        <div className="row">
          <button className="btn primary" onClick={() => setDraft({ ...EMPTY })}>
            ＋ 新增 PLU
          </button>
          <span style={{ marginLeft: 10 }}>下发到：</span>
          <select value={target} onChange={(e) => setTarget(Number(e.target.value))}>
            <option value={0}>（选择设备）</option>
            {devices.map((d) => (
              <option key={d.id} value={d.id}>
                {d.name}（{d.ip}:{d.port}）
              </option>
            ))}
          </select>
          <button className="btn primary" disabled={busy || plus.length === 0} onClick={download}>
            下发全部 PLU（{plus.length} 条）
          </button>
          <span style={{ width: 12 }} />
          <button className="btn" disabled={busy || plus.length === 0} onClick={exportCsv}>
            导出 CSV
          </button>
          <button className="btn" disabled={busy} onClick={() => fileRef.current?.click()}>
            导入 CSV
          </button>
          <input
            ref={fileRef}
            type="file"
            accept=".csv,text/csv"
            style={{ display: "none" }}
            onChange={(e) => {
              const f = e.target.files?.[0];
              if (f) void importCsv(f);
              e.target.value = "";
            }}
          />
          <span style={{ width: 12 }} />
          <button className="btn" disabled={busy || !target} onClick={captureSnapshot}>
            回收并保存快照
          </button>
        </div>
      </div>

      {draft && (
        <div className="card">
          <h2>商品资料</h2>
          <div className="form-grid">
            <div className="field">
              <label>PLU 号</label>
              <input
                type="number"
                value={draft.pluNo}
                onChange={(e) => setDraft({ ...draft, pluNo: Number(e.target.value) || 1 })}
              />
            </div>
            <div className="field">
              <label>品名</label>
              <input value={draft.name} onChange={(e) => setDraft({ ...draft, name: e.target.value })} />
            </div>
            <div className="field">
              <label>单价（元）</label>
              <input
                value={draft.priceYuan}
                onChange={(e) => setDraft({ ...draft, priceYuan: e.target.value })}
                placeholder="19.90"
              />
            </div>
            <div className="field">
              <label>称重方式</label>
              <select
                value={draft.weightFlag}
                onChange={(e) => setDraft({ ...draft, weightFlag: Number(e.target.value) })}
              >
                <option value={0}>计重</option>
                <option value={1}>计件</option>
              </select>
            </div>
            <div className="field">
              <label>条码（EAN，可空）</label>
              <input
                value={draft.eanCode}
                onChange={(e) => setDraft({ ...draft, eanCode: e.target.value })}
              />
            </div>
            <div className="field">
              <label>保质期（天）</label>
              <input
                type="number"
                value={draft.usedByDate}
                onChange={(e) => setDraft({ ...draft, usedByDate: Number(e.target.value) || 0 })}
              />
            </div>
          </div>
          <div className="row" style={{ marginTop: 12 }}>
            <button className="btn primary" onClick={save}>
              保存
            </button>
            <button className="btn" onClick={() => setDraft(null)}>
              取消
            </button>
          </div>
        </div>
      )}

      <div className="card">
        <table>
          <thead>
            <tr>
              <th className="num">PLU</th>
              <th>品名</th>
              <th className="num">单价（元）</th>
              <th>方式</th>
              <th>条码</th>
              <th className="num">保质期</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {plus.map((p) => (
              <tr key={p.pluNo}>
                <td className="num mono">{p.pluNo}</td>
                <td>{p.name || "-"}</td>
                <td className="num mono">{yuan(p.unitPrice)}</td>
                <td>{p.weightFlag === 1 ? "计件" : "计重"}</td>
                <td className="mono">{p.eanCode || "-"}</td>
                <td className="num">{p.usedByDate ?? 0}</td>
                <td>
                  <div className="row" style={{ gap: 4 }}>
                    <button
                      className="btn small"
                      onClick={() =>
                        setDraft({
                          pluNo: p.pluNo,
                          name: p.name ?? "",
                          priceYuan: yuan(p.unitPrice),
                          weightFlag: p.weightFlag ?? 0,
                          eanCode: p.eanCode ?? "",
                          usedByDate: p.usedByDate ?? 0,
                        })
                      }
                    >
                      编辑
                    </button>
                    <button className="btn small danger" onClick={() => remove(p)}>
                      删除
                    </button>
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {plus.length === 0 && <div className="empty">暂无商品，点「新增 PLU」开始编辑</div>}
      </div>

      <div className="card">
        <h2>秤端 PLU 快照（用于下发失败后回滚本地资料）</h2>
        {snapshots.length === 0 ? (
          <div className="empty">
            暂无快照。「下发」时会自动保存所选秤的快照，也可点上方「回收并保存快照」手动保存
          </div>
        ) : (
          <table>
            <thead>
              <tr>
                <th className="num">#</th>
                <th>设备</th>
                <th>时间</th>
                <th>说明</th>
                <th className="num">条数</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {snapshots.map((s) => (
                <tr key={s.id}>
                  <td className="num mono">{s.id}</td>
                  <td>{devices.find((d) => d.id === s.deviceId)?.name || `#${s.deviceId}`}</td>
                  <td className="mono">{fmtTime(s.ts)}</td>
                  <td>{s.reason || "-"}</td>
                  <td className="num">{s.pluCount}</td>
                  <td>
                    <button className="btn small" onClick={() => restoreSnapshot(s)}>
                      恢复到本地
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    </>
  );
}
