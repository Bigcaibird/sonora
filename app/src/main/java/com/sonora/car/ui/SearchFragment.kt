package com.sonora.car.ui

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.sonora.car.R
import com.sonora.car.SonoraApp
import com.sonora.car.databinding.FragmentSearchBinding
import com.sonora.car.model.MusicSource
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SearchFragment : Fragment() {

    private var _binding: FragmentSearchBinding? = null
    private val binding get() = _binding!!
    private val app: SonoraApp get() = requireActivity().application as SonoraApp

    private var filterSource: MusicSource? = null
    private lateinit var adapter: TrackAdapter
    private var pendingExternalKeyword: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSearchBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = TrackAdapter { tracks, idx ->
            app.playback.playQueue(tracks, idx)
        }
        binding.rvSearchResults.layoutManager = LinearLayoutManager(requireContext())
        binding.rvSearchResults.adapter = adapter

        binding.btnDoSearch.setOnClickListener { runSearch(binding.etSearch.text.toString()) }
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch(binding.etSearch.text.toString())
                true
            } else false
        }

        binding.ssAll.setOnClickListener { setFilter(null) }
        binding.ssNetease.setOnClickListener { setFilter(MusicSource.NETEASE) }
        binding.ssQQ.setOnClickListener { setFilter(MusicSource.QQ) }

        val quickTerms = listOf("周杰伦", "陈奕迅", "林俊杰", "Beyond", "夜车", "粤语经典")
        val dp = resources.displayMetrics.density
        quickTerms.forEach { term ->
            val chip = TextView(requireContext()).apply {
                text = term
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(requireContext(), R.color.car_text))
                setBackgroundResource(R.drawable.bg_card)
                setPadding((18 * dp).toInt(), 0, (18 * dp).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (40 * dp).toInt()
                ).apply { marginEnd = (10 * dp).toInt() }
                setOnClickListener {
                    binding.etSearch.setText(term)
                    runSearch(term)
                }
            }
            binding.quickChipRow.addView(chip)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.playback.state.collectLatest { st ->
                    adapter.updatePlayingKey(st.currentTrack?.uniqueKey)
                }
            }
        }

        pendingExternalKeyword?.let { kw ->
            pendingExternalKeyword = null
            binding.etSearch.setText(kw)
            runSearch(kw)
        }
    }

    fun submitExternalSearch(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        if (_binding == null) {
            pendingExternalKeyword = kw
            return
        }
        binding.etSearch.setText(kw)
        runSearch(kw)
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
            null to binding.ssAll,
            MusicSource.NETEASE to binding.ssNetease,
            MusicSource.QQ to binding.ssQQ
        ).forEach { (s, tv) ->
            val on = s == src
            tv.setBackgroundResource(if (on) R.drawable.bg_pill_active else R.drawable.bg_pill)
            tv.setTextColor(if (on) activeFg else normalFg)
        }
        val q = binding.etSearch.text.toString().trim()
        if (q.isNotBlank()) runSearch(q)
    }

    private fun runSearch(raw: String) {
        val kw = raw.trim()
        if (kw.isBlank()) return
        binding.tvSearchStatus.text = "正在搜索「$kw」..."
        viewLifecycleOwner.lifecycleScope.launch {
            val res = app.repository.searchAll(kw, filterSource)
            if (_binding == null) return@launch
            binding.tvSearchStatus.text = "共找到 ${res.size} 首结果"
            adapter.submitTracks(res, app.playback.state.value.currentTrack?.uniqueKey)
        }
    }
}
