package com.sonora.car.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.sonora.car.R
import com.sonora.car.databinding.ItemTrackBinding
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Track

class TrackAdapter(
    private val onClick: (List<Track>, Int) -> Unit
) : ListAdapter<Track, TrackAdapter.VH>(DIFF) {

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Track>() {
            override fun areItemsTheSame(oldItem: Track, newItem: Track): Boolean =
                oldItem.uniqueKey == newItem.uniqueKey

            override fun areContentsTheSame(oldItem: Track, newItem: Track): Boolean =
                oldItem == newItem
        }
    }

    private var playingKey: String? = null

    fun submitTracks(newItems: List<Track>, currentKey: String? = playingKey) {
        playingKey = currentKey
        submitList(newItems) {
            if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
        }
    }

    fun updatePlayingKey(key: String?) {
        if (playingKey == key) return
        val oldKey = playingKey
        playingKey = key
        val list = currentList
        if (oldKey != null) {
            val oldIdx = list.indexOfFirst { it.uniqueKey == oldKey }
            if (oldIdx >= 0) notifyItemChanged(oldIdx)
        }
        if (key != null) {
            val newIdx = list.indexOfFirst { it.uniqueKey == key }
            if (newIdx >= 0) notifyItemChanged(newIdx)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val track = getItem(position)
        val b = holder.binding
        val ctx = b.root.context
        val isPlaying = track.uniqueKey == playingKey

        b.root.setBackgroundResource(if (isPlaying) R.drawable.bg_card_selected else R.drawable.bg_card)
        b.tvIndex.text = if (isPlaying) "▶" else String.format("%02d", position + 1)
        b.tvIndex.setTextColor(
            ContextCompat.getColor(ctx, if (isPlaying) R.color.brand_coral else R.color.car_text_3)
        )
        b.tvTitle.text = track.title
        b.tvSubtitle.text = if (track.album.isNotBlank()) "${track.artist} · ${track.album}" else track.artist
        b.tvDuration.text = track.formatDuration()

        val (badgeColorRes, badgeBgRes) = when (track.source) {
            MusicSource.NETEASE -> R.color.source_netease to R.color.source_netease_bg
            MusicSource.QQ -> R.color.source_qq to R.color.source_qq_bg
            MusicSource.KUGOU -> R.color.source_kugou to R.color.source_kugou_bg
            MusicSource.KUWO -> R.color.source_kuwo to R.color.source_kuwo_bg
        }
        val badgeColor = ContextCompat.getColor(ctx, badgeColorRes)
        val badgeBg = ContextCompat.getColor(ctx, badgeBgRes)
        b.tvSource.text = track.source.displayName
        b.tvSource.setTextColor(badgeColor)
        b.tvSource.background = GradientDrawable().apply {
            setColor(badgeBg)
            cornerRadius = 10f
        }

        if (track.coverUrl.isNotBlank()) {
            b.ivCover.load(track.coverUrl) {
                crossfade(true)
                transformations(RoundedCornersTransformation(12f))
            }
        } else {
            b.ivCover.setImageDrawable(null)
        }

        b.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onClick(currentList, pos)
            }
        }
    }

    class VH(val binding: ItemTrackBinding) : RecyclerView.ViewHolder(binding.root)
}
