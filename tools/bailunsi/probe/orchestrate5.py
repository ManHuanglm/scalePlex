#!/usr/bin/env python3
"""交互式协议代理：MUABLS.exe(loopback) <-> 假秤 <-> 真秤 .75 的控制帧。

安全红线：
- 只把「控制帧」（不含 PLU 明文数据）转发给 192.168.0.75:5002 获取真实应答；
- 任何含 PLU 数据的帧一律本地记录 + 伪造 ACK，绝不转发到实体秤；
- 因此现场秤只会收到握手/控制帧，PLU 表零改动。
"""
import json
import os
import socket
import subprocess
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "capture6.jsonl")
REAL_IP = "192.168.0.75"
REAL_PORT = 5002
FALLBACK_ACK = bytes.fromhex("0300000000000a90a10000000000003b040010")
PLU_MARKERS = [b"Tomatoes", b"Apples", b"Pears", b"1001", b"1002", b"1003"]


def asciis(b):
    return "".join(chr(c) if 32 <= c < 127 else "." for c in b)


class Rec:
    def __init__(self, p):
        open(p, "w", encoding="utf-8").close()
        self.p = p
        self.lock = threading.Lock()
        self.n = 0

    def add(self, tag, d, note=""):
        if not d:
            return
        r = {"ts": time.strftime("%H:%M:%S") + f".{int(time.time()*1000)%1000:03d}",
             "tag": tag, "len": len(d), "hex": d.hex(), "ascii": asciis(d), "note": note}
        with self.lock:
            self.n += 1
            with open(self.p, "a", encoding="utf-8") as f:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"  [{tag}] {len(d)}B {asciis(d[:70])} {note}", flush=True)


def is_plu_data(d):
    return any(m in d for m in PLU_MARKERS)


def proxy(rec, stop):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("127.0.0.2", REAL_PORT))
    s.settimeout(0.15)
    real = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    real.settimeout(0.9)
    last_ack = FALLBACK_ACK
    forwarded = 0

    while not stop.is_set():
        try:
            d, a = s.recvfrom(16384)
        except socket.timeout:
            continue
        plu = is_plu_data(d)
        rec.add("SDK->SCALE", d, "[PLU-DATA: LOCAL ONLY]" if plu else "[CTRL: forward to real]")
        if plu:
            s.sendto(last_ack, a)
            continue
        # 控制帧：转发给真秤取真实应答
        try:
            real.sendto(d, (REAL_IP, REAL_PORT))
            ans, _ = real.recvfrom(4096)
            rec.add("REAL->ACK", ans, f"[real scale reply #{forwarded+1}]")
            last_ack = ans
            forwarded += 1
        except socket.timeout:
            rec.add("REAL->ACK", b"", "[no reply, fallback]")
        s.sendto(last_ack, a)
    s.close(); real.close()
    print(f"forwarded control frames to real scale: {forwarded}", flush=True)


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
    t = threading.Thread(target=proxy, args=(rec, stop), daemon=True)
    t.start()

    deadline = time.time() + 26
    while time.time() < deadline:
        time.sleep(0.3)
        if m.poll() is not None:
            print("MUABLS exited", flush=True)
            break
    print("\n=== BLSConfig.ini ===", flush=True)
    print(open(ini, "rb").read().decode("gbk", errors="replace"), flush=True)
    if m.poll() is None:
        subprocess.run(["taskkill", "/PID", str(m.pid), "/F"], capture_output=True)
    stop.set(); t.join(timeout=2)

    rows = [json.loads(l) for l in open(OUT, encoding="utf-8") if l.strip()]
    print(f"\n=== CAPTURED {len(rows)} records ===", flush=True)
    for i, r in enumerate(rows[:80]):
        print(f"  #{i+1} [{r['tag']}] {r['len']}B {r['note']}", flush=True)
        print(f"    HEX {r['hex'][:300]}", flush=True)
        print(f"    ASC {r['ascii'][:120]}", flush=True)


if __name__ == "__main__":
    main()
