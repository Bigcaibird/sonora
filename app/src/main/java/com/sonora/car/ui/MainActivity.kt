package com.sonora.car.ui

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
    private var lastBottomInset: Int = 0
    private var baseFragBottomPadding: Int = 0

    companion object {
        const val TAG_DISCOVER = "discover"
        const val TAG_LIBRARY = "library"
        const val TAG_PLAYING = "playing"
        const val TAG_SEARCH = "search"
        const val TAG_SETTINGS = "settings"
        const val EXTRA_SEARCH_KEYWORD = "com.sonora.car.extra.SEARCH_KEYWORD"
    }

    override fun attachBaseContext(newBase: Context) {
        val dm = newBase.resources.displayMetrics
        // Lynk & Co 820A is 1920x1080 @ 160dpi (1dp = 1px), making standard dp/sp too tiny at driving distance.
        // Scale to 240dpi (1.5x -> 1280x720dp logical canvas) using a sparse Configuration so uiMode stays live
        // and AppCompatDelegate DayNight (FOLLOW_SYSTEM / YES / NO) resolves without stale uiMode overrides.
        if (dm.widthPixels >= 1600 && dm.densityDpi <= 180) {
            val overrideConfig = Configuration()
            overrideConfig.densityDpi = DisplayMetrics.DENSITY_HIGH // 240dpi (1.5x)
            overrideConfig.fontScale = 1.0f
            super.attachBaseContext(newBase.createConfigurationContext(overrideConfig))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersiveSystemBars()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        app.playback.connect()
        setupNav()
        setupMiniPlayer()
        setupQuickTheme()
        observePlayback()

        switchTab(savedInstanceState?.getString("current_tab") ?: TAG_DISCOVER)
        handleExternalIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveSystemBars() {
        window.clearFlags(
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (!isNightModeActive()) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
        window.decorView.systemUiVisibility = flags
    }

    private fun applySystemBarInsets() {
        val root = binding.root
        val navRail = binding.navRail
        val fragContainer = binding.fragmentContainer
        val miniBar = binding.miniPlayerBar
        val baseNavTop = navRail.paddingTop
        val baseNavBottom = navRail.paddingBottom
        val baseFragTop = fragContainer.paddingTop
        baseFragBottomPadding = fragContainer.paddingBottom
        val baseMiniBottom = miniBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            lastBottomInset = sysBars.bottom
            navRail.setPadding(
                navRail.paddingLeft,
                baseNavTop + sysBars.top,
                navRail.paddingRight,
                baseNavBottom + sysBars.bottom
            )
            miniBar.setPadding(
                miniBar.paddingLeft,
                miniBar.paddingTop,
                miniBar.paddingRight,
                baseMiniBottom + sysBars.bottom
            )
            val fragBottom = if (currentTag == TAG_PLAYING) baseFragBottomPadding + sysBars.bottom else baseFragBottomPadding
            fragContainer.setPadding(
                fragContainer.paddingLeft,
                baseFragTop + sysBars.top,
                fragContainer.paddingRight,
                fragBottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onResume() {
        super.onResume()
        syncAutoThemeIfNeeded()
    }

    private fun syncAutoThemeIfNeeded() {
        if (app.store.getUserPrefs().themePolicy != ThemePolicy.AUTO) return
        val um = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val systemNight = when (um?.nightMode) {
            UiModeManager.MODE_NIGHT_YES -> true
            UiModeManager.MODE_NIGHT_NO -> false
            else -> (applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
        if (systemNight != isNightModeActive()) {
            recreate()
        }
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
        val hideMini = tag == TAG_PLAYING
        binding.miniPlayerBar.visibility = if (hideMini) View.GONE else View.VISIBLE
        val fc = binding.fragmentContainer
        fc.setPadding(
            fc.paddingLeft,
            fc.paddingTop,
            fc.paddingRight,
            if (hideMini) baseFragBottomPadding + lastBottomInset else baseFragBottomPadding
        )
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
