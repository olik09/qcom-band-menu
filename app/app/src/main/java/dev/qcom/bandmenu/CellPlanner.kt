package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.NetworkSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Applies a [CellPlan] and checks what came of it (Cell-Lock page, "Several"). */
class CellPlanner(private val engine: SpeedEngine, private val modemLock: Mutex, private val scope: CoroutineScope) {

    enum class Stage { EDIT, APPLYING, CHECKING, UNDOING }

    data class State(
        val sim: Int = 1,
        val plan: CellPlan = CellPlan(),
        val stage: Stage = Stage.EDIT,
        /** For the plan as last applied; null once it is edited. */
        val check: PlanCheck? = null,
        val now: Aggregate? = null,
        /** The phone isn't on the 4G primary. */
        val miss: PrimaryMiss? = null,
        /** Nothing was applied, because of a phone call. */
        val inCall: Boolean = false,
        val noData: Boolean = false,
        val error: String? = null,
        /** Undo was refused: the settings were changed elsewhere since. */
        val stale: Boolean = false,
        val canUndo: Boolean = false
    ) {
        val busy get() = stage != Stage.EDIT
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var job: Job? = null
    /** What Undo goes back to, and the settings the last plan left. */
    private var before: SpeedEngine.Reading? = null
    private var mainsBefore = SpeedEngine.Mains()
    private var after: SpeedEngine.Reading? = null

    fun edit(sim: Int, change: (CellPlan) -> CellPlan) = _state.update {
        if (it.busy) return@update it
        val mine = if (it.sim == sim) it else State(sim = sim)
        mine.copy(plan = change(mine.plan), check = null, now = null, noData = false, error = null, stale = false, miss = null, inCall = false)
    }

    /** [measurable]: mobile data runs on this SIM, so a short download can bring the secondaries in. */
    fun apply(sim: Int, m: ModemTraits, measurable: Boolean) = run(sim, Stage.APPLYING) {
        val plan = _state.value.plan
        if (engine.inCall()) return@run _state.update { it.copy(inCall = true) }
        val original = engine.read(sim) ?: return@run fail("SIM $sim")
        // The first of several tries is what Undo goes back to, unless something else was applied since.
        if (before?.sim != sim || !unchanged(original)) { before = original; mainsBefore = engine.mains(sim) }
        _state.update { it.copy(canUndo = true) }
        val main = plan.lte.firstOrNull()?.entry()
        // Before the locks are set: closed halfway, the app still knows them as its own.
        engine.rememberMains(sim, SpeedEngine.Mains(if (plan.lte.isEmpty()) engine.mains(sim).lte else main, plan.nr.firstOrNull()?.channel))
        val error = set(sim, m, plan, original)
        if (error == null && main != null) engine.moveTo(sim, main, m, restart = true)
        after = engine.read(sim)?.also(engine::publish)
        if (error != null) return@run fail(error)
        // Chosen for good: what an earlier run failed to put back is no longer wanted.
        engine.forget(sim)

        _state.update { it.copy(stage = Stage.CHECKING) }
        val seen = mutableListOf<NetworkSnapshot>()
        val cellular = engine.cellular()
        try {
            val up = !measurable || engine.waitForData(sim, cellular, settle = true, preferredMs = 1_000, timeoutMs = 25_000) { true }
            if (up && measurable) engine.measure(sim, listOf(engine.url).filter { it.isNotBlank() }.ifEmpty { SpeedEngine.SERVERS }, CHECK_MB, cellular, onSnapshot = { seen += it })
            repeat(6) { engine.sample(sim)?.let { seen += it }; delay(500) }
            _state.update { s ->
                s.copy(noData = !up, check = checkPlan(plan, seen), miss = primaryMiss(plan, seen), now = seen.mapNotNull(::aggregateOf).maxByOrNull { it.carriers * 1000 + it.mhz })
            }
            AppLog.i(TAG, "SIM $sim: ${plan.cells.map { "${plan.role(it)} ${it.label}@${it.channel}" }} -> ${_state.value.check}")
        } finally {
            cellular.stop()
            engine.closeAll()
        }
    }

    /** Back to the settings from before the first plan. */
    fun undo(sim: Int, m: ModemTraits) = run(sim, Stage.UNDOING) {
        val old = before?.takeIf { it.sim == sim } ?: return@run
        val now = engine.read(sim) ?: return@run fail("SIM $sim")
        if (!unchanged(now)) {
            before = null
            _state.update { it.copy(canUndo = false, stale = true) }
            return@run
        }
        engine.rememberMains(sim, mainsBefore)
        engine.save(old)
        if (!engine.restore(sim, m)) return@run fail("restore")
        before = null
        _state.update { it.copy(canUndo = false) }
        // Unlocking alone leaves the phone where the plan put it.
        engine.lookAround(sim, m)
        engine.read(sim)?.let(engine::publish)
    }

    /** Is [now] still what the last plan left? */
    private fun unchanged(now: SpeedEngine.Reading) = after?.let {
        it.sim == now.sim && it.state == now.state && it.locks.lte.locks.toSet() == now.locks.lte.locks.toSet() &&
            it.locks.nr.describe() == now.locks.nr.describe()
    } == true

    private suspend fun set(sim: Int, m: ModemTraits, plan: CellPlan, now: SpeedEngine.Reading): String? {
        val lteMain = listOfNotNull(plan.lte.firstOrNull()?.entry())
        // Old locks first: they may be on bands this plan leaves out. Without 4G rows, 4G stays as it is.
        if (plan.lte.isNotEmpty() && now.locks.lte.locks.isNotEmpty() && now.locks.lte.locks.toSet() != lteMain.toSet())
            engine.lockLte(emptyList(), now.locks.lte.locks)?.let { return it }
        engine.lockNr(null, now.locks.nr)?.let { return it }
        engine.apply(sim, plan.state(now.state, m), m)?.let { return it }
        if (plan.lte.isNotEmpty()) engine.lockLte(lteMain, if (now.locks.lte.locks.toSet() == lteMain.toSet()) lteMain else emptyList())?.let { return it }
        return plan.nr.firstOrNull()?.let { engine.lockNr(it, NrCellLockState()) }
    }

    private fun PlanCell.entry() = pci?.let { LteCellLockEntry(pci = it, earfcn = channel.toInt()) }

    private fun fail(why: String) = _state.update { it.copy(error = why) }

    private fun run(sim: Int, stage: Stage, block: suspend () -> Unit) {
        if (job?.isActive == true || _state.value.sim != sim) return
        _state.update { it.copy(stage = stage, check = null, now = null, noData = false, error = null, stale = false, miss = null, inCall = false) }
        job = scope.launch {
            try { modemLock.withLock { block() } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                AppLog.e(TAG, "failed", e)
                fail(e.message ?: e.javaClass.simpleName)
            } finally { _state.update { it.copy(stage = Stage.EDIT) } }
        }
    }

    companion object {
        private const val TAG = "CellPlanner"
        /** Enough traffic for the network to add its secondaries. */
        const val CHECK_MB = 20
    }
}
