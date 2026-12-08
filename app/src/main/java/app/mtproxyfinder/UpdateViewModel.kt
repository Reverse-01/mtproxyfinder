package app.mtproxyfinder

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Owns the update flow so rotation does not lose a running check or a partially
 * downloaded package. The Activity only renders [state] and opens the package
 * installer when [UiState.pendingInstall] is set.
 */
class UpdateViewModel(
    // The application context, never an Activity: this ViewModel survives rotation.
    private val application: Application,
    private val deps: UpdateDependencies = AppDependencies.update,
) : ViewModel() {

    enum class Phase { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY, FAILED }

    data class UiState(
        val phase: Phase = Phase.IDLE,
        val currentVersion: String = "",
        val update: AppUpdate? = null,
        val progress: Int = 0,
        val message: String? = null,
        val apkPath: String? = null,
        /** False for a build without `updateRepo`; the UI then hides every action. */
        val channelConfigured: Boolean = false,
        /** Set when the installer should be opened; the Activity clears it. */
        val pendingInstall: String? = null,
    ) {
        val busy: Boolean get() = phase == Phase.CHECKING || phase == Phase.DOWNLOADING
    }

    private val _state = MutableStateFlow(
        UiState(
            currentVersion = deps.currentVersion,
            channelConfigured = deps.repo.isNotBlank(),
        ),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var job: Job? = null
    private val prefs by lazy {
        application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    /** Checks at most once per [CHECK_INTERVAL_MS]; a manual check always runs. */
    fun autoCheck() {
        if (!_state.value.channelConfigured) return
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (deps.now() - last < CHECK_INTERVAL_MS) return
        check(manual = false)
    }

    fun check(manual: Boolean) {
        if (job?.isActive == true) return
        // A manual press must not be swallowed by the six-hour throttle.
        if (manual) prefs.edit().remove(KEY_LAST_CHECK).apply()
        _state.update { it.copy(phase = Phase.CHECKING, message = null, progress = 0) }
        job = viewModelScope.launch {
            val result = runCatching { deps.check() }
                .getOrElse { UpdateCheck.Failed("بررسی بروزرسانی ناموفق بود") }
            // Only a completed check starts the six-hour window. A transient network
            // failure must not silence the automatic check for the rest of the day.
            if (result !is UpdateCheck.Failed) {
                prefs.edit().putLong(KEY_LAST_CHECK, deps.now()).apply()
            }
            _state.update { current ->
                when (result) {
                    is UpdateCheck.Available -> current.copy(
                        phase = Phase.AVAILABLE,
                        update = result.update,
                        apkPath = null,
                        pendingInstall = null,
                    )

                    UpdateCheck.UpToDate -> current.copy(
                        phase = Phase.UP_TO_DATE,
                        update = null,
                        message = null,
                    )

                    is UpdateCheck.Failed -> current.copy(
                        phase = Phase.FAILED,
                        message = result.reason,
                    )
                }
            }
        }
    }

    fun download() {
        val update = _state.value.update ?: return
        if (job?.isActive == true) return
        if (update.apkUrl == null) {
            _state.update {
                it.copy(
                    phase = Phase.FAILED,
                    message = "این ریلیز بستهٔ APK قابل‌شناسایی ندارد؛ از صفحهٔ انتشار دریافت کن",
                )
            }
            return
        }
        _state.update { it.copy(phase = Phase.DOWNLOADING, progress = 0, message = null) }
        job = viewModelScope.launch {
            runCatching {
                deps.download(application, update) { percent ->
                    _state.update { it.copy(progress = percent) }
                }
            }.onSuccess { file ->
                // The decision comes from the package itself: the certificate that
                // signed it and the versionCode Android would install. A package
                // from another key, or one that does not raise the installed
                // versionCode, is deleted instead of being offered.
                val identity = runCatching { deps.inspectArtifact(application, file) }.getOrNull()
                when (val verdict = ReleaseGate.evaluate(deps.currentVersionCode, identity)) {
                    is ArtifactVerdict.Installable -> _state.update {
                        it.copy(
                            phase = Phase.READY,
                            progress = 100,
                            apkPath = file.absolutePath,
                            pendingInstall = file.absolutePath,
                        )
                    }

                    ArtifactVerdict.NotNewer -> {
                        // Authentic but not newer: Android would refuse it, so the
                        // card reports the up-to-date state rather than an error.
                        file.delete()
                        _state.update {
                            it.copy(
                                phase = Phase.UP_TO_DATE,
                                progress = 0,
                                update = null,
                                apkPath = null,
                                pendingInstall = null,
                                message = null,
                            )
                        }
                    }

                    is ArtifactVerdict.Rejected -> {
                        file.delete()
                        _state.update {
                            it.copy(
                                phase = Phase.FAILED,
                                progress = 0,
                                apkPath = null,
                                pendingInstall = null,
                                message = verdict.reason,
                            )
                        }
                    }
                }
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        phase = Phase.FAILED,
                        message = error.message ?: "دریافت بسته ناموفق بود",
                    )
                }
            }
        }
    }

    /** Re-opens the installer for an already downloaded package (the نصب button). */
    fun requestInstall() {
        val path = _state.value.apkPath
        if (path == null || !File(path).exists()) {
            _state.update {
                it.copy(phase = Phase.FAILED, message = "بستهٔ دریافتی پیدا نشد؛ دوباره دریافت کن")
            }
            return
        }
        _state.update { it.copy(pendingInstall = path) }
    }

    fun installHandled() {
        _state.update { it.copy(pendingInstall = null) }
    }

    private companion object {
        const val PREFS = "update_state"
        const val KEY_LAST_CHECK = "last_check_at"
        const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
    }
}
