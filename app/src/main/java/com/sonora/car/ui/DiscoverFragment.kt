package com.sonora.car.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import com.sonora.car.databinding.FragmentDiscoverBinding
import com.sonora.car.model.ChartItem
import com.sonora.car.model.MusicSource
import com.sonora.car.model.Playlist
import com.sonora.car.model.SourceRoutingMode
import com.sonora.car.model.Track
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class DiscoverFragment : Fragment() {

    private var _binding: FragmentDiscoverBinding? = null
    private val binding get() = _binding!!
    private val app: SonoraApp get() = requireActivity().application as SonoraApp

    private var activeTab = "foryou"
    private var sourceFilter: MusicSource? = null
    private var activeCategory = "夜晚"

    private var dailyTracks: List<Track> = emptyList()
    private var dailySource: MusicSource? = null
    private var dailyPersonalized: Boolean = false
    private var fmTracks: List<Track> = emptyList()
    private var fmSource: MusicSource? = null
    private var fmPersonalized: Boolean = false
    private var recentTracks: List<Track> = emptyList()
    private var topArtists: List<String> = emptyList()
    private var recPlaylists: List<Playlist> = emptyList()
    private var charts: List<ChartItem> = emptyList()
    private var categoryPlaylists: List<Playlist> = emptyList()
    private var detailTracks: List<Track> = emptyList()
    private var discoverLoadJob: kotlinx.coroutines.Job? = null
    private var feedSwitchJob: kotlinx.coroutines.Job? = null
    private var feedSwitchTarget: MusicSource? = null
    private var isFeedLoading: Boolean = false
    private var wasOnlyActive: Boolean? = null

    private lateinit var detailAdapter: TrackAdapter
    private val categoryTags = listOf("夜晚", "驾车", "华语", "粤语", "欧美", "轻音乐", "民谣", "流行")

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDiscoverBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        detailAdapter = TrackAdapter { tracks, idx ->
            app.playback.playQueue(tracks, idx)
        }
        binding.rvDetailTracks.layoutManager = LinearLayoutManager(requireContext())
        binding.rvDetailTracks.adapter = detailAdapter

        binding.tabForYou.setOnClickListener { switchSubTab("foryou") }
        binding.tabCharts.setOnClickListener { switchSubTab("charts") }
        binding.tabCategories.setOnClickListener { switchSubTab("categories") }

        binding.dsrcAll.setOnClickListener { setSourceFilter(null) }
        binding.dsrcNetease.setOnClickListener { setSourceFilter(MusicSource.NETEASE) }
        binding.dsrcQQ.setOnClickListener { setSourceFilter(MusicSource.QQ) }
        binding.dsrcKugou.setOnClickListener { setSourceFilter(MusicSource.KUGOU) }
        binding.dsrcKuwo.setOnClickListener { setSourceFilter(MusicSource.KUWO) }
        binding.btnRefreshDiscover.setOnClickListener { loadDiscoverData(forceRefresh = true) }

        binding.btnDetailBack.setOnClickListener {
            binding.discoverDetailContainer.visibility = View.GONE
            binding.discoverMainContainer.visibility = View.VISIBLE
        }
        binding.btnDetailPlayAll.setOnClickListener {
            if (detailTracks.isNotEmpty()) app.playback.playQueue(detailTracks, 0)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.playback.state.collectLatest { st ->
                    detailAdapter.updatePlayingKey(st.currentTrack?.uniqueKey)
                }
            }
        }

        // Hydrate immediately from repository cache if available (survives Day/Night recreate)
        app.repository.cachedDiscover?.let { snap ->
            dailyTracks = snap.dailyTracks
            dailySource = snap.dailySource
            dailyPersonalized = snap.dailyPersonalized
            fmTracks = snap.fmTracks
            fmSource = snap.fmSource
            fmPersonalized = snap.fmPersonalized
            recPlaylists = snap.recPlaylists
            charts = snap.charts
        }

        syncSourceFilterBar()
        switchSubTab("foryou")
        loadDiscoverData(forceRefresh = false)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            syncSourceFilterBar()
            if (app.repository.cachedDiscover == null) {
                loadDiscoverData(forceRefresh = true)
            }
        }
    }

    override fun onDestroyView() {
        discoverLoadJob?.cancel()
        feedSwitchJob?.cancel()
        super.onDestroyView()
        _binding = null
    }

    private fun switchSubTab(tab: String) {
        activeTab = tab
        val tabs = listOf(
            "foryou" to binding.tabForYou,
            "charts" to binding.tabCharts,
            "categories" to binding.tabCategories
        )
        val activeFg = ContextCompat.getColor(requireContext(), R.color.car_accent_fg)
        val inactiveFg = ContextCompat.getColor(requireContext(), R.color.car_text_2)
        tabs.forEach { (id, tv) ->
            val on = id == tab
            tv.setBackgroundResource(if (on) R.drawable.bg_pill_active else 0)
            tv.setTextColor(if (on) activeFg else inactiveFg)
        }
        if (tab == "categories" && categoryPlaylists.isEmpty()) {
            loadCategory(activeCategory)
        }
        renderCurrentTab()
    }

    private fun syncSourceFilterBar() {
        val prefs = app.store.getUserPrefs()
        val onlyActive = prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE
        val activeSrc = prefs.activeSource
        val pairs = listOf(
            null to binding.dsrcAll,
            MusicSource.NETEASE to binding.dsrcNetease,
            MusicSource.QQ to binding.dsrcQQ,
            MusicSource.KUGOU to binding.dsrcKugou,
            MusicSource.KUWO to binding.dsrcKuwo
        )
        pairs.forEach { (s, tv) ->
            tv.visibility = if (onlyActive && s != activeSrc) View.GONE else View.VISIBLE
        }
        val effectiveFilter = when {
            onlyActive -> activeSrc
            wasOnlyActive == true -> null
            else -> sourceFilter
        }
        wasOnlyActive = onlyActive
        setSourceFilter(effectiveFilter, reloadFeed = false)
    }

    private fun setSourceFilter(src: MusicSource?, reloadFeed: Boolean = true) {
        val changed = sourceFilter != src
        sourceFilter = src
        val activeFg = ContextCompat.getColor(requireContext(), R.color.car_accent_fg)
        val inactiveFg = ContextCompat.getColor(requireContext(), R.color.car_text_2)
        listOf(
            null to binding.dsrcAll,
            MusicSource.NETEASE to binding.dsrcNetease,
            MusicSource.QQ to binding.dsrcQQ,
            MusicSource.KUGOU to binding.dsrcKugou,
            MusicSource.KUWO to binding.dsrcKuwo
        ).forEach { (s, tv) ->
            val on = s == src
            tv.setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_pill)
            tv.setTextColor(if (on) activeFg else inactiveFg)
        }
        renderCurrentTab()
        if (reloadFeed && changed) {
            reloadFeedsForFilter(src)
        }
    }

    private fun reloadFeedsForFilter(src: MusicSource?) {
        feedSwitchJob?.cancel()
        feedSwitchTarget = src
        isFeedLoading = true
        if (src != null) {
            if (dailySource != src) {
                dailyTracks = emptyList()
                dailySource = null
                dailyPersonalized = false
            }
            if (fmSource != src) {
                fmTracks = emptyList()
                fmSource = null
                fmPersonalized = false
            }
            renderCurrentTab()
        }
        feedSwitchJob = viewLifecycleOwner.lifecycleScope.launch {
            val (daily, fm) = coroutineScope {
                val dailyDef = async { app.repository.fetchDailyRecommendWithMeta(src) }
                val fmDef = async { app.repository.fetchPersonalFmWithMeta(src) }
                dailyDef.await() to fmDef.await()
            }
            if (_binding == null || sourceFilter != src) return@launch
            isFeedLoading = false
            dailyTracks = daily.tracks
            dailySource = daily.source
            dailyPersonalized = daily.personalized
            fmTracks = fm.tracks
            fmSource = fm.source
            fmPersonalized = fm.personalized
            renderCurrentTab()
        }
    }

    private fun loadDiscoverData(forceRefresh: Boolean) {
        discoverLoadJob?.cancel()
        binding.tvDiscoverStatus.text = if (forceRefresh) "正在刷新推荐..." else "同步中..."
        discoverLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            val snap = app.repository.loadDiscoverSnapshot(forceRefresh)
            recentTracks = app.repository.getRecentTracks()
            topArtists = app.repository.getTopLocalArtists()
            if (_binding == null) return@launch
            recPlaylists = snap.recPlaylists
            charts = snap.charts
            val prefs = app.store.getUserPrefs()
            val currentFilter = sourceFilter
            val snapMatchesCurrentFilter = currentFilter == null ||
                (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE && currentFilter == prefs.activeSource)
            if (snapMatchesCurrentFilter) {
                feedSwitchJob?.cancel()
                feedSwitchTarget = currentFilter
                isFeedLoading = false
                dailyTracks = snap.dailyTracks
                dailySource = snap.dailySource
                dailyPersonalized = snap.dailyPersonalized
                fmTracks = snap.fmTracks
                fmSource = snap.fmSource
                fmPersonalized = snap.fmPersonalized
            } else if (forceRefresh || !(feedSwitchJob?.isActive == true && feedSwitchTarget == currentFilter)) {
                if (forceRefresh || dailySource != currentFilter || fmSource != currentFilter) {
                    reloadFeedsForFilter(currentFilter)
                }
            }
            binding.tvDiscoverStatus.text = if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
                "已限定音源 · ${prefs.activeSource.displayName}"
            } else {
                "按优先级展示（主音源：${prefs.activeSource.displayName}）"
            }
            renderCurrentTab()
        }
    }

    private fun loadCategory(cat: String) {
        activeCategory = cat
        binding.tvDiscoverStatus.text = "加载「$cat」..."
        viewLifecycleOwner.lifecycleScope.launch {
            val res = app.repository.fetchCategoryPlaylists(cat)
            if (_binding == null) return@launch
            categoryPlaylists = res
            binding.tvDiscoverStatus.text = "场景与分类 · $cat"
            renderCurrentTab()
        }
    }

    private fun openCollectionDetail(title: String, subtitle: String, loader: suspend () -> List<Track>) {
        binding.discoverMainContainer.visibility = View.GONE
        binding.discoverDetailContainer.visibility = View.VISIBLE
        binding.tvDetailTitle.text = title
        binding.tvDetailSubtitle.text = "正在加载曲目..."
        detailTracks = emptyList()
        detailAdapter.submitTracks(emptyList(), app.playback.state.value.currentTrack?.uniqueKey)

        viewLifecycleOwner.lifecycleScope.launch {
            val tracks = loader()
            if (_binding == null) return@launch
            detailTracks = tracks
            binding.tvDetailSubtitle.text = "$subtitle · ${tracks.size} 首"
            detailAdapter.submitTracks(tracks, app.playback.state.value.currentTrack?.uniqueKey)
        }
    }

    private fun renderCurrentTab() {
        val b = _binding ?: return
        val root = b.discoverContentRoot
        root.removeAllViews()
        when (activeTab) {
            "foryou" -> renderForYou(root)
            "charts" -> renderCharts(root)
            "categories" -> renderCategories(root)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun renderForYou(root: LinearLayout) {
        val heroRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(118)
            ).apply { bottomMargin = dp(18) }
        }

        val filteredDaily = dailyTracks.filter { sourceFilter == null || it.source == sourceFilter }
        val filteredFm = fmTracks.filter { sourceFilter == null || it.source == sourceFilter }
        val matchedDailySource = dailySource?.takeIf { sourceFilter == null || it == sourceFilter }
            ?: filteredDaily.firstOrNull()?.source
        val matchedDailyPersonalized = dailyPersonalized && matchedDailySource != null && matchedDailySource == dailySource
        val dailySrcName = matchedDailySource?.displayName
        val dailySubtitle = when {
            isFeedLoading && filteredDaily.isEmpty() -> "正在加载${sourceFilter?.displayName ?: ""}每日推荐..."
            dailySrcName != null && matchedDailyPersonalized -> "$dailySrcName · 专属每日推荐"
            dailySrcName != null -> "$dailySrcName · 公共歌单精选"
            else -> "登录账号获取专属每日推荐"
        }
        val matchedFmSource = fmSource?.takeIf { sourceFilter == null || it == sourceFilter }
            ?: filteredFm.firstOrNull()?.source
        val matchedFmPersonalized = fmPersonalized && matchedFmSource != null && matchedFmSource == fmSource
        val fmSrcName = matchedFmSource?.displayName

        heroRow.addView(
            buildHeroCard(
                badge = "每日推荐",
                title = "今日精选 ${filteredDaily.size.coerceAtLeast(30)} 首",
                subtitle = dailySubtitle,
                bgRes = R.drawable.bg_hero_daily,
                onCardClick = {
                    openCollectionDetail("每日推荐", dailySubtitle) {
                        filteredDaily.ifEmpty { app.repository.fetchDailyRecommend(sourceFilter) }
                    }
                },
                onPlayClick = {
                    if (filteredDaily.isNotEmpty()) app.playback.playQueue(filteredDaily, 0)
                    else openCollectionDetail("每日推荐", dailySubtitle) {
                        app.repository.fetchDailyRecommend(sourceFilter)
                    }
                }
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(14) }
        )

        val fmNext = filteredFm.firstOrNull()?.let {
            val tag = if (matchedFmPersonalized) "${it.source.displayName} · 专属" else "${it.source.displayName} · 公共"
            "${it.title} - ${it.artist} · $tag"
        } ?: if (isFeedLoading) "正在加载${sourceFilter?.displayName ?: ""}电台..." else "无限漫游 · 随时切歌"
        heroRow.addView(
            buildHeroCard(
                badge = "猜你喜欢 · FM",
                title = "私人漫游电台",
                subtitle = fmNext,
                bgRes = R.drawable.bg_hero_fm,
                onCardClick = {
                    val fmLabel = if (fmSrcName != null) {
                        if (matchedFmPersonalized) "$fmSrcName · 专属猜你喜欢" else "$fmSrcName · 公共精选"
                    } else "个性电台"
                    openCollectionDetail("猜你喜欢 · 漫游电台", fmLabel) {
                        filteredFm.ifEmpty { app.repository.fetchPersonalFm(sourceFilter) }
                    }
                },
                onPlayClick = {
                    if (filteredFm.isNotEmpty()) app.playback.playQueue(filteredFm, 0)
                    else viewLifecycleOwner.lifecycleScope.launch {
                        val t = app.repository.fetchPersonalFm(sourceFilter)
                        if (t.isNotEmpty()) app.playback.playQueue(t, 0)
                    }
                }
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(14) }
        )

        heroRow.addView(
            buildHeroCard(
                badge = "最近播放 · 本地",
                title = "继续上次听的歌",
                subtitle = recentTracks.firstOrNull()?.let { "${it.title} · 共 ${recentTracks.size} 首" } ?: "本机播放记录将自动保存在这里",
                bgRes = R.drawable.bg_hero_recent,
                onCardClick = {
                    openCollectionDetail("最近播放", "本机记录") { app.repository.getRecentTracks() }
                },
                onPlayClick = {
                    if (recentTracks.isNotEmpty()) app.playback.playQueue(recentTracks, 0)
                }
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        )
        root.addView(heroRow)

        val filteredPicks = filteredDaily.take(6)
        if (filteredPicks.isNotEmpty()) {
            root.addView(buildSectionTitle("猜你喜欢 · 点按即播"))
            for (rowIdx in 0 until 2) {
                val slice = filteredPicks.drop(rowIdx * 3).take(3)
                if (slice.isEmpty()) break
                val row = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(68)
                    ).apply { bottomMargin = dp(10) }
                }
                for (i in 0 until 3) {
                    val t = slice.getOrNull(i)
                    val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (i < 2) marginEnd = dp(12)
                    }
                    if (t != null) {
                        row.addView(buildQuickTrackCard(t) {
                            app.playback.playQueue(filteredPicks, rowIdx * 3 + i)
                        }, lp)
                    } else {
                        row.addView(View(requireContext()), lp)
                    }
                }
                root.addView(row)
            }
        }

        val filteredPlaylists = recPlaylists.filter { sourceFilter == null || it.source == sourceFilter }
        root.addView(buildSectionTitle("推荐歌单"))
        renderPlaylistGrid(root, filteredPlaylists.take(8))

        val artists = topArtists.ifEmpty { listOf("周杰伦", "陈奕迅", "林俊杰", "Beyond", "五月天") }
        root.addView(buildSectionTitle("常听歌手直达"))
        val artistRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(58)
            ).apply { bottomMargin = dp(12) }
        }
        artists.forEachIndexed { idx, artist ->
            val btn = TextView(requireContext()).apply {
                text = artist
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_card)
                setOnClickListener {
                    openCollectionDetail("$artist · 热门精选", "双平台聚合") {
                        app.repository.searchAll(artist, sourceFilter)
                    }
                }
            }
            artistRow.addView(
                btn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx < artists.lastIndex) marginEnd = dp(12)
                }
            )
        }
        root.addView(artistRow)
    }

    private fun renderCharts(root: LinearLayout) {
        val visible = charts.filter { sourceFilter == null || it.source == sourceFilter }
        if (visible.isEmpty()) {
            root.addView(buildEmptyHint("正在加载网易云 & QQ 音乐热榜..."))
            return
        }

        root.addView(buildSectionTitle("官方核心榜"))
        val core = visible.take(4)
        for (rowIdx in 0 until ((core.size + 1) / 2)) {
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(132)
                ).apply { bottomMargin = dp(14) }
            }
            for (c in 0 until 2) {
                val item = core.getOrNull(rowIdx * 2 + c)
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (c == 0) marginEnd = dp(14)
                }
                if (item != null) row.addView(buildCoreChartCard(item), lp)
                else row.addView(View(requireContext()), lp)
            }
            root.addView(row)
        }

        val sub = visible.drop(4)
        if (sub.isNotEmpty()) {
            root.addView(buildSectionTitle("特色与曲风榜"))
            for (rowIdx in 0 until ((sub.size + 2) / 3)) {
                val row = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(82)
                    ).apply { bottomMargin = dp(12) }
                }
                for (c in 0 until 3) {
                    val item = sub.getOrNull(rowIdx * 3 + c)
                    val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (c < 2) marginEnd = dp(12)
                    }
                    if (item != null) row.addView(buildSubChartCard(item), lp)
                    else row.addView(View(requireContext()), lp)
                }
                root.addView(row)
            }
        }
    }

    private fun renderCategories(root: LinearLayout) {
        val chipRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { bottomMargin = dp(18) }
        }
        val activeFg = ContextCompat.getColor(requireContext(), R.color.car_accent_fg)
        val normalFg = ContextCompat.getColor(requireContext(), R.color.car_text)

        categoryTags.forEachIndexed { idx, tag ->
            val on = tag == activeCategory
            val btn = TextView(requireContext()).apply {
                text = tag
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(if (on) activeFg else normalFg)
                setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_card)
                setOnClickListener { loadCategory(tag) }
            }
            chipRow.addView(
                btn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx < categoryTags.lastIndex) marginEnd = dp(10)
                }
            )
        }
        root.addView(chipRow)

        root.addView(buildSectionTitle("$activeCategory · 精选歌单"))
        if (categoryPlaylists.isEmpty()) {
            root.addView(buildEmptyHint("正在加载「$activeCategory」分类歌单..."))
        } else {
            renderPlaylistGrid(root, categoryPlaylists.take(8))
        }
    }

    /**
     * 2-column horizontal cards with crisp 1:1 square artwork (84x84dp) so covers are never stretched/cropped.
     */
    private fun renderPlaylistGrid(root: LinearLayout, list: List<Playlist>) {
        if (list.isEmpty()) {
            root.addView(buildEmptyHint("正在获取推荐歌单..."))
            return
        }
        val rows = (list.size + 1) / 2
        for (r in 0 until rows) {
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(106)
                ).apply { bottomMargin = dp(12) }
            }
            for (c in 0 until 2) {
                val pl = list.getOrNull(r * 2 + c)
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (c == 0) marginEnd = dp(14)
                }
                if (pl != null) row.addView(buildPlaylistCard(pl), lp)
                else row.addView(View(requireContext()), lp)
            }
            root.addView(row)
        }
    }

    private fun buildPlaylistCard(pl: Playlist): View {
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(12), dp(10), dp(14), dp(10))
            setOnClickListener {
                openCollectionDetail(pl.title, pl.source.displayName) {
                    app.repository.fetchPlaylistTracks(pl)
                }
            }
        }
        val iv = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundResource(R.drawable.bg_card_selected)
            if (pl.coverUrl.isNotBlank()) {
                load(pl.coverUrl) {
                    crossfade(true)
                    transformations(RoundedCornersTransformation(14f))
                }
            }
        }
        card.addView(iv)

        val info = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(16)
            }
        }
        info.addView(TextView(requireContext()).apply {
            text = pl.title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        info.addView(TextView(requireContext()).apply {
            text = "${pl.source.displayName}${if (pl.playCountText.isNotBlank()) " · ▶ ${pl.playCountText}" else ""}"
            textSize = 12f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        })
        card.addView(info)
        return card
    }

    private fun buildHeroCard(
        badge: String,
        title: String,
        subtitle: String,
        bgRes: Int,
        onCardClick: () -> Unit,
        onPlayClick: () -> Unit
    ): View {
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(bgRes)
            setPadding(dp(18), dp(14), dp(16), dp(14))
            setOnClickListener { onCardClick() }
        }
        val left = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(TextView(requireContext()).apply {
            text = badge
            textSize = 12f
            setTextColor(Color.parseColor("#CCFFFFFF"))
        })
        left.addView(TextView(requireContext()).apply {
            text = title
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(2))
        })
        left.addView(TextView(requireContext()).apply {
            text = subtitle
            textSize = 12f
            setTextColor(Color.parseColor("#B8FFFFFF"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(left)

        val playBtn = TextView(requireContext()).apply {
            text = "▶"
            textSize = 18f
            setTextColor(Color.parseColor("#11141A"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(10) }
            setOnClickListener { onPlayClick() }
        }
        card.addView(playBtn)
        return card
    }

    private fun buildQuickTrackCard(track: Track, onClick: () -> Unit): View {
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
        }
        val iv = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundResource(R.drawable.bg_card_selected)
            if (track.coverUrl.isNotBlank()) {
                load(track.coverUrl) {
                    crossfade(true)
                    transformations(RoundedCornersTransformation(12f))
                }
            }
        }
        card.addView(iv)
        val texts = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        texts.addView(TextView(requireContext()).apply {
            text = track.title
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(TextView(requireContext()).apply {
            text = "${track.artist} · ${track.source.displayName}"
            textSize = 12f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(texts)
        return card
    }

    private fun buildCoreChartCard(ch: ChartItem): View {
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setOnClickListener {
                openCollectionDetail(ch.title, "${ch.source.displayName} · ${ch.updateFrequency}") {
                    app.repository.fetchChartTracks(ch)
                }
            }
        }
        val iv = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundResource(R.drawable.bg_card_selected)
            if (ch.coverUrl.isNotBlank()) {
                load(ch.coverUrl) {
                    crossfade(true)
                    transformations(RoundedCornersTransformation(16f))
                }
            }
        }
        card.addView(iv)

        val right = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(16)
            }
        }
        right.addView(TextView(requireContext()).apply {
            text = "${ch.title}  ·  ${ch.source.displayName}"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(6))
        })
        ch.topTracks.take(3).forEachIndexed { i, line ->
            right.addView(TextView(requireContext()).apply {
                text = "${i + 1}. $line"
                textSize = 13f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, dp(1))
            })
        }
        card.addView(right)
        return card
    }

    private fun buildSubChartCard(ch: ChartItem): View {
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                openCollectionDetail(ch.title, "${ch.source.displayName} · ${ch.updateFrequency}") {
                    app.repository.fetchChartTracks(ch)
                }
            }
        }
        val iv = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundResource(R.drawable.bg_card_selected)
            if (ch.coverUrl.isNotBlank()) {
                load(ch.coverUrl) {
                    crossfade(true)
                    transformations(RoundedCornersTransformation(12f))
                }
            }
        }
        card.addView(iv)
        val texts = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        texts.addView(TextView(requireContext()).apply {
            text = ch.title
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(TextView(requireContext()).apply {
            text = "${ch.source.displayName} · ${ch.updateFrequency}"
            textSize = 12f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(texts)
        return card
    }

    private fun buildSectionTitle(title: String): TextView = TextView(requireContext()).apply {
        text = title
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
        setPadding(0, dp(4), 0, dp(10))
    }

    private fun buildEmptyHint(msg: String): TextView = TextView(requireContext()).apply {
        text = msg
        textSize = 14f
        setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_3))
        gravity = Gravity.CENTER
        setPadding(0, dp(40), 0, dp(40))
    }
}
