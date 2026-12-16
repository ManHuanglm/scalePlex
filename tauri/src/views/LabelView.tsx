import { useEffect, useState } from "react";
import { api } from "../api";
import type { LabelElement, LabelTemplate } from "../types";
import { errText, type ToastFn } from "../util";

const KINDS: { id: string; label: string }[] = [
  { id: "text", label: "自由文本" },
  { id: "pluNo", label: "货号" },
  { id: "name", label: "品名" },
  { id: "unitPrice", label: "单价" },
  { id: "weight", label: "重量" },
  { id: "totalPrice", label: "合计金额" },
  { id: "barcode", label: "条码" },
  { id: "qrcode", label: "二维码" },
  { id: "shape", label: "线框" },
];

const SAMPLE: Record<string, string> = {
  pluNo: "0001",
  name: "鲜肉（示例商品）",
  unitPrice: "19.90 元/500g",
  weight: "0.500 kg",
  totalPrice: "9.95 元",
  barcode: "2690123456789",
};

const EMPTY: LabelTemplate = { id: 0, name: "", widthMm: 40, heightMm: 30, elements: [], note: "" };

function Preview({ tpl }: { tpl: LabelTemplate }) {
  const wmm = tpl.widthMm || 40;
  const hmm = tpl.heightMm || 30;
  const scale = Math.max(2, Math.min(9, Math.min(480 / wmm, 360 / hmm)));
  const W = wmm * scale;
  const H = hmm * scale;
  return (
    <div
      className="label-preview"
      style={{ width: W, height: H, position: "relative", background: "#fff", border: "1px solid #cbd5e1", overflow: "hidden" }}
    >
      {(tpl.elements || []).map((el, idx) => {
        const left = (el.x || 0) * scale;
        const top = (el.y || 0) * scale;
        const w = (el.width || 20) * scale;
        const h = (el.height || 5) * scale;
        const style: React.CSSProperties = {
          position: "absolute",
          left,
          top,
          width: w,
          height: h,
          overflow: "hidden",
        };
        if (el.kind === "barcode") {
          return (
            <div key={idx} style={{ ...style }}>
              <div
                style={{
                  height: Math.max(6, h - 12),
                  background:
                    "repeating-linear-gradient(90deg, #111 0 2px, transparent 2px 4px, #111 4px 5px, transparent 5px 8px, #111 8px 11px, transparent 11px 13px)",
                }}
              />
              <div style={{ fontSize: Math.max(7, Math.min(11, h * 0.22)), textAlign: "center", fontFamily: "monospace" }}>
                {SAMPLE.barcode}
              </div>
            </div>
          );
        }
        if (el.kind === "qrcode") {
          return (
            <div
              key={idx}
              style={{
                ...style,
                background:
                  "repeating-conic-gradient(#111 0% 25%, #fff 0% 50%) 0 0 / 12px 12px",
                border: "2px solid #111",
              }}
            />
          );
        }
        if (el.kind === "shape") {
          return <div key={idx} style={{ ...style, border: "1px solid #111" }} />;
        }
        const text = el.kind === "text" ? el.text || "文本" : SAMPLE[el.kind] || "";
        return (
          <div
            key={idx}
            style={{
              ...style,
              fontSize: Math.max(7, (el.fontSize || 3) * scale),
              lineHeight: 1.05,
              fontWeight: el.bold ? 700 : 400,
              textAlign: (el.align as "left" | "center" | "right") || "left",
              whiteSpace: "nowrap",
            }}
          >
            {text}
          </div>
        );
      })}
    </div>
  );
}

