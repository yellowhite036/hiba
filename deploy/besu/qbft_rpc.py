#!/usr/bin/env python3
"""Call Besu's localhost-only WebSocket JSON-RPC (QBFT voting is not exposed on the LAN HTTP port).

usage: python3 qbft_rpc.py <method> [json-params]     e.g.
       python3 qbft_rpc.py qbft_getValidatorsByBlockNumber '["latest"]'
       python3 qbft_rpc.py qbft_proposeValidatorVote '["0xabc...", true]'
"""
import base64, json, os, socket, struct, sys

HOST, PORT = "127.0.0.1", int(os.environ.get("BESU_WS_PORT", "8546"))


def recv_exact(s, n):
    buf = b""
    while len(buf) < n:
        chunk = s.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("closed")
        buf += chunk
    return buf


def call(method, params):
    s = socket.create_connection((HOST, PORT), timeout=10)
    key = base64.b64encode(os.urandom(16)).decode()
    s.sendall((f"GET / HTTP/1.1\r\nHost: {HOST}:{PORT}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
               f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
    head = b""
    while b"\r\n\r\n" not in head:
        head += s.recv(1)
    if b" 101 " not in head.split(b"\r\n")[0]:
        raise RuntimeError(head.decode(errors="replace"))
    payload = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params}).encode()
    mask = os.urandom(4)
    n = len(payload)
    hdr = bytes([0x81]) + (bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + struct.pack(">H", n))
    s.sendall(hdr + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))
    data = b""
    while True:
        b0, b1 = recv_exact(s, 2)
        ln = b1 & 0x7F
        if ln == 126:
            ln = struct.unpack(">H", recv_exact(s, 2))[0]
        elif ln == 127:
            ln = struct.unpack(">Q", recv_exact(s, 8))[0]
        data += recv_exact(s, ln)
        if b0 & 0x80:
            break
    s.close()
    return json.loads(data)


if __name__ == "__main__":
    params = json.loads(sys.argv[2]) if len(sys.argv) > 2 else []
    print(json.dumps(call(sys.argv[1], params)))
