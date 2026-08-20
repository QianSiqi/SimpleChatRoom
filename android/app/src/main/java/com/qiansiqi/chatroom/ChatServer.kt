package com.qiansiqi.chatroom

import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 局域网聊天服务器（与 server.py 等价）
 *
 * 主机模式使用：在本机 [ChatRoomConstants.PORT] 端口启动 TCP 服务器，
 * 广播文字/图片/文件，支持命令 /quit /help /who /nick /w。
 */
class ChatServer(private val port: Int = ChatRoomConstants.PORT) {

    /** 调试日志回调（可选） */
    var logListener: ((String) -> Unit)? = null

    /** 聊天记录保存文件（可选，设置后所有聊天内容会追加写入） */
    var historyFile: File? = null

    private val historyLock = Any()

    private val clients = mutableMapOf<Socket, String>()  // conn -> name
    private val lock = Any()

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val isRunning: Boolean get() = running

    /** 启动服务器；端口被占用时抛异常 */
    fun start() {
        if (running) return
        try {
            serverSocket = ServerSocket(port)
        } catch (e: Exception) {
            throw IllegalStateException("端口 $port 被占用或无法监听: ${e.message}", e)
        }
        running = true
        acceptThread = Thread { acceptLoop() }.apply {
            name = "chat-server-accept"
            isDaemon = true
            start()
        }
        logListener?.invoke("服务器已启动，端口 $port")
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(lock) {
            clients.keys.forEach { runCatching { it.close() } }
            clients.clear()
        }
    }

