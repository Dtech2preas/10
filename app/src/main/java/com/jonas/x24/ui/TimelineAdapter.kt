package com.jonas.x24.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.jonas.x24.R
import com.jonas.x24.agent.TimelineItem

class TimelineAdapter(
    private val onConfirmDecision: (cardId: String, approved: Boolean) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<TimelineItem>()

    fun setItems(newItems: List<TimelineItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun addItem(item: TimelineItem) {
        items.add(item)
        notifyItemInserted(items.size - 1)
    }

    fun updateItem(updated: TimelineItem) {
        val idx = items.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            items[idx] = updated
            notifyItemChanged(idx)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is TimelineItem.UserMessage -> TYPE_USER
        is TimelineItem.AssistantMessage -> TYPE_ASSISTANT
        is TimelineItem.ToolCard -> TYPE_TOOL
        is TimelineItem.ConfirmCard -> TYPE_CONFIRM
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_TOOL -> ToolVH(inf.inflate(R.layout.item_confirm_and_tool_placeholder, parent, false))
            TYPE_CONFIRM -> ConfirmVH(inf.inflate(R.layout.item_confirm_card, parent, false))
            else -> MessageVH(inf.inflate(R.layout.item_chat_message, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is TimelineItem.UserMessage -> (holder as MessageVH).bind(
                text = if (item.hasScreenshot) "${item.text}\n[screenshot attached]" else item.text,
                isUser = true
            )
            is TimelineItem.AssistantMessage -> (holder as MessageVH).bind(item.text, isUser = false)
            is TimelineItem.ToolCard -> (holder as ToolVH).bind(item)
            is TimelineItem.ConfirmCard -> (holder as ConfirmVH).bind(item, onConfirmDecision)
        }
    }

    class MessageVH(view: View) : RecyclerView.ViewHolder(view) {
        private val bubble: TextView = view.findViewById(R.id.tvBubble)

        fun bind(text: String, isUser: Boolean) {
            val ctx = bubble.context
            val lp = bubble.layoutParams as LinearLayout.LayoutParams
            lp.gravity = if (isUser) Gravity.END else Gravity.START
            bubble.layoutParams = lp

            val bg = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isUser) R.color.accent_blue else R.color.surface_dark
                    )
                )
            }
            bubble.background = bg
            bubble.setTextColor(
                if (isUser) Color.WHITE else ContextCompat.getColor(ctx, R.color.text_primary)
            )
            bubble.text = text
        }
    }

    class ToolVH(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.tvToolName)
        private val status: TextView = view.findViewById(R.id.tvToolStatus)
        private val args: TextView = view.findViewById(R.id.tvToolArgs)
        private val output: TextView = view.findViewById(R.id.tvToolOutput)

        fun bind(item: TimelineItem.ToolCard) {
            val ctx = itemView.context
            name.text = item.toolName
            status.text = item.status
            val statusColor = when (item.status) {
                "OK" -> R.color.accent_green
                "ERROR", "DENIED" -> R.color.accent_red
                else -> R.color.accent_amber
            }
            status.setTextColor(ContextCompat.getColor(ctx, statusColor))
            args.text = item.argsSummary
            args.visibility = if (item.argsSummary.isBlank() || item.argsSummary == "{}") View.GONE else View.VISIBLE
            output.text = item.output
        }
    }

    class ConfirmVH(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.tvConfirmTitle)
        private val summary: TextView = view.findViewById(R.id.tvConfirmSummary)
        private val detail: TextView = view.findViewById(R.id.tvConfirmDetail)
        private val buttons: View = view.findViewById(R.id.layoutConfirmButtons)
        private val approve: MaterialButton = view.findViewById(R.id.btnApprove)
        private val deny: MaterialButton = view.findViewById(R.id.btnDeny)
        private val outcome: TextView = view.findViewById(R.id.tvConfirmOutcome)

        fun bind(item: TimelineItem.ConfirmCard, onDecision: (String, Boolean) -> Unit) {
            title.text = item.request.title
            summary.text = item.request.summary
            detail.text = item.request.detail

            if (item.resolved) {
                buttons.visibility = View.GONE
                outcome.visibility = View.VISIBLE
                val ok = item.approved == true
                outcome.text = if (ok) "Approved by user" else "Denied by user"
                outcome.setTextColor(
                    ContextCompat.getColor(
                        itemView.context,
                        if (ok) R.color.accent_green else R.color.accent_red
                    )
                )
            } else {
                buttons.visibility = View.VISIBLE
                outcome.visibility = View.GONE
                approve.setOnClickListener { onDecision(item.id, true) }
                deny.setOnClickListener { onDecision(item.id, false) }
            }
        }
    }

    companion object {
        private const val TYPE_USER = 1
        private const val TYPE_ASSISTANT = 2
        private const val TYPE_TOOL = 3
        private const val TYPE_CONFIRM = 4
    }
}
