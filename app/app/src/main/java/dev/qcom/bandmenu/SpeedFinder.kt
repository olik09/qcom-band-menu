package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.ServiceMode
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Applies each aggregation preset in turn, measures a download over mobile
 * data and notes which carriers were in use, then puts the modem back as it
 * was. The first test is the user's own settings, so the others have something
 * to beat. Cell and PLMN locks set by hand are left alone throughout; cells an
 * earlier result was locked to ([SpeedEngine.mains]) hold for that first test only.
 */
class SpeedFinder(private val engine: SpeedEngine, private val modemLock: Mutex, private val scope: CoroutineScope) {
    enum class Stage { IDLE, CHOOSING, APPLYING, WAITING, MEASURING, RESTORING, DONE }

    enum class Failure { REJECTED, NO_SERVICE, DOWNLOAD }

    data class Result(
        /** Null = the settings the user had. */
        val preset: AggregationPreset?,
        val mbps: Double? = null,
        val aggregate: Aggregate? = null,
        /** The mode the phone was in, e.g. "NR NSA". */
        val mode: ServiceMode? = null,
        /** False when the network didn't give what the preset is for. */
        val reached: Boolean = true,
        val failure: Failure? = null,
        val detail: String? = null,
        /** The primaries it ran on. */
        val cells: CellPlan = CellPlan()
    )

    enum class RunError { IN_CALL, DATA_OFF, NO_SERVER, NO_NETWORK, DATA_BLOCKED, DATA_SIGN_IN, DATA_SILENT, READ_FAILED, RESTORE_FAILED, UNEXPECTED;

        companion object {
            fun of(s: SpeedEngine.Servers) = when (s.noData) {
                null -> NO_SERVER
                SpeedEngine.NoData.NOT_OFFERED -> NO_NETWORK
                SpeedEngine.NoData.BLOCKED -> DATA_BLOCKED
                SpeedEngine.NoData.SIGN_IN -> DATA_SIGN_IN
                SpeedEngine.NoData.SILENT -> DATA_SILENT
            }
        }
    }

    data class State(
        val sim: Int = 1,
        val stage: Stage = Stage.IDLE,
        val plan: List<AggregationPreset?> = emptyList(),
        val results: List<Result> = emptyList(),
        val liveMbps: Double = 0.0,
        val error: RunError? = null,
        /** The settings before the run: what the presets were built on, and what "yours" means in the results. */
        val original: SimState? = null,
        /** The download servers' names; every setting is measured against the same ones. */
        val servers: List<String> = emptyList(),
        /** Why no server could be used. */
        val detail: String? = null,
        /** The user's own settings are being tried a second time. */
        val retesting: Boolean = false
    ) {
        val running get() = stage != Stage.IDLE && stage != Stage.DONE
    }

