package dev.qcom.bandmenu

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.qcom.bandmenu.network.Band
import dev.qcom.bandmenu.network.Carrier
import dev.qcom.bandmenu.network.CarrierGroup
import dev.qcom.bandmenu.network.LockRole
import dev.qcom.bandmenu.network.LockTarget
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.Rat
import dev.qcom.bandmenu.network.ServiceMode
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Runs coroutines on one thread, in simulated time: minutes of waiting take no time. */
@OptIn(InternalCoroutinesApi::class)
class VirtualTime : CoroutineDispatcher(), Delay {
    private class Task(val at: Long, val n: Long, val run: Runnable)
    private val tasks = PriorityQueue<Task>(compareBy<Task>({ it.at }, { it.n }))
    private var n = 0L
    var ms = 0L
        private set

    private fun add(delay: Long, r: Runnable) { tasks += Task(ms + delay.coerceAtLeast(0), n++, r) }
    override fun dispatch(context: CoroutineContext, block: Runnable) = add(0, block)
    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
        add(timeMillis) { with(continuation) { resumeUndispatched(Unit) } }

    /** Until [stop] or nothing is left to do. */
    fun run(stop: () -> Boolean = { false }) {
        var steps = 0
        while (!stop()) {
            val t = tasks.poll() ?: return
            ms = maxOf(ms, t.at)
            t.run.run()
            check(++steps < 5_000_000) { "never ends" }
        }
    }
}

private class FakePrefs : SharedPreferences {
    val map = mutableMapOf<String, Any?>()
    override fun getAll() = map
    override fun getString(k: String, d: String?) = map[k] as String? ?: d
    @Suppress("UNCHECKED_CAST") override fun getStringSet(k: String, d: MutableSet<String>?) = map[k] as MutableSet<String>? ?: d
    override fun getInt(k: String, d: Int) = map[k] as Int? ?: d
    override fun getLong(k: String, d: Long) = map[k] as Long? ?: d
    override fun getFloat(k: String, d: Float) = map[k] as Float? ?: d
    override fun getBoolean(k: String, d: Boolean) = map[k] as Boolean? ?: d
    override fun contains(k: String) = k in map
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit() = object : SharedPreferences.Editor {
        val todo = mutableListOf<() -> Unit>()
        private fun put(k: String, v: Any?) = apply { todo += { map[k] = v } }
        override fun putString(k: String, v: String?) = put(k, v)
        override fun putStringSet(k: String, v: MutableSet<String>?) = put(k, v)
        override fun putInt(k: String, v: Int) = put(k, v)
        override fun putLong(k: String, v: Long) = put(k, v)
        override fun putFloat(k: String, v: Float) = put(k, v)
        override fun putBoolean(k: String, v: Boolean) = put(k, v)
        override fun remove(k: String) = apply { todo += { map.remove(k) } }
        override fun clear() = apply { todo += { map.clear() } }
        override fun commit(): Boolean { todo.forEach { it() }; return true }
        override fun apply() { commit() }
    }
}

class FakeContext : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this
    private val files = mutableMapOf<String, SharedPreferences>()
    override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakePrefs() }
}

/**
 * A modem and the site it stands under, as far as the finders can tell:
 * it keeps the settings the daemon's commands write, camps on a cell they
 * allow, and adds the secondaries the network gives that primary, under
 * traffic only. Like the real one it looks at an LTE cell lock only when it
 * next picks a cell.
 */
class FakeModem(private val time: VirtualTime, context: Context = FakeContext()) : DaemonManager(context) {
    class Lte(val band: Int, val earfcn: Int, val pci: Int, val rsrp: Double, val mhz: Double)
    class Nr(val band: Int, val arfcn: Int, val pci: Int, val mhz: Double)

    val hw = HardwareBands(setOf(900), setOf(1), setOf(1, 3, 7, 8, 28, 40), setOf(1, 28, 40, 41, 77, 78))
    val lteCells = listOf(Lte(28, 9260, 256, -100.0, 10.0), Lte(3, 1279, 256, -108.0, 15.0), Lte(3, 1450, 394, -110.0, 20.0), Lte(1, 500, 159, -112.0, 20.0))
    val nrCells = listOf(Nr(78, 640704, 855, 100.0), Nr(40, 462270, 700, 50.0))
    /** What the network adds to a primary on this band. */
    val adds = mapOf(28 to (setOf(3) to setOf(40)), 3 to (setOf(28, 1) to setOf(40, 78)), 1 to (setOf(3) to emptySet()))