    /** 保存一行聊天记录到 historyFile（线程安全） */
    private fun saveHistory(line: String) {
        val f = historyFile ?: return
        try {
            synchronized(historyLock) {
                f.parentFile?.mkdirs()
                f.appendText(line + "\n", Charsets.UTF_8)
            }
        } catch (e: Exception) {
            // 忽略写入错误
        }
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val sock = serverSocket?.accept() ?: break
                Thread { handleClient(sock) }.apply {
                    name = "chat-server-client"
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                if (running) logListener?.invoke("接受连接失败: ${e.message}")
                break
            }
        }
    }

    /** 处理单个客户端连接（与 server.py handle_client 等价） */
    private fun handleClient(sock: Socket) {
        var name = ""
        try {
            // ---- 登录阶段 ----
            ChatProtocol.sendMsg(sock, systemMsg("请输入你的昵称:"))
            val (header, _) = ChatProtocol.recvMsg(sock) ?: run {
                sock.close()
                return
            }
            name = header.optString("text", "").trim()
                .ifEmpty { "用户${sock.inetAddress}" }

            synchronized(lock) { clients[sock] = name }
            logListener?.invoke("[+] $name (${sock.inetAddress}) 加入，当前在线 ${clients.size} 人")
            saveHistory("[${fullTimestamp()}] $name 加入了聊天室")

            broadcast(systemMsg("$name 加入了聊天室"), sender = sock)
            ChatProtocol.sendMsg(sock, systemMsg("欢迎！输入 /help 查看命令，/quit 退出。"))
            broadcastUserList()

            // ---- 消息循环 ----
            while (running) {
                val (h, payload) = ChatProtocol.recvMsg(sock) ?: break
                val msgType = h.optString("type", "text")
                val text = h.optString("text", "").trim()
                h.put("name", name)
                h.put("timestamp", timestamp())

                when (msgType) {
                    "text" -> {
                        if (text.isEmpty()) continue
                        when {
                            text == "/quit" -> break
                            text == "/help" ->
                                ChatProtocol.sendMsg(sock, systemMsg(helpText()))
                            text == "/who" -> {
                                val count = synchronized(lock) { clients.size }
                                val names = synchronized(lock) { clients.values.joinToString(", ") }
                                ChatProtocol.sendMsg(sock, systemMsg("在线用户 ($count): $names"))
                            }
                            text.startsWith("/nick ") -> {
                                val newName = text.substring(6).trim()
                                if (newName.isNotEmpty()) {
                                    val old = name
                                    name = newName
                                    synchronized(lock) { clients[sock] = name }
                                    h.put("name", name)
                                    saveHistory("[${fullTimestamp()}] $old 改名为 $name")
                                    broadcast(systemMsg("$old 改名为 $name"))
                                    broadcastUserList()
                                }
                            }
                            text.startsWith("/w ") -> {
                                val parts = text.substring(3).trim().split(Regex("\\s+"), limit = 2)
                                if (parts.size < 2) {
                                    ChatProtocol.sendMsg(sock, systemMsg("用法: /w <昵称> <消息>"))
                                } else {
                                    val target = findClientByName(parts[0])
                                    if (target != null && target !== sock) {
                                        saveHistory("[${fullTimestamp()}] $name 私聊 ${parts[0]}: ${parts[1]}")
                                        ChatProtocol.sendMsg(target, whisperMsg(name, parts[1]))
                                        ChatProtocol.sendMsg(
                                            sock, whisperMsg(name, "(对 ${parts[0]}) ${parts[1]}")
                                        )
                                    } else {
                                        ChatProtocol.sendMsg(sock, systemMsg("找不到用户: ${parts[0]}"))
                                    }
                                }
                            }
                            else -> {
                                h.put("text", text)
                                logListener?.invoke("[${h.optString("timestamp")}] $name: $text")
                                saveHistory("[${fullTimestamp()}] $name: $text")
                                broadcast(h, payload, sender = sock)
                            }
                        }
                    }
                    "image", "file" -> {
                        val filename = h.optString("filename", "")
                        val size = payload.size
                        logListener?.invoke("[${h.optString("timestamp")}] $name 发送$msgType: $filename ($size bytes)")
                        saveHistory("[${fullTimestamp()}] $name 发送$msgType: $filename ($size bytes)")
                        // 给发送者确认
                        ChatProtocol.sendMsg(sock, systemMsg("已发送 $msgType: $filename (${formatSize(size.toLong())})"))
                        broadcast(h, payload, sender = sock)
                    }
                }
            }
        } catch (e: Exception) {
            if (running) logListener?.invoke("客户端处理异常: ${e.message}")
        } finally {
            removeClient(sock)
        }
    }

    /** 广播消息给所有在线用户（可排除发送者） */
    private fun broadcast(header: JSONObject, payload: ByteArray = ByteArray(0), sender: Socket? = null) {
        val targets = synchronized(lock) { clients.keys.toList() }
        for (conn in targets) {
            if (conn === sender) continue
            try {
                ChatProtocol.sendMsg(conn, header, payload)
            } catch (e: Exception) {
                removeClient(conn)
            }
        }
    }

    private fun broadcastUserList() {
        val names = synchronized(lock) { clients.values.joinToString(",") }
        broadcast(JSONObject().apply {
            put("type", "users")
            put("text", names)
            put("timestamp", timestamp())
        })
    }

    private fun findClientByName(targetName: String): Socket? =
        synchronized(lock) { clients.entries.firstOrNull { it.value == targetName }?.key }

    private fun removeClient(sock: Socket) {
        val name = synchronized(lock) { clients.remove(sock) }
        runCatching { sock.close() }
        if (name != null) {
            saveHistory("[${fullTimestamp()}] $name 离开了聊天室")
            broadcast(systemMsg("$name 离开了聊天室"))
            logListener?.invoke("[-] $name 离开，当前在线 ${clients.size} 人")
            broadcastUserList()
        }
    }

    companion object {
        const val DEFAULT_PORT = 5000

        fun systemMsg(text: String) = JSONObject().apply {
            put("type", "system")
            put("text", text)
            put("timestamp", timestamp())
        }

        fun whisperMsg(name: String, text: String) = JSONObject().apply {
            put("type", "whisper")
            put("name", name)
            put("text", text)
            put("timestamp", timestamp())
        }

        fun timestamp(): String =
            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

        fun fullTimestamp(): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        fun formatSize(n: Long): String = when {
            n < 1024 -> "$n B"
            n < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", n / 1024.0)
            else -> String.format(Locale.US, "%.1f MB", n / 1024.0 / 1024.0)
        }

        fun helpText(): String =
            "========== 命令列表 ==========\n" +
            "/help            显示此帮助\n" +
            "/who             查看在线用户\n" +
            "/w <昵称> <消息>  私聊\n" +
            "/nick <新昵称>    改名\n" +
            "/quit            退出聊天\n" +
            "==============================\n" +
            "界面按钮可直接发送图片/文件"
    }
}

/** 公共常量（与 client.py / server.py 对应） */
object ChatRoomConstants {
    const val PORT = 5000
}
