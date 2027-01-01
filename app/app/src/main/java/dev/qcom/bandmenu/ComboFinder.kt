package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.ServiceMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Finds the bands on air here, then measures every combination of the ones
 * chosen, the best few twice. The user's settings, LTE cell lock included, are
 * put back after the scan and after the tests; [use] applies one for good.
 */
class ComboFinder(private val engine: SpeedEngine, private val modemLock: Mutex, private val scope: CoroutineScope) {

    enum class Stage { IDLE, SCANNING, READY, TESTING, RESTORING, DONE }

    data class State(
        val sim: Int = 1,
        val stage: Stage = Stage.IDLE,
        /** The bands found, one cell each. */
        val cells: List<LteCell> = emptyList(),
        /** The cells worth trying as the primary, a few per band. */
        val mains: List<LteCell> = emptyList(),
        /** NR bands that work with LTE, and on their own. */
        val nrNsa: Set<Int> = emptySet(),
        val nrSa: Set<Int> = emptySet(),
        val current: Combo? = null,
        val done: Int = 0,
        val total: Int = 0,
        /** The fastest few are being measured a second time. */
        val repeating: Boolean = false,
        /** The phone didn't follow the main-cell lock, so the other main cells weren't tried. */
        val mainIgnored: Boolean = false,
        val liveMbps: Double = 0.0,
        val results: List<ComboResult> = emptyList(),
        /** The scan was stopped early: there may be more bands than [cells] and the NR ones. */
        val partial: Boolean = false,
        /** Combinations a stopped test didn't get to. */
        val left: List<Combo> = emptyList(),
        val megabytes: Int = 0,
        val error: SpeedFinder.RunError? = null,
        val detail: String? = null
    ) {
        val running get() = stage == Stage.SCANNING || stage == Stage.TESTING || stage == Stage.RESTORING
    }

