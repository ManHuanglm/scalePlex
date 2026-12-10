#!/usr/bin/env python3
"""自动试探 PLU 数据帧的 ACK 规则，让 MUABLS.exe 走完整条下发流程。
全程 loopback，不接触实体秤。检测到第二条 PLU(Apples) 即判定规则正确。
"""
import json
import os
import socket
import subprocess
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "capture7.jsonl")


def asciis(b):
    return "".join(chr(c) if 32 <= c < 127 else "." for c in b)


def make_ack(d, rule):
    """基于请求帧前 19 字节构造应答。"""
    a = bytearray(d[:19])
    if len(a) < 19:
        a = (a + bytearray(19))[:19]
    a[13] = 0
    a[14] = 0
    ctrl = d[8] == 0xA1
    if ctrl:
        a[15] = (d[15] - 3) & 0xFF
        return bytes(a)
    # 数据帧候选规则
    if rule == 0:
        a[15] = (d[15] - 3) & 0xFF
    elif rule == 1:
        a[16] = (d[16] - 3) & 0xFF
    elif rule == 2:
        a[15] = (d[16] - 3) & 0xFF
    elif rule == 3:
        a[15] = 0x9B                      # 0x9E - 3
    elif rule == 4:
        a[8] = 0xA1; a[15] = 0x3B        # 复用控制帧 ACK
    elif rule == 5:
        a[8] = 0x00; a[15] = 0x02; a[16] = 0x9B
    elif rule == 6:
        a = bytearray(d[:275])            # 等长回显，仅清 [13][14]
        a[13] = 0; a[14] = 0
    elif rule == 7:
        a[15] = 0x00; a[16] = 0x00
    return bytes(a)


def run_once(rule, seconds=9):
    ini = os.path.join(HERE, "BLSConfig.ini")
    open(ini, "wb").write(
        "[SETTING]\r\nIPAddress=127.0.0.2\r\n"
        "[RESULT]\r\nResult =1\r\nMessage=\r\n".encode("gbk"))
    frames = []
    stop = threading.Event()

    def proxy():
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("127.0.0.2", 5002))
        s.settimeout(0.15)
        while not stop.is_set():
            try:
                d, addr = s.recvfrom(16384)
            except socket.timeout:
                continue
            frames.append(d)
            s.sendto(make_ack(d, rule), addr)
        s.close()

    m = subprocess.Popen([os.path.join(HERE, "MUABLS.exe")], cwd=HERE)
    time.sleep(0.35)
    t = threading.Thread(target=proxy, daemon=True)
    t.start()
    deadline = time.time() + seconds
    while time.time() < deadline and m.poll() is None:
        time.sleep(0.2)
    if m.poll() is None:
        subprocess.run(["taskkill", "/PID", str(m.pid), "/F"], capture_output=True)
    stop.set(); t.join(timeout=1)
    return frames


def main():
    best = None
    for rule in range(8):
        frames = run_once(rule)
        plu_frames = [f for f in frames if b"Tomatoes" in f or b"Apples" in f or b"Pears" in f]
        has_apples = any(b"Apples" in f for f in frames)
        uniq = []
        for f in frames:
            if f not in uniq: uniq.append(f)
        print(f"rule={rule}: frames={len(frames)} unique={len(uniq)} "
              f"plu={len(plu_frames)} apples={has_apples} "
              f"lengths={sorted(set(len(f) for f in frames))}", flush=True)
        if has_apples or (len(plu_frames) > 3 and best is None):
            best = (rule, frames)
        if has_apples:
            break
    if best:
        rule, frames = best
        print(f"\n=== WINNER rule={rule}, {len(frames)} frames ===", flush=True)
        with open(OUT, "w", encoding="utf-8") as f:
            for i, d in enumerate(frames):
                f.write(json.dumps({"i": i, "len": len(d), "hex": d.hex(),
                                    "ascii": asciis(d)}, ensure_ascii=False) + "\n")
                print(f"  #{i+1} {len(d)}B {asciis(d[:90])}", flush=True)
                if i < 40:
                    print(f"     HEX {d.hex()[:260]}", flush=True)
        print(f"saved -> {OUT}", flush=True)
    else:
        print("\nNo rule advanced SDK past the first PLU.", flush=True)


if __name__ == "__main__":
    main()
