package com.matflixtv.app.data.update

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.BuildConfig
import com.matflixtv.app.R
import com.matflixtv.app.ui.MenuFrame
import com.matflixtv.app.ui.MenuItem
import com.matflixtv.app.ui.theme.LocalTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Simulated release metadata — strictly test-only and never fetched or installed. */
internal const val SIMULATED_UPDATE_VERSION = "1.4.0 (Test Simulation)"
internal const val SIMULATED_UPDATE_BYTES = 38L * 1024L * 1024L

/**
 * Gates the Settings › About › Test Update Notification tool so it is ONLY exposed in
 * debug and TVTest builds (`BuildConfig.BUILD_CHANNEL` in `{"debug", "tvTest"}`), and
 * completely excluded from production release builds.
 */
fun isUpdaterSimulationAllowed(buildChannel: String = BuildConfig.BUILD_CHANNEL): Boolean =
    buildChannel.equals("debug", ignoreCase = true) || buildChannel.equals("tvTest", ignoreCase = true)

/** Selectable interactive scenarios inside the test-only updater simulation. */
enum class UpdaterSimulationScenario {
    FULL_FLOW,
    PERMISSION_REQUIRED,
    DOWNLOAD_ERROR,
    INSTALL_ERROR,
}

/**
 * Isolated in-memory state machine simulating the built-in updater lifecycle using the real
 * production [UpdateFlowState] models and modals without making any network requests, modifying
 * DataStore/reminder/What's New state, requesting system permissions, or invoking PackageInstaller.
 */
