#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
对运行中的接收端做最小化 WebSocket 探针，不需要配对码。
目的：判断大帧（SDP 体量，约 6~8KB）会不会让小帧正常的连接出问题。

不会发送 hello，因此不会消耗配对码尝试次数、不会触发锁定或 PIN 轮换。
"""
import base64, os, socket, ssl, struct, time

HOST, PORT = "192.168.31.117", 8443
PATH = "/ws"


class WS:
    def __init__(self, host, port):
        raw = socket.create_connection((host, port), timeout=8)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        self.s = ctx.wrap_socket(raw, server_hostname=host)
        self.s.settimeout(6)
        self.buf = b""

    def recv_exact(self, n):
        while len(self.buf) < n:
            try:
                chunk = self.s.recv(4096)
            except socket.timeout:
                return None
            if not chunk:
                return None
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def handshake(self):
        key = base64.b64encode(os.urandom(16)).decode()
        req = (f"GET {PATH} HTTP/1.1\r\nHost: {HOST}:{PORT}\r\n"
               "Upgrade: websocket\r\nConnection: Upgrade\r\n"
               f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n")
        self.s.sendall(req.encode())
        # 只读到 \r\n\r\n，别多读，否则会把帧数据吞进缓冲区
        head = b""
        while b"\r\n\r\n" not in head:
            c = self.s.recv(1)
            if not c:
                break
            head += c
        return head.decode("latin-1").split("\r\n")[0]

    def send_text(self, text):
        payload = text.encode()
        mask = os.urandom(4)
        n = len(payload)
        head = bytearray([0x81])
        if n < 126:
            head.append(0x80 | n)
        elif n < 65536:
            head.append(0x80 | 126)
            head += struct.pack("!H", n)
        else:
            head.append(0x80 | 127)
            head += struct.pack("!Q", n)
        head += mask
        self.s.sendall(bytes(head) + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))

    def read_message(self):
        hdr = self.recv_exact(2)
        if hdr is None:
            return ("closed", "")
        opcode = hdr[0] & 0x0F
        ln = hdr[1] & 0x7F
        if ln == 126:
            ln = struct.unpack("!H", self.recv_exact(2))[0]
        elif ln == 127:
            ln = struct.unpack("!Q", self.recv_exact(8))[0]
        mask = self.recv_exact(4) if (hdr[1] & 0x80) else b""
        data = self.recv_exact(ln) or b""
        if mask:
            data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        if opcode == 0x8:
            code = struct.unpack("!H", data[:2])[0] if len(data) >= 2 else -1
            return ("close", f"code={code} reason={data[2:].decode('utf-8', 'replace')}")
        return ("text" if opcode == 1 else f"op{opcode}", data.decode("utf-8", "replace"))


def main():
    ws = WS(HOST, PORT)
    line = ws.handshake()
    print("握手:", line)
    if "101" not in line:
        print("握手失败"); return

    # 1) 小帧
    ws.send_text('{"c":"ping","t":1}')
    k, v = ws.read_message()
    print(f"小帧 ping -> {k} {v[:70]}")

    # 2) 大帧：模拟真实 SDP 体量
    sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\n" + ("a=candidate:1 1 udp 1 192.168.31.1 5000 typ host\r\n" * 120)
    big = '{"c":"offer","sdp":"' + sdp.replace("\r\n", "\\r\\n") + '"}'
    print(f"发送大帧 {len(big)}B")
    ws.send_text(big)
    ws.send_text('{"c":"ping","t":2}')
    k, v = ws.read_message()
    print(f"大帧之后 -> {k} {v[:70]}")

    # 3) 再确认一次连接仍然可用
    ws.send_text('{"c":"ping","t":3}')
    k, v = ws.read_message()
    print(f"再测一次 -> {k} {v[:70]}")
    ws.s.close()


if __name__ == "__main__":
    main()
