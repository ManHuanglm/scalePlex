"""枚举 blcDevice.tlb 关键接口的方法与参数（离线解析，不注册 COM）。"""
import comtypes.typeinfo as ti
import sys

TLB = r"E:\code\code\scalep\scalePlex\tools\bailunsi\blcDevice_typelib.bin"

TARGETS = [
    "ITInterfaceBase", "ITPLU", "ITReceipt", "ITReport",
    "ITDayRe", "ITHourRe", "ITWeekRe", "ITMonthRe",
    "ITBuRe", "ITZuRe", "ITTotalRe", "ITDanRe", "ITUpRe", "ITLinRe",
    "ITXcLabel", "ITConfig", "ITTaretable", "ITHotKey", "ITDepartment", "ITDefBarCode",
]


def typestr(desc):
    k = desc.vt
    m = {
        0: "EMPTY", 1: "NULL", 2: "I2", 3: "I4", 4: "R4", 5: "R8", 6: "CY", 7: "DATE",
        8: "BSTR", 9: "IDISPATCH", 10: "ERROR", 11: "BOOL", 12: "VARIANT", 13: "IUNKNOWN",
        14: "DECIMAL", 16: "I1", 17: "UI1", 18: "UI2", 19: "UI4", 20: "I8", 21: "UI8",
        22: "INT", 23: "UINT", 24: "VOID", 25: "HRESULT", 26: "PTR",
    }
    name = m.get(k, f"vt{k}")
    if k == 26:
        try:
            return typestr(desc._.lptdesc.contents) + "*"
        except Exception:
            return "PTR"
    return name


def describe(tinfo, name):
    print(f"\n{'='*76}\n{name}  ({tinfo.GetTypeAttr().cFuncs} members)\n{'='*76}")
    ta = tinfo.GetTypeAttr()
    nfun = ta.cFuncs
    tinfo.ReleaseTypeAttr(ta)
    for j in range(nfun):
        try:
            fd = tinfo.GetFuncDesc(j)
        except Exception as e:
            print(f"  [{j}] <err {e}>")
            continue
        try:
            names = tinfo.GetDocumentation(fd.memid)
            fname = names[0] if names else f"?{j}"
        except Exception:
            fname = f"?{j}"
        kind = {
            1: "METHOD", 2: "PROPERTYGET", 4: "PROPERTYPUT", 8: "PROPERTYPUTREF",
        }.get(fd.invkind, str(fd.invkind))
        params = []
        for k in range(fd.cParams):
            p = fd.lprgelemdescParam[k]
            pn = f"p{k}"
            try:
                wf = p._.paramdesc.wParamFlags
                flag = "retval" if (wf & 0x08) else ("in" if (wf & 0x01) else ("out" if (wf & 0x02) else ""))
            except Exception:
                flag = ""
            params.append(f"{pn}:{typestr(p.tdesc)}{'['+flag+']' if flag else ''}")
        ret = typestr(fd.elemdescFunc.tdesc)
        print(f"  [{fd.memid:4d}] {kind:12s} {fname}({', '.join(params)}) -> {ret}")
        tinfo.ReleaseFuncDesc(fd)


def main():
    lib = ti.LoadTypeLibEx(TLB)
    idx = {}
    for i in range(lib.GetTypeInfoCount()):
        nm = lib.GetDocumentation(i)[0]
        idx[nm] = i
    want = sys.argv[1:] or TARGETS
    for nm in want:
        if nm not in idx:
            print(f"!! {nm} not found")
            continue
        describe(lib.GetTypeInfo(idx[nm]), nm)


if __name__ == "__main__":
    main()
