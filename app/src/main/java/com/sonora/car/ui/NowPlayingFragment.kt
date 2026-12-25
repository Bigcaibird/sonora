package com.sonora.car.ui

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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class NowPlayingFragment : Fragment() {

    private var _binding: FragmentNowPlayingBinding? = null
    private val binding get() = _binding!!
    private val app: SonoraApp get() = requireActivity().application as SonoraApp

    private var isSeeking = false
    private var lastTrackKey: String? = null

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
            val mode = app.playback.cycleRepeatMode()
            binding.btnNpMode.text = when (mode) {
                Player.REPEAT_MODE_ONE -> "单曲"
                Player.REPEAT_MODE_OFF -> "顺序"
                else -> "循环"
            }
        }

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
            if (cur.source == MusicSource.QQ) {
                Toast.makeText(requireContext(), "QQ 音乐暂不支持云端红心写回", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                val ok = app.repository.likeTrack(cur, true)
                if (_binding == null) return@launch
                Toast.makeText(
                    requireContext(),
                    if (ok) "已添加到网易云我喜欢" else "请在设置中扫码登录网易云以同步红心",
                    Toast.LENGTH_SHORT
                ).show()
                if (ok) {
                    binding.btnNpLike.setColorFilter(ContextCompat.getColor(requireContext(), R.color.source_netease))
                }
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
                    if (track != null && lastTrackKey != track.uniqueKey) {
                        lastTrackKey = track.uniqueKey
                        binding.tvNpTitle.text = track.title
                        binding.tvNpArtist.text =
                            if (track.album.isNotBlank()) "${track.artist} · ${track.album}" else track.artist
                        binding.tvNpSource.text = track.source.displayName
                        binding.btnNpLike.setColorFilter(ContextCompat.getColor(requireContext(), R.color.car_text_2))
                        if (track.coverUrl.isNotBlank()) {
                            binding.ivNpCover.load(track.coverUrl) {
                                crossfade(true)
                                transformations(RoundedCornersTransformation(24f))
                            }
                        } else {
                            binding.ivNpCover.setImageDrawable(null)
                        }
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

    private fun applyCachedPrefsToUi() {
        val prefs = app.store.getUserPrefs()
        binding.tvLyricCurrent.textSize = prefs.lyricSizeSp.coerceIn(20f, 30f)
        binding.tvNpQuality.text = prefs.qualityPref.label
    }

    override fun onDestroyView() {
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
