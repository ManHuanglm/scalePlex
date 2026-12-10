#!/usr/bin/env python3
"""本地假秤：捕获佰伦斯官方 MUABLS.exe 下发的真实协议帧。

零风险：BLSConfig.ini 的 IP 指向 127.0.0.1，本脚本只在本机监听，
绝不接触现场实体秤。每帧以 jsonl 落盘（时间/协议/端口/来源/hex/ascii）。
"""
import argparse
import json
import os
import socket
import threading
import time

DEFAULT_PORTS = [
    1111, 2000, 2020, 2305, 3000, 3001, 4000, 4001, 5001, 5002,
    5438, 6000, 7000, 8000, 8080, 9000, 9100, 9999, 10001, 12345,
]


def hexs(b):
    return b.hex()


def asciis(b):
    return "".join(chr(c) if 32 <= c < 127 else "." for c in b)


class Capture:
    def __init__(self, out, ack):
        self.out = out
        self.ack = ack
        self.lock = threading.Lock()
        self.count = 0

    def record(self, proto, bind_port, src, data):
        if not data:
            return
        row = {
            "ts": time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime())
            + f".{int(time.time() * 1000) % 1000:03d}",
            "proto": proto,
            "bind_port": bind_port,
            "src": src,
            "length": len(data),
            "hex": hexs(data),
            "ascii": asciis(data),
        }
        with self.lock:
            self.count += 1
            with open(self.out, "a", encoding="utf-8") as f:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
        print(f"[{row['ts']}] {proto}:{bind_port} <- {src} {len(data)}B "
              f"{asciis(data[:70])}", flush=True)

    def tcp_server(self, port, stop):
        try:
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("0.0.0.0", port))
            srv.listen(16)
            srv.settimeout(0.5)
        except OSError as e:
            print(f"TCP {port} bind failed: {e}", flush=True)
            return
        print(f"TCP listening {port}", flush=True)
        conns = []
        while not stop.is_set():
            try:
                c, addr = srv.accept()
                c.settimeout(0.4)
                conns.append((c, addr))
                print(f"TCP {port} accept {addr}", flush=True)
            except socket.timeout:
                pass
            except OSError:
                break
            for c, addr in list(conns):
                try:
                    d = c.recv(8192)
                    if d:
                        self.record("TCP", port, f"{addr[0]}:{addr[1]}", d)
                        if self.ack:
                            try:
                                c.sendall(self.ack)
                            except OSError:
                                pass
                    else:
                        conns.remove((c, addr))
                        c.close()
                except socket.timeout:
                    pass
                except OSError:
                    try:
                        conns.remove((c, addr))
                        c.close()
                    except (ValueError, OSError):
                        pass
        for c, _ in conns:
            c.close()
        srv.close()

    def udp_server(self, port, stop):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("0.0.0.0", port))
            s.settimeout(0.5)
        except OSError as e:
            print(f"UDP {port} bind failed: {e}", flush=True)
            return
        print(f"UDP listening {port}", flush=True)
        while not stop.is_set():
            try:
                d, addr = s.recvfrom(8192)
                self.record("UDP", port, f"{addr[0]}:{addr[1]}", d)
                if self.ack:
                    try:
                        s.sendto(self.ack, addr)
                    except OSError:
                        pass
            except socket.timeout:
                pass
        s.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--duration", type=int, default=45)
    ap.add_argument("--ports", default=",".join(str(p) for p in DEFAULT_PORTS))
    ap.add_argument("--out", default="tools/bailunsi/probe/capture.jsonl")
    ap.add_argument("--ack", default="06", help="hex ACK bytes, empty = no reply")
    args = ap.parse_args()

    ports = [int(p) for p in args.ports.split(",") if p.strip()]
    ack = bytes.fromhex(args.ack) if args.ack.strip() else b""
    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    open(args.out, "w", encoding="utf-8").close()

    cap = Capture(args.out, ack)
    stop = threading.Event()
    threads = []
    for p in ports:
        for fn in (cap.tcp_server, cap.udp_server):
            t = threading.Thread(target=fn, args=(p, stop), daemon=True)
            t.start()
            threads.append(t)
    print(f"FAKE SCALE READY: {len(ports)} TCP + {len(ports)} UDP ports, "
          f"duration={args.duration}s, ack={args.ack}", flush=True)
    try:
        time.sleep(args.duration)
    finally:
        stop.set()
        for t in threads:
            t.join(timeout=1)
    print(f"CAPTURE DONE: {cap.count} frames -> {args.out}", flush=True)


if __name__ == "__main__":
    main()
