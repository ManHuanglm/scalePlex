#!/usr/bin/env python3
"""让 MUABLS.exe 的 UDP 5002 与假秤共存：
MUABLS bind 0.0.0.0:5002 等回包；假秤 bind 127.0.0.2:5002（更具体地址 + SO_REUSEADDR）
接收发往 127.0.0.2 的数据帧。BLSConfig.ini 的 IP 指向 127.0.0.2。
零风险：全程 loopback，绝不接触现场实体秤。
"""
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "capture3.jsonl")
OTHER_PORTS = [1111, 2000, 3000, 3001, 4000, 4001, 5001, 6000, 7000, 8000, 8080, 9000, 9100, 9999, 10001]


def asciis(b):
    return "".join(chr(c) if 32 <= c < 127 else "." for c in b)


class Recorder:
    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        self.n = 0
        open(path, "w", encoding="utf-8").close()

    def add(self, tag, src, data):
        if not data:
            return
        row = {"ts": time.strftime("%H:%M:%S") + f".{int(time.time()*1000)%1000:03d}",
               "tag": tag, "src": src, "len": len(data),
               "hex": data.hex(), "ascii": asciis(data)}
        with self.lock:
            self.n += 1
            with open(self.path, "a", encoding="utf-8") as f:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
        print(f"FRAME {row['ts']} [{tag}] <- {src} {len(data)}B {asciis(data[:90])}", flush=True)


def udp_bind(ip, port, rec, stop):
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((ip, port))
        s.settimeout(0.3)
        print(f"UDP BOUND {ip}:{port}", flush=True)
    except OSError as e:
        print(f"UDP BIND FAILED {ip}:{port}: {e}", flush=True)
        return
    while not stop.is_set():
        try:
            d, addr = s.recvfrom(8192)
            rec.add(f"UDP:{ip}:{port}", f"{addr[0]}:{addr[1]}", d)
        except socket.timeout:
            pass
    s.close()


def tcp_bind(ip, port, rec, stop):
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((ip, port))
        s.listen(8)
        s.settimeout(0.3)
    except OSError:
        return
    conns = []
    while not stop.is_set():
        try:
            c, a = s.accept()
            c.settimeout(0.3)
            conns.append((c, a))
            print(f"TCP ACCEPT {ip}:{port} <- {a}", flush=True)
        except socket.timeout:
            pass
        except OSError:
            break
        for c, a in list(conns):
            try:
                d = c.recv(8192)
                if d:
                    rec.add(f"TCP:{ip}:{port}", f"{a[0]}:{a[1]}", d)
                else:
                    conns.remove((c, a)); c.close()
            except socket.timeout:
                pass
            except OSError:
                try: conns.remove((c, a)); c.close()
                except (ValueError, OSError): pass
    for c, _ in conns: c.close()
    s.close()


def netstat_for(pid):
    res = []
    for proto in ("tcp", "udp"):
        r = subprocess.run(["netstat", "-ano", "-p", proto], capture_output=True)
        for l in r.stdout.decode("gbk", errors="replace").splitlines():
            parts = l.strip().split()
            if parts and parts[-1] == str(pid):
                res.append(f"[{proto}] {l.strip()}")
    return res


def main():
    # 1) 配置指向 127.0.0.2
    ini = os.path.join(HERE, "BLSConfig.ini")
    open(ini, "wb").write(
        "[SETTING]\r\nIPAddress=127.0.0.2\r\n[RESULT]\r\nResult =1\r\nMessage=\r\n".encode("gbk"))
    print("BLSConfig.ini -> 127.0.0.2", flush=True)

    rec = Recorder(OUT)
    stop = threading.Event()
    threads = []
    # 关键：与 MUABLS 的 0.0.0.0:5002 共存的特定地址绑定
    for ip, port in [("127.0.0.2", 5002), ("0.0.0.0", 5002)]:
        t = threading.Thread(target=udp_bind, args=(ip, port, rec, stop), daemon=True)
        t.start(); threads.append(t)
    for p in OTHER_PORTS:
        for fn, ip in ((udp_bind, "0.0.0.0"), (tcp_bind, "0.0.0.0")):
            t = threading.Thread(target=fn, args=(ip, p, rec, stop), daemon=True)
            t.start(); threads.append(t)
    time.sleep(1.2)

    # 2) 启动官方 SDK
    m = subprocess.Popen([os.path.join(HERE, "MUABLS.exe")], cwd=HERE)
    print(f"MUABLS pid={m.pid}", flush=True)

    seen = set()
    deadline = time.time() + 14
    while time.time() < deadline:
        for l in netstat_for(m.pid):
            if l not in seen:
                seen.add(l); print(l, flush=True)
        time.sleep(0.25)

    print("\n=== BLSConfig.ini result ===", flush=True)
    print(open(ini, "rb").read().decode("gbk", errors="replace"), flush=True)

    subprocess.run(["taskkill", "/PID", str(m.pid), "/F"], capture_output=True)
    stop.set()
    for t in threads: t.join(timeout=1)

    rows = [json.loads(l) for l in open(OUT, encoding="utf-8") if l.strip()]
    print(f"\n=== CAPTURED {len(rows)} frames ===", flush=True)
    for r in rows[:40]:
        print(f"  {r['ts']} [{r['tag']}] <- {r['src']} {r['len']}B", flush=True)
        print(f"    HEX {r['hex'][:200]}", flush=True)
        print(f"    ASC {r['ascii'][:120]}", flush=True)


if __name__ == "__main__":
    main()
