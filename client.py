# -*- coding: utf-8 -*-
"""
局域网多人聊天客户端（GUI 版，支持文字 / 图片 / 文件）

运行方式:  python client.py
菜单 [连接] -> [创建房间] 或 [加入房间] 开始聊天。
"""
import os
import io
import json
import socket
import threading
from datetime import datetime

from tkinter import (
    Tk, Toplevel, Menu, Text, Listbox,
    StringVar, BooleanVar, END, WORD, NONE,
)
from tkinter import ttk, filedialog, messagebox, simpledialog

try:
    from PIL import Image, ImageTk
    HAS_PIL = True
except ImportError:
    HAS_PIL = False

from chat_protocol import send_msg, recv_msg

PORT = 5000
RECEIVE_DIR = "received_files"  # 接收文件保存目录
CONFIG_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "chat_config.json")


class ChatClient:
    def __init__(self, root):
        self.root = root
        self.sock = None
        self.name = ""
        self.connected = False
        self.running = False
        self.server_sock = None  # 主机模式时的服务器 socket
        self._img_refs = []      # 防止 PhotoImage 被 GC 回收
        self.config = self._load_config()   # 记住上次会话的 IP / 昵称
        self._msg_spans = []     # (start, end, info) 消息范围，用于右键引用
        self._quote_target = None  # 当前要引用的消息信息

        self._build_ui()

    # ======================== UI 构建 ========================

    def _build_ui(self):
        self.root.title("局域网聊天 v2.0")
        self.root.geometry("900x620")
        self.root.minsize(650, 420)

        # ---- 菜单栏 ----
        menubar = Menu(self.root)
        self.root.config(menu=menubar)

        m_conn = Menu(menubar, tearoff=0)
        menubar.add_cascade(label="连接", menu=m_conn)
        m_conn.add_command(label="创建房间（作为服务器）", command=self.host_mode)
        m_conn.add_command(label="加入房间…", command=self.join_mode)
        m_conn.add_separator()
        m_conn.add_command(label="断开连接", command=self.disconnect)
        m_conn.add_separator()
        m_conn.add_command(label="退出", command=self.on_close)

        m_tool = Menu(menubar, tearoff=0)
        menubar.add_cascade(label="工具", menu=m_tool)
        m_tool.add_command(label="发送图片…", command=self.send_image)
        m_tool.add_command(label="发送文件…", command=self.send_file)
        m_tool.add_command(label="清屏", command=self.clear_chat)
        m_tool.add_command(label="保存聊天记录…", command=self.save_log)

        m_help = Menu(menubar, tearoff=0)
        menubar.add_cascade(label="帮助", menu=m_help)
        m_help.add_command(label="命令帮助", command=self.show_help)
        m_help.add_command(label="关于", command=self.show_about)

        # ---- 主布局 ----
        main = ttk.Frame(self.root)
        main.pack(fill="both", expand=True, padx=6, pady=6)

        paned = ttk.PanedWindow(main, orient="horizontal")
        paned.pack(fill="both", expand=True)

        # 左侧：聊天区
        left = ttk.Frame(paned)
        paned.add(left, weight=4)

        self.chat = Text(left, wrap=WORD, state="disabled",
                         font=("Microsoft YaHei", 10), spacing1=2, spacing2=2,
                         bg="#fafafa", relief="flat", padx=8, pady=6)
        sb = ttk.Scrollbar(left, command=self.chat.yview)
        self.chat.configure(yscrollcommand=sb.set)
        self.chat.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")

        # 样式标签
        self.chat.tag_configure("sys", foreground="#888", font=("Microsoft YaHei", 9, "italic"))
        self.chat.tag_configure("me", foreground="#0066cc", font=("Microsoft YaHei", 10, "bold"))
        self.chat.tag_configure("other", foreground="#222")
        self.chat.tag_configure("whisper", foreground="#c0392b", font=("Microsoft YaHei", 9, "italic"))
        self.chat.tag_configure("ts", foreground="#aaa", font=("Microsoft YaHei", 8))
        self.chat.tag_configure("file", foreground="#27ae60")
        self.chat.tag_configure("quote", foreground="#888", font=("Microsoft YaHei", 9))
        self.chat.bind("<Button-3>", self._on_chat_right_click)  # 右键引用消息

        # 右侧：用户列表
        right = ttk.LabelFrame(paned, text=" 在线用户 ", padding=6)
        paned.add(right, weight=1)

        self.user_lb = Listbox(right, font=("Microsoft YaHei", 10),
                               height=15, activestyle="dotbox")
        self.user_lb.pack(fill="both", expand=True)
        self.user_lb.bind("<Double-Button-1>", self._on_user_dblclick)

        ttk.Separator(right, orient="horizontal").pack(fill="x", pady=6)
        self.info_var = StringVar(value="未连接")
        ttk.Label(right, textvariable=self.info_var, wraplength=150).pack()

        # ---- 引用提示栏 ----
        self.quote_bar = ttk.Frame(main)
        self.quote_label = ttk.Label(self.quote_bar, text="", foreground="#555",
                                     font=("Microsoft YaHei", 9))
        self.quote_cancel = ttk.Button(self.quote_bar, text="✕ 取消引用", width=8,
                                       command=self._clear_quote)
        self.quote_label.pack(side="left", fill="x", expand=True)
        self.quote_cancel.pack(side="right")

        # ---- 输入栏 ----
        self.bottom_frame = ttk.Frame(main)
        self.bottom_frame.pack(fill="x", pady=(6, 0))
        bottom = self.bottom_frame

        self.input_var = StringVar()
        entry = ttk.Entry(bottom, textvariable=self.input_var,
                          font=("Microsoft YaHei", 10))
        entry.pack(side="left", fill="x", expand=True, padx=(0, 4))
        entry.bind("<Return>", lambda e: self.send_text())
        entry.bind("<Shift-Return>", lambda e: self._insert_newline())
        self.entry = entry

        ttk.Button(bottom, text="发送", command=self.send_text).pack(side="left", padx=2)
        ttk.Button(bottom, text="图片", command=self.send_image).pack(side="left", padx=2)
        ttk.Button(bottom, text="文件", command=self.send_file).pack(side="left", padx=2)
        ttk.Button(bottom, text="清屏", command=self.clear_chat).pack(side="left", padx=2)

        # ---- 状态栏 ----
        self.status_var = StringVar(value=" 未连接")
        bar = ttk.Label(main, textvariable=self.status_var, relief="sunken", anchor="w")
        bar.pack(fill="x", pady=(4, 0))

        self.root.protocol("WM_DELETE_WINDOW", self.on_close)

    # ======================== 显示辅助 ========================

    def _insert_newline(self):
        cur = self.input_var.get()
        self.input_var.set(cur + "\n")

    def _append(self, text, tag=None):
        self.chat.config(state="normal")
        if tag:
            self.chat.insert(END, text, tag)
        else:
            self.chat.insert(END, text)
        self.chat.see(END)
        self.chat.config(state="disabled")

    def show_system(self, text):
        ts = datetime.now().strftime("%H:%M:%S")
        self._append(f"[{ts}] ", "ts")
        self._append(text + "\n", "sys")

    def show_chat_msg(self, name, text, is_me, ts, tag=None, quote=None):
        self._begin_span()
        self._append(f"[{ts}] ", "ts")
        if quote:
            qname = (quote.get("name") or "")
            qtext = (quote.get("text") or quote.get("filename") or "")
            self._append(f"    ╭ 引用 {qname}: {qtext[:40]}\n", "quote")
        display = "我" if is_me else name
        t = "me" if is_me else (tag or "other")
        self._append(f"{display}: ", t)
        self._append(text + "\n", t)
        self._end_span({"name": name, "text": text, "ts": ts, "type": "text",
                        "is_me": is_me})

    def show_image(self, name, data, is_me, ts, filename=""):
        self._begin_span()
        self._append(f"[{ts}] ", "ts")
        display = "我" if is_me else name
        t = "me" if is_me else "other"
        self._append(f"{display}: ", t)

        if HAS_PIL:
            try:
                img = Image.open(io.BytesIO(data))
                img.thumbnail((400, 400), Image.LANCZOS)
                photo = ImageTk.PhotoImage(img)
                self._img_refs.append(photo)
                self.chat.config(state="normal")
                self.chat.image_create(END, image=photo)
                self._append(f"  ({filename})\n", t)
                self.chat.see(END)
                self.chat.config(state="disabled")
                self._end_span({"name": name, "text": "", "ts": ts, "type": "image",
                                "filename": filename, "is_me": is_me})
                return
            except Exception as e:
                self._append(f"[图片显示失败: {e}]\n", "sys")
                return

        # 无 PIL，保存到文件
        path = self._save_file(filename or "image.png", data)
        self._append(f"[收到图片: {filename}，已保存到 {path}]\n", "file")
        self._end_span({"name": name, "text": "", "ts": ts, "type": "image",
                        "filename": filename, "is_me": is_me})

    def show_file(self, name, data, is_me, ts, filename=""):
        self._begin_span()
        path = self._save_file(filename, data)
        size_str = _fmt_size(len(data))
        self._append(f"[{ts}] ", "ts")
        display = "我" if is_me else name
        t = "me" if is_me else "other"
        self._append(f"{display} ", t)
        self._append(f"发送了文件: {filename} ({size_str})\n  已保存到: {path}\n", "file")
        self._end_span({"name": name, "text": "", "ts": ts, "type": "file",
                        "filename": filename, "is_me": is_me})

    def update_users(self, names_csv):
        self.user_lb.delete(0, END)
        if names_csv:
            for n in names_csv.split(","):
                if n:
                    display = f"{n} (我)" if n == self.name else n
                    self.user_lb.insert(END, display)

    def _save_file(self, filename, data):
        os.makedirs(RECEIVE_DIR, exist_ok=True)
        base, ext = os.path.splitext(filename)
        path = os.path.join(RECEIVE_DIR, filename)
        i = 1
        while os.path.exists(path):
            path = os.path.join(RECEIVE_DIR, f"{base}_{i}{ext}")
            i += 1
        with open(path, "wb") as f:
            f.write(data)
        return path

    # ======================== 会话配置（记住上次 IP/昵称） ========================

    def _load_config(self):
        try:
            with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            return {}

    def _save_config(self):
        try:
            with open(CONFIG_FILE, "w", encoding="utf-8") as f:
                json.dump(self.config, f, ensure_ascii=False, indent=2)
        except OSError:
            pass

    # ======================== 引用消息 ========================

    def _begin_span(self):
        self._span_start = self.chat.index("end-1c")

    def _end_span(self, info):
        try:
            end = self.chat.index("end-1c")
            self._msg_spans.append((self._span_start, end, info))
            self._msg_spans = self._msg_spans[-500:]
        except Exception:
            pass

    def _on_chat_right_click(self, event):
        """右键点击消息 -> 设为引用目标"""
        idx = self.chat.index(f"@{event.x},{event.y}")
        for start, end, info in reversed(self._msg_spans):
            try:
                if self.chat.compare(start, "<=", idx) and self.chat.compare(idx, "<=", end):
                    self._set_quote(info)
                    return
            except Exception:
                continue

    def _set_quote(self, info):
        self._quote_target = info
        label = f"引用 {info.get('name', '')}: {(info.get('text') or info.get('filename') or '')[:40]}"
        self.quote_label.config(text=label)
        self.quote_bar.pack(fill="x", pady=(4, 0), before=self.bottom_frame)
        self.entry.focus()

    def _clear_quote(self):
        self._quote_target = None
        self.quote_bar.pack_forget()

    def _alert_mention(self):
        """被 @ 到时播放系统警告音（Windows）"""
        try:
            import winsound
            winsound.MessageBeep(winsound.MB_ICONASTERISK)
        except Exception:
            pass

    def _on_user_dblclick(self, _event):
        """双击用户名 -> 插入 /w 昵称 到输入框"""
        sel = self.user_lb.curselection()
        if not sel:
            return
        raw = self.user_lb.get(sel[0])
        # 去掉 "(我)" 后缀
        name = raw.replace(" (我)", "").strip()
        self.input_var.set(f"/w {name} ")
        self.entry.focus()
        self.entry.icursor(END)

    # ======================== 连接 ========================

    def host_mode(self):
        """创建房间：启动服务器 + 本地连接"""
        if self.connected:
            messagebox.showwarning("提示", "已经连接了，请先断开")
            return

        name = simpledialog.askstring("昵称", "请输入你的昵称:", parent=self.root,
                                      initialvalue=self.config.get("last_name", ""))
        if not name:
            return
        self.name = name.strip()

        # 启动服务器
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            srv.bind(("0.0.0.0", PORT))
            srv.listen()
        except OSError as e:
            messagebox.showerror("错误", f"无法启动服务器:\n{e}\n端口 {PORT} 可能被占用")
            return
        self.server_sock = srv
        self.running = True

        lan_ip = _get_lan_ip()
        self.status_var.set(f" 主机模式  IP: {lan_ip}:{PORT}  昵称: {self.name}")
        self.info_var.set(f"IP: {lan_ip}\n端口: {PORT}")

        # 后台接收连接
        import server as srv_mod

        def accept_loop():
            while self.running:
                try:
                    conn, addr = srv.accept()
                    threading.Thread(target=srv_mod.handle_client,
                                     args=(conn, addr), daemon=True).start()
                except OSError:
                    break

        threading.Thread(target=accept_loop, daemon=True).start()

        # 本地连接
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            self.sock.connect(("127.0.0.1", PORT))
        except OSError as e:
            messagebox.showerror("错误", f"本地连接失败: {e}")
            self._cleanup_server()
            return

        # 登录
        recv_msg(self.sock)  # 收 "请输入昵称"
        send_msg(self.sock, {"type": "text", "text": self.name})

        self.connected = True
        self.config["last_name"] = self.name
        self.config["last_ip"] = lan_ip
        self._save_config()
        self.show_system(f"房间已创建！局域网 IP: {lan_ip}:{PORT}")
        self.show_system("把 IP 地址告诉朋友，他们运行 client.py -> [加入房间] 即可")
        self.show_system("点击 [图片] 按钮可发送图片，[文件] 按钮发送任意文件")

        threading.Thread(target=self._recv_loop, daemon=True).start()
        self.entry.focus()

    def join_mode(self):
        """加入房间：连接到已有服务器"""
        if self.connected:
            messagebox.showwarning("提示", "已经连接了，请先断开")
            return

        dlg = Toplevel(self.root)
        dlg.title("加入房间")
        dlg.geometry("320x200")
        dlg.transient(self.root)
        dlg.grab_set()
        dlg.resizable(False, False)

        ttk.Label(dlg, text="服务器 IP 地址:", font=("Microsoft YaHei", 10)).pack(pady=(18, 4))
        ip_var = StringVar(value=self.config.get("last_ip", ""))
        ip_entry = ttk.Entry(dlg, textvariable=ip_var, width=28, font=("Consolas", 11))
        ip_entry.pack(pady=4)
        ip_entry.focus()

        ttk.Label(dlg, text="你的昵称:", font=("Microsoft YaHei", 10)).pack(pady=4)
        name_var = StringVar(value=self.config.get("last_name", ""))
        name_entry = ttk.Entry(dlg, textvariable=name_var, width=28, font=("Microsoft YaHei", 10))
        name_entry.pack(pady=4)

        result = {}

        def do_connect():
            ip = ip_var.get().strip()
            nm = name_var.get().strip()
            if not ip or not nm:
                messagebox.showwarning("提示", "IP 和昵称不能为空", parent=dlg)
                return
            result["ip"] = ip
            result["name"] = nm
            dlg.destroy()

        ttk.Button(dlg, text="连接", command=do_connect).pack(pady=12)
        dlg.bind("<Return>", lambda e: do_connect())

        self.root.wait_window(dlg)
        if not result:
            return

        self.name = result["name"]
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            self.sock.connect((result["ip"], PORT))
        except OSError as e:
            messagebox.showerror("连接失败",
                                 f"无法连接到 {result['ip']}:{PORT}\n{e}\n"
                                 "请确认对方已运行服务器，且在同一局域网。")
            return

        # 登录
        recv_msg(self.sock)  # 收 "请输入昵称"
        send_msg(self.sock, {"type": "text", "text": self.name})

        self.connected = True
        self.running = True
        self.config["last_name"] = self.name
        self.config["last_ip"] = result["ip"]
        self._save_config()
        self.status_var.set(f" 已连接  {result['ip']}:{PORT}  昵称: {self.name}")
        self.info_var.set(f"服务器: {result['ip']}\n端口: {PORT}")

        threading.Thread(target=self._recv_loop, daemon=True).start()
        self.show_system(f"已连接到 {result['ip']}:{PORT}")
        self.entry.focus()

    def disconnect(self):
        """主动断开"""
        if not self.connected:
            return
        try:
            send_msg(self.sock, {"type": "text", "text": "/quit"})
        except OSError:
            pass
        self._on_disconnect()

    def _on_disconnect(self):
        self.connected = False
        self.running = False
        if self.sock:
            try:
                self.sock.close()
            except OSError:
                pass
            self.sock = None
        self._cleanup_server()
        self.status_var.set(" 未连接")
        self.info_var.set("未连接")
        self.user_lb.delete(0, END)
        self.show_system("已断开连接")

    def _cleanup_server(self):
        if self.server_sock:
            try:
                self.server_sock.close()
            except OSError:
                pass
            self.server_sock = None

    # ======================== 接收循环 ========================

    def _recv_loop(self):
        try:
            while self.connected:
                header, payload = recv_msg(self.sock)
                if header is None:
                    break

                tp = header.get("type", "system")
                name = header.get("name", "")
                text = header.get("text", "")
                ts = header.get("timestamp", datetime.now().strftime("%H:%M:%S"))
                fn = header.get("filename", "")
                is_me = (name == self.name and tp != "whisper")

                if tp == "system":
                    self.root.after(0, lambda t=text: self.show_system(t))
                elif tp == "text":
                    q = header.get("quote") if isinstance(header.get("quote"), dict) else None
                    self.root.after(0, lambda n=name, t=text, m=is_me, d=ts, q=q:
                                    self.show_chat_msg(n, t, m, d, quote=q))
                    if not is_me and f"@{self.name}" in text:
                        self._alert_mention()
                elif tp == "image":
                    self.root.after(0, lambda n=name, p=payload, m=is_me, d=ts, f=fn:
                                    self.show_image(n, p, m, d, f))
                elif tp == "file":
                    self.root.after(0, lambda n=name, p=payload, m=is_me, d=ts, f=fn:
                                    self.show_file(n, p, m, d, f))
                elif tp == "whisper":
                    self.root.after(0, lambda n=name, t=text, d=ts:
                                    self.show_chat_msg(n, t, False, d, "whisper"))
                    if f"@{self.name}" in text:
                        self._alert_mention()
                elif tp == "users":
                    self.root.after(0, lambda t=text: self.update_users(t))
        except OSError:
            pass
        finally:
            self.root.after(0, lambda: self._on_disconnect())

    # ======================== 发送 ========================

    def send_text(self):
        if not self.connected:
            messagebox.showwarning("提示", "请先连接到聊天室")
            return
        text = self.input_var.get()
        if not text.strip():
            return

        # 客户端命令
        if text.strip() == "/clear":
            self.clear_chat()
            self.input_var.set("")
            return

        try:
            header = {"type": "text", "text": text}
            quote = self._quote_target
            if quote:
                header["quote"] = quote
                self._clear_quote()
            send_msg(self.sock, header)
            self.input_var.set("")
            # 本地回显自己发送的消息（命令由服务器回复，不重复显示）
            if not text.strip().startswith("/"):
                ts = datetime.now().strftime("%H:%M:%S")
                self.show_chat_msg(self.name, text, True, ts, quote=quote)
        except OSError:
            self._on_disconnect()
            messagebox.showerror("错误", "发送失败，连接已断开")

    def send_image(self):
        if not self.connected:
            messagebox.showwarning("提示", "请先连接到聊天室")
            return

        path = filedialog.askopenfilename(
            title="选择图片",
            filetypes=[("图片", "*.png *.jpg *.jpeg *.gif *.bmp *.webp *.tiff"),
                       ("所有文件", "*.*")])
        if not path:
            return

        try:
            with open(path, "rb") as f:
                data = f.read()
        except OSError as e:
            messagebox.showerror("错误", f"读取失败: {e}")
            return

        if len(data) > 10 * 1024 * 1024:
            if not messagebox.askyesno("确认", "图片超过 10MB，传输可能较慢，确定发送？"):
                return

        fn = os.path.basename(path)
        try:
            send_msg(self.sock, {"type": "image", "filename": fn}, data)
            # 本地回显自己发送的图片（聊天中直接预览）
            ts = datetime.now().strftime("%H:%M:%S")
            self.show_image(self.name, data, True, ts, fn)
        except OSError:
            self._on_disconnect()
            messagebox.showerror("错误", "发送失败，连接已断开")

    def send_file(self):
        if not self.connected:
            messagebox.showwarning("提示", "请先连接到聊天室")
            return

        path = filedialog.askopenfilename(title="选择文件")
        if not path:
            return

        try:
            with open(path, "rb") as f:
                data = f.read()
        except OSError as e:
            messagebox.showerror("错误", f"读取失败: {e}")
            return

        if len(data) > 50 * 1024 * 1024:
            if not messagebox.askyesno("确认", "文件超过 50MB，传输可能较慢，确定发送？"):
                return

        fn = os.path.basename(path)
        try:
            send_msg(self.sock, {"type": "file", "filename": fn}, data)
        except OSError:
            self._on_disconnect()
            messagebox.showerror("错误", "发送失败，连接已断开")

    # ======================== 工具 ========================

    def clear_chat(self):
        self.chat.config(state="normal")
        self.chat.delete(1.0, END)
        self.chat.config(state="disabled")
        self._img_refs.clear()
        self._msg_spans.clear()

    def save_log(self):
        path = filedialog.asksaveasfilename(
            title="保存聊天记录",
            defaultextension=".txt",
            filetypes=[("文本文件", "*.txt"), ("所有文件", "*.*")])
        if not path:
            return
        content = self.chat.get(1.0, END)
        try:
            with open(path, "w", encoding="utf-8") as f:
                f.write(content)
            messagebox.showinfo("成功", f"已保存到:\n{path}")
        except OSError as e:
            messagebox.showerror("错误", f"保存失败: {e}")

    def show_help(self):
        messagebox.showinfo("命令帮助",
            "========== 命令列表 ==========\n"
            "/help            显示帮助\n"
            "/who             查看在线用户\n"
            "/w <昵称> <消息>  私聊\n"
            "/nick <新昵称>    改名\n"
            "/clear           清屏（仅自己）\n"
            "/quit            退出聊天\n"
            "==============================\n\n"
            "工具栏:\n"
            "[图片] 发送图片（聊天中直接预览）\n"
            "[文件] 发送任意文件\n"
            "[清屏] 清空聊天窗口\n\n"
            "技巧:\n"
            "双击右侧用户名可快速私聊\n"
            "右键点击聊天消息可引用该消息\n"
            "被 @昵称 提到时会播放提示音\n"
            "Shift+回车 可在输入框换行")

    def show_about(self):
        messagebox.showinfo("关于",
            "局域网聊天 v2.0\n"
            "支持文字 / 图片 / 文件传输\n\n"
            f"图片预览: {'已启用 (Pillow)' if HAS_PIL else '未启用 (pip install Pillow)'}")

    def on_close(self):
        if self.connected:
            self.disconnect()
        self.running = False
        self._cleanup_server()
        self.root.destroy()


# ======================== 工具函数 ========================

def _fmt_size(n):
    if n < 1024:
        return f"{n} B"
    if n < 1024 * 1024:
        return f"{n/1024:.1f} KB"
    return f"{n/1024/1024:.1f} MB"


def _get_lan_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except OSError:
        return "127.0.0.1"


def main():
    root = Tk()
    app = ChatClient(root)

    app.show_system("欢迎使用局域网聊天 v2.0！")
    app.show_system("点击菜单 [连接] -> [创建房间] 或 [加入房间] 开始")
    if not HAS_PIL:
        app.show_system("提示: 未安装 Pillow，图片将保存为文件。运行 pip install Pillow 可启用内联预览。")

    root.mainloop()


if __name__ == "__main__":
    main()
