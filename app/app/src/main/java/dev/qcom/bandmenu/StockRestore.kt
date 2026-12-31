package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.DiagClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A setting that isn't at its stock value. */
enum class StockItem { RAT, GSM, WCDMA, LTE, NR, NR_MODE, NR_CELL_LOCK, LTE_CELL_LOCK, PLMN_LOCK, USAGE, EARFCN_LOCK }

/**
 * What differs from stock: every RAT and band the modem supports, SA and NSA,
 * voice-centric (what phones ship with), automatic network selection, no
 * locks. The EARFCN-only lock isn't part of a daemon reply; see [StockRestore].
 */
fun notStock(state: SimState, locks: CellLockState, plmn: PlmnLockState, hw: HardwareBands): List<StockItem> = buildList {
    val rats = setOfNotNull(
        RatType.GSM.takeIf { hw.gsm.isNotEmpty() }, RatType.WCDMA.takeIf { hw.wcdma.isNotEmpty() },
        RatType.LTE.takeIf { hw.lte.isNotEmpty() }, RatType.NR.takeIf { hw.nr.isNotEmpty() }
    )
    if (!state.ratMask.containsAll(rats)) add(StockItem.RAT)
    if (!state.gsmBands.containsAll(hw.gsm)) add(StockItem.GSM)
    if (!state.wcdmaBands.containsAll(hw.wcdma)) add(StockItem.WCDMA)
    if (!state.lteBands.containsAll(hw.lte)) add(StockItem.LTE)
    if (!state.nrSaBands.containsAll(hw.nr) || !state.nrNsaBands.containsAll(hw.nr)) add(StockItem.NR)
    if (state.nrMode == NrMode.SA || state.nrMode == NrMode.NSA) add(StockItem.NR_MODE)
    if (locks.nr.active) add(StockItem.NR_CELL_LOCK)
    if (locks.lte.valid && locks.lte.locks.isNotEmpty()) add(StockItem.LTE_CELL_LOCK)
    if (plmn.valid && plmn.mode == "manual") add(StockItem.PLMN_LOCK)
    if (state.usageMode == UsageMode.DATA) add(StockItem.USAGE)
}

/**
 * Undoes everything this app can change in the modem, on every usable SIM.
 * Each step runs even if an earlier one failed, and what counts is the state
 * read back at the end, not the replies. The caller holds the modem lock.
 */
class StockRestore(private val daemon: DaemonManager, private val diag: DiagClient, private val io: CoroutineDispatcher = Dispatchers.IO) {

    class Sim(val sim: Int, val state: SimState, val locks: CellLockState, val plmn: PlmnLockState,
        val hw: HardwareBands = HardwareBands())

    class Report(
        /** Each SIM as read back. */
        val sims: List<Sim>,
        /** What is still not at stock, per SIM. */
        val left: Map<Int, List<StockItem>>,
        /** SIMs that couldn't be read or selected. */
        val failed: Set<Int>
    ) {
        val clean get() = left.isEmpty() && failed.isEmpty()
    }

    suspend fun run(sims: List<Int>, hw: HardwareBands): Report = withContext(io) {
        for (sim in sims) runCatching { restore(sim, hw) }.onFailure { AppLog.e(TAG, "SIM $sim", it) }
        delay(500)
        // SIM 1 last: the daemon stays on it, and detach and attach act on that SIM.
        val read = sims.sortedDescending().mapNotNull { sim -> runCatching { read(sim) }.getOrNull() }
        val left = read.associate { it.sim to notStock(it.state, it.locks, it.plmn, hw) }.toMutableMap()
        // Last, because clearing it restarts the modem. The items outlive a SIM
        // being turned off, so both slots are checked whichever SIMs are in use.
        // Both are read first: during that restart nothing can be.
        for (sim in (1..2).filter(::hasEarfcnLock))
            if (!clearEarfcnLock(sim)) left[sim] = left[sim].orEmpty() + StockItem.EARFCN_LOCK
        val report = Report(read, left.filterValues { it.isNotEmpty() }, sims.toSet() - read.map { it.sim }.toSet())
        AppLog.i(TAG, "Stock restore: left=${report.left} failed=${report.failed}")
        report
    }

    /** The locks [unlock] would take off [sim]; null if it can't be read. */
    suspend fun locks(sim: Int): List<StockItem>? = withContext(io) {
        val now = runCatching { read(sim) }.getOrNull() ?: return@withContext null
        lockItems(now) + listOfNotNull(StockItem.EARFCN_LOCK.takeIf { hasEarfcnLock(sim) })
    }

