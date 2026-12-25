package com.sonora.car

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.sonora.car.data.MusicRepository
import com.sonora.car.data.SonoraStore
import com.sonora.car.model.ThemePolicy
import com.sonora.car.player.PlaybackController
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class SonoraApp : Application(), ImageLoaderFactory {

    lateinit var store: SonoraStore
        private set
    lateinit var repository: MusicRepository
        private set
    lateinit var playback: PlaybackController
        private set

    override fun onCreate() {
        super.onCreate()
        store = SonoraStore(this)
        repository = MusicRepository(store)
        playback = PlaybackController(this, repository, store)
        applyThemePolicy(store.getUserPrefs().themePolicy)
    }

    fun applyThemePolicy(policy: ThemePolicy) {
        val mode = when (policy) {
            ThemePolicy.AUTO -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            ThemePolicy.NIGHT -> AppCompatDelegate.MODE_NIGHT_YES
            ThemePolicy.DAY -> AppCompatDelegate.MODE_NIGHT_NO
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    override fun newImageLoader(): ImageLoader {
        val imageHttp = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val referer = when {
                    host.contains("126.net") || host.contains("163.com") -> "https://music.163.com/"
                    host.contains("qq.com") || host.contains("gtimg.cn") -> "https://y.qq.com/"
                    else -> ""
                }
                val builder = req.newBuilder()
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 9; SonoraCar) AppleWebKit/537.36")
                if (referer.isNotBlank()) builder.header("Referer", referer)
                chain.proceed(builder.build())
            }
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient(imageHttp)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "sonora_img_cache"))
                    .maxSizeBytes(64L * 1024L * 1024L)
                    .build()
            }
            .crossfade(true)
            .build()
    }
}
