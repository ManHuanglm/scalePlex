#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
托利多（MTScaleKey / ReceiveTrade）秤端流水推送抓包器。

用途
----
MTScaleKey 的流水回收是**秤端主动上传**：秤作为客户端连到 PC 侧「回收流水组件」
监听的 TCP（新秤 bPlus / bComS / RL00）或 UDP（老秤）端口，端口由 MTScaleKey
配置工具设定，秤端「服务器 IP 和端口号」必须与之相同。线上帧格式未公开，
因此在现场把本工具跑在做交易的 PC 上，做一笔交易即可拿到真实帧。

本工具只做**被动监听 + 留档**，默认不回任何 ACK、不向秤发送任何数据，
避免干扰现场交易或触发写秤操作。

输出
----
每行一个 JSON（追加写），字段：
  ts          ISO 时间戳（毫秒）
  proto       TCP / UDP
  bind_port   本机监听端口
  src_ip      来源 IP（可据此匹配设备）
  src_port    来源端口
  length      字节数
  hex         十六进制（空格分隔）
  ascii       可打印 ASCII 视图
  preview     前 200 字节的可读文本（UTF-8 / GBK 尝试）

用法
----
  python tools/trade_push_capture.py                      # 默认端口，常驻
  python tools/trade_push_capture.py --duration 900      # 抓 15 分钟后自动退出
  python tools/trade_push_capture.py --tcp-ports 2305,5001 --udp-ports 5001
  python tools/trade_push_capture.py --out capture.jsonl --ack-hex "06"