    var state = SimState(BandConstants.ALL_RAT_TYPES, hw.gsm, hw.wcdma, hw.lte, hw.nr, hw.nr, NrMode.BOTH, UsageMode.VOICE)
    var lteLock = emptyList<LteCellLockEntry>()
    /** arfcn, pci (null = the frequency), scs, band. */
    var nrLock: List<Int?>? = null
    var plmnLocked = false
    /** Registered, but no data comes back until it registers anew. */
    var stuck = false
    /** Bands that can be received; the others are out of reach. */
    var inReach = setOf(1, 3, 28)
    /** A reading fails. */
    var unreadable = false
    var on: Lte? = lteCells[0]
    private var since = -100_000L
    /** Behaviours to test against. */
    var followsLteLock = true
    /** It reads the lock only when the radio starts. */
    var readsLockAtStart = false
    /** Without signal it doesn't search again by itself. */
    var givesUp = false
    private var lockAtStart = emptyList<LteCellLockEntry>()
    fun restart() { lockAtStart = lteLock; on = null; givesUp = false; pick() }
    private val activeLock get() = if (readsLockAtStart) lockAtStart else lteLock
    var fail: (String) -> String? = { null }
    var traffic = false
    val log = mutableListOf<String>()

    private fun candidates() = lteCells.filter { it.band in state.lteBands && it.band in inReach }
        .let { c -> if (!followsLteLock || activeLock.isEmpty()) c else c.filter { l -> activeLock.any { it.earfcn == l.earfcn && it.pci == l.pci } } }
    fun pick() {
        if (givesUp && on == null) return
        val new = if (RatType.LTE in state.ratMask) candidates().maxByOrNull { it.rsrp } else null
        if (new !== on) { on = new; since = time.ms }
    }

    override fun sendRequest(request: JSONObject): JSONObject {
        val cmd = request.getString("cmd")
        log += request.toString()
        fail(cmd)?.let { return JSONObject().put("ok", false).put("cmd", cmd).put("error", JSONObject().put("message", it)) }
        fun bands(): Set<Int> = request.optJSONArray("bands")?.let { a -> (0 until a.length()).map(a::getInt).toSet() } ?: emptySet()
        when (cmd) {
            "rat_set" -> state = state.copy(ratMask = request.getString("rat").let { r ->
                if (r == "auto") BandConstants.ALL_RAT_TYPES else r.split(',').map { RatType.valueOf(it.uppercase()) }.toSet() })
            "lte_set" -> state = state.copy(lteBands = bands())
            "nr_nsa_set" -> state = state.copy(nrNsaBands = bands())
            "nr_sa_set" -> state = state.copy(nrSaBands = bands())
            "gsm_set" -> state = state.copy(gsmBands = bands())
            "wcdma_set" -> state = state.copy(wcdmaBands = bands())
            "mode_set" -> state = state.copy(nrMode = when (request.getString("mode")) { "sa" -> NrMode.SA; "nsa" -> NrMode.NSA; else -> NrMode.BOTH })
            "lte_cell_lock_clear" -> lteLock = emptyList()
            "lte_cell_lock_multi_pci_set" -> lteLock = request.getJSONArray("pci_list").let { a -> (0 until a.length()).map { LteCellLockEntry(a.getInt(it), request.getInt("earfcn")) } }
            "nr_cell_lock_clear" -> nrLock = null
            "nr_cell_lock_pci_set" -> nrLock = listOf(request.getInt("arfcn"), request.getInt("pci"), request.getInt("scs_khz"), request.getInt("band"))
            "nr_cell_lock_arfcn_set" -> nrLock = listOf(request.getInt("arfcn"), null, request.getInt("scs_khz"), null)
            "reattach" -> { pick(); stuck = false }
            "reset" -> state = state.copy(gsmBands = hw.gsm, wcdmaBands = hw.wcdma, lteBands = hw.lte, nrNsaBands = hw.nr, nrSaBands = hw.nr)
            "query_nr_cell_lock" -> {}
            "plmn_lock_clear" -> plmnLocked = false
            "sim_set" -> {}
            else -> error("unexpected $cmd")
        }
        if (on == null || RatType.LTE !in state.ratMask || on!!.band !in state.lteBands) pick()
        return JSONObject().put("ok", true).put("cmd", cmd).put("state", reply())
    }

    private fun reply(): JSONObject {
        fun a(v: Collection<Int>) = JSONArray(v.sorted())
        val nr = nrLock
        return JSONObject().put("valid", true).put("sim", 1)
            .put("rat", JSONObject().apply { RatType.entries.forEach { put(it.name.lowercase(), it in state.ratMask) } })
            .put("nr_mode", state.nrMode.name.lowercase()).put("gsm", a(state.gsmBands)).put("wcdma", a(state.wcdmaBands)).put("lte", a(state.lteBands))
            .put("nr_nsa", a(state.nrNsaBands)).put("nr_sa", a(state.nrSaBands))
            .put("usage_pref", JSONObject().put("valid", true).put("mode_raw", 1))
            .put("hardware", JSONObject().put("gsm", a(hw.gsm)).put("wcdma", a(hw.wcdma)).put("lte", a(hw.lte)).put("nr", a(hw.nr)))
            .put("plmn_lock", JSONObject().put("valid", true).put("mode", if (plmnLocked) "manual" else "automatic"))
            .put("lte_cell_lock", JSONObject().put("valid", true).put("locks", JSONArray(lteLock.map { JSONObject().put("pci", it.pci).put("earfcn", it.earfcn) })))
            .put("nr_cell_lock", JSONObject().put("valid", true).put("type", if (nr == null) "unknown" else if (nr[1] != null) "pci" else "arfcn").apply {
                if (nr != null && nr[1] != null) put("pci_lock", JSONObject().put("pci", nr[1]).put("arfcn", nr[0]).put("scs_khz", nr[2]).put("bands", JSONArray(listOf(nr[3]))))
                else if (nr != null) put("arfcn_lock", JSONArray().put(JSONObject().put("arfcn", nr[0]).put("scs_khz", nr[2])))
            })
    }

