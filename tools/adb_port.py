#!/usr/bin/env python3
"""查平板无线调试的当前 adb 端口（单播 mDNS，Linux / macOS 都能用）。

平板的端口每次开无线调试都会变，macOS 可以用 `dns-sd -L` 查；
Linux 没有 `dns-sd`，而组播 mDNS 又常被其他程序占着 5353 端口收不到，
所以这里按 RFC 6762 直接向平板发**单播**查询（QU 位、临时源端口）：
先 PTR 查 `_adb-tls-connect._tcp.local` 的服务实例，再 SRV 查该实例的端口。

用法：
    python3 tools/adb_port.py 172.16.0.203
输出：
    172.16.0.203:<端口>
"""

import socket
import struct
import sys

TYPE_PTR = 12
TYPE_SRV = 33


def encode(name: str) -> bytes:
    return b"".join(bytes([len(p)]) + p.encode() for p in name.split(".") if p) + b"\x00"


def decode(buf: bytes, i: int):
    """解一个域名；返回 (名字, 下一段的偏移)，支持压缩指针。"""
    parts, nxt, hops = [], None, 0
    while True:
        n = buf[i]
        if n == 0:
            i += 1
            break
        if n & 0xC0 == 0xC0:
            if nxt is None:
                nxt = i + 2
            i = ((n & 0x3F) << 8) | buf[i + 1]
            hops += 1
            if hops > 20:
                raise ValueError("域名压缩指针成环")
            continue
        parts.append(buf[i + 1:i + 1 + n].decode())
        i += 1 + n
    return ".".join(parts), (nxt if nxt is not None else i)


def query(host: str, name: str, qtype: int):
    pkt = struct.pack("!HHHHHH", 0, 0, 1, 0, 0, 0) + encode(name)
    pkt += struct.pack("!HH", qtype, 0x8001)  # IN + QU（要求对方用单播回答）
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(3)
    try:
        sock.sendto(pkt, (host, 5353))
        data, _ = sock.recvfrom(4096)
    finally:
        sock.close()

    _, _, qd, an, _, _ = struct.unpack("!HHHHHH", data[:12])
    i = 12
    for _ in range(qd):
        _, i = decode(data, i)
        i += 4
    answers = []
    for _ in range(an):
        owner, i = decode(data, i)
        rtype, _, _, rdlen = struct.unpack("!HHIH", data[i:i + 10])
        i += 10
        if rtype == TYPE_PTR:
            target, _ = decode(data, i)
            answers.append((TYPE_PTR, owner, target))
        elif rtype == TYPE_SRV:
            answers.append((TYPE_SRV, owner, struct.unpack("!H", data[i + 4:i + 6])[0]))
        i += rdlen
    return answers


def main() -> int:
    host = sys.argv[1] if len(sys.argv) > 1 else "172.16.0.203"
    service = "_adb-tls-connect._tcp.local"
    instances = [v for kind, _, v in query(host, service, TYPE_PTR) if kind == TYPE_PTR]
    if not instances:
        print("没收到 PTR 应答：确认平板开着无线调试、和电脑在同一网段", file=sys.stderr)
        return 1
    for inst in instances:
        for kind, _, port in query(host, inst, TYPE_SRV):
            if kind == TYPE_SRV:
                print(f"{host}:{port}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