internal class UpdaterSimulationController(
    private val stepDelayMs: Long = 160L,
) {
    val simulatedUpdate = Update(
        version = SIMULATED_UPDATE_VERSION,
        apkUrl = "",
        tag = "v1.4.0-simulation",
        apkSizeBytes = SIMULATED_UPDATE_BYTES,
        releaseSummary = "[TEST SIMULATION — NOT A REAL UPDATE]\n" +
            "• Verifies central Update Available, Download Progress, Verification, Permission, Handover and Error dialogs.\n" +
            "• No files are downloaded, no APK is installed, and no app settings or updater state are modified.",
    )

    private val _flowState = MutableStateFlow<UpdateFlowState>(UpdateFlowState.Idle)
    val flowState: StateFlow<UpdateFlowState> = _flowState.asStateFlow()

    private val _permissionStatus = MutableStateFlow(InstallPermissionStatus.GRANTED)
    val permissionStatus: StateFlow<InstallPermissionStatus> = _permissionStatus.asStateFlow()

    private val _handoverConfirmed = MutableStateFlow(false)
    val handoverConfirmed: StateFlow<Boolean> = _handoverConfirmed.asStateFlow()

    private var activeScenario: UpdaterSimulationScenario = UpdaterSimulationScenario.FULL_FLOW
    private var failOnceOnDownload: Boolean = false
    private var failOnceOnInstall: Boolean = false
    private var progressJob: Job? = null

    fun startScenario(scenario: UpdaterSimulationScenario) {
        cancelJob()
        activeScenario = scenario
        _handoverConfirmed.value = false
        failOnceOnDownload = scenario == UpdaterSimulationScenario.DOWNLOAD_ERROR
        failOnceOnInstall = scenario == UpdaterSimulationScenario.INSTALL_ERROR
        _permissionStatus.value = if (scenario == UpdaterSimulationScenario.PERMISSION_REQUIRED) {
            InstallPermissionStatus.DENIED
        } else {
            InstallPermissionStatus.GRANTED
        }
        _flowState.value = when (scenario) {
            UpdaterSimulationScenario.INSTALL_ERROR -> UpdateFlowState.Handover(
                update = simulatedUpdate,
                apkFilePath = "",
            )
            else -> UpdateFlowState.Available(update = simulatedUpdate, manual = true)
        }
    }

    fun onUpdateNow(scope: CoroutineScope) {
        if (_permissionStatus.value == InstallPermissionStatus.DENIED) {
            _flowState.value = UpdateFlowState.PermissionRequired(
                update = simulatedUpdate,
                recheckFailed = false,
            )
            return
        }
        runDownloadAndVerify(scope)
    }

    /** Simulates opening system settings and granting "Install unknown apps" locally in memory. */
    fun onSimulateGrantPermission() {
        _permissionStatus.value = InstallPermissionStatus.GRANTED
    }

    /** Simulates pressing "Check again" on the permission modal. */
    fun onRecheckPermission(scope: CoroutineScope) {
        if (_permissionStatus.value == InstallPermissionStatus.GRANTED) {
            runDownloadAndVerify(scope)
        } else {
            _flowState.value = UpdateFlowState.PermissionRequired(
                update = simulatedUpdate,
                recheckFailed = true,
            )
        }
    }

    fun onConfirmInstallHandover() {
        cancelJob()
        if (failOnceOnInstall) {
            failOnceOnInstall = false
            _flowState.value = UpdateFlowState.Error(
                update = simulatedUpdate,
                kind = UpdateErrorKind.INSTALL_FAILED,
                message = "[TEST SIMULATION] Simulated installation failure. No APK was installed and your data is untouched.",
            )
            return
        }
        _handoverConfirmed.value = true
        _flowState.value = UpdateFlowState.Idle
    }

    fun onRetry(scope: CoroutineScope) {
        val current = _flowState.value as? UpdateFlowState.Error ?: return
        when (current.kind) {
            UpdateErrorKind.INSTALL_FAILED -> {
                _flowState.value = UpdateFlowState.Handover(
                    update = simulatedUpdate,
                    apkFilePath = "",
                )
            }
            UpdateErrorKind.PERMISSION_MISSING -> {
                _permissionStatus.value = InstallPermissionStatus.GRANTED
                runDownloadAndVerify(scope)
            }
            else -> runDownloadAndVerify(scope)
        }
    }

    fun cancelAndReset() {
        cancelJob()
        _handoverConfirmed.value = false
        failOnceOnDownload = false
        failOnceOnInstall = false
        _permissionStatus.value = InstallPermissionStatus.GRANTED
        _flowState.value = UpdateFlowState.Idle
    }

    private fun runDownloadAndVerify(scope: CoroutineScope) {
        cancelJob()
        progressJob = scope.launch {
            _flowState.value = UpdateFlowState.InProgress(
                update = simulatedUpdate,
                stage = UpdateStage.BACKUP,
                statusMessage = "[TEST SIMULATION] Preparing simulated settings snapshot…",
                cancellable = true,
            )
            delay(stepDelayMs * 2)

            val steps = listOf(12, 26, 42, 60, 78, 92, 100)
            for (pct in steps) {
                val downloaded = (SIMULATED_UPDATE_BYTES * pct) / 100L
                _flowState.value = UpdateFlowState.InProgress(
                    update = simulatedUpdate,
                    stage = UpdateStage.DOWNLOAD,
                    downloadedBytes = downloaded,
                    totalBytes = SIMULATED_UPDATE_BYTES,
                    statusMessage = "[TEST SIMULATION] Downloading simulated update ($pct%)…",
                    cancellable = true,
                )
                delay(stepDelayMs)
                if (failOnceOnDownload && pct >= 42) {
                    failOnceOnDownload = false
                    _flowState.value = UpdateFlowState.Error(
                        update = simulatedUpdate,
                        kind = UpdateErrorKind.DOWNLOAD_FAILED,
                        message = "[TEST SIMULATION] Simulated download error at $pct%. Select Try again to test recovery.",
                    )
                    return@launch
                }
            }

            _flowState.value = UpdateFlowState.InProgress(
                update = simulatedUpdate,
                stage = UpdateStage.VERIFY,
                downloadedBytes = SIMULATED_UPDATE_BYTES,
                totalBytes = SIMULATED_UPDATE_BYTES,
                statusMessage = "[TEST SIMULATION] Verifying simulated APK signature and package…",
                cancellable = false,
            )
            delay(stepDelayMs * 3)

            _flowState.value = UpdateFlowState.InProgress(
                update = simulatedUpdate,
                stage = UpdateStage.READY,
                downloadedBytes = SIMULATED_UPDATE_BYTES,
                totalBytes = SIMULATED_UPDATE_BYTES,
                statusMessage = "[TEST SIMULATION] Simulated update verified and ready.",
                cancellable = false,
            )
            delay(stepDelayMs * 2)

            _flowState.value = UpdateFlowState.Handover(
                update = simulatedUpdate,
                apkFilePath = "",
            )
        }
    }

    private fun cancelJob() {
        progressJob?.cancel()
        progressJob = null
    }
}

/**
 * Interactive test-only updater simulation host invoked exclusively from Settings › About in
 * debug and TVTest builds. Reuses the production updater modals so D-pad focus, visual layout,
 * and every stage transition can be verified safely without touching real updater state.
 */
