#!/usr/bin/env python3
"""顺序反转：先启动 MUABLS（它 bind 0.0.0.0:5002），
再由假秤以 127.0.0.2/127.0.0.3:5002 更具体地址 SO_REUSEADDR 共存接收。"""
import json
import os
import socket
import subprocess
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "capture4.jsonl")


def asciis(b):
    return "".join(chr(c) if 32 <= c < 127 else "." for c in b)


class Rec:
    def __init__(self, p):
        open(p, "w", encoding="utf-8").close()
        self.p = p
        self.lock = threading.Lock()
        self.n = 0

    def add(self, tag, src, d):
        if not d:
            return
        r = {"ts": time.strftime("%H:%M:%S") + f".{int(time.time()*1000)%1000:03d}",
             "tag": tag, "src": src, "len": len(d), "hex": d.hex(), "ascii": asciis(d)}
        with self.lock:
            self.n += 1
            with open(self.p, "a", encoding="utf-8") as f:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"FRAME [{tag}] <- {src} {len(d)}B {asciis(d[:90])}", flush=True)


def udp_listener(ip, port, rec, stop):
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((ip, port))
        s.settimeout(0.25)
        print(f"  UDP BOUND {ip}:{port}", flush=True)
    except OSError as e:
        print(f"  UDP BIND FAILED {ip}:{port}: {e}", flush=True)
        return
    while not stop.is_set():
        try:
            d, a = s.recvfrom(8192)
            rec.add(f"UDP:{ip}:{port}", f"{a[0]}:{a[1]}", d)
        except socket.timeout:
            pass
    s.close()


def netstat_for(pid):
    out = []
    for proto in ("tcp", "udp"):
        r = subprocess.run(["netstat", "-ano", "-p", proto], capture_output=True)
        for l in r.stdout.decode("gbk", errors="replace").splitlines():
            parts = l.strip().split()
            if parts and parts[-1] == str(pid):
                out.append(f"[{proto}] {l.strip()}")
    return out


def main():
    ini = os.path.join(HERE, "BLSConfig.ini")
    # 多个 IP 让 SDK 逐个尝试，扩大抓包时间窗口
    open(ini, "wb").write(
        "[SETTING]\r\nIPAddress=127.0.0.2,127.0.0.3,127.0.0.4\r\n"
        "[RESULT]\r\nResult =1\r\nMessage=\r\n".encode("gbk"))
    rec = Rec(OUT)
    stop = threading.Event()

    m = subprocess.Popen([os.path.join(HERE, "MUABLS.exe")], cwd=HERE)
    print(f"MUABLS pid={m.pid} (started first, should bind 0.0.0.0:5002)", flush=True)

    # 等关键 bind 完成
    time.sleep(0.4)
    threads = []
    for ip in ("127.0.0.2", "127.0.0.3", "127.0.0.4"):
        t = threading.Thread(target=udp_listener, args=(ip, 5002, rec, stop), daemon=True)
        t.start(); threads.append(t)
    # 其他端口也监听（不占 0.0.0.0:5002）
    for p in (1111, 3000, 3001, 4001, 5001, 6000, 9000, 10001):
        t = threading.Thread(target=udp_listener, args=("0.0.0.0", p, rec, stop), daemon=True)
        t.start(); threads.append(t)

    seen = set()
    deadline = time.time() + 16
    while time.time() < deadline:
        for l in netstat_for(m.pid):
            if l not in seen:
                seen.add(l); print(l, flush=True)
        time.sleep(0.2)

    print("\n=== BLSConfig.ini ===", flush=True)
    print(open(ini, "rb").read().decode("gbk", errors="replace"), flush=True)
    subprocess.run(["taskkill", "/PID", str(m.pid), "/F"], capture_output=True)
    stop.set()
    for t in threads: t.join(timeout=1)

    rows = [json.loads(l) for l in open(OUT, encoding="utf-8") if l.strip()]
    print(f"\n=== CAPTURED {len(rows)} frames ===", flush=True)
    for r in rows[:40]:
        print(f"  [{r['tag']}] <- {r['src']} {r['len']}B\n    HEX {r['hex'][:220]}\n    ASC {r['ascii'][:140]}", flush=True)


if __name__ == "__main__":
    main()
