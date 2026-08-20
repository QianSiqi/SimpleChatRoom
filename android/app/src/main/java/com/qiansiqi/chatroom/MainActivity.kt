package com.qiansiqi.chatroom

import android.database.Cursor
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主界面（对应 client.py 的 GUI）
 *
 * 登录面板: 输入昵称 -> 创建房间（启动本机服务器）/ 加入房间（输入 IP）
 * 聊天面板: 消息列表、在线用户、文字/图片/文件发送、命令支持
 */
class MainActivity : AppCompatActivity() {

    // ---- 登录面板 ----
    private lateinit var loginPanel: ScrollView
    private lateinit var etNickname: EditText
    private lateinit var btnCreateRoom: Button
    private lateinit var btnJoinRoom: Button
    private lateinit var tvLoginHint: TextView

    // ---- 聊天面板 ----
    private lateinit var chatPanel: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private lateinit var rvMessages: RecyclerView
    private lateinit var quoteBar: LinearLayout
    private lateinit var tvQuoteBar: TextView
    private lateinit var etInput: EditText
    private lateinit var btnImage: Button
    private lateinit var btnFile: Button
    private lateinit var btnSend: Button
    private lateinit var tvStatus: TextView

    // ---- 状态 ----
    private var chatClient: ChatClient? = null
    private var chatServer: ChatServer? = null
    private val messages = mutableListOf<ChatMessage>()
    private lateinit var adapter: MessageAdapter
    private val users = mutableListOf<String>()
    private var inChat = false
    private var connecting = false
    private var hostMode = false
    private var quoteTarget: ChatMessage? = null

    /** 记住上次会话的 IP / 昵称 */
    private val prefs by lazy { getSharedPreferences("chat_session", MODE_PRIVATE) }

