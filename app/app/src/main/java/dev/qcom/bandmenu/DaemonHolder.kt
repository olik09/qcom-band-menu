package dev.qcom.bandmenu

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.qcom.bandmenu.network.DiagClient
import dev.qcom.bandmenu.network.NetworkMonitor
import dev.qcom.bandmenu.network.ReplayRecorder
import dev.qcom.bandmenu.network.SimSlotStatus
import dev.qcom.bandmenu.ui.CellLockResult
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Owns the [DaemonManager] and loaded [ModemState] across activity recreation
 * (configuration changes), so the daemon, its socket, and the queried modem
 * state survive instead of being reset and re-initialized.
 * Cleared only when the activity really finishes.
 */
class DaemonHolder(
    val daemonManager: DaemonManager,
    val diagClient: DiagClient,
    replayDir: File,
    context: android.content.Context
) : ViewModel() {
    val scope: CoroutineScope get() = viewModelScope

    /** Serializes multi-request modem sequences (SIM select + commands). Lives
     *  here, not in the composition, so an operation still running in a
     *  destroyed activity and the new activity's init can never interleave. */
    val modemLock = Mutex()

    /** Network page poller; here so a configuration change keeps one poller. */
    val networkMonitor = NetworkMonitor(daemonManager, diagClient, viewModelScope, ReplayRecorder(replayDir))

    /** Tries the aggregation presets and measures each (Bands page). */
    val speedEngine = SpeedEngine(context.applicationContext, daemonManager, networkMonitor::sample)
    val speedFinder = SpeedFinder(speedEngine, modemLock, viewModelScope)
    /** Measures every combination of the bands on air (Bands page). */
    val comboFinder = ComboFinder(speedEngine, modemLock, viewModelScope)
    /** Primary and secondary cells chosen together (Cell-Lock page). */
    val cellPlanner = CellPlanner(speedEngine, modemLock, viewModelScope)

    val stockRestore = StockRestore(daemonManager, diagClient)
    val restoringStock = mutableStateOf(false)

    val modemState = mutableStateOf<ModemState?>(null)
    val isLoading = mutableStateOf(true)
    val showRootDenied = mutableStateOf(false)
    val showErrorDialog = mutableStateOf(false)
    val errorTitle = mutableStateOf("")
    val errorMessage = mutableStateOf("")
    val snackbarMessage = mutableStateOf<String?>(null)
    val snackbarIsError = mutableStateOf(false)
    /** A partial success (yellow), e.g. bands applied but not the NR mode; reset once shown. */
    val snackbarIsWarning = mutableStateOf(false)
    val refreshingSlots = mutableStateOf(emptySet<Int>())
    val refreshKey0 = mutableIntStateOf(0)
    val refreshKey1 = mutableIntStateOf(0)
    val cellLockResult = mutableStateOf<CellLockResult?>(null)
    /** The EARFCN-only lock (EFS) per SIM: its EARFCN; absent = none or not read yet. */
    val earfcnOnlyLocks = mutableStateOf<Map<Int, Int>>(emptyMap())
    val cellLockRefreshing = mutableStateOf(false)
    val cellLockRefreshKey = mutableIntStateOf(0)
    val cellLockSelectedSim = mutableIntStateOf(0)
    val nrIndependentSupported = mutableStateOf<Boolean?>(null)
    /** False once the modem rejected an NR mode change (the X55 reports the
     *  mode but can't set it): the Bands page's NR mode row then only shows it. */
    val nrModeSettable = mutableStateOf(true)
    val initGeneration = mutableIntStateOf(0)
    val sim2BindRetries = mutableIntStateOf(0)
    val simLabels = mutableStateOf(listOf("SIM 1", "SIM 2"))
    /** Default mobile-data SIM slot (0 = SIM 1, 1 = SIM 2, null = unknown). */
    val activeDataSlot = mutableStateOf<Int?>(null)
    val switchingDataSlot = mutableStateOf(false)
    var dataSlotVerifyJob: Job? = null
    var loadedSimLabelsKey: Triple<SimSlotStatus, SimSlotStatus, Boolean>? = null
    var initInFlight = false

    private val guardLink = object : GuardLink {
        override val engine get() = speedEngine
        override val stock get() = stockRestore
        override val lock get() = modemLock
        override val busy get() = speedFinder.state.value.running || comboFinder.state.value.running || comboFinder.opening.value ||
            cellPlanner.state.value.busy || restoringStock.value
        override suspend fun sample(sim: Int) = networkMonitor.sample(sim)
        override suspend fun absent(sim: Int) = withContext(Dispatchers.IO) { networkMonitor.simStatus(sim) }.isAbsent
        override suspend fun show(report: StockRestore.Report) = withContext(Dispatchers.Main) { showStock(report) }
        override suspend fun finished() {}
    }

    /** SIMs a test is running on: their settings are narrowed even if the user's aren't. */
    val testing = combine(speedFinder.state, comboFinder.state) { s, c ->
        setOfNotNull(s.sim.takeIf { s.running }, c.sim.takeIf { c.running })
    }.distinctUntilChanged()

    init {
        GuardSettings.load(context)
        CellProfiles.load(context)
        ModemAccess.appOpened(guardLink)
        daemonManager.beforeLaunch = ModemAccess::yieldToApp
    }

    /** Shows the SIMs as [report] read them back. */
    fun showStock(report: StockRestore.Report) {
        for (s in report.sims) {
            modemState.value = if (s.sim == 1) modemState.value?.copy(sim1 = s.state, sim1CellLock = s.locks, sim1PlmnLock = s.plmn)
                else modemState.value?.copy(sim2 = s.state, sim2CellLock = s.locks, sim2PlmnLock = s.plmn)
            earfcnOnlyLocks.value = if (StockItem.EARFCN_LOCK in report.left[s.sim].orEmpty()) earfcnOnlyLocks.value else earfcnOnlyLocks.value - s.sim
        }
        refreshKey0.intValue++; refreshKey1.intValue++; cellLockRefreshKey.intValue++
    }

    override fun onCleared() {
        // Off the main thread: stopBlocking() waits for any in-flight request,
        // sends shutdown and runs pkill. A no-op if Back already stopped it.
        // The DIAG helper is stopped too (it would also exit by itself once
        // it's no longer polled).
        Thread {
            networkMonitor.stopDiagBlocking(); daemonManager.stopBlocking()
            // Only now may the guard start a daemon of its own: the stop above kills any.
            ModemAccess.appClosed(guardLink)
        }.start()
    }
}