    /** What [use] or [openAll] applied. [combo] null = everything open; [error] null when the modem took it. */
    data class Applied(val sim: Int, val combo: Combo?, val error: String?, /** The carriers in use afterwards. */ val now: Aggregate? = null,
        /** Null = no main cell asked for. */ val moved: SpeedEngine.Moved? = null,
        /** The primaries locked with [lockTo]. */ val cells: CellPlan? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val _applied = MutableSharedFlow<Applied>(extraBufferCapacity = 2)
    val applied: SharedFlow<Applied> = _applied
    private val _opening = MutableStateFlow(false)
    /** [openAll] or [use] is under way. */
    val opening: StateFlow<Boolean> = _opening
    private var job: Job? = null
    /** From the scan, reused by the tests that follow it. */
    private var servers: List<String> = emptyList()

    /** Stopped early, it keeps what it found by then; with nothing found, the last scan's list stays. */
    fun scan(sim: Int, modem: ModemTraits, bands: SimBandFilter) = launchRun(sim) {
        val before = _state.value.takeIf { it.sim == sim && it.cells.isNotEmpty() }
        _state.value = State(sim = sim, stage = Stage.SCANNING)
        var stopped = true
        try {
            session(sim, modem, freshServers = true) { original, cellular -> doScan(sim, modem, bands, original, cellular) }
            stopped = false
        } finally {
            _state.update {
                if (it.cells.isEmpty() && before != null) before.copy(stage = Stage.READY, error = it.error, detail = it.detail)
                else it.copy(stage = if (it.cells.isEmpty()) Stage.IDLE else Stage.READY, partial = stopped)
            }
        }
    }

    /** Measures [combos]; with [more], in addition to the results there are. Stopped early, the results so far stay. */
    fun test(sim: Int, modem: ModemTraits, combos: List<Combo>, megabytes: Int, more: Boolean = false) = launchRun(sim) {
        _state.update {
            val kept = if (more) it.results else emptyList()
            it.copy(stage = Stage.TESTING, results = kept, done = kept.size, total = kept.size + combos.size, error = null, detail = null,
                repeating = false, mainIgnored = more && it.mainIgnored, left = combos, megabytes = megabytes)
        }
        try {
            session(sim, modem, freshServers = servers.isEmpty()) { original, cellular ->
                for (combo in combos) {
                    if (combo.main != null && _state.value.mainIgnored) continue
                    val r = measure(sim, modem, combo, original, megabytes, cellular)
                    _state.update { it.copy(results = it.results + r, done = it.done + 1, left = it.left - combo) }
                    // A lock that did nothing three times only measures the same cell again.
                    val tried = _state.value.results.filter { it.combo.main != null && it.on != null }
                    if (!_state.value.mainIgnored && tried.size >= MAIN_TRIES && tried.none { it.mainHeld }) _state.update { s ->
                        val left = s.left.filter { it.main == null }
                        s.copy(mainIgnored = true, left = left, total = s.done + left.size)
                    }
                }
                _state.update { it.copy(repeating = true) }
                for (first in ranked(_state.value.results).filter { it.mbps != null }.take(REPEATS).filter { it.runs.size < 2 }) {
                    val again = measure(sim, modem, first.combo, original, megabytes, cellular)
                    _state.update { s -> s.copy(results = s.results.map { if (it.combo == first.combo) it.plus(again) else it }) }
                }
            }
        } finally {
            _state.update { it.copy(stage = if (it.results.isEmpty()) Stage.READY else Stage.DONE, current = null, repeating = false, liveMbps = 0.0) }
        }
    }

    /** Applies [combo] and leaves it on. Other cell locks are removed: they could contradict the bands, and the tests ran without them. */
    fun use(sim: Int, modem: ModemTraits, combo: Combo) {
        if (job?.isActive == true) return
        _opening.value = true
        job = scope.launch {
            try { modemLock.withLock {
                val now = engine.read(sim)
                val error = if (now == null) "SIM $sim" else set(sim, modem, combo, now.state, now.locks)
                // Chosen for good: what an earlier run failed to put back is no longer wanted.
                if (error == null) engine.forget(sim)
                val main = combo.main?.takeIf { error == null }?.let { LteCellLockEntry(pci = it.pci, earfcn = it.earfcn) }
                engine.rememberMain(sim, main)
                val moved = main?.let { engine.moveTo(sim, it, modem, restart = true) }
                engine.read(sim)?.let(engine::publish)
                _applied.tryEmit(Applied(sim, combo, error, moved = moved))
            } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                AppLog.e(TAG, "apply failed", e)
                _applied.tryEmit(Applied(sim, combo, e.message ?: e.javaClass.simpleName))
            } finally { _opening.value = false }
        }
    }

    /**
     * Applies what a test measured and keeps the phone on the primaries it ran
     * on, [cells]. The bands alone leave it to the network which of them leads,
     * and that changes within seconds. The others can only be allowed.
     */
    fun lockTo(sim: Int, modem: ModemTraits, target: (SimState) -> SimState, cells: CellPlan) {
        if (job?.isActive == true || cells.isEmpty) return
        _opening.value = true
        job = scope.launch {
            try { modemLock.withLock {
                if (engine.inCall()) return@withLock _applied.emit(Applied(sim, null, null, moved = SpeedEngine.Moved(false, null, call = true)))
                val now = engine.read(sim) ?: return@withLock _applied.emit(Applied(sim, null, "SIM $sim"))
                val main = cells.lte.firstOrNull()?.entry()
                val nr = cells.nr.firstOrNull()
                // Before the locks are set: closed halfway, the app still knows them as its own.
                engine.rememberMains(sim, SpeedEngine.Mains(cells.lteLocks.ifEmpty { engine.mains(sim).lte }, nr?.channel))
                val error = engine.setCells(sim, modem, target(now.state), cells.lteLocks, nr, now)
                if (error == null) engine.forget(sim)
                val moved = main?.takeIf { error == null }?.let { engine.moveTo(sim, it, modem, restart = true, backups = cells.backups) }
                // The 5G side is set up with the connection, so one from before the lock may still be led by another cell.
                if (error == null && nr != null) engine.reconnect(sim)
                engine.read(sim)?.let(engine::publish)
                AppLog.i(TAG, "SIM $sim: locked to ${cells.mainsLabel} on ${cells.cells.map { it.channel }}: ${error ?: "4G held ${moved?.held}"}")
                _applied.emit(Applied(sim, null, error, moved = moved, cells = cells))
            } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                AppLog.e(TAG, "lock failed", e)
                _applied.tryEmit(Applied(sim, null, e.message ?: e.javaClass.simpleName))
            } finally { _opening.value = false }
        }
    }

    /** Every band on, cell locks off, and a fresh search. */
    fun openAll(sim: Int, modem: ModemTraits, bands: SimBandFilter) {
        if (job?.isActive == true) return
        _opening.value = true
        job = scope.launch {
            try {
                modemLock.withLock {
                    val error = engine.openAll(sim, modem, bands)
                    if (error == null) delay(3000)
                    _applied.tryEmit(Applied(sim, null, error, engine.sample(sim)?.let(::aggregateOf)))
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                AppLog.e(TAG, "opening failed", e)
                _applied.tryEmit(Applied(sim, null, e.message ?: e.javaClass.simpleName))
            } finally { _opening.value = false }
        }
    }

    /** Ends the scan or the tests; the results so far stay, and the settings are put back. */
    fun stop() {
        job?.cancel()
        scope.launch { engine.closeAll() }
    }

    fun toBands() = _state.update { if (it.running || it.cells.isEmpty()) it else it.copy(stage = Stage.READY, error = null) }
    /** The last results again, after [toBands]. */
    fun toResults() = _state.update { if (it.running || it.results.isEmpty()) it else it.copy(stage = Stage.DONE) }
    fun clear() { if (!_state.value.running) _state.value = State() }

    private fun launchRun(sim: Int, block: suspend () -> Unit) {
        if (job?.isActive == true || sim in engine.interrupted.value) return
        job = scope.launch {
            try {
                modemLock.withLock { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "run failed", e)
                _state.update { it.copy(error = SpeedFinder.RunError.UNEXPECTED, detail = e.message ?: e.javaClass.simpleName) }
            } finally {
                // Only a cancelled scan is still marked as running here.
                _state.update { if (it.running) it.copy(stage = Stage.IDLE) else it }
            }
        }
    }

    /** Reads and saves the settings, runs [block], and puts them back however it ends. */
    private suspend fun session(
        sim: Int, modem: ModemTraits, freshServers: Boolean,
        block: suspend (SpeedEngine.Reading, SpeedEngine.Cellular) -> Unit
    ) {
        fun fail(e: SpeedFinder.RunError, detail: String? = null) = _state.update { it.copy(error = e, detail = detail) }
        if (engine.inCall()) return fail(SpeedFinder.RunError.IN_CALL)
        if (!engine.dataEnabled()) return fail(SpeedFinder.RunError.DATA_OFF)
        val original = engine.read(sim) ?: return fail(SpeedFinder.RunError.READ_FAILED)
        val primary = engine.sample(sim)?.let(::primaryLteBand)
        val cellular = engine.cellular()
        var saved = false
        try {
            if (freshServers) {
                val found = engine.chooseServers(sim, engine.url, cellular)
                if (found.urls.isEmpty()) return fail(SpeedFinder.RunError.of(found), found.error)
                servers = found.urls
            }
            saved = true
            engine.save(original)
            block(original, cellular)
        } finally {
            cellular.stop()
            withContext(NonCancellable) {
                engine.closeAll()
                if (saved) {
                    _state.update { it.copy(stage = Stage.RESTORING, liveMbps = 0.0) }
                    if (!engine.restore(sim, modem)) fail(SpeedFinder.RunError.RESTORE_FAILED)
                    else engine.returnFrom(sim, modem, primary)
                }
            }
        }
    }

    /** Bands first and then the lock, so the locked cell is allowed by the time it's locked. */
    private suspend fun set(sim: Int, modem: ModemTraits, combo: Combo, base: SimState, all: CellLockState): String? {
        val locks = all.lte.locks
        engine.lockNr(null, all.nr)?.let { return it }
        val want = listOfNotNull(combo.main?.let { LteCellLockEntry(pci = it.pci, earfcn = it.earfcn) })
        // An old lock goes first: it may be on a band this combination leaves out.
        if (locks.isNotEmpty() && locks.toSet() != want.toSet()) engine.lockLte(emptyList(), locks)?.let { return it }
        engine.apply(sim, comboState(combo, base, modem.independentNr), modem)?.let { return it }
        return engine.lockLte(want, if (locks.toSet() == want.toSet()) locks else emptyList())
    }

    private suspend fun measure(
        sim: Int, modem: ModemTraits, combo: Combo, original: SpeedEngine.Reading, megabytes: Int, cellular: SpeedEngine.Cellular
    ): ComboResult {
        _state.update { it.copy(current = combo, liveMbps = 0.0) }
        val now = engine.read(sim) ?: return ComboResult(combo, failure = SpeedFinder.Failure.REJECTED, detail = "SIM $sim")
        set(sim, modem, combo, original.state, if (NrLockCodec.encode(original.locks.nr) == null) now.locks.copy(nr = NrCellLockState()) else now.locks)?.let {
            AppLog.w(TAG, "${combo.label} main=${combo.main}: $it")
            return ComboResult(combo, failure = SpeedFinder.Failure.REJECTED, detail = it)
        }
        // Before the wait for data: it breaks the connection on the way.
        combo.main?.let { engine.moveTo(sim, LteCellLockEntry(pci = it.pci, earfcn = it.earfcn), modem) }
        val up = engine.waitForData(sim, cellular, settle = true, preferredMs = 12_000, timeoutMs = 25_000) { s ->
            if (combo.sa) s.mode == ServiceMode.NR_SA
            else primaryLteBand(s) in combo.lte
        }
        if (!up) return ComboResult(combo, failure = SpeedFinder.Failure.NO_SERVICE)
        val on = mutableListOf<LteCell>()
        val m = engine.measure(sim, servers, megabytes, cellular, onSnapshot = { s -> primaryLteCell(s)?.let(on::add) }, onRate = { rate -> _state.update { it.copy(liveMbps = rate) } })
        val r = ComboResult(combo, listOfNotNull(m.mbps), m.aggregate, m.mode, SpeedFinder.Failure.DOWNLOAD.takeIf { m.error != null }, m.error,
            // The one it was on most of the time.
            on = on.groupBy { it.earfcn to it.pci }.values.maxByOrNull { it.size }?.last(), cells = mainCells(m.seen, modem.hardware.nr))
        AppLog.i(TAG, "${combo.label} main=${combo.main} on=${r.on}: ${m.mbps?.toInt()} Mbps, ${m.aggregate}, ${m.mode}, ${m.error}")
        return r
    }

    /**
     * Allows everything, notes what shows up, takes those bands away and looks
     * again until nothing new comes: a phone reports what it would use first,
     * not everything on air. A cell heard as a neighbour counts too.
     */
    private suspend fun doScan(sim: Int, modem: ModemTraits, bands: SimBandFilter, original: SpeedEngine.Reading, cellular: SpeedEngine.Cellular) {
        if (original.locks.lte.locks.isNotEmpty()) engine.lockLte(emptyList(), original.locks.lte.locks)
        // Only a lock that can be put back afterwards.
        if (NrLockCodec.encode(original.locks.nr) != null) engine.lockNr(null, original.locks.nr)
        val base = original.state
        val lteAll = modem.hardware.lte intersect bands.lte
        val cells = mutableListOf<LteCell>()
        val heard = mutableListOf<LteCell>()
        fun hear(seen: NetworkSnapshot) {
            heard += allLteCells(seen).filter { it.band in lteAll }
            _state.update { it.copy(mains = mainCandidates(heard, MAINS_PER_BAND)) }
        }
        fun note(found: List<LteCell>, allowed: Set<Int>) {
            for (c in found.filter { it.band in lteAll }) {
                val old = cells.firstOrNull { it.band == c.band }
                if (old == null) cells += c
                // Serving on this band beats an earlier sighting as a neighbour.
                else if (c.band in allowed && (c.rsrp ?: -200.0) > (old.rsrp ?: -200.0)) cells[cells.indexOf(old)] = c
            }
            _state.update { it.copy(cells = cells.sortedBy { c -> c.band }) }
        }

        var left = lteAll
        repeat(LTE_PASSES) {
            if (left.isEmpty()) return@repeat
            val before = cells.map { it.band }.toSet()
            val allowed = left
            val seen = look(sim, modem, comboState(Combo(left), base, modem.independentNr), cellular, { hear(it); note(lteCells(it), allowed) }) { primaryLteBand(it) in allowed }
            val new = cells.map { it.band }.toSet() - before
            left = if (seen.isEmpty() || new.isEmpty()) emptySet() else left - new
        }

        val nrAll = modem.hardware.nr intersect bands.nrNsa
        if (nrAll.isNotEmpty() && cells.isNotEmpty()) {
            // The network ties NR bands to the LTE primary, so with and without the low bands.
            val primaries = listOf(lteAll, lteAll - LOW_LTE_BANDS).distinct().filter { set -> cells.any { it.band in set } }
            for (lte in primaries) {
                for (pass in 1..NR_PASSES) {
                    val allowed = nrAll - _state.value.nrNsa
                    if (allowed.isEmpty()) break
                    val seen = look(sim, modem, comboState(Combo(lte, allowed), base, modem.independentNr), cellular, { s ->
                        hear(s)
                        note(lteCells(s), lte)
                        _state.update { it.copy(nrNsa = it.nrNsa + nrBands(s, allowed)) }
                    }) { primaryLteBand(it) in lte }
                    if (seen.all { nrBands(it, allowed).isEmpty() }) break
                }
            }
        }
        val saAll = modem.hardware.nr intersect bands.nrSa
        if (saAll.isNotEmpty()) {
            look(sim, modem, comboState(Combo(emptySet(), saAll, sa = true), base, modem.independentNr), cellular, { s ->
                if (s.mode == ServiceMode.NR_SA) _state.update { it.copy(nrSa = it.nrSa + nrBands(s, saAll)) }
            }) { it.mode == ServiceMode.NR_SA }
        }
        AppLog.i(TAG, "scan: LTE=$cells NSA=${_state.value.nrNsa} SA=${_state.value.nrSa}")
    }

    /**
     * Applies [state] and takes readings under a little traffic, which is what
     * brings secondaries and NR in. Each goes to [each] at once: a scan can be
     * stopped at any moment, and what it saw by then counts.
     */
    private suspend fun look(
        sim: Int, modem: ModemTraits, state: SimState, cellular: SpeedEngine.Cellular, each: (NetworkSnapshot) -> Unit, wanted: (NetworkSnapshot) -> Boolean
    ): List<NetworkSnapshot> {
        if (engine.apply(sim, state, modem) != null) return emptyList()
        if (!engine.waitForData(sim, cellular, settle = true, preferredMs = 20_000, timeoutMs = 18_000, wanted = wanted)) return emptyList()
        val seen = mutableListOf<NetworkSnapshot>()
        engine.measure(sim, servers, SCAN_MB, cellular, onSnapshot = { seen += it; each(it) })
        repeat(4) { delay(500); engine.sample(sim)?.let { seen += it; each(it) } }
        return seen
    }

    companion object {
        private const val TAG = "ComboFinder"
        val DATA_CHOICES_MB = listOf(30, 50, 100)
        private const val SCAN_MB = 8
        private const val LTE_PASSES = 4
        private const val NR_PASSES = 3
        private const val MAIN_TRIES = 3
        private const val MAINS_PER_BAND = 3
        /** What a scan can use: every pass, and choosing the servers. */
        const val SCAN_TOTAL_MB = SCAN_MB * (LTE_PASSES + 2 * NR_PASSES + 1) + SpeedEngine.PROBE_TOTAL_MB
        const val REPEATS = 3
        /** Applying, registering and measuring one combination, as a rule. */
        const val SECONDS_EACH = 25
        const val MAX_COMBOS = 100
    }
}
