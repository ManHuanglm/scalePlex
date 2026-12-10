#!/usr/bin/env python3
"""用真秤 .75 的真实 ACK 回给本地 MUABLS.exe，诱使其发出完整的 PLU 下发帧序列。
所有流量都在 loopback，绝不向实体秤下发任何 PLU 数据。
"""
import json
import os
import socket
import subprocess
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "capture5.jsonl")
ACK = bytes.fromhex("0300000000000a90a10000000000003b040010")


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
        print(f"FRAME #{self.n} [{tag}] <- {src} {len(d)}B {asciis(d[:64])}", flush=True)


def responder(ip, rec, stop):
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((ip, 5002))
        s.settimeout(0.2)
        print(f"  BOUND {ip}:5002", flush=True)
    except OSError as e:
        print(f"  BIND FAILED {ip}:5002: {e}", flush=True)
        return
    while not stop.is_set():
        try:
            d, a = s.recvfrom(16384)
            rec.add(f"UDP:{ip}:5002", f"{a[0]}:{a[1]}", d)
            # 回真秤 ACK，让 SDK 进入下一阶段
            s.sendto(ACK, a)
        except socket.timeout:
            pass
    s.close()


def main():
    ini = os.path.join(HERE, "BLSConfig.ini")
    open(ini, "wb").write(
        "[SETTING]\r\nIPAddress=127.0.0.2\r\n"
        "[RESULT]\r\nResult =1\r\nMessage=\r\n".encode("gbk"))
    rec = Rec(OUT)
    stop = threading.Event()

    m = subprocess.Popen([os.path.join(HERE, "MUABLS.exe")], cwd=HERE)
    print(f"MUABLS pid={m.pid}", flush=True)
    time.sleep(0.35)
    threads = []
    t = threading.Thread(target=responder, args=("127.0.0.2", rec, stop), daemon=True)
    t.start(); threads.append(t)

    deadline = time.time() + 22
    while time.time() < deadline:
        time.sleep(0.3)
        if m.poll() is not None:
            print("MUABLS exited early", flush=True)
            break

    print("\n=== BLSConfig.ini ===", flush=True)
    print(open(ini, "rb").read().decode("gbk", errors="replace"), flush=True)
    if m.poll() is None:
        subprocess.run(["taskkill", "/PID", str(m.pid), "/F"], capture_output=True)
    stop.set()
    for t in threads: t.join(timeout=1)

    rows = [json.loads(l) for l in open(OUT, encoding="utf-8") if l.strip()]
    print(f"\n=== CAPTURED {len(rows)} frames ===", flush=True)
    for i, r in enumerate(rows[:60]):
        print(f"  #{i+1} [{r['tag']}] {r['len']}B", flush=True)
        print(f"    HEX {r['hex'][:260]}", flush=True)
        print(f"    ASC {r['ascii'][:100]}", flush=True)


if __name__ == "__main__":
    main()
