package dev.qcom.bandmenu

import android.content.Context
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import com.topjohnwu.superuser.Shell
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.ServiceMode
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the modem can do, as the apply path needs it. */
class ModemTraits(val hardware: HardwareBands, val independentNr: Boolean, val nrModeSettable: Boolean)

/**
 * What the speed finder and the combination finder share: downloads bound to
 * mobile data, waiting for service, applying settings, and putting the user's
 * own back. The original settings and LTE cell lock are saved to disk before
 * the first change and forgotten once they are back, so a run the system kills
 * can still be undone ([interrupted]). Callers hold the modem lock.
 */
open class SpeedEngine(
    context: Context,
    private val daemon: DaemonManager,
    /** One reading of a SIM, null if it failed ([dev.qcom.bandmenu.network.NetworkMonitor.sample]). */
    private val sampler: suspend (Int) -> NetworkSnapshot?,
    // The tests run on simulated time.
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val nanos: () -> Long = System::nanoTime
) {

    /** One SIM's settings and locks as read back. */
    data class Reading(val sim: Int, val state: SimState, val locks: CellLockState)

    /** Why mobile data doesn't get through. */
    enum class NoData {
        /** Android offers no mobile connection at all. */
        NOT_OFFERED,
        /** It does, but not to this app: Data Saver, the app's own data switch, or a VPN that allows nothing beside it. */
        BLOCKED,
        /** Something else answers, as an operator's page does when a package has run out. */
        SIGN_IN,
        /** Connected, and nothing comes back. */
        SILENT
    }

    class Servers(val urls: List<String>, /** Why there are none. */ val error: String?, val noData: NoData? = null)

    class Measured(val mbps: Double?, val aggregate: Aggregate?, val mode: ServiceMode?, val error: String?,
        /** What was in use while it ran. */ val seen: List<NetworkSnapshot> = emptyList())

    private val appContext = context.applicationContext
    private fun elapsedMs(t0: Long) = (nanos() - t0) / 1_000_000

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    // The speed finder's old file name: a run cut short before an update is still found.
    private val prefs = context.getSharedPreferences("speed_finder", Context.MODE_PRIVATE)
    private val open = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    private val _changed = MutableSharedFlow<Reading>(extraBufferCapacity = 8)
    /** Settings a finder left in the modem, for the pages to show. */
    val changed: SharedFlow<Reading> = _changed
    private val _interrupted = MutableStateFlow((1..2).filter { prefs.contains(key(it)) }.toSet())
    /** SIMs whose settings an earlier run never got to put back. */
    val interrupted: StateFlow<Set<Int>> = _interrupted

    /** The user's own download address; blank = automatic. */
    var url: String
        // The first builds saved their only server, which soon refuses with HTTP 429.
        get() = prefs.getString("url", null)?.takeIf { "speed.cloudflare.com" !in it }.orEmpty()
        set(v) = prefs.edit().putString("url", v).apply()

    /** The mobile data switch; true when it can't be read. */
    fun dataEnabled(): Boolean = runCatching { telephony.isDataEnabled }.getOrDefault(true)

    private val audio = context.getSystemService(AudioManager::class.java)

    /** A SIM is in and on; without one there is no signal to find. */
    open fun simReady(sim: Int): Boolean = runCatching { telephony.getSimState(sim - 1) == TelephonyManager.SIM_STATE_READY }.getOrDefault(true)

    /** A phone call is on, which most changes here would cut off. */
    open fun inCall(): Boolean = runCatching { audio.mode == AudioManager.MODE_IN_CALL }.getOrDefault(false)

    /** The phone shares its connection: a hotspot, USB or Bluetooth. */
    private fun sharing(): Boolean = runCatching {
        appContext.registerReceiver(null, IntentFilter("android.net.conn.TETHER_STATE_CHANGED"))?.getStringArrayListExtra("tetherArray")?.isNotEmpty()
    }.getOrNull() ?: false

    /**
     * The modem starts over and reads its locks before it picks a cell. Only
     * the mobile radio goes off ([RadioHelper]); flight mode would also end a
     * hotspot, so it is just the second choice, and [sparingHotspot] none at
     * all while the connection is shared. False if nothing was restarted.
     */
    protected open suspend fun restartRadio(sparingHotspot: Boolean): Boolean = withContext(io) {
        fun flight() = Shell.cmd("cmd connectivity airplane-mode").exec().out.joinToString("").trim()
        if (flight() != "disabled") return@withContext false
        AppLog.i(TAG, "restarting the radio")
        fun helper(what: String) = Shell.cmd("CLASSPATH='${appContext.applicationInfo.sourceDir.replace("'", "'\\''")}' /system/bin/app_process /system/bin ${RadioHelper::class.java.name} $what")
            .exec().let { it.out + it.err }.map { it.trim() }
        val said = helper("restart")
        if (RadioHelper.OK in said) return@withContext true
        AppLog.w(TAG, "radio restart: ${said.lastOrNull { it.isNotEmpty() } ?: "no answer"}")
        // Ended halfway, or the radio didn't come back: it is not left off.
        if (said.none { it.startsWith(RadioHelper.ERR_PREFIX) } || said.any { "still off" in it }) helper("on")
        if (sparingHotspot && sharing()) {
            AppLog.w(TAG, "no flight mode, the connection is shared")
            return@withContext false
        }
        Shell.cmd("cmd connectivity airplane-mode enable; sleep 4; cmd connectivity airplane-mode disable").exec()
        repeat(3) {
            if (flight() == "disabled") return@withContext true
            Shell.cmd("sleep 1; cmd connectivity airplane-mode disable").exec()
        }
        AppLog.e(TAG, "flight mode is still on")
        false
    }

    suspend fun sample(sim: Int): NetworkSnapshot? = sampler(sim)

    /**
     * The servers to measure against, fastest first: the user's own if it
     * answers, else those of [SERVERS] that do. All are used at once, so each
     * sees only a connection or two per test: one alone took the first test and
     * then stopped answering. Meant to run before any setting is changed.
     */
    open suspend fun chooseServers(sim: Int, own: String, cellular: Cellular): Servers {
        val t0 = nanos()
        var nudged = false
        ownCheck = null
        var through = false
        while (true) {
            if (cellular.up && online(cellular)) { through = true; break }
            val waited = elapsedMs(t0)
            if (waited > DATA_MS) break
            // A connection that is up and silent mostly works again once it's made anew. No setting changes.
            if (!nudged && waited > NUDGE_MS && cellular.up && !cellular.blocked && !inCall()) {
                nudged = true
                AppLog.i(TAG, "mobile data is silent, connecting again")
                withContext(io) { runCatching { bind(sim); daemon.reattach() } }
            }
            delay(500)
        }
        if (!cellular.up) return Servers(emptyList(), null, NoData.NOT_OFFERED)
        // Even if the check pages don't answer: an ad blocker or the operator may hold back just those.
        var lastError: String? = null
        val working = mutableListOf<Pair<String, Double>>()
        for (url in if (own.isBlank()) SERVERS else listOf(own)) {
            val (mbps, error) = probe(url, cellular)
            AppLog.i(TAG, "server ${URL(url).host}: ${error ?: "${mbps.toInt()} Mbps"}")
            if (error != null) lastError = "${URL(url).host}: $error" else working += url to mbps
        }
        val urls = working.sortedByDescending { it.second }.map { it.first }
        if (through) return Servers(urls, lastError)
        // Then a server that does answer tells from now on whether data gets through.
        ownCheck = urls.firstOrNull()
        val why = when {
            urls.isNotEmpty() -> null
            cellular.blocked -> NoData.BLOCKED
            signIn -> NoData.SIGN_IN
            else -> NoData.SILENT
        }
        AppLog.w(TAG, "check pages don't answer; servers: ${urls.size}, $why")
        return Servers(urls, lastError, why)
    }

    /** A test server to ask instead of [CHECKS], where those don't get through. */
    @Volatile private var ownCheck: String? = null
    /** Something other than the check page answered last. */
    @Volatile private var signIn = false

    /** Whether mobile data really gets through, whatever the download servers do. */
    open suspend fun online(cellular: Cellular): Boolean = withContext(io) {
        val said = mutableListOf<String>()
        fun ask(network: Network, url: String): Int? {
            var conn: HttpURLConnection? = null
            return try {
                conn = network.openConnection(URL(url)) as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.responseCode.also { said += "$network $it" }
            } catch (e: Exception) {
                said += "$network ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                null
            } finally { runCatching { conn?.disconnect() } }
        }
        val own = ownCheck
        for (n in cellular.candidates()) {
            val codes = if (own != null) listOfNotNull(ask(n, own)) else CHECKS.asSequence().map { ask(n, it) }.onEach { signIn = it != null && it != 204 }
                .takeWhileInclusive { it != 204 }.filterNotNull().toList()
            if (if (own != null) codes.any { it < 500 } else 204 in codes) { cellular.use(n); note("ok on $n"); return@withContext true }
        }
        note("no answer, blocked=${cellular.blocked}: ${said.ifEmpty { listOf("no mobile network") }.joinToString("; ")}")
        false
    }

    /** What the last check came to, for the debug log: only when that changes, as it's asked twice a second. */
    @Volatile private var noted = ""
    private fun note(what: String) {
        if (what == noted) return
        noted = what
        AppLog.i(TAG, "mobile data: $what")
    }

    private fun <T> Sequence<T>.takeWhileInclusive(go: (T) -> Boolean) = sequence { for (x in this@takeWhileInclusive) { yield(x); if (!go(x)) break } }

    /** A short download: its speed, or why it failed. */
    private suspend fun probe(url: String, cellular: Cellular): Pair<Double, String?> = coroutineScope {
        val bytes = AtomicLong()
        val lastError = arrayOfNulls<String>(1)
        val t0 = nanos()
        val workers = List(2) { launch(io) { stream(listOf(url), 0, cellular, bytes, PROBE_BYTES) { lastError[0] = it } } }
        while (elapsedMs(t0) < PROBE_MS && bytes.get() < PROBE_BYTES && workers.any { it.isActive }) delay(50)
        val mbps = bytes.get() * 8_000.0 / (nanos() - t0)
        workers.forEach { it.cancel() }
        closeAll()
        mbps to if (bytes.get() == 0L) lastError[0] ?: "timeout" else null
    }

    /**
     * Waits until [wanted] holds with mobile data getting through; after
     * [preferredMs] any LTE or NR service will do. False after [timeoutMs].
     */
    suspend fun waitForData(
        sim: Int, cellular: Cellular, settle: Boolean,
        preferredMs: Long = 20_000, timeoutMs: Long = 45_000, wanted: (NetworkSnapshot) -> Boolean
    ): Boolean {
        // The old registration still reads as service right after the write.
        if (settle) delay(SETTLE_MS)
        val t0 = nanos()
        while (elapsedMs(t0) < timeoutMs) {
            val s = sampler(sim)
            // Registered isn't enough: right after a change data can still be dead.
            if (s != null && s.mode in DATA_MODES && cellular.up &&
                (wanted(s) || elapsedMs(t0) > preferredMs) && online(cellular)) return true
            delay(500)
        }
        return false
    }

    /** Downloads up to [megabytes] and notes the carriers in use under load. Ends early when [enough]. */
    suspend fun measure(
        sim: Int, servers: List<String>, megabytes: Int, cellular: Cellular,
        maxMs: Long = MEASURE_MS, enough: () -> Boolean = { false },
        onSnapshot: (NetworkSnapshot) -> Unit = {}, onRate: (Double) -> Unit = {}
    ): Measured = coroutineScope {
        val limit = megabytes * 1_000_000L
        val bytes = AtomicLong()
        val lastError = arrayOfNulls<String>(1)
        val workers = List(STREAMS) { i -> launch(io) { stream(servers, i, cellular, bytes, limit) { lastError[0] = it } } }
        // The carriers under load: idle, the network drops the secondary ones.
        var best: Pair<ServiceMode, Aggregate?>? = null
        val seen = mutableListOf<NetworkSnapshot>()
        val watcher = launch {
            while (isActive) {
                sampler(sim)?.takeIf { it.mode in DATA_MODES }?.let { s ->
                    seen += s
                    onSnapshot(s)
                    val now = s.mode to aggregateOf(s)
                    if (best == null || rank(now) > rank(best!!)) best = now
                }
                delay(300)
            }
        }
        val t0 = nanos()
        val samples = mutableListOf(0L to 0L)
        // The time counts from the first data, not from the first connection attempt.
        var dataAt = 0L
        while (bytes.get() < limit && workers.any { it.isActive } && !enough()) {
            if (dataAt == 0L) { if (elapsedMs(t0) > FIRST_BYTE_MS) break } else if (elapsedMs(dataAt) > maxMs) break
            delay(200)
            if (dataAt == 0L && bytes.get() > 0) dataAt = nanos()
            samples += (nanos() - t0) to bytes.get()
            onRate(rateMbps(samples.takeLast(6)))
        }
        workers.forEach { it.cancel() }
        // A blocked read doesn't see the cancel; closing the socket ends it.
        closeAll()
        // A fast link can reach the limit before the watcher's first reading.
        if (best == null) delay(700)
        watcher.cancel()
        // The limit is reached somewhere within the last step; its idle rest isn't slowness.
        if (bytes.get() >= limit && samples.size > 4) samples.removeAt(samples.lastIndex)
        // A trickle that died isn't a speed.
        val ok = bytes.get() >= MIN_BYTES
        Measured(if (ok) steadyMbps(samples) else null, best?.second, best?.first, if (ok) null else lastError[0] ?: "timeout", seen)
    }

    private fun rank(v: Pair<ServiceMode, Aggregate?>) =
        // The NR leg first (an NSA round before it is added reads as LTE), then width.
        (if (v.first == ServiceMode.LTE) 0.0 else 1e6) + (v.second?.let { it.carriers * 1e3 + it.mhz } ?: 0.0)

    /**
     * One download stream: request after request until cancelled or [limit] is
     * reached in all. It starts on server number [first] and moves to the next
     * whenever one fails; one that refuses (HTTP 4xx) isn't asked again.
     */
    protected open suspend fun stream(servers: List<String>, first: Int, cellular: Cellular, bytes: AtomicLong, limit: Long, onError: (String) -> Unit) {
        val buf = ByteArray(64 * 1024)
        val left = servers.toMutableList()
        var at = first
        while (currentCoroutineContext().isActive && bytes.get() < limit && left.isNotEmpty()) {
            val url = left[at % left.size]
            var conn: HttpURLConnection? = null
            try {
                val sep = if ('?' in url) '&' else '?'
                val target = URL("$url${sep}run=${nanos()}_${Random.nextInt(32768)}")
                // Bound to mobile data, or a phone on Wi-Fi would measure the Wi-Fi.
                val network = cellular.network ?: throw IOException("no mobile data")
                conn = network.openConnection(target) as HttpURLConnection
                open.add(conn)
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                conn.setRequestProperty("Accept-Encoding", "identity")
                val code = conn.responseCode
                if (code in 400..499) {
                    // The server refuses: asking again only prolongs it.
                    onError("HTTP $code")
                    left -= url
                    continue
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                conn.inputStream.use { input ->
                    while (currentCoroutineContext().isActive && bytes.get() < limit) {
                        val n = input.read(buf)
                        if (n < 0) break
                        bytes.addAndGet(n.toLong())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!currentCoroutineContext().isActive) return
                onError(e.message?.take(60) ?: e.javaClass.simpleName)
                at++
                delay(500)
            } finally {
                conn?.let { open.remove(it); runCatching { it.disconnect() } }
            }
        }
    }

    // ── Modem ────────────────────────────────────────────────────────────

    /** Selects [sim] and reads its settings; null when they can't be read. */
    suspend fun read(sim: Int): Reading? = withContext(io) {
        runCatching { bind(sim) }.getOrNull()?.takeIf { it.state.ratMask.isNotEmpty() }
    }

    private fun bind(sim: Int): Reading {
        val resp = JsonStateParser.parseResponse(daemon.simSet(sim))
        if (!resp.ok) throw IOException(resp.error?.message ?: "SIM $sim")
        return Reading(sim, resp.simState ?: SimState(), resp.cellLockState ?: CellLockState())
    }

    /** Null when the modem took everything, else what it said. */
    suspend fun apply(sim: Int, state: SimState, m: ModemTraits): String? = withContext(io) {
        try {
            val target = BandValidator.validateSimState(state, m.hardware)
            val current = bind(sim).state
            val hasNr = m.hardware.nr.isNotEmpty()
            // The mode is part of what's tested, so a modem that can't set it fails the test.
            if (hasNr && !m.nrModeSettable && target.nrMode != current.nrMode) return@withContext "NR mode"
            val mode = nrModeCommand(target, current, hasNr, m.nrModeSettable)
            var error: String? = null
            for (cmd in bandCommands(target, current, hasNr, m.independentNr, mode)) {
                val resp = JsonStateParser.parseResponse(daemon.sendRequest(cmd))
                if (!resp.ok && error == null) error = resp.error?.message ?: cmd.optString("cmd")
            }
            delay(200)
            error
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, "apply failed", e)
            e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * Makes the LTE cell lock of the SIM selected last be [want] (empty = no
     * lock). Written only when it differs. Null when done, else what went wrong.
     */
    suspend fun lockLte(want: List<LteCellLockEntry>, have: List<LteCellLockEntry>): String? = withContext(io) {
        if (want.toSet() == have.toSet()) return@withContext null
        try {
            val resp = JsonStateParser.parseResponse(
                if (want.isEmpty()) daemon.lteCellLockClear()
                // One command holds one EARFCN; the app never sets more than that.
                else want.first().earfcn.let { e -> daemon.lteCellLockMultiPciSet(e, want.filter { it.earfcn == e }.map { it.pci }) }
            )
            if (resp.ok) null else resp.error?.message ?: "cell lock"
        } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
    }

    /** On disk before the modem changes, hence commit(). */
    suspend fun save(original: Reading) = withContext(io) {
        val lock = original.locks.lte.locks.joinToString(";") { "${it.earfcn}:${it.pci}" }
        prefs.edit().putString(key(original.sim), SimStateCodec.encode(original.state)).putString(lockKey(original.sim), lock).apply {
            // A lock that can't be set again from its reading is never taken off, so it isn't saved either.
            val nr = NrLockCodec.encode(original.locks.nr)
            if (nr == null) remove(nrLockKey(original.sim)) else putString(nrLockKey(original.sim), nr)
        }.commit()
    }

    /** False when the settings aren't back; they are then kept for [restoreInterrupted]. */
    suspend fun restore(sim: Int, m: ModemTraits): Boolean = withContext(NonCancellable) {
        val original = prefs.getString(key(sim), null)?.let(SimStateCodec::decode)
        if (original == null) { forget(sim); return@withContext true }
        // Absent in a save by an older build, which never touched the lock.
        val lock = prefs.getString(lockKey(sim), null)?.split(';')?.mapNotNull { e ->
            val (earfcn, pci) = e.split(':').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 } ?: return@mapNotNull null
            LteCellLockEntry(pci = pci, earfcn = earfcn)
        }
        val nrLock = prefs.getString(nrLockKey(sim), null)
        repeat(3) { attempt ->
            // The locks first: with them on, the bands may have no cell to use.
            val was = read(sim)
            var error = was?.let { now -> lock?.let { lockLte(it, now.locks.lte.locks) } }
            val nrWrong = nrLock != null && was != null && NrLockCodec.encode(was.locks.nr) != nrLock
            if (nrWrong) error = lockNr(null, was!!.locks.nr) ?: error
            error = apply(sim, original, m) ?: error
            if (nrWrong && nrLock!!.isNotEmpty()) error = setNrLock(nrLock) ?: error
            val now = read(sim)
            now?.let(::publish)
            if (error == null && now != null && (nrLock == null || NrLockCodec.encode(now.locks.nr) == nrLock) && (lock == null || now.locks.lte.locks.toSet() == lock.toSet()) &&
                sameSettings(BandValidator.validateSimState(now.state, m.hardware), BandValidator.validateSimState(original, m.hardware), m.independentNr)
            ) {
                forget(sim)
                AppLog.i(TAG, "SIM $sim: settings put back")
                return@withContext true
            }
            AppLog.w(TAG, "SIM $sim: restore attempt ${attempt + 1} failed ($error)")
            delay(1000)
        }
        _interrupted.update { it + sim }
        false
    }

    /**
     * Opens everything on [sim] and removes its cell locks, then has the phone
     * search again. Null when done, else what went wrong.
     */
    suspend fun openAll(sim: Int, m: ModemTraits, bands: SimBandFilter): String? {
        val now = read(sim) ?: return "SIM $sim"
        var error = lockLte(emptyList(), now.locks.lte.locks)
        if (now.locks.nr.active) error = withContext(io) {
            runCatching { JsonStateParser.parseResponse(daemon.nrCellLockClear()) }
                .fold({ r -> if (r.ok) null else r.error?.message ?: "cell lock" }, { it.message ?: "cell lock" })
        } ?: error
        error = apply(sim, presetState(AggregationPreset.AUTO, now.state, bands, m.independentNr), m) ?: error
        rememberMain(sim, null)
        if (error == null) lookAround(sim, m)
        read(sim)?.let(::publish)
        return error
    }

    /**
     * Makes the phone leave the LTE band it's on and choose again. Opening the
     * bands doesn't do that: a phone moved to B3 by a lock stays there, and
     * while connected it reports only that frequency, as if the others were
     * still off. So the current band is taken away for a moment.
     */
    suspend fun lookAround(sim: Int, m: ModemTraits) {
        val on = sampler(sim)?.let(::primaryLteBand)
        if (on == null) { findSignal(sim, patienceMs = 6_000); return }
        val now = read(sim) ?: return
        val others = now.state.lteBands - on
        // Pinned on purpose, or nowhere else to go.
        if (now.locks.lte.locks.isNotEmpty() || others.isEmpty() || on !in now.state.lteBands) return
        save(now)
        try {
            if (apply(sim, now.state.copy(lteBands = others), m) == null) {
                val t0 = nanos()
                while (elapsedMs(t0) < LOOK_AROUND_MS) {
                    delay(500)
                    val band = sampler(sim)?.let(::primaryLteBand)
                    if (band != null && band != on) break
                }
            }
        } finally {
            restore(sim, m)
        }
    }

    /** After tests: a new search if they left the phone on another LTE band than [before]. */
    suspend fun returnFrom(sim: Int, m: ModemTraits, before: Int?) {
        delay(2000)
        val on = sampler(sim)?.let(::primaryLteBand)
        val cell = sampler(sim)?.let(::primaryLteCell)
        val locks = read(sim)?.locks?.lte?.locks.orEmpty()
        // A lock that was put back is only followed when the phone next picks a cell.
        if (cell != null && locks.isNotEmpty() && locks.none { it.earfcn == cell.earfcn && it.pci == cell.pci }) return reconnect(sim)
        if (before != null && on == null) findSignal(sim, patienceMs = 15_000)
        else if (before != null && on != before) lookAround(sim, m)
    }

    /**
     * For a phone without 4G or 5G after its locks came off. A modem that has
     * searched in vain for a while searches again only now and then, however
     * many bands it has just been given back. So it gets [patienceMs] to do it
     * by itself, then the radio is restarted, which searches at once.
     * Returns whether there is 4G or 5G.
     */
    suspend fun findSignal(sim: Int, patienceMs: Long): Boolean {
        suspend fun back(ms: Long): Boolean {
            val t0 = nanos()
            do {
                if (sampler(sim)?.mode in DATA_MODES) return true
                delay(500)
            } while (elapsedMs(t0) < ms)
            return false
        }
        if (back(patienceMs)) return true
        if (!simReady(sim) || inCall()) return false
        AppLog.i(TAG, "SIM $sim: no signal")
        // Without signal there is nothing to share.
        return restartRadio(sparingHotspot = false) && back(45_000)
    }

    /** Lets go of the connection and makes it anew; no setting changes. */
    suspend fun reconnect(sim: Int) { withContext(io) { runCatching { bind(sim); daemon.reattach() } } }

    /** What [moveTo] came to: whether the phone is on the cell, and the one it is on. [call] = not tried, because of a call. */
    class Moved(val held: Boolean, val on: LteCell?, val call: Boolean = false)

    /**
     * Gets the phone onto the LTE cell it has just been locked to. The lock is
     * stored at once but only looked at when the phone next picks a cell, so a
     * connected phone stays where it is (seen: locked to PCI 394, serving on
     * PCI 256). It is given a moment, then a new attach, then its current band
     * is taken away briefly, which leaves it nothing but to choose again.
     * Some modems still go back to the old cell after all that, and only read
     * the lock when they start: [restart] allows that ([restartRadio]), for a
     * lock the user set, not for each of a test's. A phone that settles on
     * another cell after that doesn't follow the lock, and nothing below would
     * change its mind: no point in waiting longer.
     * Never on the word of the reply alone: the modem may not follow the lock.
     */
    suspend fun moveTo(sim: Int, want: LteCellLockEntry, m: ModemTraits, restart: Boolean = false, /** Locked as well, so as good. */ backups: List<Int> = emptyList()): Moved {
        fun wanted(c: LteCell?) = c != null && c.earfcn == want.earfcn && (c.pci == want.pci || c.pci in backups)
        var on: LteCell? = null
        var settled = false
        suspend fun there(ms: Long, settledMs: Long = Long.MAX_VALUE): Boolean {
            val t0 = nanos()
            var other: Pair<Int, Int>? = null
            var since = t0
            do {
                on = sampler(sim)?.let(::primaryLteCell)
                val cell = on?.let { it.earfcn to it.pci }
                if (cell != other) { other = cell; since = nanos() }
                if (cell != null && !wanted(on) && elapsedMs(since) >= settledMs) { settled = true; return false }
                if (wanted(on)) {
                    // Twice in a row: a handover back can follow at once.
                    delay(1000)
                    on = sampler(sim)?.let(::primaryLteCell) ?: on
                    if (wanted(on)) return true
                }
                delay(500)
            } while (elapsedMs(t0) < ms)
            return false
        }
        // Every look is another 2 s for a phone that needs the restart anyway.
        if (there(if (restart) 2_000 else 3_000)) return Moved(true, on)
        if (inCall()) return Moved(false, on, call = true)
        if (restart) {
            if (restartRadio(sparingHotspot = true) && there(25_000, settledMs = 5_000)) return Moved(true, on)
            if (settled) {
                AppLog.w(TAG, "SIM $sim: locked to $want but settled on $on")
                return Moved(false, on)
            }
        } else {
            withContext(io) { runCatching { bind(sim); daemon.reattach() } }
            if (there(7_000)) return Moved(true, on)
        }

        val reading = read(sim)
        val now = reading?.state
        val band = on?.band
        if (now != null && band != null) {
            // Every other band the modem has, if this one is all that's allowed.
            val others = (now.lteBands - band).ifEmpty { m.hardware.lte - band }
            // Saved like a test's, in case the app is closed in these seconds; during a test the original is.
            val mine = !prefs.contains(key(sim))
            if (mine) save(reading)
            try {
                if (others.isNotEmpty() && apply(sim, now.copy(lteBands = others), m) == null) delay(3_000)
            } finally {
                withContext(NonCancellable) {
                    if (mine) restore(sim, m) else if (apply(sim, now, m) != null) apply(sim, now, m)
                }
            }
            if (there(10_000)) return Moved(true, on)
        }
        AppLog.w(TAG, "SIM $sim: locked to $want but serving on $on")
        return Moved(false, on)
    }

    /**
     * Sets [state] and locks [lte] and [nr], in place of any lock in [now].
     * Empty [lte] = the 4G lock stays as it is. Null when done, else what went wrong.
     */
    suspend fun setCells(sim: Int, m: ModemTraits, state: SimState, lte: List<LteCellLockEntry>, nr: PlanCell?, now: Reading): String? {
        val locks = now.locks.lte.locks
        val same = locks.toSet() == lte.toSet()
        // Old locks first: they may be on bands that [state] leaves out.
        if (lte.isNotEmpty() && locks.isNotEmpty() && !same) lockLte(emptyList(), locks)?.let { return it }
        lockNr(null, now.locks.nr)?.let { return it }
        apply(sim, state, m)?.let { return it }
        if (lte.isNotEmpty() && !same) lockLte(lte, emptyList())?.let { return it }
        return nr?.let { lockNr(it, NrCellLockState()) }
    }

    /** Main cells the app locked for a choice of bands, so that choosing others later can release them. */
    data class Mains(/** The primary first, then its backups. */ val lte: List<LteCellLockEntry> = emptyList(), val nrArfcn: Long? = null)

    fun mains(sim: Int) = Mains(
        prefs.getString(mainKey(sim), null)?.split(':')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size >= 2 }?.let { n -> n.drop(1).map { LteCellLockEntry(pci = it, earfcn = n[0]) } }.orEmpty(),
        prefs.getLong(nrMainKey(sim), 0L).takeIf { it > 0 }
    )

    fun rememberMains(sim: Int, m: Mains) = prefs.edit().apply {
        if (m.lte.isEmpty()) remove(mainKey(sim)) else putString(mainKey(sim), (listOf(m.lte[0].earfcn) + m.lte.map { it.pci }).joinToString(":"))
        if (m.nrArfcn == null) remove(nrMainKey(sim)) else putLong(nrMainKey(sim), m.nrArfcn)
    }.apply()

    fun rememberMain(sim: Int, cell: LteCellLockEntry?) = rememberMains(sim, Mains(listOfNotNull(cell)))

    /** Locks NR to [want], the cell if its PCI is known and else the frequency; null removes a lock in [have]. */
    suspend fun lockNr(want: PlanCell?, have: NrCellLockState): String? {
        if (want == null && !have.active) return null
        return sendNr {
            val scs = want?.scsKhz ?: 30
            when {
                want == null -> daemon.nrCellLockClear()
                want.pci != null && want.band != null -> daemon.nrCellLockPciSet(want.channel.toInt(), want.pci, scs, want.band)
                else -> daemon.nrCellLockArfcnSet(want.channel.toInt(), scs)
            }
        }
    }

    /** Sets the lock [NrLockCodec] wrote down. */
    private suspend fun setNrLock(text: String): String? {
        val n = text.split(' ').drop(1).mapNotNull { it.toIntOrNull() }
        return sendNr { if (n.size == 4) daemon.nrCellLockPciSet(n[0], n[1], n[2], n[3]) else daemon.nrCellLockArfcnSet(n[0], n[1]) }
    }

    private suspend fun sendNr(send: () -> org.json.JSONObject): String? = withContext(io) {
        try {
            val r = JsonStateParser.parseResponse(send())
            if (r.ok) null else r.error?.message ?: "5G cell lock"
        } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
    }

    /**
     * Releases that lock, if it is still the one in place. It belongs to the
     * combination, so it goes when other bands are applied; a lock the user set
     * on the Cell-Lock page is left alone.
     */
    suspend fun dropMain(sim: Int) {
        val (lte, nr) = mains(sim)
        if (lte.isEmpty() && nr == null) return
        val now = read(sim) ?: return
        val error = unlockMains(sim, now)
        AppLog.i(TAG, "SIM $sim: chosen main cells released (4G $lte, 5G $nr)${error?.let { ", failed: $it" } ?: ""}")
        read(sim)?.let(::publish)
        if (error == null) rememberMain(sim, null)
    }

    /** The locks of [mains] that are in place in [now]. */
    fun holdsMains(sim: Int, now: Reading): Boolean = mains(sim).let { (lte, nr) ->
        (lte.isNotEmpty() && now.locks.lte.locks.toSet() == lte.toSet()) || (nr != null && heldNr(now) == nr)
    }

    private fun heldNr(now: Reading): Long? =
        now.locks.nr.takeIf { it.active }?.let { l -> (l.pciLock?.takeIf { it.arfcn > 0 }?.arfcn ?: l.arfcnLock?.firstOrNull()?.arfcn)?.toLong() }

    /** Takes those locks off, without forgetting them. */
    suspend fun unlockMains(sim: Int, now: Reading): String? {
        val (lte, nr) = mains(sim)
        var error: String? = null
        val locks = now.locks.lte.locks
        if (lte.isNotEmpty() && locks.toSet() == lte.toSet()) error = lockLte(emptyList(), locks)
        if (nr != null && heldNr(now) == nr) error = lockNr(null, now.locks.nr) ?: error
        return error
    }

    fun publish(r: Reading) { _changed.tryEmit(r) }

    fun forget(sim: Int) {
        prefs.edit().remove(key(sim)).remove(lockKey(sim)).remove(nrLockKey(sim)).apply()
        _interrupted.update { it - sim }
    }

    /** Off the main thread: closing a TLS socket writes to it, which Android refuses there. */
    suspend fun closeAll() = withContext(NonCancellable + io) {
        open.forEach { runCatching { it.disconnect() } }
        open.clear()
    }

    /** Mobile data, held up until [Cellular.stop]. */
    open fun cellular(): Cellular = Cellular().also { it.start() }

    /** Follows the mobile data network, which goes away and comes back as settings change. */
    open inner class Cellular : ConnectivityManager.NetworkCallback() {
        @Volatile private var offered: Network? = null
        @Volatile private var working: Network? = null
        /** Android keeps this app off the network it offered. */
        @Volatile var blocked = false
            private set

        /** The one that last got through, as long as it's there. */
        val network: Network? get() = candidates().let { c -> working?.takeIf { it in c } ?: c.firstOrNull() }
        fun use(n: Network) { working = n }

        /**
         * The mobile network Android offered, and the one the phone itself is
         * using if that is a mobile one too: with a VPN on, only that may get out.
         */
        fun candidates(): List<Network> = listOfNotNull(offered, runCatching {
            cm.activeNetwork?.takeIf { n ->
                cm.getNetworkCapabilities(n)?.let { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } == true
            }
        }.getOrNull()).distinct()

        open val up: Boolean get() = network != null

        open fun start() = cm.requestNetwork(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).build(), this
        )

        open fun stop() { runCatching { cm.unregisterNetworkCallback(this) } }

        override fun onAvailable(n: Network) { offered = n }
        override fun onLost(n: Network) { if (offered == n) offered = null }
        override fun onBlockedStatusChanged(n: Network, b: Boolean) {
            if (b != blocked) AppLog.i(TAG, "mobile data ${if (b) "blocked" else "allowed"} for the app")
            blocked = b
        }
    }

    companion object {
        private const val TAG = "SpeedEngine"
        /**
         * Hosting companies' speed-test files, from near Saudi Arabia outwards.
         * About 1 GB each, so a test takes a few requests, not hundreds.
         */
        val SERVERS = listOf(
            "https://speedtest.dx1.bamboozle.me/1gb.bin", // Dubai
            "https://bom-in-ping.vultr.com/vultr.com.1000MB.bin", // Mumbai
            "https://del-in-ping.vultr.com/vultr.com.1000MB.bin", // Delhi
            "https://fra-de-ping.vultr.com/vultr.com.1000MB.bin", // Frankfurt
            "https://proof.ovh.net/files/1Gb.dat" // France
        )
        /** Tiny pages that answer 204 and nothing else (what phones use to test a connection). */
        private val CHECKS = listOf("http://connectivitycheck.gstatic.com/generate_204", "http://cp.cloudflare.com/generate_204")
        /** How long to wait for mobile data, and when to connect again meanwhile. */
        private const val DATA_MS = 40_000L
        private const val NUDGE_MS = 12_000L
        private const val FIRST_BYTE_MS = 15_000L
        private const val MIN_BYTES = 1_000_000L
        private const val PROBE_BYTES = 10_000_000L
        private const val PROBE_MS = 4_000L
        /** What choosing servers can use on top of the tests. */
        const val PROBE_TOTAL_MB = 50
        private const val STREAMS = 6
        private const val SETTLE_MS = 4_000L
        private const val LOOK_AROUND_MS = 10_000L
        private const val MEASURE_MS = 12_000L
        val DATA_MODES = setOf(ServiceMode.LTE, ServiceMode.NR_NSA, ServiceMode.NR_SA)

        private fun key(sim: Int) = "original_sim$sim"
        private fun nrMainKey(sim: Int) = "nr_main_sim$sim"
        private fun mainKey(sim: Int) = "main_cell_sim$sim"
        private fun nrLockKey(sim: Int) = "original_nr_lock_sim$sim"
        private fun lockKey(sim: Int) = "original_lock_sim$sim"
    }
}