    class Request(
        val sim: Int, val modem: ModemTraits, val bands: SimBandFilter,
        /** Blank = automatic. */
        val url: String, val megabytes: Int
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var job: Job? = null

    fun start(r: Request) {
        if (job?.isActive == true || r.sim in engine.interrupted.value) return
        val plan = listOf<AggregationPreset?>(null) + availablePresets(r.modem.hardware, r.bands)
        _state.value = State(sim = r.sim, stage = Stage.CHOOSING, plan = plan)
        job = scope.launch {
            try {
                // Held for the whole run: nothing else may move the modem between tests.
                modemLock.withLock { run(r, plan) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "run failed", e)
                _state.update { it.copy(error = RunError.UNEXPECTED, detail = e.message ?: e.javaClass.simpleName) }
            } finally {
                _state.update { it.copy(stage = Stage.DONE, liveMbps = 0.0) }
            }
        }
    }

    /** Ends the run; the original settings are still put back. */
    fun stop() {
        job?.cancel()
        scope.launch { engine.closeAll() }
    }

    /** Back to the setup page. */
    fun clear() { if (!_state.value.running) _state.value = State() }

    /** Puts back what an interrupted run left behind. */
    fun restoreInterrupted(sim: Int, modem: ModemTraits) {
        if (job?.isActive == true) return
        job = scope.launch { modemLock.withLock { engine.restore(sim, modem) } }
    }

    private suspend fun run(r: Request, plan: List<AggregationPreset?>) {
        if (engine.inCall()) {
            _state.update { it.copy(error = RunError.IN_CALL) }
            return
        }
        if (!engine.dataEnabled()) {
            _state.update { it.copy(error = RunError.DATA_OFF) }
            return
        }
        val reading = engine.read(r.sim)
        if (reading == null) {
            _state.update { it.copy(error = RunError.READ_FAILED) }
            return
        }
        val original = reading.state
        _state.update { it.copy(original = original) }
        val primary = engine.sample(r.sim)?.let(::primaryLteBand)
        val cellular = engine.cellular()
        try {
            val servers = engine.chooseServers(r.sim, r.url, cellular)
            if (servers.urls.isEmpty()) {
                // Nothing has been changed yet, so there is nothing to put back.
                _state.update { it.copy(error = RunError.of(servers), detail = servers.error) }
                return
            }
            // A preset that is what the user already has would be the same test twice.
            val tests = plan.filter {
                it == null || BandValidator.validateSimState(presetState(it, original, r.bands, r.modem.independentNr), r.modem.hardware) != original
            }
            _state.update { it.copy(servers = servers.urls.map { s -> URL(s).host }, plan = tests) }
            engine.save(reading)
            var lifted = false
            for (preset in tests) {
                if (preset != null && !lifted && engine.holdsMains(r.sim, reading)) {
                    lifted = true
                    engine.unlockMains(r.sim, reading)?.let { AppLog.w(TAG, "SIM ${r.sim}: $it") }
                }
                val result = test(r, servers.urls, preset, original, cellular)
                AppLog.i(TAG, "SIM ${r.sim} ${preset ?: "current"}: $result")
                _state.update { it.copy(results = it.results + result, liveMbps = 0.0) }
            }
            // Going first, the user's settings meet whatever state the connection was
            // in: one run had no data there, then the same bands worked a minute later.
            // So a failure is tried again on a fresh registration before it's believed.
            if (_state.value.results.firstOrNull()?.failure != null) {
                _state.update { it.copy(retesting = true) }
                stage(Stage.APPLYING)
                if (lifted) { if (engine.restore(r.sim, r.modem)) engine.save(reading) } else engine.apply(r.sim, original, r.modem)
                val again = test(r, servers.urls, null, original, cellular, settle = true)
                AppLog.i(TAG, "SIM ${r.sim} current, again: $again")
                _state.update { it.copy(results = listOf(again) + it.results.drop(1), liveMbps = 0.0) }
            }
        } finally {
            cellular.stop()
            withContext(NonCancellable) {
                engine.closeAll()
                if (_state.value.error == null) {
                    _state.update { it.copy(stage = Stage.RESTORING, liveMbps = 0.0, retesting = false) }
                    if (!engine.restore(r.sim, r.modem)) _state.update { it.copy(error = RunError.RESTORE_FAILED) }
                    else if (_state.value.results.isNotEmpty()) engine.returnFrom(r.sim, r.modem, primary)
                }
            }
        }
    }

    private suspend fun test(
        r: Request, servers: List<String>, preset: AggregationPreset?, original: SimState,
        cellular: SpeedEngine.Cellular, settle: Boolean = preset != null
    ): Result {
        stage(Stage.APPLYING)
        if (preset != null) {
            val error = engine.apply(r.sim, presetState(preset, original, r.bands, r.modem.independentNr), r.modem)
            if (error != null) return Result(preset, failure = Failure.REJECTED, detail = error)
        }
        var last: Result? = null
        // Twice before blaming the setting: a connection can stall for a moment.
        repeat(2) { attempt ->
            stage(Stage.WAITING)
            if (attempt > 0) delay(3000)
            // NSA registers on LTE; its NR leg comes with traffic.
            val up = engine.waitForData(r.sim, cellular, settle && attempt == 0) { it.mode in preset.modes(idle = true) }
            if (!up) return Result(preset, failure = Failure.NO_SERVICE)
            stage(Stage.MEASURING)
            val m = engine.measure(r.sim, servers, r.megabytes, cellular, onRate = { rate -> _state.update { it.copy(liveMbps = rate) } })
            val result = Result(preset, m.mbps, m.aggregate, m.mode, m.mode in preset.modes(idle = false),
                Failure.DOWNLOAD.takeIf { m.error != null }, m.error, mainCells(m.seen, r.modem.hardware.nr))
            if (m.error == null) return result
            last = result
        }
        return last!!
    }

    private fun AggregationPreset?.modes(idle: Boolean): Set<ServiceMode?> = when (this) {
        AggregationPreset.NR -> setOf(ServiceMode.NR_SA)
        AggregationPreset.LTE_NR, AggregationPreset.LTE_NR_MID ->
            if (idle) setOf(ServiceMode.LTE, ServiceMode.NR_NSA) else setOf(ServiceMode.NR_NSA)
        AggregationPreset.LTE, AggregationPreset.LTE_MID -> setOf(ServiceMode.LTE)
        else -> SpeedEngine.DATA_MODES + null
    }

    private fun stage(s: Stage) = _state.update { it.copy(stage = s) }

    companion object {
        private const val TAG = "SpeedFinder"
        val DATA_CHOICES_MB = listOf(100, 300, 1000)
    }
}

/**
 * The result to recommend. Within 10% speeds are the same for one short test,
 * so there the more flexible setting wins: what the user has, then automatic.
 * A preset the network didn't provide is never recommended.
 */
fun bestResult(results: List<SpeedFinder.Result>): SpeedFinder.Result? {
    val usable = results.filter { it.mbps != null && it.reached }
    val top = usable.maxOfOrNull { it.mbps!! } ?: return null
    val close = usable.filter { it.mbps!! >= top * 0.9 }
    return close.firstOrNull { it.preset == null }
        ?: close.firstOrNull { it.preset == AggregationPreset.AUTO }
        // Going without the low bands costs coverage, so it has to be clearly faster.
        ?: close.filter { it.preset?.skipsLowBands != true }.maxByOrNull { it.mbps!! }
        ?: close.maxBy { it.mbps!! }
}
