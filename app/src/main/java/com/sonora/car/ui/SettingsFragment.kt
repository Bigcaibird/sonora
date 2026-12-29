package com.sonora.car.ui

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.sonora.car.R
import com.sonora.car.SonoraApp
import com.sonora.car.databinding.FragmentSettingsBinding
import com.sonora.car.model.MusicSource
import com.sonora.car.model.QrPollStatus
import com.sonora.car.model.QualityPref
import com.sonora.car.model.SourceRoutingMode
import com.sonora.car.model.ThemePolicy
import com.sonora.car.player.SonoraPlaybackService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val app: SonoraApp get() = requireActivity().application as SonoraApp

    private var activeTab = "accounts"
    private var qqUseWeChat = true
    private var kuwoUseWeChat = true
    private var neteaseQrPollJob: Job? = null
    private var qqQrPollJob: Job? = null
    private var kugouQrPollJob: Job? = null
    private var kuwoQrPollJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        activeTab = savedInstanceState?.getString("settings_active_tab") ?: activeTab
        binding.stabAccounts.setOnClickListener { switchGroup("accounts") }
        binding.stabPlayback.setOnClickListener { switchGroup("playback") }
        binding.stabAppearance.setOnClickListener { switchGroup("appearance") }
        binding.stabStorage.setOnClickListener { switchGroup("storage") }
        switchGroup(activeTab)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("settings_active_tab", activeTab)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null && activeTab != "accounts") {
            renderSettingsBody()
        }
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null && activeTab != "accounts") {
            renderSettingsBody()
        }
    }

    override fun onDestroyView() {
        neteaseQrPollJob?.cancel()
        qqQrPollJob?.cancel()
        kugouQrPollJob?.cancel()
        kuwoQrPollJob?.cancel()
        super.onDestroyView()
        _binding = null
    }

    private fun switchGroup(tab: String) {
        neteaseQrPollJob?.cancel()
        qqQrPollJob?.cancel()
        kugouQrPollJob?.cancel()
        kuwoQrPollJob?.cancel()
        activeTab = tab
        val textOn = ContextCompat.getColor(requireContext(), R.color.car_text)
        val textOff = ContextCompat.getColor(requireContext(), R.color.car_text_2)
        listOf(
            "accounts" to binding.stabAccounts,
            "playback" to binding.stabPlayback,
            "appearance" to binding.stabAppearance,
            "storage" to binding.stabStorage
        ).forEach { (id, tv) ->
            val on = id == tab
            tv.setBackgroundResource(if (on) R.drawable.bg_card_selected else 0)
            tv.setTextColor(if (on) textOn else textOff)
            tv.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        renderSettingsBody()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun renderSettingsBody() {
        val b = _binding ?: return
        val root = b.settingsContent
        root.removeAllViews()
        when (activeTab) {
            "accounts" -> renderAccountsPanel(root)
            "playback" -> renderPlaybackPanel(root)
            "appearance" -> renderAppearancePanel(root)
            "storage" -> renderStoragePanel(root)
        }
    }

    private fun renderAccountsPanel(root: LinearLayout) {
        root.addView(buildHeading("音源账号与歌单同步", "登录自己的官方账号直连获取会员音源并同步云端歌单，凭据经 Android Keystore 加密存储于本机"))

        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }

        row.addView(
            buildNeteaseAccountCard(),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(18) }
        )
        row.addView(
            buildQQAccountCard(),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(row)

        val row2 = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
        row2.addView(
            buildKugouAccountCard(),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(18) }
        )
        row2.addView(
            buildKuwoAccountCard(),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(row2)
    }

    private fun buildNeteaseAccountCard(): View {
        val acc = app.repository.getAccount(MusicSource.NETEASE)
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(22), dp(22), dp(22), dp(22))
        }
        card.addView(TextView(requireContext()).apply {
            text = "网易云音乐"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.source_netease))
        })

        if (acc.loggedIn) {
            card.addView(TextView(requireContext()).apply {
                text = "已登录：${acc.nickname} (${acc.vipLabel})"
                textSize = 15f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
                setPadding(0, dp(12), 0, dp(18))
            })
            val btnRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(buildActionBtn("立即同步歌单", true) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val list = app.repository.syncAllUserPlaylists()
                    if (_binding == null) return@launch
                    Toast.makeText(requireContext(), "已同步 ${list.size} 个歌单", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) })
            btnRow.addView(buildActionBtn("退出登录", false) {
                app.repository.logout(MusicSource.NETEASE)
                renderSettingsBody()
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            card.addView(btnRow)
        } else {
            val qrStatus = TextView(requireContext()).apply {
                text = "正在生成网易云登录二维码..."
                textSize = 13f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
                setPadding(0, dp(10), 0, dp(12))
            }
            val qrImage = ImageView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(dp(176), dp(176)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
                setBackgroundColor(Color.WHITE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            card.addView(qrStatus)
            card.addView(qrImage)
            card.addView(buildActionBtn("刷新二维码", false) {
                startNeteaseQrFlow(qrImage, qrStatus)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)))

            startNeteaseQrFlow(qrImage, qrStatus)
        }
        return card
    }

    private fun startNeteaseQrFlow(qrImage: ImageView, statusView: TextView) {
        neteaseQrPollJob?.cancel()
        neteaseQrPollJob = viewLifecycleOwner.lifecycleScope.launch {
            statusView.text = "正在获取二维码..."
            val session = app.repository.startNeteaseQrLogin()
            if (_binding == null) return@launch
            if (session == null) {
                statusView.text = "获取二维码失败，请检查车机网络后点击刷新"
                return@launch
            }
            qrImage.setImageBitmap(QrCodeGenerator.generate(session.qrUrl, 300))
            statusView.text = "请用手机「网易云音乐」App 扫一扫登录"

            while (isActive && _binding != null) {
                delay(2500L)
                val poll = app.repository.pollNeteaseQr(session.key)
                if (_binding == null) return@launch
                statusView.text = poll.message
                when (poll.status) {
                    QrPollStatus.CONFIRMED -> {
                        val acc = app.repository.completeNeteaseLogin(poll.cookie)
                        if (_binding == null) return@launch
                        if (acc != null) {
                            Toast.makeText(requireContext(), "网易云登录成功：${acc.nickname}", Toast.LENGTH_SHORT).show()
                            app.repository.syncAllUserPlaylists()
                            renderSettingsBody()
                        }
                        return@launch
                    }
                    QrPollStatus.EXPIRED -> return@launch
                    else -> Unit
                }
            }
        }
    }

    private fun buildQQAccountCard(): View {
        val acc = app.repository.getAccount(MusicSource.QQ)
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(22), dp(22), dp(22), dp(22))
        }
        card.addView(LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(requireContext()).apply {
                text = "QQ 音乐"
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(requireContext(), R.color.source_qq))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (!acc.loggedIn) {
                addView(buildActionBtn("微信扫码", qqUseWeChat) {
                    if (!qqUseWeChat) {
                        qqUseWeChat = true
                        renderSettingsBody()
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(6) })
                addView(buildActionBtn("QQ扫码", !qqUseWeChat) {
                    if (qqUseWeChat) {
                        qqUseWeChat = false
                        renderSettingsBody()
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)))
            }
        })

        if (acc.loggedIn) {
            card.addView(TextView(requireContext()).apply {
                text = "已接入：${acc.nickname} (${acc.vipLabel})"
                textSize = 15f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
                setPadding(0, dp(12), 0, dp(18))
            })
            val btnRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(buildActionBtn("同步 QQ 歌单", true) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val list = app.repository.syncAllUserPlaylists()
                    if (_binding == null) return@launch
                    Toast.makeText(requireContext(), "已同步 ${list.size} 个歌单", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) })
            btnRow.addView(buildActionBtn("退出账号", false) {
                app.repository.logout(MusicSource.QQ)
                renderSettingsBody()
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            card.addView(btnRow)
        } else {
            val status = TextView(requireContext()).apply {
                text = "正在生成 QQ 音乐官方登录二维码..."
                textSize = 13f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
                setPadding(0, dp(10), 0, dp(12))
            }
            val qrImage = ImageView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(dp(176), dp(176)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
                setBackgroundColor(Color.WHITE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            card.addView(status)
            card.addView(qrImage)

            card.addView(buildActionBtn("刷新二维码", false) {
                startQQQrFlow(qrImage, status)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)))

            startQQQrFlow(qrImage, status)
        }
        return card
    }

    private fun buildKugouAccountCard(): View {
        val acc = app.repository.getAccount(MusicSource.KUGOU)
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(22), dp(22), dp(22), dp(22))
        }
        card.addView(TextView(requireContext()).apply {
            text = "酷狗音乐"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.source_kugou))
        })

        if (acc.loggedIn) {
            card.addView(TextView(requireContext()).apply {
                text = "已登录：${acc.nickname} (${acc.vipLabel})"
                textSize = 15f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
                setPadding(0, dp(12), 0, dp(18))
            })
            val btnRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(buildActionBtn("同步酷狗歌单", true) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val list = app.repository.syncAllUserPlaylists()
                    if (_binding == null) return@launch
                    Toast.makeText(requireContext(), "已同步 ${list.size} 个歌单", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) })
            btnRow.addView(buildActionBtn("退出登录", false) {
                app.repository.logout(MusicSource.KUGOU)
                renderSettingsBody()
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            card.addView(btnRow)
        } else {
            val status = TextView(requireContext()).apply {
                text = "正在生成酷狗官方登录二维码..."
                textSize = 13f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
                setPadding(0, dp(10), 0, dp(12))
            }
            val qrImage = ImageView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(dp(176), dp(176)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
                setBackgroundColor(Color.WHITE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            card.addView(status)
            card.addView(qrImage)
            card.addView(buildActionBtn("刷新二维码", false) {
                startKugouQrFlow(qrImage, status)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)))

            startKugouQrFlow(qrImage, status)
        }
        return card
    }

    private fun startKugouQrFlow(qrImage: ImageView, statusView: TextView) {
        kugouQrPollJob?.cancel()
        kugouQrPollJob = viewLifecycleOwner.lifecycleScope.launch {
            statusView.text = "正在获取酷狗登录二维码..."
            val session = app.repository.startKugouQrLogin()
            if (_binding == null) return@launch
            if (session == null) {
                statusView.text = "获取二维码失败，请检查车机网络后点击刷新"
                return@launch
            }
            qrImage.setImageBitmap(session.qrBitmap)
            statusView.text = "请打开手机「酷狗音乐」App 扫一扫登录"

            while (isActive && _binding != null) {
                delay(2200L)
                val poll = app.repository.pollKugouQr(session.qrcodeKey)
                if (_binding == null) return@launch
                statusView.text = poll.message
                when (poll.status) {
                    QrPollStatus.CONFIRMED -> {
                        val acc = app.repository.completeKugouLogin(poll.cookie)
                        if (_binding == null) return@launch
                        if (acc != null) {
                            Toast.makeText(requireContext(), "酷狗登录成功：${acc.nickname}", Toast.LENGTH_SHORT).show()
                            app.repository.syncAllUserPlaylists()
                            renderSettingsBody()
                        }
                        return@launch
                    }
                    QrPollStatus.EXPIRED -> return@launch
                    else -> Unit
                }
            }
        }
    }

    private fun buildKuwoAccountCard(): View {
        val acc = app.repository.getAccount(MusicSource.KUWO)
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(22), dp(22), dp(22), dp(22))
        }
        card.addView(LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(requireContext()).apply {
                text = "酷我音乐"
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(requireContext(), R.color.source_kuwo))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (!acc.loggedIn) {
                addView(buildActionBtn("微信扫码", kuwoUseWeChat) {
                    if (!kuwoUseWeChat) {
                        kuwoUseWeChat = true
                        renderSettingsBody()
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(6) })
                addView(buildActionBtn("QQ扫码", !kuwoUseWeChat) {
                    if (kuwoUseWeChat) {
                        kuwoUseWeChat = false
                        renderSettingsBody()
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)))
            }
        })

        if (acc.loggedIn) {
            card.addView(TextView(requireContext()).apply {
                text = "已接入：${acc.nickname} (${acc.vipLabel})"
                textSize = 15f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
                setPadding(0, dp(12), 0, dp(18))
            })
            val btnRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(buildActionBtn("同步酷我歌单", true) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val list = app.repository.syncAllUserPlaylists()
                    if (_binding == null) return@launch
                    Toast.makeText(requireContext(), "已同步 ${list.size} 个歌单", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) })
            btnRow.addView(buildActionBtn("退出账号", false) {
                app.repository.logout(MusicSource.KUWO)
                renderSettingsBody()
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            card.addView(btnRow)
        } else {
            val status = TextView(requireContext()).apply {
                text = "正在生成酷我官方微信登录二维码..."
                textSize = 13f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
                setPadding(0, dp(10), 0, dp(12))
            }
            val qrImage = ImageView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(dp(176), dp(176)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
                setBackgroundColor(Color.WHITE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            card.addView(status)
            card.addView(qrImage)
            card.addView(buildActionBtn("刷新二维码", false) {
                startKuwoWxQrFlow(qrImage, status)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)))

            startKuwoWxQrFlow(qrImage, status)
        }
        return card
    }

    private fun startKuwoWxQrFlow(qrImage: ImageView, statusView: TextView) {
        kuwoQrPollJob?.cancel()
        val useWx = kuwoUseWeChat
        kuwoQrPollJob = viewLifecycleOwner.lifecycleScope.launch {
            statusView.text = if (useWx) "正在获取酷我微信登录二维码..." else "正在获取酷我 QQ 登录二维码..."
            val session = if (useWx) app.repository.startKuwoWxQrLogin() else app.repository.startKuwoQqQrLogin()
            if (_binding == null) return@launch
            if (session == null) {
                statusView.text = "获取二维码失败，请检查车机网络后点击刷新"
                return@launch
            }
            qrImage.setImageBitmap(session.qrBitmap)
            statusView.text = if (useWx) "请打开手机「微信」扫一扫登录酷我账号" else "请打开手机「QQ」扫一扫登录酷我账号"

            while (isActive && _binding != null) {
                delay(if (useWx) 500L else 2500L)
                val poll = if (useWx) app.repository.pollKuwoWxQr(session.uuid) else app.repository.pollKuwoQqQr(session.uuid)
                if (_binding == null) return@launch
                statusView.text = poll.message
                when (poll.status) {
                    QrPollStatus.CONFIRMED -> {
                        val acc = app.repository.completeKuwoLogin(poll.cookie)
                        if (_binding == null) return@launch
                        if (acc != null) {
                            Toast.makeText(requireContext(), "酷我登录成功：${acc.nickname}", Toast.LENGTH_SHORT).show()
                            app.repository.syncAllUserPlaylists()
                            renderSettingsBody()
                        }
                        return@launch
                    }
                    QrPollStatus.EXPIRED -> return@launch
                    else -> Unit
                }
            }
        }
    }

    private fun startQQQrFlow(qrImage: ImageView, statusView: TextView) {
        qqQrPollJob?.cancel()
        val useWx = qqUseWeChat
        qqQrPollJob = viewLifecycleOwner.lifecycleScope.launch {
            statusView.text = if (useWx) "正在获取微信登录二维码..." else "正在获取 QQ 登录二维码..."
            val session = if (useWx) app.repository.startQQWxQrLogin() else app.repository.startQQQrLogin()
            if (_binding == null) return@launch
            if (session == null) {
                statusView.text = "获取二维码失败，请检查车机网络后点击刷新"
                return@launch
            }
            qrImage.setImageBitmap(session.qrBitmap)
            statusView.text = if (useWx) "请打开手机「微信」扫一扫登录" else "请打开手机「QQ」扫一扫登录"

            while (isActive && _binding != null) {
                if (!useWx) delay(2500L) else delay(500L)
                val poll = if (useWx) app.repository.pollQQWxQr(session.qrsig) else app.repository.pollQQQr(session.qrsig)
                if (_binding == null) return@launch
                statusView.text = poll.message
                when (poll.status) {
                    QrPollStatus.CONFIRMED -> {
                        val acc = app.repository.completeQQCookieLogin(poll.cookie)
                        if (_binding == null) return@launch
                        if (acc != null) {
                            Toast.makeText(requireContext(), "QQ 音乐登录成功：${acc.nickname}", Toast.LENGTH_SHORT).show()
                            app.repository.syncAllUserPlaylists()
                            renderSettingsBody()
                        } else {
                            statusView.text = "凭据验证失败，请点击刷新重试"
                        }
                        return@launch
                    }
                    QrPollStatus.EXPIRED -> return@launch
                    else -> Unit
                }
            }
        }
    }

    private fun showQQCookieDialog() {
        val input = EditText(requireContext()).apply {
            hint = "粘贴 y.qq.com 的 Cookie（含 uin=...; qm_keyst=...）"
            minLines = 3
        }
        AlertDialog.Builder(requireContext())
            .setTitle("接入 QQ 音乐账号")
            .setView(input)
            .setPositiveButton("验证并同步") { _, _ ->
                val cookie = input.text.toString().trim()
                if (cookie.isNotBlank()) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val acc = app.repository.completeQQCookieLogin(cookie)
                        if (_binding == null) return@launch
                        if (acc != null) {
                            Toast.makeText(requireContext(), "QQ 音乐接入成功：${acc.nickname}", Toast.LENGTH_SHORT).show()
                            app.repository.syncAllUserPlaylists()
                            renderSettingsBody()
                        } else {
                            Toast.makeText(requireContext(), "Cookie 无效（缺少 uin 或格式错误）", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderPlaybackPanel(root: LinearLayout) {
        val prefs = app.store.getUserPrefs()
        val priority = prefs.normalizedPriority()
        root.addView(buildHeading("播放与音源策略", "可限定单音源播放，或按自定义优先级自动降级兜底"))

        // 1) 音源路由模式
        root.addView(buildOptionRow(
            title = "音源使用模式",
            subtitle = if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
                "严格限制仅使用「${prefs.activeSource.displayName}」，不跨平台降级兜底"
            } else {
                "歌曲优先直连所属原平台，无法播放时按优先级顺序自动降级兜底"
            },
            options = listOf(
                Triple("优先级兜底", prefs.sourceMode == SourceRoutingMode.PRIORITY_FALLBACK) {
                    val cur = app.store.getUserPrefs()
                    app.store.saveUserPrefs(cur.copy(sourceMode = SourceRoutingMode.PRIORITY_FALLBACK))
                    app.repository.invalidateDiscoverCache()
                    renderSettingsBody()
                },
                Triple("仅用当前音源", prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
                    val cur = app.store.getUserPrefs()
                    app.store.saveUserPrefs(cur.copy(sourceMode = SourceRoutingMode.ONLY_ACTIVE))
                    app.repository.invalidateDiscoverCache()
                    renderSettingsBody()
                }
            )
        ))

        // 2) 当前使用音源（同步置顶为最高优先级）
        root.addView(buildOptionRow(
            title = if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) "当前限定音源" else "当前优先音源",
            subtitle = if (prefs.sourceMode == SourceRoutingMode.ONLY_ACTIVE) {
                "搜索、推荐与播放将仅使用此音源"
            } else {
                "选中后自动置顶为第 1 优先级，其他音源按下方顺序降级兜底"
            },
            options = MusicSource.DEFAULT_PRIORITY.map { src ->
                Triple(src.displayName, prefs.activeSource == src) {
                    val cur = app.store.getUserPrefs()
                    app.store.saveUserPrefs(cur.withActiveSource(src))
                    app.repository.invalidateDiscoverCache()
                    renderSettingsBody()
                }
            }
        ))

        // 3) 音源优先级排序卡片（仅在优先级兜底模式展示排序操作）
        if (prefs.sourceMode == SourceRoutingMode.PRIORITY_FALLBACK) {
            root.addView(buildSourcePriorityCard(priority))
        }

        root.addView(buildOptionRow(
            title = "默认播放音质",
            subtitle = "QQ 音乐遇加密流时自动降级为可播高音质",
            options = listOf(
                Triple("SQ 无损", prefs.qualityPref == QualityPref.SQ) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(qualityPref = QualityPref.SQ))
                    renderSettingsBody()
                },
                Triple("HQ 320k", prefs.qualityPref == QualityPref.HQ) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(qualityPref = QualityPref.HQ))
                    renderSettingsBody()
                },
                Triple("标准省流", prefs.qualityPref == QualityPref.STD) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(qualityPref = QualityPref.STD))
                    renderSettingsBody()
                }
            )
        ))

        root.addView(buildToggleRow(
            title = "上车自动续播",
            subtitle = "启动 Sonora 后自动恢复上次播放队列与进度",
            checked = prefs.autoResume
        ) {
            val cur = app.store.getUserPrefs()
            app.store.saveUserPrefs(cur.copy(autoResume = !cur.autoResume))
            renderSettingsBody()
        })

        root.addView(buildOptionRow(
            title = "导航播报音频焦点",
            subtitle = "实时响应高德/系统导航 AudioFocus 语音指令",
            options = listOf(
                Triple("压低音量混音", prefs.duckOnNav) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(duckOnNav = true))
                    renderSettingsBody()
                },
                Triple("暂停后恢复", !prefs.duckOnNav) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(duckOnNav = false))
                    renderSettingsBody()
                }
            )
        ))
    }

    private fun buildSourcePriorityCard(priority: List<MusicSource>): View {
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(20), dp(18), dp(20), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        card.addView(TextView(requireContext()).apply {
            text = "音源兜底优先级（高 → 低）"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
        })
        card.addView(TextView(requireContext()).apply {
            text = "歌曲优先直连所属原平台，无法播放时按以下顺序自动降级兜底；推荐与搜索仍按此优先级展示"
            textSize = 12f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            setPadding(0, dp(3), 0, dp(12))
        })

        priority.forEachIndexed { idx, src ->
            val acc = app.repository.getAccount(src)
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(if (idx == 0) R.drawable.bg_card_selected else R.drawable.bg_pill)
                setPadding(dp(14), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = dp(8) }
            }

            row.addView(TextView(requireContext()).apply {
                text = "${idx + 1}"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(
                    ContextCompat.getColor(
                        requireContext(),
                        if (idx == 0) R.color.brand_coral else R.color.car_text_2
                    )
                )
                layoutParams = LinearLayout.LayoutParams(dp(28), LinearLayout.LayoutParams.WRAP_CONTENT)
            })

            val info = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                }
            }
            val roleTag = if (idx == 0) "主音源 · 最高优先" else "第 $idx 顺位兜底"
            val loginTag = if (acc.loggedIn) "已登录 ${acc.nickname}" else "未登录"
            info.addView(TextView(requireContext()).apply {
                text = "${src.displayName}  ·  $roleTag"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
            })
            info.addView(TextView(requireContext()).apply {
                text = loginTag
                textSize = 12f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            })
            row.addView(info)

            if (idx > 0) {
                row.addView(buildActionBtn("置顶", false) {
                    val cur = app.store.getUserPrefs()
                    app.store.saveUserPrefs(cur.withActiveSource(src))
                    app.repository.invalidateDiscoverCache()
                    renderSettingsBody()
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginStart = dp(6) })

                row.addView(buildActionBtn("上移", false) {
                    val list = priority.toMutableList()
                    val tmp = list[idx - 1]
                    list[idx - 1] = list[idx]
                    list[idx] = tmp
                    val cur = app.store.getUserPrefs()
                    app.store.saveUserPrefs(cur.withSourcePriority(list))
                    app.repository.invalidateDiscoverCache()
                    renderSettingsBody()
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginStart = dp(6) })
            }

            if (idx < priority.lastIndex) {
                row.addView(buildActionBtn("下移", false) {
                    val list = priority.toMutableList()
                    val tmp = list[idx + 1]
                    list[idx + 1] = list[idx]
                    list[idx] = tmp
                    val cur = app.store.getUserPrefs()
                    app.store.saveUserPrefs(cur.withSourcePriority(list))
                    app.repository.invalidateDiscoverCache()
                    renderSettingsBody()
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginStart = dp(6) })
            }

            card.addView(row)
        }
        return card
    }

    private fun renderAppearancePanel(root: LinearLayout) {
        val prefs = app.store.getUserPrefs()
        root.addView(buildHeading("外观与歌词", "车机日夜双主题与高对比余光歌词"))

        root.addView(buildOptionRow(
            title = "日夜主题策略",
            subtitle = "支持跟随车机系统深浅色或手动固定",
            options = listOf(
                Triple("跟随车机", prefs.themePolicy == ThemePolicy.AUTO) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(themePolicy = ThemePolicy.AUTO))
                    app.applyThemePolicy(ThemePolicy.AUTO)
                    renderSettingsBody()
                },
                Triple("始终夜间", prefs.themePolicy == ThemePolicy.NIGHT) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(themePolicy = ThemePolicy.NIGHT))
                    app.applyThemePolicy(ThemePolicy.NIGHT)
                    renderSettingsBody()
                },
                Triple("始终日间", prefs.themePolicy == ThemePolicy.DAY) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(themePolicy = ThemePolicy.DAY))
                    app.applyThemePolicy(ThemePolicy.DAY)
                    renderSettingsBody()
                }
            )
        ))

        root.addView(buildOptionRow(
            title = "沉浸播放页歌词字号",
            subtitle = "行车时大字号更易余光扫读",
            options = listOf(
                Triple("标准 (22sp)", prefs.lyricSizeSp <= 23f) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(lyricSizeSp = 22f))
                    renderSettingsBody()
                },
                Triple("大号 (26sp)", prefs.lyricSizeSp in 24f..28f) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(lyricSizeSp = 26f))
                    renderSettingsBody()
                },
                Triple("超大 (32sp)", prefs.lyricSizeSp >= 30f) {
                    app.store.saveUserPrefs(app.store.getUserPrefs().copy(lyricSizeSp = 32f))
                    renderSettingsBody()
                }
            )
        ))
    }

    private fun renderStoragePanel(root: LinearLayout) {
        val prefs = app.store.getUserPrefs()
        root.addView(buildHeading("缓存与关于", "ExoPlayer 边听边存，过隧道弱网不卡顿"))

        val cacheTitleView = TextView(requireContext()).apply {
            text = "音频缓存上限（计算中...）"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
        }

        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val left = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(cacheTitleView)
        left.addView(TextView(requireContext()).apply {
            text = "调整上限后将在下次启动生效；清理缓存安全释放磁盘空间"
            textSize = 12f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            setPadding(0, dp(3), 0, 0)
        })
        card.addView(left)

        listOf(
            Triple("512 MB", prefs.cacheLimitMb == 512) {
                app.store.saveUserPrefs(app.store.getUserPrefs().copy(cacheLimitMb = 512))
                Toast.makeText(requireContext(), "缓存上限已设为 512 MB（下次启动生效）", Toast.LENGTH_SHORT).show()
                renderSettingsBody()
            },
            Triple("2 GB", prefs.cacheLimitMb == 2048) {
                app.store.saveUserPrefs(app.store.getUserPrefs().copy(cacheLimitMb = 2048))
                Toast.makeText(requireContext(), "缓存上限已设为 2 GB（下次启动生效）", Toast.LENGTH_SHORT).show()
                renderSettingsBody()
            },
            Triple("清理缓存", false, {
                viewLifecycleOwner.lifecycleScope.launch {
                    SonoraPlaybackService.clearCacheSafely()
                    if (_binding == null) return@launch
                    Toast.makeText(requireContext(), "音频缓存已安全清理", Toast.LENGTH_SHORT).show()
                    renderSettingsBody()
                }
                Unit
            })
        ).forEach { (label, active, onClick) ->
            card.addView(buildActionBtn(label, active, onClick), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(42)
            ).apply { marginStart = dp(8) })
        }
        root.addView(card)

        viewLifecycleOwner.lifecycleScope.launch {
            val usedMb = app.store.getAudioCacheSizeMb()
            if (_binding != null) {
                cacheTitleView.text = "音频缓存上限（当前已用 $usedMb MB）"
            }
        }

        root.addView(buildToggleRow(
            title = "启动时自动增量同步歌单",
            subtitle = "先秒开本地缓存，后台静默刷新云端变更",
            checked = prefs.autoSyncOnBoot
        ) {
            val cur = app.store.getUserPrefs()
            app.store.saveUserPrefs(cur.copy(autoSyncOnBoot = !cur.autoSyncOnBoot))
            renderSettingsBody()
        })

        val verName = runCatching {
            requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).versionName
        }.getOrDefault("0.2.0")
        root.addView(TextView(requireContext()).apply {
            text = "Sonora for 820A · v$verName · 纯原生 Kotlin + AndroidX Media3"
            textSize = 13f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_3))
            setPadding(dp(4), dp(24), 0, 0)
        })
    }

    private fun buildHeading(title: String, sub: String): View = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(requireContext()).apply {
            text = title
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
        })
        addView(TextView(requireContext()).apply {
            text = sub
            textSize = 13f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            setPadding(0, dp(4), 0, 0)
        })
    }

    private fun buildOptionRow(
        title: String,
        subtitle: String,
        options: List<Triple<String, Boolean, () -> Unit>>
    ): View {
        val card = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val left = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(TextView(requireContext()).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
        })
        left.addView(TextView(requireContext()).apply {
            text = subtitle
            textSize = 12f
            setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text_2))
            setPadding(0, dp(3), 0, 0)
        })
        card.addView(left)

        options.forEach { (label, active, onClick) ->
            card.addView(buildActionBtn(label, active, onClick), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(42)
            ).apply { marginStart = dp(8) })
        }
        return card
    }

    private fun buildToggleRow(title: String, subtitle: String, checked: Boolean, onToggle: () -> Unit): View {
        return buildOptionRow(
            title = title,
            subtitle = subtitle,
            options = listOf(Triple(if (checked) "已开启" else "已关闭", checked, onToggle))
        )
    }

    private fun buildActionBtn(label: String, primary: Boolean, onClick: () -> Unit): TextView {
        return TextView(requireContext()).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            setBackgroundResource(if (primary) R.drawable.bg_pill_active else R.drawable.bg_pill)
            setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (primary) R.color.car_accent_fg else R.color.car_text_2
                )
            )
            setOnClickListener { onClick() }
        }
    }
}