    /** Takes every lock off [sim] alone and makes it search again. Voice/data-centric stays: it locks nothing. */
    suspend fun unlock(sim: Int): Report? = withContext(io) {
        val hw = runCatching { read(sim) }.getOrNull()?.hw ?: return@withContext null
        runCatching { restore(sim, hw, usage = false) }.onFailure { AppLog.e(TAG, "SIM $sim", it) }
        delay(500)
        val now = runCatching { read(sim) }.getOrNull()
        val left = now?.let(::lockItems).orEmpty().toMutableList()
        // Clearing the EARFCN lock restarts the modem, which searches anyway.
        if (hasEarfcnLock(sim)) { if (!clearEarfcnLock(sim)) left += StockItem.EARFCN_LOCK }
        else step("search") { daemon.reattach() }
        // Where the app expects the daemon between operations.
        if (sim != 1) step("sim 1") { daemon.simSet(1) }
        Report(listOfNotNull(now), if (left.isEmpty()) emptyMap() else mapOf(sim to left), if (now == null) setOf(sim) else emptySet())
            .also { AppLog.i(TAG, "SIM $sim unlocked: left=${it.left} failed=${it.failed}") }
    }

    private fun lockItems(s: Sim) = notStock(s.state, s.locks, s.plmn, s.hw) - StockItem.USAGE

    private fun restore(sim: Int, hw: HardwareBands, usage: Boolean = true) {
        val now = JsonStateParser.parseResponse(daemon.simSet(sim))
        if (!now.ok) throw java.io.IOException(now.error?.message ?: "SIM $sim")
        // Before the bands: on some phones a RAT write changes the band masks.
        step("rat") { daemon.ratSet(BandConstants.ALL_RAT_TYPES) }
        // reset stops at the first mask the modem refuses; then try them one by one.
        if (!step("bands") { daemon.reset() }) {
            step("gsm") { daemon.gsmSet(hw.gsm) }
            step("wcdma") { daemon.wcdmaSet(hw.wcdma) }
            step("lte") { daemon.lteSet(hw.lte) }
            if (hw.nr.isNotEmpty()) {
                step("nr") { daemon.nrSet(hw.nr) }
                step("nr sa") { daemon.nrSaSet(hw.nr) }
                step("nr nsa") { daemon.nrNsaSet(hw.nr) }
            }
        }
        // Only when it differs: some modems refuse any write of the mode.
        if (hw.nr.isNotEmpty() && now.simState?.nrMode != NrMode.BOTH) step("mode") { daemon.modeSet(NrMode.BOTH) }
        if (hw.nr.isNotEmpty()) clearNrLock(sim)
        step("lte lock") { daemon.lteCellLockClear() }
        if (now.plmnLockState?.mode != "automatic") step("plmn") { daemon.plmnLockClear() }
        if (usage && now.simState?.usageMode == UsageMode.DATA) step("usage") { daemon.usagePrefSet(UsageMode.VOICE) }
    }

    /** The clear can take effect after its reply, so it's checked, and repeated if the lock is still there. */
    private fun clearNrLock(sim: Int) {
        for (attempt in 1..3) {
            step("nr lock") { daemon.nrCellLockClear() }
            val lock = runCatching { JsonStateParser.parseResponse(daemon.queryNrCellLock()).cellLockState?.nr }.getOrNull()
            AppLog.i(TAG, "SIM $sim: NR lock type=${lock?.type} raw=${lock?.typeRaw} after clear $attempt: ${lock?.describe() ?: "none"}")
            if (lock?.active != true) return
            Thread.sleep(1000)
        }
    }

    private fun step(name: String, send: () -> org.json.JSONObject): Boolean {
        val error = try {
            JsonStateParser.parseResponse(send()).let { if (it.ok) null else it.error?.message ?: "rejected" }
        } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
        if (error != null) AppLog.w(TAG, "$name: $error")
        return error == null
    }

    private fun read(sim: Int): Sim? {
        val r = JsonStateParser.parseResponse(daemon.simSet(sim))
        val state = r.simState?.takeIf { r.ok && it.ratMask.isNotEmpty() } ?: return null
        return Sim(sim, state, r.cellLockState ?: CellLockState(), r.plmnLockState ?: PlmnLockState(), r.hardware ?: HardwareBands())
    }

    /** A phone without DIAG can't have set one through this app, so unreadable counts as none. */
    private fun hasEarfcnLock(sim: Int): Boolean = try { diag.earfcnLockGet(sim) != null } catch (e: Exception) {
        AppLog.w(TAG, "EARFCN-only lock SIM $sim unreadable: ${e.message}")
        false
    }

    private suspend fun clearEarfcnLock(sim: Int): Boolean {
        // The modem may still be coming back from clearing the other SIM's lock.
        repeat(5) {
            if (runCatching { diag.earfcnLock(sim, 0, 0).optBoolean("ok") }.getOrDefault(false)) return true
            delay(4000)
        }
        return false
    }

    private companion object { const val TAG = "StockRestore" }
}
