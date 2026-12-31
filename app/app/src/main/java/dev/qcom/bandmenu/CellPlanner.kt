package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.NetworkSnapshot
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
        val noData: Boolean = false,
        val error: String? = null,
        val canUndo: Boolean = false
    ) {
        val busy get() = stage != Stage.EDIT
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var job: Job? = null
    private var before: SpeedEngine.Reading? = null

    fun edit(sim: Int, change: (CellPlan) -> CellPlan) = _state.update {
        if (it.busy) return@update it
        val mine = if (it.sim == sim) it else State(sim = sim)
        mine.copy(plan = change(mine.plan), check = null, now = null, noData = false, error = null)
    }

    /** [measurable]: mobile data runs on this SIM, so a short download can bring the secondaries in. */
    fun apply(sim: Int, m: ModemTraits, measurable: Boolean) = run(sim, Stage.APPLYING) {
        val plan = _state.value.plan
        val original = engine.read(sim) ?: return@run fail("SIM $sim")
        // The first of several tries is what Undo goes back to.
        if (before?.sim != sim) before = original
        _state.update { it.copy(canUndo = true) }
        val error = set(sim, m, plan, original)
        if (error != null) { engine.read(sim)?.let(engine::publish); return@run fail(error) }

        val main = plan.lte.firstOrNull()?.entry()
        engine.rememberMain(sim, main, plan.nr.firstOrNull()?.channel)
        if (main != null) engine.moveTo(sim, main, m)
        engine.read(sim)?.let(engine::publish)

        _state.update { it.copy(stage = Stage.CHECKING) }
        val seen = mutableListOf<NetworkSnapshot>()
        val cellular = engine.Cellular().also { it.start() }
        try {
            val up = !measurable || engine.waitForData(sim, cellular, settle = true, preferredMs = 1_000, timeoutMs = 25_000) { true }
            if (up && measurable) engine.measure(sim, SpeedEngine.SERVERS, CHECK_MB, cellular, onSnapshot = { seen += it })
            repeat(6) { engine.sample(sim)?.let { seen += it }; delay(500) }
            _state.update { s ->
                s.copy(noData = !up, check = checkPlan(plan, seen), now = seen.mapNotNull(::aggregateOf).maxByOrNull { it.carriers * 1000 + it.mhz })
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
        engine.read(sim)?.let { now -> engine.lockNr(null, now.locks.nr) }
        engine.rememberMain(sim, null)
        engine.save(old)
        val ok = engine.restore(sim, m)
        engine.relockNr(old.locks.nr)?.let { AppLog.w(TAG, "5G lock not put back: $it") }
        engine.read(sim)?.let(engine::publish)
        if (ok) { before = null; _state.update { it.copy(canUndo = false, check = null, now = null, noData = false) } } else fail("restore")
    }

    private suspend fun set(sim: Int, m: ModemTraits, plan: CellPlan, now: SpeedEngine.Reading): String? {
        val lteMain = listOfNotNull(plan.lte.firstOrNull()?.entry())
        // Old locks first: they may be on bands this plan leaves out.
        if (now.locks.lte.locks.isNotEmpty() && now.locks.lte.locks.toSet() != lteMain.toSet())
            engine.lockLte(emptyList(), now.locks.lte.locks)?.let { return it }
        engine.lockNr(null, now.locks.nr)?.let { return it }
        engine.apply(sim, plan.state(now.state, m), m)?.let { return it }
        engine.lockLte(lteMain, if (now.locks.lte.locks.toSet() == lteMain.toSet()) lteMain else emptyList())?.let { return it }
        return plan.nr.firstOrNull()?.let { engine.lockNr(it, NrCellLockState()) }
    }

    private fun PlanCell.entry() = pci?.let { LteCellLockEntry(pci = it, earfcn = channel.toInt()) }

    private fun fail(why: String) = _state.update { it.copy(error = why) }

    private fun run(sim: Int, stage: Stage, block: suspend () -> Unit) {
        if (job?.isActive == true || sim in engine.interrupted.value || _state.value.sim != sim) return
        _state.update { it.copy(stage = stage, check = null, now = null, noData = false, error = null) }
        job = scope.launch {
            try { modemLock.withLock { block() } } finally { _state.update { it.copy(stage = Stage.EDIT) } }
        }
    }

    companion object {
        private const val TAG = "CellPlanner"
        /** Enough traffic for the network to add its secondaries. */
        const val CHECK_MB = 20
    }
}
