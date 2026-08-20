package com.qiansiqi.chatroom

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 聊天协议模块 - 长度前缀帧协议（与 chat_protocol.py 完全兼容）
 *
 * 消息帧格式:
 *   [4字节 header_len 大端][header JSON][4字节 payload_len 大端][payload 二进制数据]
 *
 * header JSON 字段:
 *   type:     text | image | file | system | users | whisper
 *   name:     发送者昵称
 *   text:     文本内容
 *   filename: 文件名（图片/文件时使用）
 *   timestamp: 时间戳
 */
object ChatProtocol {

    /** 单次传输上限（50MB），防止恶意大包 */
    const val MAX_PAYLOAD = 50 * 1024 * 1024

    private const val MAX_HEADER = 1024 * 1024

    /**
     * 发送一条帧消息（线程安全：对同一 socket 的发送会互斥）
     * 等价于 Python 的 send_msg()（一次 sendall 拼好整帧）
     */
    fun sendMsg(socket: Socket, header: JSONObject, payload: ByteArray = ByteArray(0)) {
        val headerBytes = header.toString().toByteArray(Charsets.UTF_8)
        synchronized(socket) {
            val out = DataOutputStream(socket.getOutputStream())
            // >I 大端 4 字节
            out.writeInt(headerBytes.size)
            out.write(headerBytes)
            out.writeInt(payload.size)
            out.write(payload)
            out.flush()
        }
    }

    /**
     * 接收一条帧消息，返回 (header, payload)；
     * 连接断开/协议错误返回 null（等价于 Python 的 (None, None)）
     */
    fun recvMsg(socket: Socket): Pair<JSONObject, ByteArray>? {
        return try {
            val input = DataInputStream(socket.getInputStream())

            // 1. 读 header 长度
            val headerLen = readIntOrNull(input) ?: return null
            if (headerLen <= 0 || headerLen > MAX_HEADER) return null

            // 2. 读 header JSON
            val headerBytes = ByteArray(headerLen)
            if (readFullyOrNull(input, headerBytes) == null) return null
            val header = JSONObject(String(headerBytes, Charsets.UTF_8))

            // 3. 读 payload 长度
            val payloadLen = readIntOrNull(input) ?: return null
            if (payloadLen < 0 || payloadLen > MAX_PAYLOAD) return null

            // 4. 读 payload
            val payload = if (payloadLen > 0) {
                val buf = ByteArray(payloadLen)
                if (readFullyOrNull(input, buf) == null) return null
                buf
            } else {
                ByteArray(0)
            }

            header to payload
        } catch (e: EOFException) {
            null
        } catch (e: IOException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun readIntOrNull(input: DataInputStream): Int? {
        return try {
            val buf = ByteArray(4)
            input.readFully(buf)
            ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).int
        } catch (e: Exception) {
            null
        }
    }

    private fun readFullyOrNull(input: DataInputStream, buf: ByteArray): ByteArray? {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return null
            off += n
        }
        return buf
    }
}
