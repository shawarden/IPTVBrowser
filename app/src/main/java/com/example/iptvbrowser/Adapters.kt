package com.example.iptvbrowser

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Fmt {
    /** "Thu 06:30–07:30" using the device's 12/24h setting. */
    fun range(ctx: Context, start: Long, stop: Long): String {
        val time = android.text.format.DateFormat.getTimeFormat(ctx)
        val day = SimpleDateFormat("EEE", Locale.getDefault())
        return day.format(Date(start)) + " " + time.format(Date(start)) + "–" + time.format(Date(stop))
    }

    fun time(ctx: Context, t: Long): String =
        android.text.format.DateFormat.getTimeFormat(ctx).format(Date(t))
}

// ---------------------------------------------------------------- facets (countries / languages)

data class FacetRow(val facet: Facet, val selected: Boolean, val excluded: Boolean = false)

class FacetAdapter(
    private val onClick: (FacetRow) -> Unit,
    private val onLong: (FacetRow) -> Unit,
) :
    ListAdapter<FacetRow, FacetAdapter.VH>(DIFF) {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val label: TextView = v.findViewById(R.id.facetLabel)
        val count: TextView = v.findViewById(R.id.facetCount)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_facet, parent, false))
        vh.itemView.setOnClickListener {
            val p = vh.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(getItem(p))
        }
        vh.itemView.setOnLongClickListener {
            val p = vh.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onLong(getItem(p))
            true
        }
        return vh
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val r = getItem(position)
        // A tick marks chosen entries; the "All ..." row (key null) is selected when nothing else is.
        holder.label.text = when {
            r.excluded -> "✕ " + r.facet.label
            r.selected && r.facet.key != null -> "✓ " + r.facet.label
            else -> r.facet.label
        }
        // Hidden entries are greyed out and struck through: channels matching them are filtered out.
        val flags = holder.label.paintFlags
        holder.label.paintFlags =
            if (r.excluded) flags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
            else flags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv()
        holder.label.alpha = if (r.excluded) 0.45f else 1f
        holder.count.alpha = if (r.excluded) 0.45f else 1f
        holder.count.text = r.facet.count.toString()
        holder.itemView.isSelected = r.selected
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<FacetRow>() {
            override fun areItemsTheSame(a: FacetRow, b: FacetRow) = a.facet.key == b.facet.key
            override fun areContentsTheSame(a: FacetRow, b: FacetRow) = a == b
        }
    }
}

// ---------------------------------------------------------------- channels

class ChannelAdapter(
    private val nowOf: (Channel) -> String?,
    private val isFav: (Channel) -> Boolean,
    private val metaOf: (Channel) -> String,
    private val onClick: (Channel, Int) -> Unit,
    private val onLong: (Channel, Int) -> Unit,
    private val onFocus: (Channel) -> Unit,
) : RecyclerView.Adapter<ChannelAdapter.VH>() {

    private var items: List<Channel> = emptyList()

    /** Channel highlighted as "current" while focus is elsewhere (the guide panel); -1 = none. */
    private var selectedId = -1

    fun submit(list: List<Channel>) {
        items = list
        notifyDataSetChanged()
    }

    fun refreshVisible() {
        if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
    }

    fun setSelected(id: Int) {
        if (selectedId == id) return
        selectedId = id
        refreshVisible()
    }

    override fun getItemCount() = items.size

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val logo: ImageView = v.findViewById(R.id.chLogo)
        val name: TextView = v.findViewById(R.id.chName)
        val meta: TextView = v.findViewById(R.id.chMeta)
        val now: TextView = v.findViewById(R.id.chNow)
        val star: TextView = v.findViewById(R.id.chStar)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false))
        vh.itemView.setOnClickListener {
            val p = vh.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(items[p], p)
        }
        vh.itemView.setOnLongClickListener {
            val p = vh.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onLong(items[p], p)
            true
        }
        vh.itemView.setOnFocusChangeListener { _, has ->
            if (has) {
                val p = vh.bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) onFocus(items[p])
            }
        }
        return vh
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val c = items[position]
        h.itemView.isSelected = c.id == selectedId
        h.name.text = c.name
        h.meta.text = metaOf(c)
        val now = nowOf(c)
        if (now.isNullOrEmpty()) {
            h.now.visibility = View.GONE
        } else {
            h.now.visibility = View.VISIBLE
            h.now.text = "▶ $now"
        }
        h.star.visibility = if (isFav(c)) View.VISIBLE else View.GONE
        h.logo.load(c.logo.takeIf { it.isNotBlank() } ?: R.drawable.ic_tv) {
            placeholder(R.drawable.ic_tv)
            error(R.drawable.ic_tv)
        }
    }
}

// ---------------------------------------------------------------- programmes (EPG list)

class ProgrammeAdapter(private val onFocus: (Programme) -> Unit) :
    RecyclerView.Adapter<ProgrammeAdapter.VH>() {

    private var items: List<Programme> = emptyList()
    private var now = 0L

    fun submit(list: List<Programme>, nowMs: Long) {
        items = list
        now = nowMs
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val time: TextView = v.findViewById(R.id.progTime)
        val title: TextView = v.findViewById(R.id.progTitle)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_programme, parent, false))
        vh.itemView.setOnFocusChangeListener { _, has ->
            if (has) {
                val p = vh.bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) onFocus(items[p])
            }
        }
        return vh
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val p = items[position]
        val live = p.start <= now && now < p.stop
        h.time.text = (if (live) "● NOW  " else "") + Fmt.range(h.itemView.context, p.start, p.stop)
        h.time.setTextColor(
            androidx.core.content.ContextCompat.getColor(
                h.itemView.context, if (live) R.color.accent else R.color.text_dim
            )
        )
        h.title.text = p.title
    }
}
