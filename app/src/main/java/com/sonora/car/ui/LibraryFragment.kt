package com.sonora.car.ui

import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import coil.transform.RoundedCornersTransformation
import com.sonora.car.R
import com.sonora.car.SonoraApp
import com.sonora.car.databinding.FragmentLibraryBinding
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Playlist
import com.sonora.car.model.Track
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class LibraryFragment : Fragment() {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!
    private val app: SonoraApp get() = requireActivity().application as SonoraApp

    private var allPlaylists: List<Playlist> = emptyList()
    private var filterSource: MusicSource? = null
    private var selectedPlaylistKey: String? = null
    private var currentTracks: List<Track> = emptyList()
    private lateinit var trackAdapter: TrackAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        trackAdapter = TrackAdapter { tracks, idx ->
            app.playback.playQueue(tracks, idx)
        }
        binding.rvLibraryTracks.layoutManager = LinearLayoutManager(requireContext())
        binding.rvLibraryTracks.adapter = trackAdapter

        binding.fltAll.setOnClickListener { setFilter(null) }
        binding.fltNetease.setOnClickListener { setFilter(MusicSource.NETEASE) }
        binding.fltQQ.setOnClickListener { setFilter(MusicSource.QQ) }
        binding.fltKugou.setOnClickListener { setFilter(MusicSource.KUGOU) }
        binding.fltKuwo.setOnClickListener { setFilter(MusicSource.KUWO) }
        binding.btnSyncPlaylists.setOnClickListener { syncPlaylists() }
        binding.btnPlayAllLibrary.setOnClickListener {
            if (currentTracks.isNotEmpty()) app.playback.playQueue(currentTracks, 0)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.playback.state.collectLatest { st ->
                    trackAdapter.updatePlayingKey(st.currentTrack?.uniqueKey)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            allPlaylists = app.repository.getCachedMergedPlaylists()
            if (_binding == null) return@launch
            renderPlaylistSidebar()
            if (app.store.getUserPrefs().autoSyncOnBoot) {
                syncPlaylists()
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) syncPlaylists()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun setFilter(src: MusicSource?) {
        filterSource = src
        val activeFg = ContextCompat.getColor(requireContext(), R.color.car_accent_fg)
        val normalFg = ContextCompat.getColor(requireContext(), R.color.car_text_2)
        listOf(
            null to binding.fltAll,
            MusicSource.NETEASE to binding.fltNetease,
            MusicSource.QQ to binding.fltQQ,
            MusicSource.KUGOU to binding.fltKugou,
            MusicSource.KUWO to binding.fltKuwo
        ).forEach { (s, tv) ->
            val on = s == src
            tv.setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_pill)
            tv.setTextColor(if (on) activeFg else normalFg)
        }
        renderPlaylistSidebar()
    }

    fun syncPlaylists() {
        val b = _binding ?: return
        b.btnSyncPlaylists.text = "同步中..."
        viewLifecycleOwner.lifecycleScope.launch {
            val synced = app.repository.syncAllUserPlaylists()
            if (_binding == null) return@launch
            allPlaylists = synced
            binding.btnSyncPlaylists.text = "同步"
            renderPlaylistSidebar()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun renderPlaylistSidebar() {
        val b = _binding ?: return
        val visible = allPlaylists.filter { filterSource == null || it.source == filterSource }
        val container = b.playlistListContainer
        container.removeAllViews()

        if (visible.isEmpty()) {
            val hint = TextView(requireContext()).apply {
                text = "暂无同步歌单\n点击左侧「设置」扫码登录网易云或接入 QQ 账号"
                textSize = 14f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_3))
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(48), dp(12), dp(12))
                setOnClickListener {
                    (activity as? MainActivity)?.switchTab(MainActivity.TAG_SETTINGS)
                }
            }
            container.addView(hint)
            return
        }

        if (selectedPlaylistKey == null || visible.none { it.uniqueKey == selectedPlaylistKey }) {
            selectPlaylist(visible.first())
        }

        visible.forEach { pl ->
            val selected = pl.uniqueKey == selectedPlaylistKey
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(if (selected) R.drawable.bg_card_selected else 0)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(70)
                ).apply { bottomMargin = dp(4) }
                setOnClickListener { selectPlaylist(pl) }
            }

            val iv = ImageView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundResource(R.drawable.bg_card)
                if (pl.coverUrl.isNotBlank()) {
                    load(pl.coverUrl) {
                        crossfade(true)
                        transformations(RoundedCornersTransformation(12f))
                    }
                }
            }
            row.addView(iv)

            val texts = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                }
            }
            texts.addView(TextView(requireContext()).apply {
                text = pl.title
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val kindLabel = if (pl.isCollected) "收藏 · " else ""
            texts.addView(TextView(requireContext()).apply {
                text = "${pl.source.displayName} · $kindLabel${pl.trackCount} 首"
                textSize = 12f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
                maxLines = 1
            })
            row.addView(texts)
            container.addView(row)
        }
    }

    private fun selectPlaylist(pl: Playlist) {
        selectedPlaylistKey = pl.uniqueKey
        val kindLabel = if (pl.isCollected) "收藏 · " else ""
        binding.tvActivePlTitle.text = pl.title
        binding.tvActivePlMeta.text = "${pl.source.displayName} · ${kindLabel}正在加载曲目..."
        if (pl.coverUrl.isNotBlank()) {
            binding.ivActivePlCover.load(pl.coverUrl) {
                crossfade(true)
                transformations(RoundedCornersTransformation(14f))
            }
        }
        renderPlaylistSidebarOnlyHighlight()

        viewLifecycleOwner.lifecycleScope.launch {
            val tracks = app.repository.fetchPlaylistTracks(pl)
            if (_binding == null || selectedPlaylistKey != pl.uniqueKey) return@launch
            currentTracks = tracks
            binding.tvActivePlMeta.text = "${pl.source.displayName} · $kindLabel${tracks.size} 首歌曲"
            trackAdapter.submitTracks(tracks, app.playback.state.value.currentTrack?.uniqueKey)
        }
    }

    private fun renderPlaylistSidebarOnlyHighlight() {
        val visible = allPlaylists.filter { filterSource == null || it.source == filterSource }
        val container = binding.playlistListContainer
        for (i in 0 until container.childCount) {
            val pl = visible.getOrNull(i) ?: continue
            container.getChildAt(i).setBackgroundResource(
                if (pl.uniqueKey == selectedPlaylistKey) R.drawable.bg_card_selected else 0
            )
        }
    }
}