@Composable
fun UpdaterSimulationHost(
    currentVersion: String,
    onClose: () -> Unit,
) {
    if (!isUpdaterSimulationAllowed()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val controller = remember { UpdaterSimulationController() }
    val flowState by controller.flowState.collectAsState()
    val permissionStatus by controller.permissionStatus.collectAsState()
    val handoverConfirmed by controller.handoverConfirmed.collectAsState()
    val scope = rememberCoroutineScope()
    var showLauncher by remember { mutableStateOf(true) }

    DisposableEffect(Unit) {
        onDispose { controller.cancelAndReset() }
    }

    fun closeAll() {
        controller.cancelAndReset()
        onClose()
    }

    when {
        handoverConfirmed -> {
            UpdateModalFrame(
                title = stringResource(R.string.upd_sim_complete_title),
                subtitle = SIMULATED_UPDATE_VERSION,
                testTag = "update_simulation_complete_modal",
                dismissOnBack = true,
                onDismiss = ::closeAll,
                footer = {
                    UpdateModalButton(
                        label = stringResource(R.string.set_b_close),
                        primary = true,
                        modifier = Modifier.testTag("update_simulation_complete_close_button"),
                        onClick = ::closeAll,
                    )
                },
            ) {
                Text(
                    text = stringResource(R.string.upd_sim_complete_body),
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = Color(0xFFEAF0FA),
                )
            }
        }
        showLauncher && flowState == UpdateFlowState.Idle -> {
            MenuFrame(
                title = stringResource(R.string.upd_sim_menu_title),
                onDismiss = ::closeAll,
            ) { first ->
                Text(
                    text = stringResource(R.string.upd_sim_menu_subtitle),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = LocalTheme.current.colors.muted,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
                MenuItem(
                    label = stringResource(R.string.upd_sim_scenario_full),
                    modifier = Modifier
                        .focusRequester(first)
                        .testTag("upd_sim_full_flow"),
                ) {
                    showLauncher = false
                    controller.startScenario(UpdaterSimulationScenario.FULL_FLOW)
                }
                MenuItem(
                    label = stringResource(R.string.upd_sim_scenario_permission),
                    modifier = Modifier.testTag("upd_sim_permission_flow"),
                ) {
                    showLauncher = false
                    controller.startScenario(UpdaterSimulationScenario.PERMISSION_REQUIRED)
                }
                MenuItem(
                    label = stringResource(R.string.upd_sim_scenario_download_error),
                    modifier = Modifier.testTag("upd_sim_download_error"),
                ) {
                    showLauncher = false
                    controller.startScenario(UpdaterSimulationScenario.DOWNLOAD_ERROR)
                }
                MenuItem(
                    label = stringResource(R.string.upd_sim_scenario_install_error),
                    modifier = Modifier.testTag("upd_sim_install_error"),
                ) {
                    showLauncher = false
                    controller.startScenario(UpdaterSimulationScenario.INSTALL_ERROR)
                }
                MenuItem(
                    label = stringResource(R.string.set_b_close),
                    modifier = Modifier.testTag("upd_sim_close"),
                ) { closeAll() }
            }
        }
        else -> when (val state = flowState) {
            is UpdateFlowState.Available -> UpdateAvailableModal(
                update = state.update,
                currentVersion = currentVersion,
                permissionStatus = permissionStatus,
                onUpdateNow = { controller.onUpdateNow(scope) },
                onRemindLater = ::closeAll,
            )
            is UpdateFlowState.PermissionRequired -> UpdatePermissionModal(
                recheckFailed = state.recheckFailed,
                onOpenSettings = { controller.onSimulateGrantPermission() },
                onCheckAgain = { controller.onRecheckPermission(scope) },
                onCancel = ::closeAll,
            )
            is UpdateFlowState.InProgress -> UpdateProgressModal(
                state = state,
                onCancel = ::closeAll,
            )
            is UpdateFlowState.Handover -> UpdateHandoverModal(
                update = state.update,
                onInstallUpdate = { controller.onConfirmInstallHandover() },
                onCancel = ::closeAll,
            )
            is UpdateFlowState.Error -> UpdateErrorModal(
                state = state,
                onRetry = { controller.onRetry(scope) },
                onOpenSettings = {
                    controller.onSimulateGrantPermission()
                    controller.onRetry(scope)
                },
                onClose = ::closeAll,
            )
            UpdateFlowState.Idle -> closeAll()
        }
    }
}
