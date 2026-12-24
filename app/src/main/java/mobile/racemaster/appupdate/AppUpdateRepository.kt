package mobile.racemaster.appupdate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import mobile.racemaster.serverstatus.ServerStatus
import mobile.racemaster.serversync.AppBuildInfo
import mobile.racemaster.serversync.AppWhatsNewResponse
import mobile.racemaster.serversync.MuleSyncClient
import mobile.racemaster.serversync.ServerRequestException
import mobile.racemaster.settings.SettingsRepository
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Where the updater has got to. Every state is something that actually happened: a server without a build for this
 *  app's type is [NoBuild], not "up to date", and a failure keeps its reason. */
sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val versionName: String) : AppUpdateState
    /** The server has published no [variant] build, so there is nothing this app could update to. */
    data class NoBuild(val variant: String) : AppUpdateState
    /** [notes] is null when the server has no release notes published (or they could not be fetched); say so, do not imply there are none. */
    data class Available(val build: AppBuildInfo, val notes: AppWhatsNewResponse?) : AppUpdateState
    data class Downloading(val build: AppBuildInfo, val bytes: Long) : AppUpdateState
    /** The verified APK is on disk and waiting for the user to install it. */
    data class Ready(val build: AppBuildInfo, val file: File) : AppUpdateState
    data class Failed(val message: String) : AppUpdateState
}

/**
 * Finds out from the logged-in server whether a newer build of this same build type (debug or release: they are signed
 * differently and cannot replace each other, see [AppUpdatePolicy.variantFor]) is published, fetches what changed, and
 * downloads it, but only when [download] is called, which the UI does after the user confirms (an APK is about 20 MB).
 * Installing is handed to Android's package installer by the UI (see AppInstall.kt).
 *
 * The automatic check ([startAutoCheck]) runs once per app start. Everything goes through the shared [MuleSyncClient].
 */
class AppUpdateRepository(
    private val client: MuleSyncClient,
    private val settingsRepository: SettingsRepository,
    private val scope: CoroutineScope,
    private val updatesDir: File,
    private val installedVersionName: String,
    private val installedVersionCode: Int,
    private val isDebugBuild: Boolean,
) {
    private val _state = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private val variant = AppUpdatePolicy.variantFor(isDebugBuild)
    private val autoCheckStarted = AtomicBoolean(false)
    private var job: Job? = null

    /** Waits for the server to be reachable with an accepted login, then checks once, [AppUpdateTuning.STARTUP_CHECK_DELAY]
     *  later. Safe to call repeatedly: only the first call does anything. */
    fun startAutoCheck(serverStatus: Flow<ServerStatus>) {
        if (!autoCheckStarted.compareAndSet(false, true)) return
        scope.launch {
            serverStatus.first { AppUpdatePolicy.mayCheckAutomatically(it) }
            delay(AppUpdateTuning.STARTUP_CHECK_DELAY)
            check()
        }
    }

    /** Asks the server now. Ignored while a check or download is already running. */
    suspend fun check() {
        val current = _state.value
        if (current is AppUpdateState.Checking || current is AppUpdateState.Downloading) return
        _state.value = AppUpdateState.Checking
        _state.value = try {
            val baseUrl = settingsRepository.serverBaseUrl.first()
            val token = settingsRepository.authToken.first()
            if (baseUrl == null || token == null) {
                AppUpdateState.Failed("Not logged in to a server")
            } else {
                val build = client.getAppLatest(baseUrl, token).builds[variant]
                when {
                    build == null -> AppUpdateState.NoBuild(variant)
                    !AppUpdatePolicy.isNewer(build.versionCode, installedVersionCode) -> {
                        clearDownloads()
                        AppUpdateState.UpToDate(installedVersionName)
                    }
                    else -> AppUpdateState.Available(build, notesOrNull(baseUrl, token, build))
                }
            }
        } catch (e: ServerRequestException) {
            AppUpdateState.Failed("Server said ${e.statusCode}: ${e.message}")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppUpdateState.Failed("Could not reach the server")
        }
    }

    // The notes are a courtesy: if they cannot be fetched the update is still offered, with the notes shown as unavailable.
    private suspend fun notesOrNull(baseUrl: String, token: String, build: AppBuildInfo): AppWhatsNewResponse? =
        try {
            client.getAppWhatsNew(baseUrl, token, installedVersionName, build.versionName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /** Downloads the offered build in the background (it carries on if the dialog is closed) and verifies it. Call only
     *  after the user has confirmed: it uses a lot of data. Ignored unless an update is [AppUpdateState.Available]; after a
     *  failure, [check] again to get back to Available. */
    fun download() {
        val build = (_state.value as? AppUpdateState.Available)?.build ?: return
        startDownload(build)
    }

    private fun startDownload(build: AppBuildInfo) {
        job?.cancel()
        _state.value = AppUpdateState.Downloading(build, 0)
        job = scope.launch {
            _state.value = try {
                val baseUrl = settingsRepository.serverBaseUrl.first()
                val token = settingsRepository.authToken.first()
                if (baseUrl == null || token == null) throw IllegalStateException("Not logged in to a server")
                clearDownloads()
                val file = File(updatesDir, "racemaster-$variant-${build.versionName}.apk")
                client.downloadApk(baseUrl, token, variant, file, build.size, build.sha256) { bytes ->
                    _state.value = AppUpdateState.Downloading(build, bytes)
                }
                AppUpdateState.Ready(build, file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ServerRequestException) {
                AppUpdateState.Failed("Server said ${e.statusCode}: ${e.message}")
            } catch (e: Exception) {
                AppUpdateState.Failed("Download failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun clearDownloads() {
        updatesDir.listFiles()?.forEach { it.delete() }
    }
}
