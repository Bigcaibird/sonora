package com.sonora.car.ui

import androidx.appcompat.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import coil.load
import coil.transform.RoundedCornersTransformation
import com.sonora.car.R
import com.sonora.car.SonoraApp
import com.sonora.car.databinding.FragmentNowPlayingBinding
import com.sonora.car.model.LyricLine
import com.sonora.car.model.MusicSource
import com.sonora.car.model.QualityPref
import com.sonora.car.model.SourceRoutingMode
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class NowPlayingFragment : Fragment() {

    private var _binding: FragmentNowPlayingBinding? = null
    private val binding get() = _binding!!
    private val app: SonoraApp get() = requireActivity().application as SonoraApp

    private var isSeeking = false
    private var lastTrackKey: String? = null
    private var quickSourceDialog: AlertDialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentNowPlayingBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        applyCachedPrefsToUi()

        binding.btnNpPlay.setOnClickListener { app.playback.togglePlayPause() }
        binding.btnNpPrev.setOnClickListener { app.playback.playPrevious() }
        binding.btnNpNext.setOnClickListener { app.playback.playNext() }
        binding.btnNpMode.setOnClickListener {
            app.playback.cycleRepeatMode()
        }
        binding.btnNpQueue.setOnClickListener {
            PlayQueueDialog.show(requireContext(), app, viewLifecycleOwner)
        }

        // Tappable source badge: quick switch active source & routing mode
        binding.tvNpSource.setOnClickListener { showQuickSourceDialog() }

        // Tappable quality badge cycles SQ -> HQ -> STD
        binding.tvNpQuality.setOnClickListener {
            val cur = app.store.getUserPrefs()
            val next = when (cur.qualityPref) {
                QualityPref.SQ -> QualityPref.HQ
                QualityPref.HQ -> QualityPref.STD
                QualityPref.STD -> QualityPref.SQ
            }
            app.store.saveUserPrefs(cur.copy(qualityPref = next))
            binding.tvNpQuality.text = next.label
            Toast.makeText(requireContext(), "已切换默认音质：${next.label}（下首生效）", Toast.LENGTH_SHORT).show()
        }

        binding.btnNpLike.setOnClickListener {
            val cur = app.playback.state.value.currentTrack ?: return@setOnClickListener
            val srcName = cur.source.displayName
            app.playback.toggleCurrentTrackLiked { ok, cloudSynced, finalLiked ->
                if (_binding == null) return@toggleCurrentTrackLiked
                val msg = when {
                    !ok && cloudSynced -> "${srcName}云端红心同步失败，请检查登录状态"
                    finalLiked && cloudSynced -> "已添加到${srcName}我喜欢"
                    !finalLiked && cloudSynced -> "已取消${srcName}红心"
                    finalLiked -> "已加入本地收藏"
                    else -> "已取消本地收藏"
                }
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            }
        }

        binding.seekNp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = app.playback.state.value.durationMs
                    binding.tvNpCurTime.text = formatTime((dur * progress) / 1000L)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { isSeeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                val dur = app.playback.state.value.durationMs
                val target = (dur * (seekBar?.progress ?: 0)) / 1000L
                app.playback.seekTo(target)
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.playback.state.collectLatest { st ->
                    val track = st.currentTrack
                    if (track == null && lastTrackKey != null) {
                        lastTrackKey = null
                        binding.tvNpTitle.text = "未在播放"
                        binding.tvNpArtist.text = "从推荐或歌单选择歌曲开始收听"
                        binding.tvNpSource.text = "Sonora"
                        binding.ivNpCover.setImageDrawable(null)
                    } else if (track != null && lastTrackKey != track.uniqueKey) {
                        lastTrackKey = track.uniqueKey
                        binding.tvNpTitle.text = track.title
                        binding.tvNpArtist.text =
                            if (track.album.isNotBlank()) "${track.artist} · ${track.album}" else track.artist
                        if (track.coverUrl.isNotBlank()) {
                            binding.ivNpCover.load(track.coverUrl) {
                                crossfade(true)
                                transformations(RoundedCornersTransformation(24f))
                            }
                        } else {
                            binding.ivNpCover.setImageDrawable(null)
                        }
                    }

                    if (track != null) {
                        updateSourceBadge(track.source, st.actualPlaySource)
                    }

                    binding.btnNpLike.setColorFilter(
                        ContextCompat.getColor(
                            requireContext(),
                            if (st.isCurrentTrackLiked) R.color.source_netease else R.color.car_text_2
                        )
                    )
                    binding.btnNpMode.text = when {
                        st.shuffleModeEnabled -> "随机"
                        st.repeatMode == Player.REPEAT_MODE_ONE -> "单曲"
                        st.repeatMode == Player.REPEAT_MODE_OFF -> "顺序"
                        else -> "循环"
                    }

                    binding.btnNpPlay.setImageResource(if (st.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                    binding.tvNpDurTime.text = formatTime(st.durationMs)
                    if (!isSeeking) {
                        binding.tvNpCurTime.text = formatTime(st.positionMs)
                        val progress = if (st.durationMs > 0L) {
                            ((st.positionMs * 1000L) / st.durationMs).toInt().coerceIn(0, 1000)
                        } else 0
                        binding.seekNp.progress = progress
                    }

                    renderLyrics(st.lyrics, st.positionMs, st.errorMessage)
                }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) applyCachedPrefsToUi()
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) applyCachedPrefsToUi()
    }

    private fun updateSourceBadge(trackSource: MusicSource, actual: MusicSource?) {
        val prefs = app.store.getUserPrefs()
        val display = actual ?: trackSource
        binding.tvNpSource.text = when {
            prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE -> "${display.displayName} · 限定"
            actual == null || actual == trackSource -> trackSource.displayName
            else -> {
                val order = prefs.normalizedPriority()
                if (order.indexOf(actual) < order.indexOf(trackSource)) {
                    "${actual.displayName} · 优先"
                } else {
                    "${actual.displayName} · 兜底"
                }
            }
        }
    }

    private fun showQuickSourceDialog() {
        quickSourceDialog?.dismiss()
        val prefs = app.store.getUserPrefs()
        val priorityText = prefs.normalizedPriority().joinToString(" → ") { it.displayName }
        val modeLabel = if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
            "切换为「优先级兜底」（$priorityText）"
        } else {
            "切换为「仅用当前音源」（${prefs.activeSource.displayName}）"
        }
        val items = arrayOf(
            "当前音源：网易云${if (prefs.activeSource == MusicSource.NETEASE) " ✓" else ""}",
            "当前音源：QQ音乐${if (prefs.activeSource == MusicSource.QQ) " ✓" else ""}",
            "当前音源：酷狗${if (prefs.activeSource == MusicSource.KUGOU) " ✓" else ""}",
            "当前音源：酷我${if (prefs.activeSource == MusicSource.KUWO) " ✓" else ""}",
            modeLabel
        )
        val title = if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
            "音源策略：仅用 ${prefs.activeSource.displayName}"
        } else {
            "音源策略：优先级兜底"
        }
        quickSourceDialog = AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setItems(items) { _, which ->
                val cur = app.store.getUserPrefs()
                val updated = when (which) {
                    0 -> cur.withActiveSource(MusicSource.NETEASE)
                    1 -> cur.withActiveSource(MusicSource.QQ)
                    2 -> cur.withActiveSource(MusicSource.KUGOU)
                    3 -> cur.withActiveSource(MusicSource.KUWO)
                    4 -> {
                        val nextMode = if (cur.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
                            SourceRoutingMode.PRIORITY_FALLBACK
                        } else {
                            SourceRoutingMode.ONLY_ACTIVE
                        }
                        cur.copy(sourceMode = nextMode)
                    }
                    else -> return@setItems
                }
                app.store.saveUserPrefs(updated)
                app.repository.invalidateDiscoverCache()
                val tip = if (updated.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
                    "已限定仅使用：${updated.activeSource.displayName}"
                } else {
                    "优先级：${updated.normalizedPriority().joinToString(" > ") { it.displayName }}"
                }
                Toast.makeText(requireContext(), tip, Toast.LENGTH_SHORT).show()
                if (app.playback.state.value.currentTrack != null) {
                    app.playback.replayCurrentTrack()
                }
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener { quickSourceDialog = null }
            .show()
    }

    private fun applyCachedPrefsToUi() {
        val prefs = app.store.getUserPrefs()
        binding.tvLyricCurrent.textSize = prefs.lyricSizeSp.coerceIn(20f, 30f)
        binding.tvNpQuality.text = prefs.qualityPref.label
        val st = app.playback.state.value
        st.currentTrack?.let { updateSourceBadge(it.source, st.actualPlaySource) }
    }

    override fun onDestroyView() {
        quickSourceDialog?.dismiss()
        quickSourceDialog = null
        super.onDestroyView()
        _binding = null
    }

    private fun renderLyrics(lines: List<LyricLine>, posMs: Long, err: String?) {
        val slots = listOf(
            binding.tvLyricPrev4,
            binding.tvLyricPrev3,
            binding.tvLyricPrev2,
            binding.tvLyricPrev1,
            binding.tvLyricCurrent,
            binding.tvLyricNext1,
            binding.tvLyricNext2,
            binding.tvLyricNext3,
            binding.tvLyricNext4
        )
        if (!err.isNullOrBlank()) {
            slots.forEach { it.text = ""; it.setOnClickListener(null) }
            binding.tvLyricCurrent.text = err
            return
        }
        if (lines.isEmpty()) {
            slots.forEach { it.text = ""; it.setOnClickListener(null) }
            binding.tvLyricCurrent.text = if (lastTrackKey == null) "选一首歌开始收听" else "纯音乐或暂无歌词"
            return
        }
        var curIdx = 0
        for (i in lines.indices) {
            if (lines[i].timeMs <= posMs + 250L) curIdx = i else break
        }
        val offsets = listOf(-4, -3, -2, -1, 0, 1, 2, 3, 4)
        slots.forEachIndexed { idx, tv ->
            val target = lines.getOrNull(curIdx + offsets[idx])
            tv.text = target?.text.orEmpty()
            if (target != null && offsets[idx] != 0) {
                tv.setOnClickListener { app.playback.seekTo(target.timeMs) }
            } else {
                tv.setOnClickListener(null)
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L).toInt()
        return String.format("%02d:%02d", sec / 60, sec % 60)
    }
}
