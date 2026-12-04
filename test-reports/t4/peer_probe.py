#!/usr/bin/env python3
"""T4 设备侧取证脚本：在宿主上扮演「发送端」，连进设备上以监听模式运行的 App。

拓扑：
    宿主 python  --tcp-->  127.0.0.1:<hostPort>
                             │ adb forward tcp:<hostPort> tcp:<devicePort>
                             ▼
                        设备 App（RECEIVER + TCP + listen）

它做三件事：
1. 连上去，读出 App 发来的 HELLO，校验版本/角色/设备名（证明握手是双向的）；
2. 发自己的 HELLO（SENDER），完成握手；
3. 发一对 KEY DOWN/UP，让 App 走既有回注通道注入（看 logcat 的 [remote→inject]）。

帧格式与 protocol/Protocol.kt 完全一致：
    magic 2B(0x4750) | version 1B | type 1B | seq 4B | len 2B | payload NB | crc8 1B
HELLO 负载：version 2B | role 1B | nameLen 1B | name UTF-8 | codeLen 1B | code
KEY      负载：keyCode 2B | isDown 1B
TEST     负载：seq 4B | timestamp 8B
"""
import socket
import struct
import sys
import time

MAGIC = b'\x47\x50'
VERSION = 1
TYPE_HELLO = 1
TYPE_KEY = 2
TYPE_HEARTBEAT = 5
TYPE_TEST = 8
ROLE_SENDER = 0
ROLE_RECEIVER = 1
ROLE_NAMES = {ROLE_SENDER: 'SENDER', ROLE_RECEIVER: 'RECEIVER'}


def crc8(data: bytes) -> int:
    crc = 0
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = ((crc << 1) ^ 0x07) & 0xFF if crc & 0x80 else (crc << 1) & 0xFF
    return crc


def frame(msg_type: int, seq: int, payload: bytes = b'') -> bytes:
    return (MAGIC + bytes([VERSION, msg_type]) + struct.pack('>i', seq)
            + struct.pack('>H', len(payload)) + payload + bytes([crc8(payload)]))


def hello_payload(name: str, role: int, pairing_code: str) -> bytes:
    encoded = name.encode('utf-8')
    code = pairing_code.encode('utf-8')
    return (struct.pack('>H', VERSION) + bytes([role, len(encoded)]) + encoded
            + bytes([len(code)]) + code)


def key_payload(key_code: int, is_down: bool) -> bytes:
    return struct.pack('>H', key_code) + bytes([1 if is_down else 0])


def read_frame(sock) -> bytes:
    header = b''
    while len(header) < 10:
        chunk = sock.recv(10 - len(header))
        if not chunk:
            raise EOFError('对端关闭')
        header += chunk
    if header[0:2] != MAGIC:
        raise ValueError('magic 不对：%s' % header.hex())
    length = struct.unpack('>H', header[8:10])[0]
    body = b''
    while len(body) < length + 1:
        chunk = sock.recv(length + 1 - len(body))
        if not chunk:
            raise EOFError('对端关闭')
        body += chunk
    return header + body


def parse_hello(raw: bytes):
    payload = raw[10:-1]
    version = struct.unpack('>H', payload[0:2])[0]
    role = payload[2]
    name_len = payload[3]
    name = payload[4:4 + name_len].decode('utf-8', 'replace')
    return version, role, name


def main() -> int:
    host = sys.argv[1] if len(sys.argv) > 1 else '127.0.0.1'
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 19527
    key_code = int(sys.argv[3]) if len(sys.argv) > 3 else 96  # KEYCODE_BUTTON_A
    pairing_code = sys.argv[4] if len(sys.argv) > 4 else '000000'  # 设备界面上显示的 6 位码

    sock = socket.create_connection((host, port), timeout=5)
    sock.settimeout(5)
    print('[1] 已连接 %s:%d' % (host, port))

    raw = read_frame(sock)
    version, role, name = parse_hello(raw)
    print('[2] 收到设备 HELLO: version=%d role=%s name=%r' % (version, ROLE_NAMES.get(role, role), name))
    assert version == VERSION, '版本不匹配'
    assert role == ROLE_RECEIVER, '设备角色应为 RECEIVER'

    sock.sendall(frame(TYPE_HELLO, 1, hello_payload('host-probe', ROLE_SENDER, pairing_code)))
    print('[3] 已发 HELLO（SENDER，配对码=%s）' % pairing_code)

    sock.sendall(frame(TYPE_KEY, 2, key_payload(key_code, True)))
    print('[4] 已发 KEY DOWN keyCode=%d' % key_code)
    time.sleep(0.4)
    sock.sendall(frame(TYPE_KEY, 3, key_payload(key_code, False)))
    print('[5] 已发 KEY UP   keyCode=%d' % key_code)

    # 5 条连通性测试包：App 只计数，绝不注入
    for index in range(5):
        sock.sendall(frame(TYPE_TEST, 10 + index, struct.pack('>i', 1000 + index) + struct.pack('>q', 0)))
    print('[6] 已发 5 条 TEST 包（不应触发按键注入）')

    # 保持连接 2 秒，让 App 有心跳交互的时间窗
    sock.sendall(frame(TYPE_HEARTBEAT, 20))
    time.sleep(2)
    sock.close()
    print('[7] 关闭连接（App 应转入重连并报「对端关闭连接」）')
    return 0


if __name__ == '__main__':
    sys.exit(main())
