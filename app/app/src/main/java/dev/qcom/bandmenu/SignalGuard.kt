package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.ServiceMode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** SIMs with something locked: bands, RATs or the NR mode limited, a cell, operator or EARFCN lock. Voice/data-centric isn't a lock. */
fun lockedSims(m: ModemState, earfcnLocks: Set<Int>): Set<Int> = buildSet {
    fun locked(s: SimState, l: CellLockState, p: PlmnLockState) =
        s.ratMask.isNotEmpty() && (notStock(s, l, p, m.hardware) - StockItem.USAGE).isNotEmpty()
    if (m.sim1Available && (locked(m.sim1, m.sim1CellLock, m.sim1PlmnLock) || 1 in earfcnLocks)) add(1)
    if (m.sim2Available && (locked(m.sim2, m.sim2CellLock, m.sim2PlmnLock) || 2 in earfcnLocks)) add(2)
}

/** The modem as [SignalGuard] reaches it: through the open app, or by itself. */
interface GuardLink {
    val engine: SpeedEngine
    val stock: StockRestore
    /** Held during multi-command sequences. */
    val lock: Mutex
    /** A test or an apply is running, which takes the signal away on purpose. */
    val busy: Boolean
    suspend fun sample(sim: Int): NetworkSnapshot?
    /** The SIM is off or taken out. */
    suspend fun absent(sim: Int): Boolean
    /** Shows what was read back after unlocking. */
    suspend fun show(report: StockRestore.Report)
    /** An attempt to unlock is over, whatever came of it. */
    suspend fun finished()
}

/**
 * Removes a SIM's locks once it has had neither 4G nor 5G for [minutes]
 * without a break. A reading that failed says nothing, so it neither counts
 * nor resets; but the time only counts while readings keep coming, because
 * signal in between would go unseen.
 */
class SignalGuard(
    private val now: () -> Long,
    /** Asked at every check: a change counts at once. */
    private val minutes: () -> Int,
    /** Flight mode or a call: no signal, or only 2G/3G, is to be expected. */
    private val excused: () -> Boolean,
    private val onUnlocked: (sim: Int, minutes: Int, left: List<StockItem>) -> Unit
) {
    private class Loss(val since: Long, var seen: Long)
    private val losses = mutableMapOf<Int, Loss>()
    /** What unlocking couldn't remove: the same again isn't worth another try. */
    private val stuck = mutableMapOf<Int, List<StockItem>>()

    /** Without signal now, so the next [check] should come soon. */
    val counting get() = losses.isNotEmpty()

    /** Looks at [sims] once. Returns those with nothing left to unlock. */
    suspend fun check(sims: Set<Int>, link: GuardLink?): Set<Int> {
        losses.keys.retainAll(sims)
        if (excused() || link?.busy == true) { losses.clear(); return emptySet() }
        if (link == null || link.lock.isLocked) return emptySet()
        val done = mutableSetOf<Int>()
        for (sim in sims) {
            val mode = link.sample(sim)?.mode ?: continue
            when (mode) {
                ServiceMode.UNKNOWN -> continue
                in HAVE_SIGNAL -> { losses -= sim; stuck -= sim; continue }
                else -> {}
            }
            if (link.absent(sim)) { losses -= sim; continue }
            val t = now()
            val loss = losses[sim]?.takeIf { t - it.seen <= GAP_MS } ?: Loss(t, t).also {
                losses[sim] = it
                AppLog.i(TAG, "SIM $sim: no 4G or 5G ($mode)")
            }
            loss.seen = t
            if (t - loss.since < minutes() * 60_000L) continue
            if (unlock(sim, link)) done += sim
            losses -= sim
        }
        return done
    }

    private suspend fun unlock(sim: Int, link: GuardLink): Boolean = link.lock.withLock {
        try { unlockNow(sim, link) } finally { link.finished() }
    }

    private suspend fun unlockNow(sim: Int, link: GuardLink): Boolean {
        // It took a moment to get here: the signal may have come back.
        if (link.sample(sim)?.mode in HAVE_SIGNAL) return false
        val before = link.stock.locks(sim) ?: return false
        if (before.isEmpty()) return true
        if (before == stuck[sim]) return false
        AppLog.w(TAG, "SIM $sim: no 4G or 5G for ${minutes()} minutes, removing $before")
        val report = link.stock.unlock(sim) ?: return false
        val left = report.left[sim].orEmpty()
        if (sim !in report.failed) {
            // Old settings of a test, or a main cell the app chose, aren't wanted back now.
            link.engine.forget(sim)
            link.engine.rememberMain(sim, null)
        }
        link.show(report)
        if (left.isEmpty()) stuck -= sim else stuck[sim] = left
        onUnlocked(sim, minutes(), left)
        if (sim !in report.failed) link.engine.findSignal(sim, patienceMs = 20_000)
        return left.isEmpty() && sim !in report.failed
    }

    companion object {
        private const val TAG = "SignalGuard"
        const val DEFAULT_MINUTES = 5
        /** The phone is kept awake while it counts, so not for days. */
        val MINUTES = 1..180

        /** What was typed, null if it isn't a number of minutes in [MINUTES]. */
        fun parseMinutes(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in MINUTES }

        /** Longest silence between two readings that still counts as one loss. */
        const val GAP_MS = 2 * 60_000L
        private val HAVE_SIGNAL = setOf(ServiceMode.LTE, ServiceMode.NR_NSA, ServiceMode.NR_SA)
    }
}
