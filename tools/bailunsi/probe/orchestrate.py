#!/usr/bin/env python3
"""编排：假秤让出 5002，运行官方 MUABLS.exe，高频轮询其连接/监听端口并汇总抓帧。"""
import json
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
PORTS = "1111,2000,2020,2305,3000,3001,4000,4001,5001,5438,6000,7000,8000,8080,9000,9100,9999,10001,12345"
OUT = os.path.join(HERE, "capture2.jsonl")


def netstat_lines(proto, pid):
    r = subprocess.run(["netstat", "-ano", "-p", proto], capture_output=True)
    txt = r.stdout.decode("gbk", errors="replace")
    out = []
    for l in txt.splitlines():
        parts = l.strip().split()
        if parts and parts[-1] == str(pid):
            out.append(l.strip())
    return out


def main():
    # 干净起点
    open(OUT, "w", encoding="utf-8").close()
    cap = subprocess.Popen(
        [sys.executable, os.path.join(HERE, "fake_scale.py"),
         "--duration", "28", "--ports", PORTS, "--out", OUT, "--ack", ""],
        cwd=os.path.dirname(HERE), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    time.sleep(1.5)
    m = subprocess.Popen([os.path.join(HERE, "MUABLS.exe")], cwd=HERE)
    print(f"MUABLS pid={m.pid}", flush=True)

    seen = set()
    deadline = time.time() + 14
    while time.time() < deadline:
        for proto in ("tcp", "udp"):
            for l in netstat_lines(proto, m.pid):
                if l not in seen:
                    seen.add(l)
                    print(f"[{proto}] {l}", flush=True)
        time.sleep(0.25)

    print("\n=== BLSConfig.ini after run ===", flush=True)
    try:
        print(open(os.path.join(HERE, "BLSConfig.ini"), "rb").read().decode("gbk", errors="replace"), flush=True)
    except Exception as e:
        print("read err", e, flush=True)

    # 结束测试进程（仅本轮启动的）
    subprocess.run(["taskkill", "/PID", str(m.pid), "/F"], capture_output=True)
    try:
        cap.wait(timeout=20)
    except subprocess.TimeoutExpired:
        cap.kill()
    out = cap.stdout.read() if cap.stdout else ""
    print("\n=== fake scale output (tail) ===", flush=True)
    print("\n".join(out.splitlines()[-15:]), flush=True)

    print("\n=== captured frames ===", flush=True)
    rows = [json.loads(l) for l in open(OUT, encoding="utf-8") if l.strip()]
    print("count", len(rows), flush=True)
    for r in rows[:30]:
        print(f"  {r['ts']} {r['proto']}:{r['bind_port']} <- {r['src']} {r['length']}B "
              f"{r['ascii'][:80]} | {r['hex'][:80]}", flush=True)


if __name__ == "__main__":
    main()