    // ---- 文件选择 ----
    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) sendPicked(uri, isImage = true)
    }
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) sendPicked(uri, isImage = false)
    }

    // ---- 客户端事件回调（与 client.py _recv_loop 对应） ----
    private val clientListener = object : ChatClient.Listener {
        override fun onSystem(text: String, ts: String) {
            addMessage(ChatMessage(MsgType.SYSTEM, text = text, ts = ts))
        }

        override fun onText(name: String, text: String, isMe: Boolean, ts: String, quote: JSONObject?) {
            val myName = chatClient?.name ?: ""
            if (!isMe && myName.isNotEmpty() && text.contains("@" + myName)) {
                alertMention()
            }
            addMessage(ChatMessage(
                MsgType.TEXT, name = name, text = text, ts = ts, isMe = isMe,
                quote = quote?.toQuote()
            ))
        }

        override fun onImage(name: String, payload: ByteArray, isMe: Boolean, ts: String, filename: String) {
            // 后台解码缩略图，避免卡顿
            Thread {
                val bmp = ImageUtil.decodeScaled(payload, 900)
                runOnUiThread {
                    addMessage(ChatMessage(MsgType.IMAGE, name = name, ts = ts, filename = filename, isMe = isMe, image = bmp))
                }
            }.start()
        }

        override fun onFile(name: String, payload: ByteArray, isMe: Boolean, ts: String, filename: String) {
            // 后台保存文件
            Thread {
                val path = saveReceived(filename, payload)
                runOnUiThread {
                    addMessage(ChatMessage(
                        MsgType.FILE, name = name, ts = ts, filename = filename,
                        sizeText = ChatServer.formatSize(payload.size.toLong()),
                        savedPath = path, isMe = isMe
                    ))
                }
            }.start()
        }

        override fun onWhisper(name: String, text: String, ts: String, quote: JSONObject?) {
            val myName = chatClient?.name ?: ""
            if (myName.isNotEmpty() && text.contains("@" + myName)) {
                alertMention()
            }
            addMessage(ChatMessage(
                MsgType.WHISPER, name = name, text = text, ts = ts,
                quote = quote?.toQuote()
            ))
        }

        override fun onUsers(namesCsv: String) {
            users.clear()
            namesCsv.split(",").filter { it.isNotEmpty() }.forEach { users.add(it) }
        }

        override fun onDisconnected() = runOnUiThread { handleDisconnected() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        loginPanel = findViewById(R.id.loginPanel)
        etNickname = findViewById(R.id.etNickname)
        btnCreateRoom = findViewById(R.id.btnCreateRoom)
        btnJoinRoom = findViewById(R.id.btnJoinRoom)
        tvLoginHint = findViewById(R.id.tvLoginHint)

        chatPanel = findViewById(R.id.chatPanel)
        toolbar = findViewById(R.id.toolbar)
        rvMessages = findViewById(R.id.rvMessages)
        quoteBar = findViewById(R.id.quoteBar)
        tvQuoteBar = findViewById(R.id.tvQuoteBar)
        etInput = findViewById(R.id.etInput)
        btnImage = findViewById(R.id.btnImage)
        btnFile = findViewById(R.id.btnFile)
        btnSend = findViewById(R.id.btnSend)
        tvStatus = findViewById(R.id.tvStatus)

        // 记住上次的昵称
        etNickname.setText(prefs.getString("last_name", ""))

        tvLoginHint.text = "本机局域网 IP: ${NetworkUtil.getLanIp()}\n" +
                "创建房间后，把 IP 告诉朋友，他们选择 [加入房间] 即可"

        adapter = MessageAdapter(messages)
        rvMessages.layoutManager = LinearLayoutManager(this)
        rvMessages.adapter = adapter
        setSupportActionBar(toolbar)

        // 长按消息 -> 引用
        adapter.onMessageLongClick = { msg ->
            if (msg.type != MsgType.SYSTEM) {
                setQuote(msg)
                true
            } else false
        }
        findViewById<Button>(R.id.btnCancelQuote).setOnClickListener { clearQuote() }

        btnCreateRoom.setOnClickListener { createRoom() }
        btnJoinRoom.setOnClickListener { showJoinDialog() }

        btnSend.setOnClickListener { sendText() }
        btnImage.setOnClickListener {
            if (checkConnected()) imagePicker.launch("image/*")
        }
        btnFile.setOnClickListener {
            if (checkConnected()) filePicker.launch(arrayOf("*/*"))
        }
        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendText()
                true
            } else false
        }

        showLoginPanel()

        // 调试/自动化入口：可直接通过 intent 参数自动加入房间，无需手动输入
        // 用法: adb shell am start -n com.qiansiqi.chatroom/.MainActivity \
        //       --es join_ip 192.168.1.100 --es join_name 我的昵称 [--ei join_port 5000]
        intent.getStringExtra("join_ip")?.let { ip ->
            val name = intent.getStringExtra("join_name")
                ?.takeIf { it.isNotBlank() }
                ?: etNickname.text.toString().trim().ifEmpty { "android" }
            val port = intent.getIntExtra("join_port", ChatRoomConstants.PORT)
            etNickname.setText(name)
            joinRoom(ip, port, name)
        }
    }

    // ======================== 登录流程 ========================

    private fun createRoom() {
        val nickname = etNickname.text.toString().trim()
        if (nickname.isEmpty()) {
            toast("请输入昵称")
            return
        }
        if (connecting) return
        connecting = true
        setLoginButtonsEnabled(false)
        tvLoginHint.text = "正在创建房间…"

        Thread {
            try {
                // 启动服务器（与 server.py main() 对应），聊天记录保存到文件
                val server = ChatServer().apply {
                    historyFile = File(getExternalFilesDir(null), "server_history.log")
                }
                server.start()
                chatServer = server
                // 本机连接（与 client.py host_mode 对应）
                chatClient = ChatClient(clientListener)
                chatClient!!.connect("127.0.0.1", ChatRoomConstants.PORT, nickname) { ok, err ->
                    runOnUiThread {
                        connecting = false
                        setLoginButtonsEnabled(true)
                        if (ok) {
                            enteredChat("127.0.0.1", ChatRoomConstants.PORT, host = true)
                        } else {
                            chatServer?.stop()
                            chatServer = null
                            tvLoginHint.text = loginHintText()
                            toast("本地连接失败: $err")
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    connecting = false
                    setLoginButtonsEnabled(true)
                    tvLoginHint.text = loginHintText()
                    toast("无法启动服务器: ${e.message}")
                }
            }
        }.start()
    }

    private fun showJoinDialog() {
        if (connecting) return
        val nickname = etNickname.text.toString().trim()
        if (nickname.isEmpty()) {
            toast("请先在下方输入昵称")
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_join, null)
        val etIp = view.findViewById<EditText>(R.id.etIp)
        val etPort = view.findViewById<EditText>(R.id.etPort)
        val etJoinName = view.findViewById<EditText>(R.id.etJoinName)
        // 记住上次会话的 IP / 昵称
        etIp.setText(prefs.getString("last_ip", ""))
        etJoinName.setText(nickname)

        MaterialAlertDialogBuilder(this)
            .setTitle("加入房间")
            .setView(view)
            .setPositiveButton("连接", null)
            .setNegativeButton("取消", null)
            .create()
            .apply {
                setOnShowListener {
                    getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        // 兼容中文输入法：全角句号/空格统一转成半角点号
                        val ip = etIp.text.toString().trim()
                            .replace("。", ".")
                            .replace("．", ".")
                            .replace(" ", "")
                        val port = etPort.text.toString().trim().toIntOrNull() ?: ChatRoomConstants.PORT
                        val nm = etJoinName.text.toString().trim()
                        if (ip.isEmpty() || nm.isEmpty()) {
                            toast("IP 和昵称不能为空")
                            return@setOnClickListener
                        }
                        dismiss()
                        joinRoom(ip, port, nm)
                    }
                }
            }
            .show()
    }

    private fun joinRoom(ip: String, port: Int, nickname: String) {
        connecting = true
        setLoginButtonsEnabled(false)
        tvLoginHint.text = "正在连接 $ip:$port …"
        chatClient = ChatClient(clientListener)
        chatClient!!.connect(ip, port, nickname) { ok, err ->
            runOnUiThread {
                connecting = false
                setLoginButtonsEnabled(true)
                if (ok) {
                    enteredChat(ip, port, host = false)
                } else {
                    tvLoginHint.text = loginHintText()
                    toast("连接失败: $err")
                }
            }
        }
    }

    private fun enteredChat(ip: String, port: Int, host: Boolean) {
        hostMode = host
        inChat = true
        messages.clear()
        adapter.notifyDataSetChanged()
        users.clear()

        loginPanel.isVisible = false
        chatPanel.isVisible = true

        // 记住本次会话的 IP / 昵称
        prefs.edit()
            .putString("last_name", chatClient?.name ?: "")
            .putString("last_ip", if (host) NetworkUtil.getLanIp() else ip)
            .apply()

        supportActionBar?.title = "局域网聊天"
        supportActionBar?.subtitle = if (host) {
            "主机模式  IP: ${NetworkUtil.getLanIp()}:$port  昵称: ${chatClient?.name}"
        } else {
            "已连接  $ip:$port  昵称: ${chatClient?.name}"
        }
        tvStatus.text = if (host) {
            "主机模式  IP: ${NetworkUtil.getLanIp()}:$port  昵称: ${chatClient?.name}"
        } else {
            "已连接  $ip:$port  昵称: ${chatClient?.name}"
        }
        invalidateOptionsMenu()

        if (host) {
            addMessage(ChatMessage(MsgType.SYSTEM, text = "房间已创建！局域网 IP: ${NetworkUtil.getLanIp()}:${ChatRoomConstants.PORT}"))
            addMessage(ChatMessage(MsgType.SYSTEM, text = "把 IP 地址告诉朋友，他们在手机上选择 [加入房间] 即可"))
        } else {
            addMessage(ChatMessage(MsgType.SYSTEM, text = "已连接到聊天室"))
        }
        addMessage(ChatMessage(MsgType.SYSTEM, text = "点击 [图片] 按钮可发送图片，[文件] 按钮发送任意文件；输入 /help 查看命令"))
        etInput.requestFocus()
    }

    private fun handleDisconnected() {
        if (!inChat) return
        inChat = false
        hostMode = false
        chatServer?.stop()
        chatServer = null
        chatClient = null
        toast("已断开连接")
        showLoginPanel()
    }

    private fun showLoginPanel() {
        chatPanel.isVisible = false
        loginPanel.isVisible = true
        tvLoginHint.text = loginHintText()
        invalidateOptionsMenu()
    }

    private fun loginHintText(): String =
        "本机局域网 IP: ${NetworkUtil.getLanIp()}\n" +
                "创建房间后，把 IP 告诉朋友，他们选择 [加入房间] 即可"

    private fun setLoginButtonsEnabled(enabled: Boolean) {
        btnCreateRoom.isEnabled = enabled
        btnJoinRoom.isEnabled = enabled
    }

    private fun checkConnected(): Boolean {
        if (chatClient?.connected != true) {
            toast("请先连接到聊天室")
            return false
        }
        return true
    }

    // ======================== 聊天显示 ========================

    private fun addMessage(msg: ChatMessage) {
        messages.add(msg)
        adapter.notifyItemInserted(messages.size - 1)
        rvMessages.scrollToPosition(messages.size - 1)
    }

    private fun clearChat() {
        messages.clear()
        adapter.notifyDataSetChanged()
    }

    // ======================== 发送 ========================

    private fun sendText() {
        if (!checkConnected()) return
        val text = etInput.text.toString()
        if (text.isBlank()) return

        if (text.trim() == "/clear") {
            clearChat()
            etInput.setText("")
            return
        }
        // 若设置了引用目标，把引用信息放进消息头
        val q = quoteTarget
        val quoteJson = q?.let {
            JSONObject().apply {
                put("name", it.name)
                put("text", if (it.type == MsgType.TEXT || it.type == MsgType.WHISPER) it.text else "")
                put("filename", it.filename)
                put("timestamp", it.ts)
                put("type", it.type.name.lowercase())
            }
        }
        if (q != null) clearQuote()
        chatClient?.sendText(text, quoteJson)
        etInput.setText("")
        // 本地回显自己发送的消息（命令由服务器回复，不重复显示）
        if (!text.trim().startsWith("/")) {
            addMessage(ChatMessage(
                MsgType.TEXT,
                name = chatClient?.name ?: "",
                text = text,
                ts = ChatServer.timestamp(),
                isMe = true,
                quote = q?.let {
                    Quote(
                        name = it.name,
                        text = if (it.type == MsgType.TEXT || it.type == MsgType.WHISPER) it.text else it.filename,
                        ts = it.ts,
                        type = it.type.name.lowercase()
                    )
                }
            ))
        }
    }

    private fun sendPicked(uri: Uri, isImage: Boolean) {
        val client = chatClient ?: return
        val resolver = contentResolver
        val filename = queryDisplayName(uri)
            ?: if (isImage) "image_${System.currentTimeMillis()}.jpg" else "file_${System.currentTimeMillis()}"

        Thread {
            try {
                val data = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: run {
                        runOnUiThread { toast("无法读取文件") }
                        return@Thread
                    }
                val limit = if (isImage) 10L * 1024 * 1024 else 50L * 1024 * 1024
                val send: () -> Unit = {
                    if (isImage) {
                        client.sendImage(filename, data)
                        echoSentImage(filename, data)
                    } else {
                        client.sendFile(filename, data)
                    }
                }
                if (data.size > limit) {
                    runOnUiThread {
                        MaterialAlertDialogBuilder(this)
                            .setTitle("确认")
                            .setMessage("${if (isImage) "图片" else "文件"}超过 ${if (isImage) "10" else "50"}MB，传输可能较慢，确定发送？")
                            .setPositiveButton("发送") { _, _ -> send() }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                } else {
                    send()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("发送失败: ${e.message}") }
            }
        }.start()
    }

    /** 本地回显自己发送的图片（解码缩略图预览，与收到的图片显示一致） */
    private fun echoSentImage(filename: String, data: ByteArray) {
        Thread {
            val bmp = ImageUtil.decodeScaled(data, 900)
            runOnUiThread {
                addMessage(ChatMessage(
                    MsgType.IMAGE,
                    name = chatClient?.name ?: "",
                    ts = ChatServer.timestamp(),
                    filename = filename,
                    isMe = true,
                    image = bmp
                ))
            }
        }.start()
    }

    private fun queryDisplayName(uri: Uri): String? {
        var cursor: Cursor? = null
        return try {
            cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) cursor.getString(0) else null
        } catch (e: Exception) {
            null
        } finally {
            cursor?.close()
        }
    }

    /** 保存接收文件（与 client.py _save_file 等价，自动重命名避免覆盖） */
    private fun saveReceived(filename: String, data: ByteArray): String {
        val dir = File(getExternalFilesDir(null), "received").apply { mkdirs() }
        val base = filename.substringBeforeLast('.')
        val ext = filename.substringAfterLast('.', "")
        var f = File(dir, filename)
        var i = 1
        while (f.exists()) {
            f = File(dir, if (ext.isEmpty()) "${base}_$i" else "${base}_$i.$ext")
            i++
        }
        f.writeBytes(data)
        return f.absolutePath
    }

    // ======================== 菜单 ========================

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_chat, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val enabled = inChat
        for (i in 0 until menu.size()) {
            menu.getItem(i).isEnabled = enabled
        }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_users -> { showUserDialog(); true }
            R.id.action_clear -> { clearChat(); true }
            R.id.action_save -> { saveLog(); true }
            R.id.action_help -> { showHelp(); true }
            R.id.action_about -> { showAbout(); true }
            R.id.action_disconnect -> { doDisconnect(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun doDisconnect() {
        chatClient?.disconnect()
        // handleDisconnected 由接收循环触发
    }

    private fun showUserDialog() {
        if (users.isEmpty()) {
            toast("暂无其他在线用户")
            return
        }
        val items = users.map { if (it == chatClient?.name) "$it (我)" else it }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("在线用户 (${users.size})")
            .setItems(items) { _, which ->
                val raw = items[which].replace(" (我)", "")
                etInput.setText("/w $raw ")
                etInput.setSelection(etInput.text.length)
                etInput.requestFocus()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun saveLog() {
        val sb = StringBuilder()
        for (m in messages) {
            val who = if (m.isMe) "我" else m.name
            when (m.type) {
                MsgType.SYSTEM -> sb.append("[${m.ts}] ${m.text}\n")
                MsgType.TEXT, MsgType.WHISPER -> sb.append("[${m.ts}] $who: ${m.text}\n")
                MsgType.IMAGE -> sb.append("[${m.ts}] $who: [图片 ${m.filename}]\n")
                MsgType.FILE -> sb.append("[${m.ts}] $who: [文件 ${m.filename} (${m.sizeText}) 已保存到 ${m.savedPath}]\n")
            }
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val f = File(getExternalFilesDir(null), "chat_log_$stamp.txt")
        try {
            f.writeText(sb.toString())
            toast("聊天记录已保存到:\n${f.absolutePath}")
        } catch (e: Exception) {
            toast("保存失败: ${e.message}")
        }
    }

    private fun showHelp() {
        MaterialAlertDialogBuilder(this)
            .setTitle("命令帮助")
            .setMessage(
                "========== 命令列表 ==========\n" +
                "/help            显示帮助\n" +
                "/who             查看在线用户\n" +
                "/w <昵称> <消息>  私聊\n" +
                "/nick <新昵称>    改名\n" +
                "/clear           清屏（仅自己）\n" +
                "/quit            退出聊天\n" +
                "==============================\n\n" +
                "工具栏:\n" +
                "[图片] 发送图片（聊天中直接预览）\n" +
                "[文件] 发送任意文件\n" +
                "[清屏] 清空聊天窗口\n\n" +
                "技巧:\n" +
                "点击菜单 [用户] 选择用户可快速私聊\n" +
                "长按消息可引用该消息\n" +
                "被 @昵称 提到时会播放提示音并震动"
            )
            .setPositiveButton("确定", null)
            .show()
    }

    private fun showAbout() {
        MaterialAlertDialogBuilder(this)
            .setTitle("关于")
            .setMessage("局域网聊天 v2.0 (Android)\n支持文字 / 图片 / 文件传输\n\n与 Python 版 (client.py / server.py) 协议完全兼容，可互相通信")
            .setPositiveButton("确定", null)
            .show()
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    // ======================== 引用 ========================

    private fun setQuote(msg: ChatMessage) {
        quoteTarget = msg
        val label = if (msg.text.isNotEmpty()) msg.text else msg.filename
        tvQuoteBar.text = "引用 ${msg.name}: $label"
        quoteBar.visibility = View.VISIBLE
    }

    private fun clearQuote() {
        quoteTarget = null
        quoteBar.visibility = View.GONE
    }

    // ======================== @ 提醒（提示音 + 震动） ========================

    private fun alertMention() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(this, uri)?.play()
        } catch (e: Exception) {
            // ignore
        }
        try {
            val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(300)
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    /** 协议 quote 字段 -> 展示用 Quote 模型 */
    private fun JSONObject.toQuote(): Quote = Quote(
        name = optString("name"),
        text = optString("text").ifEmpty { optString("filename") },
        ts = optString("timestamp"),
        type = optString("type")
    )

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (inChat) {
            doDisconnect()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        chatClient?.disconnect()
        chatServer?.stop()
    }
}

/** 局域网 IP 获取（对应 client.py _get_lan_ip） */
object NetworkUtil {
    fun getLanIp(): String {
        return try {
            val enums = NetworkInterface.getNetworkInterfaces()
            while (enums.hasMoreElements()) {
                val ni = enums.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        return a.hostAddress ?: "127.0.0.1"
                    }
                }
            }
            "127.0.0.1"
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }
}