注意
----
* 端口被别的进程占用时会自动跳过并在 stderr 报告，不影响其它端口。
* 若秤端要求 ACK 才会续推，可用 --ack-hex 指定回包（十六进制，如 06）。
* Windows 上若收不到包，检查防火墙入站规则是否放行这些端口。
"""
from __future__ import annotations

import argparse
import json
import socket
import sys
import threading
import time
from datetime import datetime

DEFAULT_TCP = [2305, 3001, 5001, 8001, 5438, 9898, 9899, 9000, 6000, 7000, 10001]
DEFAULT_UDP = [2305, 3001, 5001, 8001, 9000, 6000, 7000, 9999, 10000, 11000]

_lock = threading.Lock()
_stop = threading.Event()
_ack: bytes = b""


def ts() -> str:
    return datetime.now().isoformat(timespec="milliseconds")


def hexs(b: bytes) -> str:
    return " ".join(f"{x:02X}" for x in b)


def asciis(b: bytes) -> str:
    return "".join(chr(x) if 32 <= x < 127 else "." for x in b)


def preview(b: bytes, limit: int = 200) -> str:
    head = b[:limit]
    for enc in ("utf-8", "gbk", "latin-1"):
        try:
            return head.decode(enc, errors="replace")
        except Exception:
            continue
    return ""


class Capture:
    def __init__(self, path: str):
        self.path = path
        self.count = 0

    def record(self, *, proto: str, bind_port: int, src_ip: str,
               src_port: int, data: bytes) -> None:
        if not data:
            return
        entry = {
            "ts": ts(),
            "proto": proto,
            "bind_port": bind_port,
            "src_ip": src_ip,
            "src_port": src_port,
            "length": len(data),
            "hex": hexs(data[:4096]),
            "ascii": asciis(data[:256]),
            "preview": preview(data),
        }
        with _lock:
            self.count += 1
            with open(self.path, "a", encoding="utf-8") as f:
                f.write(json.dumps(entry, ensure_ascii=False) + "\n")
            n = self.count
            print(
                f"[{entry['ts']}] #{n} {proto} :{bind_port} <- {src_ip}:{src_port} "
                f"len={len(data)}  {entry['ascii'][:100]}",
                flush=True,
            )
            print(f"    HEX: {entry['hex'][:240]}", flush=True)


def tcp_connection(cap: Capture, c: socket.socket, addr, port: int) -> None:
    c.settimeout(2.0)
    parts: list[bytes] = []
    try:
        while not _stop.is_set():
            try:
                d = c.recv(8192)
                if not d:
                    break
                parts.append(d)
                if sum(len(x) for x in parts) > 65536:
                    break
            except socket.timeout:
                break  # 秤端发完一帧后不主动断连，超时即认为本帧结束
            except OSError:
                break
        data = b"".join(parts)
        if data:
            cap.record(proto="TCP", bind_port=port, src_ip=addr[0],
                       src_port=addr[1], data=data)
            if _ack:
                try:
                    c.sendall(_ack)
                except OSError:
                    pass
    finally:
        try:
            c.close()
        except OSError:
            pass


def tcp_listener(cap: Capture, port: int) -> None:
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("0.0.0.0", port))
        s.listen(16)
        s.settimeout(1.0)
        print(f"[TCP] listening 0.0.0.0:{port}", flush=True)
        while not _stop.is_set():
            try:
                c, addr = s.accept()
            except socket.timeout:
                continue
            except OSError as e:
                print(f"[TCP] :{port} accept error: {e}", file=sys.stderr, flush=True)
                break
            threading.Thread(target=tcp_connection, args=(cap, c, addr, port),
                             daemon=True).start()
    except OSError as e:
        print(f"[TCP] :{port} bind failed (skipped): {e}", file=sys.stderr, flush=True)
    finally:
        try:
            s.close()
        except OSError:
            pass


def udp_listener(cap: Capture, port: int) -> None:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("0.0.0.0", port))
        s.settimeout(1.0)
        print(f"[UDP] listening 0.0.0.0:{port}", flush=True)
        while not _stop.is_set():
            try:
                d, addr = s.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError as e:
                print(f"[UDP] :{port} recv error: {e}", file=sys.stderr, flush=True)
                break
            cap.record(proto="UDP", bind_port=port, src_ip=addr[0],
                       src_port=addr[1], data=d)
            if _ack:
                try:
                    s.sendto(_ack, addr)
                except OSError:
                    pass
    except OSError as e:
        print(f"[UDP] :{port} bind failed (skipped): {e}", file=sys.stderr, flush=True)
    finally:
        try:
            s.close()
        except OSError:
            pass


def main() -> int:
    global _ack
    p = argparse.ArgumentParser(description="托利多流水推送抓包器（只读监听）")
    p.add_argument("--out", default="app/data/logs/trade_push_capture.jsonl",
                   help="输出 jsonl 路径（追加写）")
    p.add_argument("--tcp-ports", default=",".join(str(x) for x in DEFAULT_TCP))
    p.add_argument("--udp-ports", default=",".join(str(x) for x in DEFAULT_UDP))
    p.add_argument("--duration", type=int, default=0,
                   help="抓取秒数，0 = 常驻直到 Ctrl-C")
    p.add_argument("--ack-hex", default="",
                   help="可选：收到帧后回的 ACK（十六进制，如 06），默认不回")
    a = p.parse_args()

    _ack = bytes.fromhex(a.ack_hex.replace(" ", "")) if a.ack_hex else b""

    tcp_ports = [int(x) for x in a.tcp_ports.split(",") if x.strip()]
    udp_ports = [int(x) for x in a.udp_ports.split(",") if x.strip()]

    cap = Capture(a.out)
    print(f"=== 托利多流水推送抓包器启动 {ts()} ===", flush=True)
    print(f"输出: {a.out}", flush=True)
    print(f"TCP 端口: {tcp_ports}", flush=True)
    print(f"UDP 端口: {udp_ports}", flush=True)
    print(f"本机 IP: {socket.gethostbyname_ex(socket.gethostname())[2]}", flush=True)
    print("等待秤端推送（现场做一笔交易）…\n", flush=True)

    threads = []
    for port in tcp_ports:
        t = threading.Thread(target=tcp_listener, args=(cap, port), daemon=True)
        t.start()
        threads.append(t)
    for port in udp_ports:
        t = threading.Thread(target=udp_listener, args=(cap, port), daemon=True)
        t.start()
        threads.append(t)

    try:
        if a.duration > 0:
            _stop.wait(a.duration)
        else:
            while not _stop.is_set():
                time.sleep(0.5)
    except KeyboardInterrupt:
        pass
    finally:
        _stop.set()
        time.sleep(0.3)
        print(f"\n=== 抓包结束，共 {cap.count} 帧，留档于 {a.out} ===", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
