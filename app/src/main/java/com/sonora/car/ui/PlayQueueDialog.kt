package com.sonora.car.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sonora.car.R
import com.sonora.car.SonoraApp
import com.sonora.car.databinding.DialogPlayQueueBinding
import com.sonora.car.databinding.ItemQueueTrackBinding
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Track
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 车机右侧抽屉式「当前播放列表」弹窗：
 * - 实时高亮当前播放曲目，打开时自动滚动定位；
 * - 支持点击任意曲目立即切播、单曲移除、清空列表与快捷切换播放模式。
 */
object PlayQueueDialog {

    fun show(context: Context, app: SonoraApp, lifecycleOwner: LifecycleOwner) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val binding = DialogPlayQueueBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)
        dialog.setCanceledOnTouchOutside(true)

        val adapter = QueueAdapter(
            onPlay = { index -> app.playback.playQueueIndex(index) },
            onRemove = { index -> app.playback.removeFromQueue(index) }
        )
        val lm = LinearLayoutManager(context)
        binding.rvQueue.layoutManager = lm
        binding.rvQueue.adapter = adapter

        binding.btnQueueClose.setOnClickListener { dialog.dismiss() }
        binding.btnQueueMode.setOnClickListener { app.playback.cycleRepeatMode() }
        binding.btnQueueClear.setOnClickListener { app.playback.clearQueue() }

        var scrolledOnce = false
        val collectJob: Job = lifecycleOwner.lifecycleScope.launch {
            app.playback.state.collectLatest { st ->
                val count = st.queue.size
                binding.tvQueueTitle.text = "播放列表 ($count)"
                binding.btnQueueMode.text = when {
                    st.shuffleModeEnabled -> "随机播放"
                    st.repeatMode == Player.REPEAT_MODE_ONE -> "单曲循环"
                    st.repeatMode == Player.REPEAT_MODE_OFF -> "顺序播放"
                    else -> "列表循环"
                }
                binding.btnQueueClear.isEnabled = count > 0
                binding.btnQueueClear.alpha = if (count > 0) 1f else 0.4f
                binding.tvQueueEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
                binding.rvQueue.visibility = if (count == 0) View.GONE else View.VISIBLE

                adapter.submit(st.queue, st.currentIndex)
                if (!scrolledOnce && st.currentIndex in st.queue.indices) {
                    scrolledOnce = true
                    binding.rvQueue.post {
                        val target = (st.currentIndex - 2).coerceAtLeast(0)
                        lm.scrollToPositionWithOffset(target, 0)
                    }
                }
            }
        }

        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (dialog.isShowing) dialog.dismiss()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        dialog.setOnDismissListener {
            collectJob.cancel()
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
        dialog.show()

        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = context.resources.displayMetrics
            val drawerWidth = (dm.widthPixels * 0.46f).toInt()
                .coerceAtLeast((440 * dm.density).toInt())
                .coerceAtMost(dm.widthPixels)
            win.setLayout(drawerWidth, WindowManager.LayoutParams.MATCH_PARENT)
            win.setGravity(Gravity.END)
            win.setDimAmount(0.45f)
        }
    }

    private class QueueAdapter(
        private val onPlay: (Int) -> Unit,
        private val onRemove: (Int) -> Unit
    ) : RecyclerView.Adapter<QueueAdapter.VH>() {

        private var items: List<Track> = emptyList()
        private var currentIndex: Int = -1

        fun submit(newItems: List<Track>, newCurrentIndex: Int) {
            if (items == newItems && currentIndex == newCurrentIndex) return
            items = newItems
            currentIndex = newCurrentIndex
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemQueueTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val track = items[position]
            val b = holder.binding
            val ctx = b.root.context
            val isPlaying = position == currentIndex

            b.root.setBackgroundResource(if (isPlaying) R.drawable.bg_card_selected else R.drawable.bg_card)
            b.tvQueueIndex.text = if (isPlaying) "▶" else String.format("%02d", position + 1)
            b.tvQueueIndex.setTextColor(
                ContextCompat.getColor(ctx, if (isPlaying) R.color.brand_coral else R.color.car_text_3)
            )
            b.tvQueueTrackTitle.text = track.title
            b.tvQueueTrackTitle.setTextColor(
                ContextCompat.getColor(ctx, if (isPlaying) R.color.brand_coral else R.color.car_text)
            )
            b.tvQueueTrackArtist.text = track.artist
            b.tvQueueTrackDuration.text = track.formatDuration()

            val (badgeColorRes, badgeBgRes) = when (track.source) {
                MusicSource.NETEASE -> R.color.source_netease to R.color.source_netease_bg
                MusicSource.QQ -> R.color.source_qq to R.color.source_qq_bg
                MusicSource.KUGOU -> R.color.source_kugou to R.color.source_kugou_bg
                MusicSource.KUWO -> R.color.source_kuwo to R.color.source_kuwo_bg
            }
            b.tvQueueTrackSource.text = track.source.displayName
            b.tvQueueTrackSource.setTextColor(ContextCompat.getColor(ctx, badgeColorRes))
            b.tvQueueTrackSource.background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(ctx, badgeBgRes))
                cornerRadius = 6f * ctx.resources.displayMetrics.density
            }

            b.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onPlay(pos)
            }
            b.btnQueueRemove.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onRemove(pos)
            }
        }

        class VH(val binding: ItemQueueTrackBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
