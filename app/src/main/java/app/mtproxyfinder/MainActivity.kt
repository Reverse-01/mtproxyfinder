package app.mtproxyfinder

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import app.mtproxyfinder.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ProxyAdapter
    private lateinit var viewModel: ScanViewModel
    private lateinit var updateViewModel: UpdateViewModel
    private var updateState: UpdateViewModel.UiState? = null

    private lateinit var favorites: FavoriteStore
    private var favoriteKeys: Set<String> = emptySet()
    private var filterMode: ProxyFilterMode = ProxyFilterMode.ALL
    private var searchQuery: String = ""
    private var lastScanState: ScanViewModel.UiState? = null

    private val settings by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Keep the first frame at the top: otherwise the connect button inside
        // the best card takes focus and scrolls the page down on small screens.
        binding.rootScroll.isFocusableInTouchMode = true
        binding.rootScroll.requestFocus()
        binding.rootScroll.scrollTo(0, 0)

        viewModel = ViewModelProvider(this, scanViewModelFactory())[ScanViewModel::class.java]

        favorites = FavoriteStore(this)
        favoriteKeys = favorites.load()
        searchQuery = savedInstanceState?.getString(KEY_QUERY).orEmpty()
        filterMode = savedInstanceState?.getString(KEY_FILTER)
            ?.let { saved -> ProxyFilterMode.values().firstOrNull { it.name == saved } }
            ?: ProxyFilterMode.ALL

        adapter = ProxyAdapter(
            onClick = ::connect,
            onFavorite = ::toggleFavorite,
            onCopy = ::copyLink,
        )
        adapter.setFavorites(favoriteKeys)
        binding.proxyList.layoutManager = LinearLayoutManager(this)
        binding.proxyList.adapter = adapter

        binding.searchInput.setText(searchQuery)
        binding.filterChips.check(filterChipId(filterMode))
        binding.searchInput.doAfterTextChanged { editable ->
            val query = editable?.toString().orEmpty()
            if (query != searchQuery) {
                searchQuery = query
                refreshVisibleList()
            }
        }
        binding.filterChips.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = filterFromChip(checkedIds.firstOrNull() ?: R.id.filter_all)
            if (mode != filterMode) {
                filterMode = mode
                refreshVisibleList()
            }
        }
        binding.manualButton.setOnClickListener { showManualDialog() }

        updateViewModel = ViewModelProvider(this, updateViewModelFactory())[UpdateViewModel::class.java]
        binding.updateCheckButton.setOnClickListener { updateViewModel.check(manual = true) }
        binding.updateInstallButton.setOnClickListener {
            if (updateState?.phase == UpdateViewModel.Phase.READY) {
                updateViewModel.requestInstall()
            } else {
                updateViewModel.download()
            }
        }
        binding.updateReleaseButton.setOnClickListener {
            val url = updateState?.update?.releaseUrl.orEmpty()
            if (!UpdateInstaller.openReleasePage(this, url)) {
                copyToClipboard(url)
                Snackbar.make(binding.root, url, Snackbar.LENGTH_LONG).show()
            }
        }

        binding.connectBestButton.setOnClickListener {
            viewModel.state.value.verified.firstOrNull()?.let(::connect)
        }
        binding.scanButton.setOnClickListener {
            if (viewModel.state.value.busy) viewModel.cancel() else startScan()
        }
        binding.stateAction.setOnClickListener {
            if (viewModel.state.value.busy) viewModel.cancel() else startScan()
        }
        binding.aboutSection.setOnClickListener { openCreator() }

        binding.autoSwitch.isChecked = settings.getBoolean(KEY_AUTO_CONNECT, true)
        binding.autoSwitch.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean(KEY_AUTO_CONNECT, checked).apply()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                updateViewModel.state.collect(::renderUpdate)
            }
        }
        viewModel.start(binding.autoSwitch.isChecked)
        updateViewModel.autoCheck()
    }

    private fun scanViewModelFactory(): ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ScanViewModel(application, AppDependencies.scan) as T
        }

    private fun updateViewModelFactory(): ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                UpdateViewModel(application, AppDependencies.update) as T
        }

    private fun render(state: ScanViewModel.UiState) {
        lastScanState = state
        renderStats(state)
        styleStatus(state)

        val hasResults = state.verified.isNotEmpty()
        val terminalEmpty = !hasResults && state.phase in EMPTY_STATES
        val scanningEmpty = !hasResults && state.phase in SCANNING_STATES
        val showStateCard = terminalEmpty || scanningEmpty

        binding.listHeader.visibility = if (hasResults) View.VISIBLE else View.GONE
        binding.listControls.visibility = if (hasResults) View.VISIBLE else View.GONE
        binding.proxyList.visibility = if (hasResults) View.VISIBLE else View.GONE
        refreshVisibleList()
        val coverage = state.revalidation
        binding.revalidateStatus.visibility =
            if (coverage == null) View.GONE else View.VISIBLE
        if (coverage != null) {
            binding.revalidateStatus.text = getString(
                R.string.revalidation_progress,
                coverage.checked,
                coverage.total,
                coverage.removed,
                coverage.pending,
            )
        }
        binding.listEmptyCard.visibility =
            if (isWideLayout && !hasResults) View.VISIBLE else View.GONE
        binding.stateCard.visibility = if (showStateCard) View.VISIBLE else View.GONE
        binding.scanButton.visibility = if (showStateCard) View.GONE else View.VISIBLE
        binding.statusPanel.visibility = if (terminalEmpty) View.GONE else View.VISIBLE
        if (showStateCard) showState(state, terminalEmpty)

        val best = state.verified.firstOrNull()
        if (best != null) showBest(best) else binding.bestCard.visibility = View.GONE

        // The main action turns into a stop button while a scan runs, so a slow
        // network never traps the user in a spinner with no way out.
        binding.scanButton.isEnabled = true
        binding.scanButton.setText(if (state.busy) R.string.stop_scan else R.string.scan)
        binding.scanButton.setIconResource(
            if (state.busy) R.drawable.ic_stop else R.drawable.ic_search,
        )

        when (state.phase) {
            ScanViewModel.Phase.STARTING,
            ScanViewModel.Phase.REFRESHING,
            -> showIndeterminateProgress()

            ScanViewModel.Phase.TESTING -> showDeterminateProgress(state.tested, state.tcpTotal)
            ScanViewModel.Phase.PROBING -> showDeterminateProgress(state.probed, state.probeTotal)

            else -> binding.progress.visibility = View.GONE
        }

        binding.status.text = when (state.phase) {
            ScanViewModel.Phase.STARTING,
            ScanViewModel.Phase.REFRESHING,
            -> if (state.cachedAt > 0L) {
                getString(R.string.status_cached_refreshing, relativeTime(state.cachedAt))
            } else {
                getString(R.string.status_fetching)
            }

            ScanViewModel.Phase.TESTING -> getString(
                R.string.status_testing,
                state.tested,
                state.tcpTotal,
                state.alive,
            )

            ScanViewModel.Phase.PROBING -> getString(
                R.string.status_probing,
                state.probed,
                state.probeTotal,
                state.verified.size,
            )

            ScanViewModel.Phase.DONE -> getString(
                R.string.status_done,
                state.scanned,
                state.verified.size,
                state.okSources,
                state.totalSources,
            )

            ScanViewModel.Phase.NO_ALIVE -> getString(R.string.status_no_alive)
            ScanViewModel.Phase.NO_VERIFIED -> getString(R.string.status_no_verified)
            ScanViewModel.Phase.CANCELLED ->
                getString(R.string.status_cancelled, state.verified.size)
            ScanViewModel.Phase.FAILED -> if (state.verified.isNotEmpty()) {
                getString(R.string.status_refresh_failed)
            } else {
                getString(R.string.status_fetch_failed)
            }
        }

        state.connect?.let { proxy ->
            viewModel.connectHandled()
            connect(proxy)
        }

        state.manual?.let(::showManualResult)
    }

    /** Applies the search text, transport/favorite filter and starred set to the list. */
    private fun refreshVisibleList() {
        val state = lastScanState ?: return
        val all = state.verified
        val visible = if (all.isEmpty()) {
            emptyList()
        } else {
            ProxyFilter.apply(all, searchQuery, filterMode, favoriteKeys)
        }
        adapter.setFavorites(favoriteKeys)
        adapter.submitList(visible)
        binding.listCount.text = if (visible.size == all.size) {
            all.size.toString()
        } else {
            "${visible.size}/${all.size}"
        }
        binding.filterEmpty.visibility =
            if (all.isNotEmpty() && visible.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun toggleFavorite(proxy: Proxy) {
        favoriteKeys = favorites.toggle(proxy.key)
        refreshVisibleList()
        lastScanState?.verified?.firstOrNull()?.let { best ->
            updateFavoriteButton(binding.bestFavorite, best)
        }
    }

    private fun updateFavoriteButton(button: ImageButton, proxy: Proxy) {
        val favorite = proxy.key in favoriteKeys
        button.setImageResource(if (favorite) R.drawable.ic_star else R.drawable.ic_star_outline)
        button.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (favorite) R.color.accent else R.color.text_secondary),
        )
        button.contentDescription = getString(
            if (favorite) R.string.favorite_remove else R.string.favorite_add,
            proxy.server,
        )
    }

    private fun copyLink(proxy: Proxy) {
        copyToClipboard(proxy.tgLink)
        Snackbar.make(binding.root, getString(R.string.link_copied, proxy.address), Snackbar.LENGTH_SHORT)
            .show()
    }

    private fun filterChipId(mode: ProxyFilterMode): Int = when (mode) {
        ProxyFilterMode.ALL -> R.id.filter_all
        ProxyFilterMode.FAKETLS -> R.id.filter_tls
        ProxyFilterMode.SECURE -> R.id.filter_secure
        ProxyFilterMode.CLASSIC -> R.id.filter_classic
        ProxyFilterMode.FAVORITES -> R.id.filter_favorites
    }

    private fun filterFromChip(id: Int): ProxyFilterMode = when (id) {
        R.id.filter_tls -> ProxyFilterMode.FAKETLS
        R.id.filter_secure -> ProxyFilterMode.SECURE
        R.id.filter_classic -> ProxyFilterMode.CLASSIC
        R.id.filter_favorites -> ProxyFilterMode.FAVORITES
        else -> ProxyFilterMode.ALL
    }

    private fun showManualDialog() {
        val input = AppCompatEditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = getString(R.string.manual_hint)
            maxLines = 3
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(4), dp(22), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.manual_title)
            .setMessage(R.string.manual_message)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.manual_run) { _, _ ->
                viewModel.checkManualProxy(input.text?.toString().orEmpty())
            }
            .show()
    }

    private fun showManualResult(manual: ScanViewModel.ManualCheck) {
        when (manual.phase) {
            ScanViewModel.ManualCheck.Phase.CHECKING -> Unit
            ScanViewModel.ManualCheck.Phase.INVALID -> {
                viewModel.manualHandled()
                Snackbar.make(binding.root, R.string.manual_invalid, Snackbar.LENGTH_LONG).show()
            }

            ScanViewModel.ManualCheck.Phase.REJECTED -> {
                viewModel.manualHandled()
                Snackbar.make(
                    binding.root,
                    getString(R.string.manual_rejected, manual.server, manual.port),
                    Snackbar.LENGTH_LONG,
                ).show()
            }

            ScanViewModel.ManualCheck.Phase.VERIFIED -> {
                viewModel.manualHandled()
                Snackbar.make(
                    binding.root,
                    getString(
                        R.string.manual_verified,
                        manual.server,
                        manual.port,
                        manual.latencyMs ?: 0,
                    ),
                    Snackbar.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_QUERY, searchQuery)
        outState.putString(KEY_FILTER, filterMode.name)
    }

    private val isWideLayout: Boolean
        get() = resources.configuration.screenWidthDp >= WIDE_WIDTH_DP

    private fun showState(state: ScanViewModel.UiState, terminal: Boolean) {
        val visual = when (state.phase) {
            ScanViewModel.Phase.FAILED -> StateVisual(
                R.drawable.ic_error,
                R.color.bad,
                R.string.state_error_title,
                R.string.state_error_message,
            )

            ScanViewModel.Phase.NO_ALIVE -> StateVisual(
                R.drawable.ic_offline,
                R.color.warn,
                R.string.state_no_alive_title,
                R.string.state_no_alive_message,
            )

            ScanViewModel.Phase.NO_VERIFIED -> StateVisual(
                R.drawable.ic_block,
                R.color.warn,
                R.string.state_no_verified_title,
                R.string.state_no_verified_message,
            )

            ScanViewModel.Phase.CANCELLED -> StateVisual(
                R.drawable.ic_stop,
                R.color.warn,
                R.string.state_cancelled_title,
                R.string.state_cancelled_message,
            )

            ScanViewModel.Phase.TESTING -> StateVisual(
                R.drawable.ic_search,
                R.color.accent,
                R.string.state_scanning_testing_title,
                R.string.state_scanning_testing_message,
            )

            ScanViewModel.Phase.PROBING -> StateVisual(
                R.drawable.ic_search,
                R.color.accent,
                R.string.state_scanning_probing_title,
                R.string.state_scanning_probing_message,
            )

            else -> StateVisual(
                R.drawable.ic_search,
                R.color.accent,
                R.string.state_scanning_fetching_title,
                R.string.state_scanning_fetching_message,
            )
        }

        val color = ContextCompat.getColor(this, visual.color)
        binding.stateIcon.setImageResource(visual.icon)
        binding.stateIcon.imageTintList = ColorStateList.valueOf(color)
        binding.stateIconBadge.backgroundTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, 32))
        binding.stateCard.strokeColor = ColorUtils.setAlphaComponent(color, 90)
        binding.stateTitle.setText(visual.title)
        binding.stateMessage.setText(visual.message)
        binding.stateAction.visibility = View.VISIBLE
        binding.stateAction.setText(if (terminal) R.string.scan_again else R.string.stop_scan)
        binding.stateAction.setIconResource(
            if (terminal) R.drawable.ic_refresh else R.drawable.ic_stop,
        )
    }

    private fun startScan() {
        viewModel.scan(binding.autoSwitch.isChecked)
    }

    private data class StateVisual(
        val icon: Int,
        val color: Int,
        val title: Int,
        val message: Int,
    )

    private fun renderStats(state: ScanViewModel.UiState) {
        val hasCount = state.verified.isNotEmpty() || state.scanned > 0 || state.tcpTotal > 0
        binding.statsVerified.text = if (hasCount) {
            state.verified.size.toString()
        } else {
            getString(R.string.stat_empty)
        }

        val average = state.verified.mapNotNull { it.latencyMs }.average()
        binding.statsLatency.text = if (average.isNaN()) {
            getString(R.string.stat_empty)
        } else {
            getString(R.string.latency_format, average.roundToInt())
        }

        binding.statsSources.text = if (state.totalSources > 0) {
            "${state.okSources}/${state.totalSources}"
        } else {
            getString(R.string.stat_empty)
        }
    }

    private fun styleStatus(state: ScanViewModel.UiState) {
        val (dot, text) = when (state.phase) {
            ScanViewModel.Phase.DONE -> R.color.good to R.color.text_secondary
            ScanViewModel.Phase.FAILED -> R.color.bad to R.color.text_primary
            ScanViewModel.Phase.CANCELLED -> R.color.warn to R.color.text_primary
            ScanViewModel.Phase.NO_ALIVE,
            ScanViewModel.Phase.NO_VERIFIED,
            -> R.color.warn to R.color.text_primary

            else -> R.color.accent to R.color.text_primary
        }
        val dotColor = ContextCompat.getColor(this, dot)
        binding.statusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        binding.statusPanel.strokeColor = ColorUtils.setAlphaComponent(dotColor, 70)
        binding.status.setTextColor(ContextCompat.getColor(this, text))
    }

    private fun renderUpdate(state: UpdateViewModel.UiState) {
        updateState = state
        binding.updateVersion.text = getString(R.string.update_current_version, state.currentVersion)
        // A build without a release channel must not invite a check that can never
        // succeed (and must not probe a repository that does not exist).
        if (!state.channelConfigured) {
            binding.updateStatus.setText(R.string.update_channel_missing)
            binding.updateNotes.visibility = View.GONE
            binding.updateProgress.visibility = View.GONE
            binding.updateCheckButton.visibility = View.GONE
            binding.updateInstallButton.visibility = View.GONE
            binding.updateReleaseButton.visibility = View.GONE
            return
        }
        binding.updateCheckButton.visibility = View.VISIBLE
        binding.updateCheckButton.isEnabled = !state.busy
        binding.updateCheckButton.setText(
            if (state.phase == UpdateViewModel.Phase.CHECKING) {
                R.string.update_checking
            } else {
                R.string.update_check
            },
        )
        binding.updateStatus.text = when (state.phase) {
            UpdateViewModel.Phase.IDLE -> getString(R.string.update_idle)
            UpdateViewModel.Phase.CHECKING -> getString(R.string.update_checking_status)
            UpdateViewModel.Phase.UP_TO_DATE ->
                getString(R.string.update_up_to_date, state.currentVersion)
            UpdateViewModel.Phase.AVAILABLE ->
                getString(R.string.update_available, state.update?.version.orEmpty())
            UpdateViewModel.Phase.DOWNLOADING -> getString(R.string.update_progress, state.progress)
            UpdateViewModel.Phase.READY ->
                getString(R.string.update_ready, state.update?.version.orEmpty())
            UpdateViewModel.Phase.FAILED -> getString(R.string.update_failed, state.message.orEmpty())
        }

        binding.updateProgress.visibility =
            if (state.phase == UpdateViewModel.Phase.DOWNLOADING) View.VISIBLE else View.GONE
        if (state.phase == UpdateViewModel.Phase.DOWNLOADING) {
            binding.updateProgress.isIndeterminate = false
            binding.updateProgress.progress = state.progress
        }

        val update = state.update
        val canInstall = update?.apkUrl != null && state.phase in INSTALLABLE_UPDATE_STATES
        binding.updateInstallButton.visibility = if (canInstall) View.VISIBLE else View.GONE
        if (canInstall && update != null) {
            binding.updateInstallButton.text = getString(
                if (state.phase == UpdateViewModel.Phase.READY) {
                    R.string.update_install_ready
                } else {
                    R.string.update_install
                },
                update.version,
            )
        }

        val releaseUrl = update?.releaseUrl.orEmpty()
        binding.updateReleaseButton.visibility =
            if (releaseUrl.isNotBlank() && state.phase in RELEASE_UPDATE_STATES) {
                View.VISIBLE
            } else {
                View.GONE
            }

        val notes = update?.notes.orEmpty()
        binding.updateNotes.visibility =
            if (state.phase == UpdateViewModel.Phase.AVAILABLE && notes.isNotBlank()) {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (notes.isNotBlank()) binding.updateNotes.text = notes.take(NOTES_PREVIEW_CHARS)

        state.pendingInstall?.let { path ->
            updateViewModel.installHandled()
            if (!UpdateInstaller.install(this, File(path))) {
                Snackbar.make(binding.root, R.string.update_install_blocked, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun showBest(proxy: Proxy) {
        binding.bestCard.visibility = View.VISIBLE
        binding.bestServer.text = proxy.server
        binding.bestMeta.text = if (proxy.measured) {
            getString(
                R.string.best_meta_quality,
                proxy.port,
                proxy.transport ?: "MTProto",
                proxy.probeOkSamples,
                proxy.probeAttempts,
                ProxyAdapter.sourceLabel(proxy),
            )
        } else {
            getString(
                R.string.best_meta,
                proxy.port,
                proxy.transport ?: "MTProto",
                ProxyAdapter.sourceLabel(proxy),
            )
        }

        val latency = proxy.latencyMs ?: 0
        val color = ProxyAdapter.latencyColor(this, latency)
        binding.bestPing.text = getString(R.string.latency_format, latency)
        binding.bestPing.setTextColor(color)
        binding.bestPing.background = ProxyAdapter.latencyPill(this, color)

        binding.bestFreshness.text = freshnessLabel(proxy)
        binding.bestFreshness.setTextColor(
            ContextCompat.getColor(
                this,
                if (ProxyFreshness.isStale(proxy, System.currentTimeMillis())) {
                    R.color.warn
                } else {
                    R.color.text_secondary
                },
            ),
        )
        updateFavoriteButton(binding.bestFavorite, proxy)
        binding.bestFavorite.setOnClickListener { toggleFavorite(proxy) }
    }

    private fun freshnessLabel(proxy: Proxy): String {
        if (proxy.measuredAt <= 0L) return getString(R.string.freshness_unknown)
        val now = System.currentTimeMillis()
        if (ProxyFreshness.isStale(proxy, now)) return getString(R.string.freshness_stale)
        val minutes = ProxyFreshness.ageMinutes(proxy, now)
        return when {
            minutes < 1 -> getString(R.string.freshness_now)
            minutes < 60 -> getString(R.string.freshness_minutes, minutes)
            else -> getString(R.string.freshness_hours, minutes / 60)
        }
    }

    private fun showIndeterminateProgress() {
        if (binding.progress.isIndeterminate) {
            binding.progress.visibility = View.VISIBLE
            return
        }
        binding.progress.visibility = View.GONE
        binding.progress.isIndeterminate = true
        binding.progress.visibility = View.VISIBLE
    }

    private fun showDeterminateProgress(done: Int, total: Int) {
        if (total <= 0) {
            binding.progress.visibility = View.GONE
            return
        }
        if (binding.progress.isIndeterminate) {
            binding.progress.visibility = View.GONE
            binding.progress.isIndeterminate = false
        }
        binding.progress.max = total
        binding.progress.progress = done.coerceIn(0, total)
        binding.progress.visibility = View.VISIBLE
    }

    private fun relativeTime(timestamp: Long): String {
        val minutes = ((System.currentTimeMillis() - timestamp) / 60_000L).coerceAtLeast(0L)
        return when {
            minutes < 1 -> getString(R.string.time_now)
            minutes < 60 -> getString(R.string.time_minutes, minutes)
            minutes < 24 * 60 -> getString(R.string.time_hours, minutes / 60)
            else -> getString(R.string.time_days, minutes / (24 * 60))
        }
    }

    private fun connect(proxy: Proxy) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(proxy.tgLink)))
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(proxy.webLink)))
            } catch (e2: ActivityNotFoundException) {
                copyToClipboard(proxy.webLink)
                Snackbar.make(binding.root, R.string.telegram_missing, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun openCreator() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CREATOR_URL)))
        } catch (e: ActivityNotFoundException) {
            copyToClipboard(CREATOR_URL)
            Snackbar.make(binding.root, R.string.telegram_missing, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
    }

    private companion object {
        const val CREATOR_URL = "https://t.me/Linux01"
        const val KEY_AUTO_CONNECT = "auto_connect"
        const val KEY_QUERY = "list_query"
        const val KEY_FILTER = "list_filter"
        const val WIDE_WIDTH_DP = 600
        const val NOTES_PREVIEW_CHARS = 240

        val INSTALLABLE_UPDATE_STATES = setOf(
            UpdateViewModel.Phase.AVAILABLE,
            UpdateViewModel.Phase.READY,
        )
        val RELEASE_UPDATE_STATES = setOf(
            UpdateViewModel.Phase.AVAILABLE,
            UpdateViewModel.Phase.READY,
            UpdateViewModel.Phase.FAILED,
        )

        val EMPTY_STATES = setOf(
            ScanViewModel.Phase.FAILED,
            ScanViewModel.Phase.NO_ALIVE,
            ScanViewModel.Phase.NO_VERIFIED,
            ScanViewModel.Phase.CANCELLED,
        )
        val SCANNING_STATES = setOf(
            ScanViewModel.Phase.STARTING,
            ScanViewModel.Phase.REFRESHING,
            ScanViewModel.Phase.TESTING,
            ScanViewModel.Phase.PROBING,
        )
    }
}
