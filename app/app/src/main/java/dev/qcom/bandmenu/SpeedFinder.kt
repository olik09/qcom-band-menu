package dev.qcom.bandmenu

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import dev.qcom.bandmenu.network.NetworkMonitor
import dev.qcom.bandmenu.network.ServiceMode
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Applies each aggregation preset in turn, measures a download over mobile
 * data and notes which carriers were in use, then puts the modem back as it
 * was. The first test is the user's own settings, so the others have something
 * to beat. Cell and PLMN locks are left alone throughout.
 *
 * The original settings are saved before the first change and cleared once they
 * are back, so a run the system kills can still be undone ([interrupted]).
 */
class SpeedFinder(
    context: Context,
    private val daemon: DaemonManager,
    private val monitor: NetworkMonitor,
    private val modemLock: Mutex,
    private val scope: CoroutineScope
) {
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
        val detail: String? = null
    )

    enum class RunError { DATA_OFF, NO_SERVER, READ_FAILED, RESTORE_FAILED }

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
        val sim: Int, val hardware: HardwareBands, val bands: SimBandFilter,
        val independentNr: Boolean, val nrModeSettable: Boolean,
        /** Blank = use [SERVERS]. */
        val url: String, val megabytes: Int
    )

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val prefs = context.getSharedPreferences("speed_finder", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val _restored = MutableSharedFlow<Pair<Int, SimState>>(extraBufferCapacity = 4)
    /** SIM and settings as read back after a run put them back. */
    val restored: SharedFlow<Pair<Int, SimState>> = _restored
    private val _interrupted = MutableStateFlow((1..2).filter { prefs.contains(key(it)) }.toSet())
    /** SIMs whose settings an earlier run never got to put back. */
    val interrupted: StateFlow<Set<Int>> = _interrupted

    private var job: Job? = null
    private val open = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    /** The user's own download address; blank = automatic. */
    var url: String
        // The first builds saved their only server, which soon refuses with HTTP 429.
        get() = prefs.getString("url", null)?.takeIf { "speed.cloudflare.com" !in it }.orEmpty()
        set(v) = prefs.edit().putString("url", v).apply()

    fun start(r: Request) {
        if (job?.isActive == true || r.sim in _interrupted.value) return
        val plan = listOf<AggregationPreset?>(null) + availablePresets(r.hardware, r.bands)
        _state.value = State(sim = r.sim, stage = Stage.CHOOSING, plan = plan)
        job = scope.launch {
            try {
                // Held for the whole run: nothing else may move the modem between tests.
                modemLock.withLock { run(r, plan) }
            } finally {
                _state.update { it.copy(stage = Stage.DONE, liveMbps = 0.0) }
            }
        }
    }

    /** Ends the run; the original settings are still put back. */
    fun stop() {
        job?.cancel()
        scope.launch { closeAll() }
    }

    /** Back to the setup page. */
    fun clear() { if (!_state.value.running) _state.value = State() }

    /** Nothing left to put back: the modem was taken to stock instead. */
    fun forgetInterrupted() { _interrupted.value.forEach(::forget) }

    /** Puts back what an interrupted run left behind. */
    fun restoreInterrupted(sim: Int, hardware: HardwareBands, independentNr: Boolean, nrModeSettable: Boolean) {
        if (job?.isActive == true) return
        val saved = prefs.getString(key(sim), null)?.let(SimStateCodec::decode)
        if (saved == null) { forget(sim); return }
        job = scope.launch {
            modemLock.withLock { restore(sim, saved, hardware, independentNr, nrModeSettable) }
        }
    }

    private suspend fun run(r: Request, plan: List<AggregationPreset?>) {
        if (!dataEnabled()) {
            _state.update { it.copy(error = RunError.DATA_OFF) }
            return
        }
        val original = withContext(Dispatchers.IO) { runCatching { bind(r.sim) }.getOrNull() }
            ?.takeIf { it.ratMask.isNotEmpty() }
        if (original == null) {
            _state.update { it.copy(error = RunError.READ_FAILED) }
            return
        }
        _state.update { it.copy(original = original) }
        val cellular = Cellular().also { it.start() }
        val servers = try { chooseServers(r.url, cellular) } catch (e: CancellationException) { cellular.stop(); throw e }
        if (servers.isEmpty()) {
            // Nothing has been changed yet, so there is nothing to put back.
            cellular.stop()
            _state.update { it.copy(error = RunError.NO_SERVER) }
            return
        }
        // A preset that is what the user already has would be the same test twice.
        val tests = plan.filter {
            it == null || BandValidator.validateSimState(presetState(it, original, r.bands, r.independentNr), r.hardware) != original
        }
        _state.update { it.copy(servers = servers.map { s -> URL(s).host }, plan = tests) }
        try {
            // commit(), not apply(): it must be on disk before the modem changes.
            withContext(Dispatchers.IO) { prefs.edit().putString(key(r.sim), SimStateCodec.encode(original)).commit() }
            for (preset in tests) {
                val result = test(r, servers, preset, original, cellular)
                AppLog.i(TAG, "SIM ${r.sim} ${preset ?: "current"}: $result")
                _state.update { it.copy(results = it.results + result, liveMbps = 0.0) }
            }
            // Going first, the user's settings meet whatever state the connection was
            // in: one run had no data there, then the same bands worked a minute later.
            // So a failure is tried again on a fresh registration before it's believed.
            if (_state.value.results.firstOrNull()?.failure != null) {
                _state.update { it.copy(retesting = true) }
                stage(Stage.APPLYING)
                apply(r.sim, original, r.hardware, r.independentNr, r.nrModeSettable)
                val again = test(r, servers, null, original, cellular, settle = true)
                AppLog.i(TAG, "SIM ${r.sim} current, again: $again")
                _state.update { it.copy(results = listOf(again) + it.results.drop(1), liveMbps = 0.0) }
            }
        } finally {
            cellular.stop()
            closeAll()
            withContext(NonCancellable) {
                _state.update { it.copy(stage = Stage.RESTORING, liveMbps = 0.0, retesting = false) }
                restore(r.sim, original, r.hardware, r.independentNr, r.nrModeSettable)
            }
        }
    }

    /**
     * The servers to measure against, fastest first: the user's own if it
     * answers, else those of [SERVERS] that do. All are used at once, so each
     * sees only a connection or two per test: one alone took the first test and
     * then stopped answering. Runs before any setting has been changed.
     */
    private suspend fun chooseServers(own: String, cellular: Cellular): List<String> {
        val t0 = System.nanoTime()
        while (cellular.network == null || !online(cellular)) {
            if (elapsedMs(t0) > 20_000) { _state.update { it.copy(detail = "no mobile data") }; return emptyList() }
            delay(500)
        }
        val working = mutableListOf<Pair<String, Double>>()
        for (url in if (own.isBlank()) SERVERS else listOf(own)) {
            val (mbps, error) = probe(url, cellular)
            AppLog.i(TAG, "server ${URL(url).host}: ${error ?: "${mbps.toInt()} Mbps"}")
            if (error != null) _state.update { it.copy(detail = "${URL(url).host}: $error") }
            else working += url to mbps
        }
        return working.sortedByDescending { it.second }.map { it.first }
    }

    /** Whether mobile data really gets through, whatever the download servers do. */
    private suspend fun online(cellular: Cellular): Boolean = withContext(Dispatchers.IO) {
        CHECKS.any { url ->
            var conn: HttpURLConnection? = null
            try {
                conn = cellular.network?.openConnection(URL(url)) as? HttpURLConnection ?: return@any false
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                conn.useCaches = false
                conn.responseCode == 204
            } catch (_: Exception) { false } finally { runCatching { conn?.disconnect() } }
        }
    }

    /** A short download: its speed, or why it failed. */
    private suspend fun probe(url: String, cellular: Cellular): Pair<Double, String?> = coroutineScope {
        val bytes = AtomicLong()
        val lastError = arrayOfNulls<String>(1)
        val t0 = System.nanoTime()
        val workers = List(2) { launch(Dispatchers.IO) { stream(listOf(url), 0, cellular, bytes, PROBE_BYTES) { lastError[0] = it } } }
        while (elapsedMs(t0) < PROBE_MS && bytes.get() < PROBE_BYTES && workers.any { it.isActive }) delay(50)
        val mbps = bytes.get() * 8_000.0 / (System.nanoTime() - t0)
        workers.forEach { it.cancel() }
        closeAll()
        mbps to if (bytes.get() == 0L) lastError[0] ?: "timeout" else null
    }

    private suspend fun test(r: Request, servers: List<String>, preset: AggregationPreset?, original: SimState, cellular: Cellular, settle: Boolean = preset != null): Result {
        stage(Stage.APPLYING)
        if (preset != null) {
            val target = presetState(preset, original, r.bands, r.independentNr)
            val error = apply(r.sim, target, r.hardware, r.independentNr, r.nrModeSettable)
            if (error != null) return Result(preset, failure = Failure.REJECTED, detail = error)
        }
        stage(Stage.WAITING)
        if (!waitForData(r.sim, preset, cellular, settle))
            return Result(preset, failure = Failure.NO_SERVICE)
        stage(Stage.MEASURING)
        val first = measure(r, servers, preset, cellular)
        if (first.failure == null) return first
        // Once more before blaming the setting: a connection can stall for a moment.
        stage(Stage.WAITING)
        delay(3000)
        if (!waitForData(r.sim, preset, cellular, settle = false)) return Result(preset, failure = Failure.NO_SERVICE)
        stage(Stage.MEASURING)
        return measure(r, servers, preset, cellular)
    }

    /**
     * Waits for LTE or NR service with mobile data up. The preset's own mode
     * gets a little longer, except the NR leg of NSA: that comes with traffic.
     */
    private suspend fun waitForData(sim: Int, preset: AggregationPreset?, cellular: Cellular, settle: Boolean): Boolean {
        // The old registration still reads as service right after the write.
        if (settle) delay(SETTLE_MS)
        val t0 = System.nanoTime()
        while (elapsedMs(t0) < SERVICE_TIMEOUT_MS) {
            val mode = monitor.sample(sim)?.mode
            val up = mode in DATA_MODES && cellular.network != null
            val wanted = when (preset) {
                AggregationPreset.NR -> mode == ServiceMode.NR_SA
                AggregationPreset.LTE_NR, AggregationPreset.LTE_NR_MID -> mode == ServiceMode.LTE || mode == ServiceMode.NR_NSA
                AggregationPreset.LTE, AggregationPreset.LTE_MID -> mode == ServiceMode.LTE
                else -> true
            }
            // Registered isn't enough: right after a change data can still be dead.
            if (up && (wanted || elapsedMs(t0) > PREFERRED_MODE_MS) && online(cellular)) return true
            delay(500)
        }
        return false
    }

    private suspend fun measure(r: Request, servers: List<String>, preset: AggregationPreset?, cellular: Cellular): Result = coroutineScope {
        val limit = r.megabytes * 1_000_000L
        val bytes = AtomicLong()
        val lastError = arrayOfNulls<String>(1)
        val workers = List(STREAMS) { i -> launch(Dispatchers.IO) { stream(servers, i, cellular, bytes, limit) { lastError[0] = it } } }
        // The carriers under load: idle, the network drops the secondary ones.
        var best: Pair<ServiceMode, Aggregate?>? = null
        val watcher = launch {
            while (isActive) {
                monitor.sample(r.sim)?.takeIf { it.mode in DATA_MODES }?.let { s ->
                    val now = s.mode to aggregateOf(s)
                    if (best == null || rank(now) > rank(best!!)) best = now
                }
                delay(300)
            }
        }
        val t0 = System.nanoTime()
        val samples = mutableListOf(0L to 0L)
        // The time counts from the first data, not from the first connection attempt.
        var dataAt = 0L
        while (bytes.get() < limit && workers.any { it.isActive }) {
            if (dataAt == 0L) { if (elapsedMs(t0) > FIRST_BYTE_MS) break } else if (elapsedMs(dataAt) > MEASURE_MS) break
            delay(200)
            if (dataAt == 0L && bytes.get() > 0) dataAt = System.nanoTime()
            samples += (System.nanoTime() - t0) to bytes.get()
            _state.update { it.copy(liveMbps = rateMbps(samples.takeLast(6))) }
        }
        workers.forEach { it.cancel() }
        // A blocked read doesn't see the cancel; closing the socket ends it.
        closeAll()
        // A fast link can reach the limit before the watcher's first reading.
        if (best == null) delay(700)
        watcher.cancel()
        val mode = best?.first
        val reached = when (preset) {
            AggregationPreset.LTE_NR, AggregationPreset.LTE_NR_MID -> mode == ServiceMode.NR_NSA
            AggregationPreset.NR -> mode == ServiceMode.NR_SA
            AggregationPreset.LTE, AggregationPreset.LTE_MID -> mode == ServiceMode.LTE
            else -> true
        }
        // A trickle that died isn't a speed.
        if (bytes.get() < MIN_BYTES) Result(preset, aggregate = best?.second, mode = mode, reached = reached, failure = Failure.DOWNLOAD, detail = lastError[0] ?: "timeout")
        else Result(preset, steadyMbps(samples), best?.second, mode, reached)
    }

    private fun rank(v: Pair<ServiceMode, Aggregate?>) =
        // The NR leg first (an NSA round before it is added reads as LTE), then width.
        (if (v.first == ServiceMode.LTE) 0.0 else 1e6) + (v.second?.let { it.carriers * 1e3 + it.mhz } ?: 0.0)

    /**
     * One download stream: request after request until cancelled or [limit] is
     * reached in all. It starts on server number [first] and moves to the next
     * whenever one fails; one that refuses (HTTP 4xx) isn't asked again.
     */
    private suspend fun stream(servers: List<String>, first: Int, cellular: Cellular, bytes: AtomicLong, limit: Long, onError: (String) -> Unit) {
        val buf = ByteArray(64 * 1024)
        val left = servers.toMutableList()
        var at = first
        while (currentCoroutineContext().isActive && bytes.get() < limit && left.isNotEmpty()) {
            val url = left[at % left.size]
            var conn: HttpURLConnection? = null
            try {
                val sep = if ('?' in url) '&' else '?'
                val target = URL("$url${sep}run=${System.nanoTime()}_${Random.nextInt(32768)}")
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

    /** Selects [sim] and returns its settings. Blocking. */
    private fun bind(sim: Int): SimState? {
        val resp = JsonStateParser.parseResponse(daemon.simSet(sim))
        if (!resp.ok) throw IOException(resp.error?.message ?: "SIM $sim")
        return resp.simState
    }

    /** Null when the modem took everything, else what it said. */
    private suspend fun apply(sim: Int, state: SimState, hw: HardwareBands, independentNr: Boolean, modeSettable: Boolean): String? =
        withContext(Dispatchers.IO) {
            try {
                val target = BandValidator.validateSimState(state, hw)
                val current = bind(sim)
                val hasNr = hw.nr.isNotEmpty()
                // The mode is part of what's tested, so a modem that can't set it fails the test.
                if (hasNr && !modeSettable && target.nrMode != current?.nrMode) return@withContext "NR mode"
                val mode = nrModeCommand(target, current, hasNr, modeSettable)
                var error: String? = null
                for (cmd in bandCommands(target, current, hasNr, independentNr, mode)) {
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

    private suspend fun restore(sim: Int, original: SimState, hw: HardwareBands, independentNr: Boolean, modeSettable: Boolean) {
        repeat(3) { attempt ->
            val error = apply(sim, original, hw, independentNr, modeSettable)
            val now = withContext(Dispatchers.IO) { runCatching { bind(sim) }.getOrNull() }
            if (error == null && now != null && sameSettings(BandValidator.validateSimState(now, hw), BandValidator.validateSimState(original, hw), independentNr)) {
                forget(sim)
                _restored.tryEmit(sim to now)
                AppLog.i(TAG, "SIM $sim: settings put back")
                return
            }
            AppLog.w(TAG, "SIM $sim: restore attempt ${attempt + 1} failed ($error)")
            now?.let { _restored.tryEmit(sim to it) }
            delay(1000)
        }
        // Kept on disk, so the Bands page can offer it again.
        _interrupted.update { it + sim }
        _state.update { it.copy(error = RunError.RESTORE_FAILED) }
    }

    private fun forget(sim: Int) {
        prefs.edit().remove(key(sim)).apply()
        _interrupted.update { it - sim }
    }

    /** The mobile data switch; true when it can't be read. */
    private fun dataEnabled(): Boolean = runCatching { telephony.isDataEnabled }.getOrDefault(true)

    private fun stage(s: Stage) = _state.update { it.copy(stage = s) }

    /** Off the main thread: closing a TLS socket writes to it, which Android refuses there. */
    private suspend fun closeAll() = withContext(NonCancellable + Dispatchers.IO) {
        open.forEach { runCatching { it.disconnect() } }
        open.clear()
    }

    /** Follows the mobile data network, which goes away and comes back as settings change. */
    private inner class Cellular : ConnectivityManager.NetworkCallback() {
        @Volatile var network: Network? = null
            private set

        fun start() = cm.requestNetwork(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).build(), this
        )

        fun stop() { runCatching { cm.unregisterNetworkCallback(this) } }

        override fun onAvailable(n: Network) { network = n }
        override fun onLost(n: Network) { if (network == n) network = null }
    }

    companion object {
        private const val TAG = "SpeedFinder"
        /**
         * Hosting companies' speed-test files, from near Saudi Arabia outwards.
         * About 1 GB each, so a test takes a few requests, not hundreds.
         */
        private val SERVERS = listOf(
            "https://speedtest.dx1.bamboozle.me/1gb.bin", // Dubai
            "https://bom-in-ping.vultr.com/vultr.com.1000MB.bin", // Mumbai
            "https://del-in-ping.vultr.com/vultr.com.1000MB.bin", // Delhi
            "https://fra-de-ping.vultr.com/vultr.com.1000MB.bin", // Frankfurt
            "https://proof.ovh.net/files/1Gb.dat" // France
        )
        /** Tiny pages that answer 204 and nothing else (what phones use to test a connection). */
        private val CHECKS = listOf("http://connectivitycheck.gstatic.com/generate_204", "http://cp.cloudflare.com/generate_204")
        private const val FIRST_BYTE_MS = 15_000L
        private const val MIN_BYTES = 1_000_000L
        private const val PROBE_BYTES = 10_000_000L
        private const val PROBE_MS = 4_000L
        /** What choosing a server can use on top of the tests. */
        const val PROBE_TOTAL_MB = 50
        val DATA_CHOICES_MB = listOf(100, 300, 1000)
        private const val STREAMS = 6
        private const val SETTLE_MS = 4_000L
        private const val SERVICE_TIMEOUT_MS = 45_000L
        private const val PREFERRED_MODE_MS = 20_000L
        private const val MEASURE_MS = 12_000L
        private val DATA_MODES = setOf(ServiceMode.LTE, ServiceMode.NR_NSA, ServiceMode.NR_SA)

        private fun key(sim: Int) = "original_sim$sim"
        private fun elapsedMs(t0: Long) = (System.nanoTime() - t0) / 1_000_000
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
 * The speed once the download is up to pace: the best stretch of about two
 * seconds, so the slow start and the moment a carrier joins don't count
 * against a setting. A run shorter than that is measured whole.
 */
internal fun steadyMbps(samples: List<Pair<Long, Long>>, windowNanos: Long = 2_000_000_000L): Double {
    if (samples.size < 2) return 0.0
    if (samples.last().first - samples.first().first <= windowNanos) return rateMbps(samples)
    var best = 0.0
    var start = 0
    for (end in samples.indices) {
        while (start + 1 < end && samples[end].first - samples[start + 1].first >= windowNanos) start++
        if (samples[end].first - samples[start].first >= windowNanos)
            best = maxOf(best, rateMbps(listOf(samples[start], samples[end])))
    }
    return best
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
