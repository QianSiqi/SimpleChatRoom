# -*- coding: utf-8 -*-
"""
局域网多人聊天服务器（支持文字 / 图片 / 文件）

运行方式:  python server.py
其他人通过本机的局域网 IP 地址连接。
"""
import json
import os
import socket
import threading
from datetime import datetime

from chat_protocol import send_msg, recv_msg

HOST = "0.0.0.0"
PORT = 5000

# conn -> {"name": str}
clients = {}
lock = threading.Lock()


def timestamp():
    return datetime.now().strftime("%H:%M:%S")


def full_ts():
    return datetime.now().strftime("%Y-%m-%d %H:%M:%S")


def save_history(line):
    """把一行聊天记录追加写入当天的日志文件（线程安全）"""
    try:
        os.makedirs("chat_logs", exist_ok=True)
        path = os.path.join("chat_logs", datetime.now().strftime("chat_%Y-%m-%d.log"))
        with lock:
            with open(path, "a", encoding="utf-8") as f:
                f.write(line + "\n")
    except OSError:
        pass


def broadcast(header, payload=b"", sender=None):
    """广播消息给所有在线用户（可排除发送者）"""
    with lock:
        targets = list(clients.keys())
    for conn in targets:
        if conn is sender:
            continue
        try:
            send_msg(conn, header, payload)
        except OSError:
            remove_client(conn)


def send_to(conn, header, payload=b""):
    """发送消息给单个用户"""
    try:
        send_msg(conn, header, payload)
    except OSError:
        remove_client(conn)


def remove_client(conn):
    with lock:
        info = clients.pop(conn, None)
    try:
        conn.close()
    except OSError:
        pass
    if info:
        name = info["name"]
        save_history(f"[{full_ts()}] {name} 离开了聊天室")
        broadcast({
            "type": "system",
            "text": f"{name} 离开了聊天室",
            "timestamp": timestamp(),
        })
        print(f"[-] {name} 离开，当前在线 {len(clients)} 人")
        broadcast_user_list()


def broadcast_user_list():
    """广播在线用户列表"""
    with lock:
        names = [info["name"] for info in clients.values()]
    broadcast({
        "type": "users",
        "text": ",".join(names),
        "timestamp": timestamp(),
    })


def find_client_by_name(target_name):
    """根据昵称查找连接"""
    with lock:
        for conn, info in clients.items():
            if info["name"] == target_name:
                return conn
    return None


def handle_client(conn, addr):
    """处理单个客户端连接"""
    name = ""
    try:
        # ---- 登录阶段 ----
        send_to(conn, {"type": "system", "text": "请输入你的昵称:", "timestamp": timestamp()})
        header, _ = recv_msg(conn)
        if header is None:
            conn.close()
            return
        name = (header.get("text") or "").strip() or f"用户{addr[1]}"

        with lock:
            clients[conn] = {"name": name}

        print(f"[+] {name} ({addr[0]}) 加入，当前在线 {len(clients)} 人")
        save_history(f"[{full_ts()}] {name} 加入了聊天室")
        broadcast({"type": "system", "text": f"{name} 加入了聊天室", "timestamp": timestamp()},
                  sender=conn)
        send_to(conn, {"type": "system",
                       "text": "欢迎！直接输入文字回车发送。输入 /help 查看命令，/quit 退出。",
                       "timestamp": timestamp()})
        broadcast_user_list()

        # ---- 消息循环 ----
        while True:
            header, payload = recv_msg(conn)
            if header is None:
                break

            msg_type = header.get("type", "text")
            text = (header.get("text") or "").strip()
            header["name"] = name
            header["timestamp"] = timestamp()

            if msg_type == "text":
                if not text:
                    continue
                if text == "/quit":
                    break
                if text == "/help":
                    send_to(conn, {"type": "system", "text": _help_text(), "timestamp": timestamp()})
                    continue
                if text == "/who":
                    with lock:
                        names = [i["name"] for i in clients.values()]
                    send_to(conn, {"type": "system",
                                   "text": f"在线用户 ({len(names)}): {', '.join(names)}",
                                   "timestamp": timestamp()})
                    continue
                if text.startswith("/nick "):
                    new_name = text[6:].strip()
                    if new_name:
                        old = name
                        name = new_name
                        with lock:
                            clients[conn]["name"] = name
                        header["name"] = name
                        save_history(f"[{full_ts()}] {old} 改名为 {name}")
                        broadcast({"type": "system",
                                   "text": f"{old} 改名为 {name}",
                                   "timestamp": timestamp()})
                        broadcast_user_list()
                    continue
                if text.startswith("/w "):
                    parts = text[3:].split(None, 1)
                    if len(parts) < 2:
                        send_to(conn, {"type": "system", "text": "用法: /w <昵称> <消息>", "timestamp": timestamp()})
                        continue
                    target_name, whisper_text = parts[0], parts[1]
                    target_conn = find_client_by_name(target_name)
                    if target_conn and target_conn is not conn:
                        save_history(f"[{full_ts()}] {name} 私聊 {target_name}: {whisper_text}")
                        send_to(target_conn, {"type": "whisper", "name": name,
                                              "text": whisper_text, "timestamp": timestamp()})
                        send_to(conn, {"type": "whisper", "name": name,
                                       "text": f"(对 {target_name}) {whisper_text}",
                                       "timestamp": timestamp()})
                    else:
                        send_to(conn, {"type": "system",
                                       "text": f"找不到用户: {target_name}",
                                       "timestamp": timestamp()})
                    continue

                # 普通文字消息
                header["text"] = text
                print(f"[{header['timestamp']}] {name}: {text}")
                save_history(f"[{full_ts()}] {name}: {text}")
                broadcast(header, payload, sender=conn)

            elif msg_type in ("image", "file"):
                filename = header.get("filename", "")
                size = len(payload)
                print(f"[{header['timestamp']}] {name} 发送{msg_type}: {filename} ({size} bytes)")
                save_history(f"[{full_ts()}] {name} 发送{msg_type}: {filename} ({size} bytes)")
                # 给发送者确认
                send_to(conn, {"type": "system",
                               "text": f"已发送 {msg_type}: {filename} ({_fmt_size(size)})",
                               "timestamp": timestamp()})
                broadcast(header, payload, sender=conn)

    except (OSError, UnicodeDecodeError, json.JSONDecodeError):
        pass
    finally:
        remove_client(conn)


def _help_text():
    return (
        "========== 命令列表 ==========\n"
        "/help            显示此帮助\n"
        "/who             查看在线用户\n"
        "/w <昵称> <消息>  私聊\n"
        "/nick <新昵称>    改名\n"
        "/quit            退出聊天\n"
        "==============================\n"
        "GUI 客户端可直接点击按钮发送图片/文件"
    )


def _fmt_size(n):
    if n < 1024:
        return f"{n} B"
    if n < 1024 * 1024:
        return f"{n/1024:.1f} KB"
    return f"{n/1024/1024:.1f} MB"


def get_lan_ip():
    """获取本机局域网 IP"""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except OSError:
        return "127.0.0.1"


def main():
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((HOST, PORT))
    server.listen()
    print("=" * 50)
    print("  聊天服务器已启动！(支持文字/图片/文件)")
    print(f"  局域网 IP: {get_lan_ip()}")
    print(f"  端口: {PORT}")
    print("=" * 50)
    try:
        while True:
            conn, addr = server.accept()
            threading.Thread(target=handle_client, args=(conn, addr), daemon=True).start()
    except KeyboardInterrupt:
        print("\n服务器已关闭。")
    finally:
        server.close()


if __name__ == "__main__":
    main()
