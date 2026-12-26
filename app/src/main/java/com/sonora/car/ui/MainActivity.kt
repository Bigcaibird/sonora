package com.sonora.car.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import coil.load
import coil.transform.RoundedCornersTransformation
import com.sonora.car.R
import com.sonora.car.SonoraApp
import com.sonora.car.databinding.ActivityMainBinding
import com.sonora.car.model.ThemePolicy
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val app: SonoraApp get() = application as SonoraApp

    private val fragments = mutableMapOf<String, Fragment>()
    private var currentTag: String = TAG_DISCOVER
    private var lastMiniTrackKey: String? = null

    companion object {
        const val TAG_DISCOVER = "discover"
        const val TAG_LIBRARY = "library"
        const val TAG_PLAYING = "playing"
        const val TAG_SEARCH = "search"
        const val TAG_SETTINGS = "settings"
        const val EXTRA_SEARCH_KEYWORD = "com.sonora.car.extra.SEARCH_KEYWORD"
    }

    override fun attachBaseContext(newBase: Context) {
        val config = Configuration(newBase.resources.configuration)
        val dm = newBase.resources.displayMetrics
        // Lynk & Co 820A is 1920x1080 @ 160dpi (1dp = 1px), making standard dp/sp too tiny at driving distance.
        // Scale to 240dpi (1.5x -> 1280x720dp logical canvas) so all text, icons, and buttons match OEM car scale.
        if (dm.widthPixels >= 1600 && dm.densityDpi <= 180) {
            config.densityDpi = DisplayMetrics.DENSITY_HIGH // 240dpi (1.5x)
            config.fontScale = 1.0f
        }
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app.playback.connect()
        setupNav()
        setupMiniPlayer()
        setupQuickTheme()
        observePlayback()

        switchTab(savedInstanceState?.getString("current_tab") ?: TAG_DISCOVER)
        handleExternalIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalIntent(intent)
    }

    private fun handleExternalIntent(intent: Intent?) {
        val kw = intent?.getStringExtra(EXTRA_SEARCH_KEYWORD)?.trim().orEmpty()
        if (kw.isEmpty()) return
        intent?.removeExtra(EXTRA_SEARCH_KEYWORD)
        switchTab(TAG_SEARCH)
        supportFragmentManager.executePendingTransactions()
        val frag = (fragments[TAG_SEARCH] ?: supportFragmentManager.findFragmentByTag(TAG_SEARCH)) as? SearchFragment
        frag?.submitExternalSearch(kw)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("current_tab", currentTag)
    }

    private fun setupNav() {
        binding.navDiscover.setOnClickListener { switchTab(TAG_DISCOVER) }
        binding.navLibrary.setOnClickListener { switchTab(TAG_LIBRARY) }
        binding.navPlaying.setOnClickListener { switchTab(TAG_PLAYING) }
        binding.navSearch.setOnClickListener { switchTab(TAG_SEARCH) }
        binding.navSettings.setOnClickListener { switchTab(TAG_SETTINGS) }
    }

    private fun setupMiniPlayer() {
        binding.miniPlayerInfo.setOnClickListener { switchTab(TAG_PLAYING) }
        binding.btnMiniPrev.setOnClickListener { app.playback.playPrevious() }
        binding.btnMiniPlay.setOnClickListener { app.playback.togglePlayPause() }
        binding.btnMiniNext.setOnClickListener { app.playback.playNext() }
        binding.btnMiniQueue.setOnClickListener {
            PlayQueueDialog.show(this, app, this)
        }
    }

    private fun setupQuickTheme() {
        updateQuickThemeLabel()
        binding.btnQuickTheme.setOnClickListener {
            val isNightNow = isNightModeActive()
            val nextPolicy = if (isNightNow) ThemePolicy.DAY else ThemePolicy.NIGHT
            val prefs = app.store.getUserPrefs().copy(themePolicy = nextPolicy)
            app.store.saveUserPrefs(prefs)
            app.applyThemePolicy(nextPolicy)
            recreate()
        }
    }

    private fun isNightModeActive(): Boolean {
        val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun updateQuickThemeLabel() {
        binding.btnQuickTheme.text = if (isNightModeActive()) "日间" else "夜间"
    }

    fun switchTab(tag: String) {
        currentTag = tag
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()

        val target = fragments[tag] ?: fm.findFragmentByTag(tag) ?: when (tag) {
            TAG_DISCOVER -> DiscoverFragment()
            TAG_LIBRARY -> LibraryFragment()
            TAG_PLAYING -> NowPlayingFragment()
            TAG_SEARCH -> SearchFragment()
            TAG_SETTINGS -> SettingsFragment()
            else -> DiscoverFragment()
        }.also {
            fragments[tag] = it
            tx.add(R.id.fragmentContainer, it, tag)
        }
        fragments[tag] = target

        fm.fragments.forEach { f ->
            if (f == target) tx.show(f) else tx.hide(f)
        }
        tx.commitAllowingStateLoss()

        updateNavHighlight(tag)
        binding.miniPlayerBar.visibility = if (tag == TAG_PLAYING) View.GONE else View.VISIBLE
    }

    private fun updateNavHighlight(activeTag: String) {
        val items = listOf(
            Triple(TAG_DISCOVER, binding.navDiscover, Pair(binding.iconDiscover, binding.labelDiscover)),
            Triple(TAG_LIBRARY, binding.navLibrary, Pair(binding.iconLibrary, binding.labelLibrary)),
            Triple(TAG_PLAYING, binding.navPlaying, Pair(binding.iconPlaying, binding.labelPlaying)),
            Triple(TAG_SEARCH, binding.navSearch, Pair(binding.iconSearch, binding.labelSearch)),
            Triple(TAG_SETTINGS, binding.navSettings, Pair(binding.iconSettings, binding.labelSettings))
        )
        val activeFg = ContextCompat.getColor(this, R.color.car_accent_fg)
        val inactiveFg = ContextCompat.getColor(this, R.color.car_text_2)

        items.forEach { (tag, container, views) ->
            val active = tag == activeTag
            container.setBackgroundResource(if (active) R.drawable.bg_pill_active else 0)
            views.first.setColorFilter(if (active) activeFg else inactiveFg)
            views.second.setTextColor(if (active) activeFg else inactiveFg)
        }
    }

    private fun observePlayback() {
        lifecycleScope.launch {
            app.playback.state.collectLatest { st ->
                val track = st.currentTrack
                if (track != null) {
                    val showSource = st.actualPlaySource ?: track.source
                    binding.miniTitle.text = track.title
                    binding.miniArtist.text = st.errorMessage ?: "${track.artist} · ${showSource.displayName}"
                    if (lastMiniTrackKey != track.uniqueKey) {
                        lastMiniTrackKey = track.uniqueKey
                        if (track.coverUrl.isNotBlank()) {
                            binding.miniCover.load(track.coverUrl) {
                                crossfade(true)
                                transformations(RoundedCornersTransformation(14f))
                            }
                        } else {
                            binding.miniCover.setImageDrawable(null)
                        }
                    }
                } else if (lastMiniTrackKey != null || binding.miniTitle.text != "Sonora · 选一首歌开始播放") {
                    lastMiniTrackKey = null
                    binding.miniTitle.text = "Sonora · 选一首歌开始播放"
                    binding.miniArtist.text = "标准 MediaSession 已就绪"
                    binding.miniCover.setImageDrawable(null)
                }
                binding.btnMiniPlay.setImageResource(
                    if (st.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )
            }
        }
    }
}
