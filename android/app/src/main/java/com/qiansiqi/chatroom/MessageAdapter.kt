package com.qiansiqi.chatroom

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

/**
 * 聊天消息列表适配器（对应 client.py 中聊天 Text 区域的显示逻辑）
 */
class MessageAdapter(private val messages: MutableList<ChatMessage>) :
    RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** 长按某条消息时的回调（用于引用），返回 true 表示消费长按事件 */
    var onMessageLongClick: ((ChatMessage) -> Boolean)? = null

    companion object {
        private const val TYPE_SYSTEM = 0
        private const val TYPE_TEXT = 1
        private const val TYPE_IMAGE = 2
        private const val TYPE_FILE = 3
        private const val TYPE_WHISPER = 4
    }

    override fun getItemViewType(position: Int): Int = when (messages[position].type) {
        MsgType.SYSTEM -> TYPE_SYSTEM
        MsgType.TEXT -> TYPE_TEXT
        MsgType.IMAGE -> TYPE_IMAGE
        MsgType.FILE -> TYPE_FILE
        MsgType.WHISPER -> TYPE_WHISPER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val holder = when (viewType) {
            TYPE_SYSTEM -> SystemHolder(
                inflater.inflate(R.layout.item_msg_system, parent, false)
            )
            TYPE_IMAGE -> ImageHolder(
                inflater.inflate(R.layout.item_msg_image, parent, false)
            )
            TYPE_FILE -> FileHolder(
                inflater.inflate(R.layout.item_msg_file, parent, false)
            )
            else -> TextHolder(inflater.inflate(R.layout.item_msg_text, parent, false))
        }
        holder.itemView.setOnLongClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onMessageLongClick?.invoke(messages[pos]) ?: false
            } else false
        }
        return holder
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val msg = messages[position]
        when (holder) {
            is SystemHolder -> holder.bind(msg)
            is TextHolder -> holder.bind(msg)
            is ImageHolder -> holder.bind(msg)
            is FileHolder -> holder.bind(msg)
        }
    }

    override fun getItemCount(): Int = messages.size

    // ======================== 系统消息 ========================

    class SystemHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tv: TextView = view.findViewById(R.id.tvSystem)
        fun bind(msg: ChatMessage) {
            tv.text = "[${msg.ts}] ${msg.text}"
        }
    }

    // ======================== 文字 / 私聊 ========================

    class TextHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val root: LinearLayout = view.findViewById(R.id.itemRoot)
        private val tvTs: TextView = view.findViewById(R.id.tvTs)
        private val tvName: TextView = view.findViewById(R.id.tvName)
        private val tvQuote: TextView = view.findViewById(R.id.tvQuote)
        private val tvText: TextView = view.findViewById(R.id.tvText)
        private val ctx = view.context

        fun bind(msg: ChatMessage) {
            val whisper = msg.type == MsgType.WHISPER
            tvTs.text = msg.ts
            tvName.text = if (msg.isMe) "我" else msg.name

            // 引用块显示
            val q = msg.quote
            if (q != null) {
                tvQuote.visibility = View.VISIBLE
                tvQuote.text = "引用 ${q.name}: ${q.text}"
            } else {
                tvQuote.visibility = View.GONE
            }

            if (msg.isMe) {
                root.setGravity(android.view.Gravity.END)
                tvName.setTextColor(ContextCompat.getColor(ctx, R.color.color_me))
                tvText.setBackgroundResource(R.drawable.bubble_me)
            } else if (whisper) {
                root.setGravity(android.view.Gravity.START)
                tvName.setTextColor(ContextCompat.getColor(ctx, R.color.color_whisper))
                tvText.setBackgroundResource(R.drawable.bubble_whisper)
            } else {
                root.setGravity(android.view.Gravity.START)
                tvName.setTextColor(ContextCompat.getColor(ctx, R.color.color_other))
                tvText.setBackgroundResource(R.drawable.bubble_other)
            }
            tvText.setTextColor(
                ContextCompat.getColor(ctx, if (whisper) R.color.color_whisper else R.color.color_text)
            )
            tvText.text = msg.text
        }
    }

    // ======================== 图片 ========================

    class ImageHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tvTs: TextView = view.findViewById(R.id.tvTs)
        private val tvName: TextView = view.findViewById(R.id.tvName)
        private val ivImage: ImageView = view.findViewById(R.id.ivImage)
        private val tvCaption: TextView = view.findViewById(R.id.tvCaption)
        private val ctx = view.context

        fun bind(msg: ChatMessage) {
            tvTs.text = msg.ts
            tvName.text = (if (msg.isMe) "我" else msg.name) + " 发送了图片:"
            tvName.setTextColor(
                ContextCompat.getColor(ctx, if (msg.isMe) R.color.color_me else R.color.color_other)
            )
            if (msg.image != null) {
                ivImage.setImageBitmap(msg.image)
                ivImage.visibility = View.VISIBLE
            } else {
                ivImage.setImageDrawable(null)
                ivImage.visibility = View.VISIBLE
            }
            tvCaption.text = msg.filename
        }
    }

    // ======================== 文件 ========================

    class FileHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tvTs: TextView = view.findViewById(R.id.tvTs)
        private val tvName: TextView = view.findViewById(R.id.tvName)
        private val tvFile: TextView = view.findViewById(R.id.tvFile)
        private val tvPath: TextView = view.findViewById(R.id.tvPath)
        private val ctx = view.context

        fun bind(msg: ChatMessage) {
            tvTs.text = msg.ts
            tvName.text = (if (msg.isMe) "我" else msg.name) + " 发送了文件:"
            tvName.setTextColor(
                ContextCompat.getColor(ctx, if (msg.isMe) R.color.color_me else R.color.color_other)
            )
            tvFile.text = "${msg.filename} (${msg.sizeText})"
            tvPath.text = if (msg.savedPath.isNotEmpty()) "已保存到: ${msg.savedPath}" else ""
        }
    }
}
