package com.zenoplayer.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.zenoplayer.app.R
import com.zenoplayer.app.data.ContentKind
import com.zenoplayer.app.data.LibraryItemEntity

/**
 * Poster grid adapter (prototype §1): 2:3 posters, title + meta,
 * live badge for channels, favourite heart.
 */
class LibraryAdapter(
    private val onClick: (LibraryItemEntity) -> Unit
) : RecyclerView.Adapter<LibraryAdapter.Holder>() {

    private var items: List<LibraryItemEntity> = emptyList()

    fun submit(list: List<LibraryItemEntity>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_poster, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ImageView = view.findViewById(R.id.posterImage)
        private val badge: TextView = view.findViewById(R.id.posterBadge)
        private val fav: ImageView = view.findViewById(R.id.posterFav)
        private val title: TextView = view.findViewById(R.id.posterTitle)
        private val meta: TextView = view.findViewById(R.id.posterMeta)

        fun bind(item: LibraryItemEntity) {
            title.text = item.title
            meta.text = listOfNotNull(
                item.category,
                item.year?.toString(),
                formatDuration(item.durationMs)
            ).joinToString(" · ")
            badge.visibility = if (item.kind == ContentKind.CHANNEL.name) {
                badge.text = "EN DIRECT"
                View.VISIBLE
            } else {
                View.GONE
            }
            fav.visibility = if (item.favorite) View.VISIBLE else View.GONE
            // Poster loading: local thumbnails are loaded by the system
            // via MediaStore in a later pass; for now the gradient
            // placeholder + play glyph is shown (no network fetch here).
            image.setImageResource(R.drawable.ic_play)
            itemView.setOnClickListener { onClick(item) }
        }

        private fun formatDuration(ms: Long): String? {
            if (ms <= 0) return null
            val s = ms / 1000
            return "%02d:%02d".format(s / 60, s % 60)
        }
    }
}