    val hasData get() = on != null && !stuck && time.ms - since > 1500 && state.nrMode.let { it != NrMode.SA || RatType.NR !in state.ratMask }

    fun carriers(): Pair<List<Lte>, List<Nr>> {
        val p = on?.takeIf { hasData } ?: return emptyList<Lte>() to emptyList()
        if (!traffic) return listOf(p) to emptyList()
        val (l, n) = adds.getValue(p.band)
        val lte = lteCells.filter { it !== p && it.band in l && it.band in state.lteBands }.distinctBy { it.earfcn }
        val nr = if (RatType.NR !in state.ratMask) emptyList() else nrCells.filter { c -> c.band in n && c.band in state.nrNsaBands }
        // Locked, NR has to start on that cell.
        val lock = nrLock
        return listOf(p) + lte to if (lock == null) nr else if (nr.any { it.arfcn == lock[0] }) nr.sortedByDescending { it.arfcn == lock[0] } else emptyList()
    }

    /** 1 Mbps for each MHz in use. */
    val mbps get() = carriers().let { (l, n) -> l.sumOf { it.mhz } + n.sumOf { it.mhz } }

    fun snapshot(): NetworkSnapshot {
        val (l, n) = carriers()
        val lte = l.mapIndexed { i, c -> Carrier(if (i == 0) "P" else "S$i", "B${c.band}", c.earfcn.toString(), c.mhz, "Active", c.pci, c.rsrp) }
        val nr = n.mapIndexed { i, c -> Carrier(if (i == 0) "SCG" else "S${l.size + i}", null, c.arfcn.toString(), null, "Active", if (i == 0) c.pci else null) }
        val mode = if (l.isEmpty()) ServiceMode.NO_SERVICE else if (n.isEmpty()) ServiceMode.LTE else ServiceMode.NR_NSA
        return NetworkSnapshot(1, time.ms, 0, mode, "", null, null, emptyList(), emptyList(),
            if (l.isEmpty()) emptyList() else listOf(CarrierGroup("CA", "", lte, table = true)),
            if (n.isEmpty()) null else CarrierGroup("ENDC", "", lte + nr, table = true, endc = true), emptyList(), emptyList(), emptyList(), emptyList())
    }
}

/** The engine with its downloads simulated: they run at the modem's speed while it has service. */
class FakeEngine(val time: VirtualTime, val modem: FakeModem, context: Context = FakeContext()) :
    SpeedEngine(context, modem, { modem.snapshot() }, time, { time.ms * 1_000_000 }) {
    var serversUp = true
    var calling = false
    var simIn = true
    override fun simReady(sim: Int) = simIn
    var restarts = 0
    override fun inCall() = calling
    /** Flight mode can be switched from here. */
    var canRestart = true
    override suspend fun restartRadio(sparingHotspot: Boolean): Boolean { if (!canRestart) return false; restarts++; delay(4000); modem.restart(); return true }
    /** Choose for real, from downloads and checks that are simulated. */
    var reallyChoose = false
    /** The check pages are held back, the servers aren't. */
    var checksBlocked = false
    override suspend fun chooseServers(sim: Int, own: String, cellular: Cellular): Servers {
        if (reallyChoose) return super.chooseServers(sim, own, cellular)
        delay(2000)
        return if (serversUp) Servers(listOf("https://example.com/f"), null) else Servers(emptyList(), "down")
    }
    override suspend fun online(cellular: Cellular): Boolean { delay(50); return modem.hasData && !checksBlocked }
    override suspend fun stream(servers: List<String>, first: Int, cellular: Cellular, bytes: AtomicLong, limit: Long, onError: (String) -> Unit) {
        if (first != 0 || !serversUp) return
        modem.traffic = true
        try {
            while (bytes.get() < limit) { delay(100); if (modem.hasData) bytes.addAndGet((modem.mbps * 12_500).toLong()) }
        } finally { modem.traffic = false }
    }
    override fun cellular(): Cellular = object : Cellular() {
        override val up get() = modem.on != null
        override fun stop() {}
    }
}
