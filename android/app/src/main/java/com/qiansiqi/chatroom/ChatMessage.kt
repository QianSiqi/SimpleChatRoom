package com.qiansiqi.chatroom

import android.graphics.Bitmap

/** 消息类型（对应协议 header 的 type 字段） */
enum class MsgType { SYSTEM, TEXT, IMAGE, FILE, WHISPER }

/** 被引用的消息信息（对应协议 header 中的 quote 字段） */
data class Quote(
    val name: String = "",
    val text: String = "",
    val ts: String = "",
    val type: String = ""
)

/** 一条聊天消息（对应 client.py 中显示的一条记录） */
data class ChatMessage(
    val type: MsgType,
    val name: String = "",
    val text: String = "",
    val ts: String = "",
    val filename: String = "",
    val sizeText: String = "",
    val savedPath: String = "",
    val isMe: Boolean = false,
    val quote: Quote? = null,
    var image: Bitmap? = null
)