/** An NR cell lock as text, to set it again later: "pci ARFCN PCI SCS BAND" or "arfcn ARFCN SCS". */
internal object NrLockCodec {
    /** "" = no lock; null = one that a reading doesn't give in full (several cells, gNBs). */
    fun encode(l: NrCellLockState): String? {
        if (!l.active) return ""
        if (l.type == "multi_pci" || l.type == "gnb_allowlist" || l.multiPciLock) return null
        l.pciLock?.takeIf { it.arfcn > 0 && l.type != "arfcn" }?.let { p -> return p.bands.singleOrNull()?.let { "pci ${p.arfcn} ${p.pci} ${p.scsKhz} $it" } }
        return l.arfcnLock?.filter { it.arfcn > 0 }?.singleOrNull()?.let { "arfcn ${it.arfcn} ${it.scsKhz}" }
    }
}

/** Do two readings hold the same settings? One NR mask ([independentNr] false) is compared once. */
internal fun sameSettings(a: SimState, b: SimState, independentNr: Boolean): Boolean =
    a.ratMask == b.ratMask && a.gsmBands == b.gsmBands && a.wcdmaBands == b.wcdmaBands && a.lteBands == b.lteBands &&
        a.nrNsaBands == b.nrNsaBands && (!independentNr || a.nrSaBands == b.nrSaBands) &&
        (a.nrMode == b.nrMode || a.nrMode == NrMode.UNKNOWN || b.nrMode == NrMode.UNKNOWN)

/** Mbps from the first to the last of [samples] (nanoseconds, cumulative bytes). */
internal fun rateMbps(samples: List<Pair<Long, Long>>): Double {
    if (samples.size < 2) return 0.0
    val (t0, b0) = samples.first()
    val (t1, b1) = samples.last()
    return if (t1 <= t0) 0.0 else (b1 - b0) * 8_000.0 / (t1 - t0)
}

/**
 * The speed that lasts: the average from the moment the download is up to pace.
 * The first two seconds after the first data, or a third of a shorter run, don't
 * count: there the connection still speeds up and the network adds carriers.
 * Dips after that do count. The best two seconds of a run, as it was before,
 * said 112 Mbps where a speed test then got 18.
 */
internal fun steadyMbps(samples: List<Pair<Long, Long>>): Double {
    val run = samples.drop((samples.indexOfLast { it.second == 0L }).coerceAtLeast(0))
    if (run.size < 2) return 0.0
    val start = run.first().first
    val skip = minOf(2_000_000_000L, (run.last().first - start) / 3)
    return rateMbps(run.dropWhile { it.first - start < skip }.takeIf { it.size > 1 } ?: run)
}