export default function LabelView({ toast }: { toast: ToastFn }) {
  const [list, setList] = useState<LabelTemplate[]>([]);
  const [editing, setEditing] = useState<LabelTemplate | null>(null);
  const [busy, setBusy] = useState(false);

  const load = async () => {
    try {
      setList(await api.listLabelTemplates());
    } catch (e) {
      toast("err", errText(e));
    }
  };
  useEffect(() => {
    void load();
  }, []);

  const updateEl = (i: number, patch: Partial<LabelElement>) => {
    if (!editing) return;
    const els = (editing.elements || []).map((e, idx) => (idx === i ? { ...e, ...patch } : e));
    setEditing({ ...editing, elements: els });
  };

  const addEl = (kind: string) => {
    if (!editing) return;
    const el: LabelElement = {
      id: `e${Date.now()}`,
      kind,
      x: 2,
      y: Math.min((editing.elements || []).length * 4 + 2, (editing.heightMm || 30) - 6),
      width: 20,
      height: kind === "barcode" ? 12 : kind === "qrcode" ? 12 : 5,
      fontSize: 3,
      text: kind === "text" ? "文本" : "",
      align: "left",
      bold: false,
    };
    setEditing({ ...editing, elements: [...(editing.elements || []), el] });
  };

  const save = async () => {
    if (!editing) return;
    if (!editing.name.trim()) {
      toast("err", "请填写模板名称");
      return;
    }
    setBusy(true);
    try {
      const id = await api.saveLabelTemplate(editing);
      toast("ok", `标签模板已保存（#${id}）`);
      setEditing(null);
      await load();
    } catch (e) {
      toast("err", errText(e));
    } finally {
      setBusy(false);
    }
  };

  const remove = async (t: LabelTemplate) => {
    if (!t.id) return;
    if (!confirm(`确定删除标签模板「${t.name}」？`)) return;
    try {
      await api.deleteLabelTemplate(t.id);
      await load();
    } catch (e) {
      toast("err", errText(e));
    }
  };

  return (
    <>
      <div className="card">
        <div className="row">
          <button className="btn primary" onClick={() => setEditing({ ...EMPTY, elements: [] })}>
            ＋ 新建标签模板
          </button>
          <span className="meta" style={{ color: "var(--muted)" }}>
            本地标签设计器：画布按毫米定位，可放置品名/单价/重量/条码等字段（模板保存在本地库）
          </span>
        </div>
      </div>

      {editing && (
        <div className="card">
          <h2>{editing.id ? `编辑模板 #${editing.id}` : "新建模板"}</h2>
          <div className="form-grid">
            <div className="field">
              <label>模板名称</label>
              <input value={editing.name} onChange={(e) => setEditing({ ...editing, name: e.target.value })} placeholder="如 40x30 生鲜标" />
            </div>
            <div className="field">
              <label>宽 (mm)</label>
              <input
                type="number"
                value={editing.widthMm ?? 40}
                onChange={(e) => setEditing({ ...editing, widthMm: Number(e.target.value) || 40 })}
              />
            </div>
            <div className="field">
              <label>高 (mm)</label>
              <input
                type="number"
                value={editing.heightMm ?? 30}
                onChange={(e) => setEditing({ ...editing, heightMm: Number(e.target.value) || 30 })}
              />
            </div>
            <div className="field">
              <label>备注</label>
              <input value={editing.note || ""} onChange={(e) => setEditing({ ...editing, note: e.target.value })} />
            </div>
          </div>

          <div className="label-editor-grid" style={{ marginTop: 12 }}>
            <div>
              <div className="row" style={{ marginBottom: 6 }}>
                <b>元素（{editing.elements?.length ?? 0}）</b>
                {KINDS.map((k) => (
                  <button key={k.id} className="btn small" onClick={() => addEl(k.id)}>
                    ＋{k.label}
                  </button>
                ))}
              </div>
              <div style={{ maxHeight: 300, overflow: "auto" }}>
                <table>
                  <thead>
                    <tr>
                      <th>类型</th>
                      <th className="num">X</th>
                      <th className="num">Y</th>
                      <th className="num">宽</th>
                      <th className="num">高</th>
                      <th className="num">字号</th>
                      <th>文本 / 对齐</th>
                      <th />
                    </tr>
                  </thead>
                  <tbody>
                    {(editing.elements || []).map((el, i) => (
                      <tr key={el.id || i}>
                        <td>
                          <select value={el.kind} onChange={(e) => updateEl(i, { kind: e.target.value })}>
                            {KINDS.map((k) => (
                              <option key={k.id} value={k.id}>
                                {k.label}
                              </option>
                            ))}
                          </select>
                        </td>
                        {(["x", "y", "width", "height", "fontSize"] as const).map((f) => (
                          <td key={f} className="num">
                            <input
                              type="number"
                              step="0.5"
                              style={{ width: 52 }}
                              value={el[f] ?? 0}
                              onChange={(e) => updateEl(i, { [f]: Number(e.target.value) || 0 })}
                            />
                          </td>
                        ))}
                        <td>
                          <div className="row" style={{ gap: 4 }}>
                            {el.kind === "text" && (
                              <input
                                style={{ width: 88 }}
                                value={el.text || ""}
                                onChange={(e) => updateEl(i, { text: e.target.value })}
                              />
                            )}
                            <select value={el.align || "left"} onChange={(e) => updateEl(i, { align: e.target.value })}>
                              <option value="left">左</option>
                              <option value="center">中</option>
                              <option value="right">右</option>
                            </select>
                            <input
                              type="checkbox"
                              checked={!!el.bold}
                              title="加粗"
                              onChange={(e) => updateEl(i, { bold: e.target.checked })}
                            />
                          </div>
                        </td>
                        <td>
                          <button
                            className="btn small danger"
                            onClick={() =>
                              setEditing({
                                ...editing,
                                elements: (editing.elements || []).filter((_, idx) => idx !== i),
                              })
                            }
                          >
                            删
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <div className="row" style={{ marginTop: 10 }}>
                <button className="btn primary" disabled={busy} onClick={save}>
                  保存模板
                </button>
                <button className="btn" disabled={busy} onClick={() => setEditing(null)}>
                  取消
                </button>
              </div>
            </div>
            <div>
              <h2 style={{ marginTop: 0 }}>预览（{editing.widthMm}×{editing.heightMm} mm）</h2>
              <Preview tpl={editing} />
              <div className="meta" style={{ marginTop: 6, color: "var(--muted)", fontSize: 11.5 }}>
                示例数据仅为预览；实际打印/下发模板元素由驱动层按机型转换。
              </div>
            </div>
          </div>
        </div>
      )}

      <div className="card">
        <h2>已保存的标签模板（{list.length}）</h2>
        {list.length === 0 ? (
          <div className="empty">暂无标签模板，点「新建标签模板」开始设计</div>
        ) : (
          <table>
            <thead>
              <tr>
                <th className="num">#</th>
                <th>名称</th>
                <th className="num">尺寸</th>
                <th className="num">元素数</th>
                <th>备注</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {list.map((t) => (
                <tr key={t.id}>
                  <td className="num mono">{t.id}</td>
                  <td>
                    <b>{t.name}</b>
                  </td>
                  <td className="num">
                    {t.widthMm}×{t.heightMm} mm
                  </td>
                  <td className="num">{t.elements?.length ?? 0}</td>
                  <td>{t.note || "-"}</td>
                  <td>
                    <div className="row" style={{ gap: 4 }}>
                      <button className="btn small" onClick={() => setEditing({ ...t, elements: [...(t.elements || [])] })}>
                        编辑/预览
                      </button>
                      <button className="btn small danger" onClick={() => remove(t)}>
                        删除
                      </button>
                    </div>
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
