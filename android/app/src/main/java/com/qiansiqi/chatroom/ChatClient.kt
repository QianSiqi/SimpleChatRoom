package com.qiansiqi.chatroom

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 聊天客户端（与 client.py 的连接与接收逻辑等价）
 *
 * 负责: 建立连接、登录握手（收"请输入昵称"后发送昵称）、
 * 后台接收循环、发送文字/图片/文件。
 */
class ChatClient(private val listener: Listener) {

    interface Listener {
        fun onSystem(text: String, ts: String)
        fun onText(name: String, text: String, isMe: Boolean, ts: String, quote: JSONObject?)
        fun onImage(name: String, payload: ByteArray, isMe: Boolean, ts: String, filename: String)
        fun onFile(name: String, payload: ByteArray, isMe: Boolean, ts: String, filename: String)
        fun onWhisper(name: String, text: String, ts: String, quote: JSONObject?)
        fun onUsers(namesCsv: String)
        /** 连接断开（服务器关闭/网络异常/主动断开都会触发） */
        fun onDisconnected()
    }

    var name: String = ""
        private set

    @Volatile var connected: Boolean = false
        private set

    private var sock: Socket? = null
    private var recvThread: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    /** 发送专用线程池：所有 socket 写入都在后台线程执行（主线程写 socket 会被 Android 拒绝） */
    private val sendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "chat-client-send").apply { isDaemon = true }
    }

    /**
     * 连接服务器（在后台线程执行），回调在主线程。
     * onResult(成功, 错误信息)
     */
    fun connect(ip: String, port: Int, nickname: String, onResult: (Boolean, String?) -> Unit) {
        Thread {
            var s: Socket? = null
            try {
                s = Socket()
                s.connect(InetSocketAddress(ip, port), 8000)
                sock = s

                // 登录握手: 收 "请输入昵称" 再发送昵称
                if (ChatProtocol.recvMsg(s) == null) {
                    main.post { onResult(false, "服务器未响应，请检查 IP 和端口") }
                    return@Thread
                }
                ChatProtocol.sendMsg(s, JSONObject().apply {
                    put("type", "text")
                    put("text", nickname)
                })
                name = nickname
                connected = true
                main.post { onResult(true, null) }
                startRecvLoop(s)
            } catch (e: Exception) {
                runCatching { s?.close() }
                sock = null
                main.post { onResult(false, e.message ?: "连接失败") }
            }
        }.apply {
            name = "chat-client-connect"
            isDaemon = true
            start()
        }
    }

    /** 后台接收循环（与 client.py _recv_loop 等价） */
    private fun startRecvLoop(s: Socket) {
        recvThread = Thread {
            try {
                while (connected) {
                    val (h, payload) = ChatProtocol.recvMsg(s) ?: break
                    val tp = h.optString("type", "system")
                    val nm = h.optString("name", "")
                    val text = h.optString("text", "")
                    val ts = h.optString("timestamp", ChatServer.timestamp())
                    val fn = h.optString("filename", "")
                    val quote = h.optJSONObject("quote")
                    val isMe = nm == name && tp != "whisper"

                    main.post {
                        when (tp) {
                            "system" -> listener.onSystem(text, ts)
                            "text" -> listener.onText(nm, text, isMe, ts, quote)
                            "image" -> listener.onImage(nm, payload, isMe, ts, fn)
                            "file" -> listener.onFile(nm, payload, isMe, ts, fn)
                            "whisper" -> listener.onWhisper(nm, text, ts, quote)
                            "users" -> listener.onUsers(text)
                        }
                    }
                }
            } catch (e: Exception) {
                // 连接异常，走 onDisconnected
            } finally {
                connected = false
                main.post { listener.onDisconnected() }
            }
        }.apply {
            name = "chat-client-recv"
            isDaemon = true
            start()
        }
    }

    // ======================== 发送 ========================
    // 注意：Android 禁止在主线程进行 Socket 读写（会抛 NetworkOnMainThreadException），
    // 所以所有发送都提交到后台线程执行。

    fun sendText(text: String, quote: JSONObject? = null) {
        val s = sock ?: return
        val header = JSONObject().apply {
            put("type", "text")
            put("text", text)
            if (quote != null) put("quote", quote)
        }
        sendExecutor.execute {
            try {
                ChatProtocol.sendMsg(s, header)
            } catch (e: Exception) {
                forceDisconnect()
            }
        }
    }

    fun sendImage(filename: String, data: ByteArray) = sendPayload("image", filename, data)

    fun sendFile(filename: String, data: ByteArray) = sendPayload("file", filename, data)

    private fun sendPayload(type: String, filename: String, data: ByteArray) {
        val s = sock ?: return
        val header = JSONObject().apply {
            put("type", type)
            put("filename", filename)
        }
        sendExecutor.execute {
            try {
                ChatProtocol.sendMsg(s, header, data)
            } catch (e: Exception) {
                forceDisconnect()
            }
        }
    }

    /** 主动断开：先发送 /quit 再关闭连接（在发送线程中执行，避免主线程网络操作） */
    fun disconnect() {
        if (!connected) return
        val s = sock ?: return
        sendExecutor.execute {
            try {
                ChatProtocol.sendMsg(s, JSONObject().apply {
                    put("type", "text")
                    put("text", "/quit")
                })
            } catch (e: Exception) {
                // ignore
            }
            closeSocket()
        }
    }

    fun forceDisconnect() {
        closeSocket()
    }

    private fun closeSocket() {
        connected = false
        runCatching { sock?.close() }
        sock = null
    }
}
