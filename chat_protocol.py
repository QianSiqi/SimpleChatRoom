# -*- coding: utf-8 -*-
"""
聊天协议模块 - 长度前缀帧协议，支持文字/图片/文件传输

消息帧格式:
  [4字节 header_len][header JSON][4字节 payload_len][payload 二进制数据]

header JSON 字段:
  type:     text | image | file | system | users | whisper
  name:     发送者昵称
  text:     文本内容
  filename: 文件名（图片/文件时使用）
  timestamp: 时间戳
"""
import struct
import json

# 单次传输上限（50MB），防止恶意大包
MAX_PAYLOAD = 50 * 1024 * 1024


def send_msg(sock, header: dict, payload: bytes = b""):
    """发送一条帧消息（线程安全，一次性 sendall）"""
    header_bytes = json.dumps(header, ensure_ascii=False).encode("utf-8")
    header_len = struct.pack(">I", len(header_bytes))
    payload_len = struct.pack(">I", len(payload))
    sock.sendall(header_len + header_bytes + payload_len + payload)


def recv_exact(sock, n: int):
    """精确接收 n 个字节，连接断开返回 None"""
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(min(n - len(buf), 65536))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def recv_msg(sock):
    """接收一条帧消息，返回 (header_dict, payload_bytes)；连接断开返回 (None, None)"""
    # 1. 读 header 长度
    raw = recv_exact(sock, 4)
    if raw is None:
        return None, None
    header_len = struct.unpack(">I", raw)[0]
    if header_len <= 0 or header_len > 1024 * 1024:
        return None, None

    # 2. 读 header JSON
    raw = recv_exact(sock, header_len)
    if raw is None:
        return None, None
    header = json.loads(raw.decode("utf-8"))

    # 3. 读 payload 长度
    raw = recv_exact(sock, 4)
    if raw is None:
        return None, None
    payload_len = struct.unpack(">I", raw)[0]
    if payload_len > MAX_PAYLOAD:
        return None, None

    # 4. 读 payload
    if payload_len > 0:
        payload = recv_exact(sock, payload_len)
        if payload is None:
            return None, None
    else:
        payload = b""

    return header, payload
