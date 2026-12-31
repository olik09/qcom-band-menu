package dev.qcom.bandmenu

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import dev.qcom.bandmenu.network.DiagClient
import dev.qcom.bandmenu.network.NetworkMonitor
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.SimSlotStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The switch, and the SIMs being watched; on disk, so that a restart or a reboot goes on watching. */
object GuardSettings {
    private const val PREFS = "signal_guard"
    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled

    private val _minutes = MutableStateFlow(SignalGuard.DEFAULT_MINUTES)
    /** How long without signal before it unlocks. */
    val minutes: StateFlow<Int> = _minutes

    fun load(c: Context) {
        _enabled.value = prefs(c).getBoolean("enabled", true)
        _minutes.value = prefs(c).getInt("minutes", SignalGuard.DEFAULT_MINUTES).coerceIn(SignalGuard.MINUTES)
    }
    fun setMinutes(c: Context, m: Int) {
        _minutes.value = m
        prefs(c).edit().putInt("minutes", m).apply()
    }
    fun setEnabled(c: Context, on: Boolean) {
        _enabled.value = on
        prefs(c).edit().putBoolean("enabled", on).apply()
    }

    fun sims(c: Context): Set<Int> = if (!prefs(c).getBoolean("enabled", true)) emptySet() else
        prefs(c).getString("sims", "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()
    fun setSims(c: Context, sims: Set<Int>) = prefs(c).edit().putString("sims", sims.sorted().joinToString(",")).apply()

    /** True once: the notification permission is asked for with the first lock. */
    fun askOnce(c: Context): Boolean = !prefs(c).getBoolean("asked", false).also { prefs(c).edit().putBoolean("asked", true).apply() }
}

/**
 * Who talks to the root daemon, which serves one connection at a time: the
 * app while it's open, else the guard. The guard lets go before the app
 * connects ([yieldToApp], from the app's launch thread).
 */
object ModemAccess {
    @Volatile private var app: GuardLink? = null
    private val gate = Mutex()
    private var own: OwnLink? = null

    fun appOpened(link: GuardLink) { app = link }
    fun appClosed(link: GuardLink) { if (app === link) app = null }

    /** Blocks while the guard is reading or unlocking. */
    fun yieldToApp() = runBlocking { gate.withLock { own?.release(); own = null } }

    suspend fun <T> use(context: Context, block: suspend (GuardLink?) -> T): T {
        app?.let { return block(it) }
        return gate.withLock {
            val opened = app
            if (opened != null) return@withLock block(null)
            val link = own ?: OwnLink(context.applicationContext).also { own = it }
            block(link.takeIf { it.ready() })
        }
    }

    /** The guard is done: its daemon isn't needed any more. */
    suspend fun close() = gate.withLock {
        own?.let { if (app == null) it.stop() else it.release() }
        own = null
    }

    /** The guard's own connection, with the app closed. */
    private class OwnLink(context: Context) : GuardLink {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val daemon = DaemonManager(context)
        private val diag = DiagClient(context)
        private val monitor = NetworkMonitor(daemon, diag, scope)
        override val engine = SpeedEngine(context, daemon, monitor::sample)
        override val stock = StockRestore(daemon, diag)
        override val lock = Mutex()
        override val busy = false
        private var started = false
        private var tried = 0L

        /** Starts the daemon if needed. A lost connection is made again by the next request; a daemon that died isn't, so it's started again. */
        suspend fun ready(): Boolean {
            if (daemon.isReady.value) return true
            // Not every minute: without root each try may ask for it.
            if (started && SystemClock.elapsedRealtime() - tried < RETRY_MS) return false
            tried = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { if (started) daemon.retry() else daemon.start({}) }
            started = true
            withTimeoutOrNull(START_MS) { while (!daemon.isReady.value) delay(250) }
            if (!daemon.isReady.value) AppLog.w("SignalGuard", "daemon not reachable")
            return daemon.isReady.value
        }

        override suspend fun sample(sim: Int): NetworkSnapshot? = monitor.sample(sim)
        override suspend fun absent(sim: Int) = withContext(Dispatchers.IO) { monitor.simStatus(sim) }.isAbsent
        override suspend fun show(report: StockRestore.Report) {}
        /** Unlocking starts the DIAG helper. */
        override suspend fun finished() { withContext(Dispatchers.IO) { runCatching { diag.stop() } } }

        fun release() { scope.cancel(); daemon.release() }
        suspend fun stop() { scope.cancel(); withContext(Dispatchers.IO) { daemon.stopBlocking() } }

        private companion object { const val START_MS = 20_000L; const val RETRY_MS = 5 * 60_000L }
    }
}

internal val SimSlotStatus.isAbsent get() = this == SimSlotStatus.DISABLED || this == SimSlotStatus.NO_SIM

/**
 * Runs [SignalGuard] while a SIM has locks, also with the app closed and the
 * screen off. In deep sleep nothing runs, so an alarm looks now and then; once
 * the signal is gone the CPU is kept awake until it's back or the locks are off.
 */
class SignalGuardService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val awake by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qbm:signal-guard").apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Started without the app, after a reboot.
        GuardSettings.load(this)
        running = this
        scope.launch { watch() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val shown = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                startForeground(NOTE_WATCHING, watchingNote(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTE_WATCHING, watchingNote())
        }.onFailure { AppLog.w(TAG, "can't run in the background: ${it.message}") }.isSuccess
        if (!shown) { stopSelf(); return START_NOT_STICKY }
        wake.trySend(Unit)
        return START_STICKY
    }

    private suspend fun watch() {
        val guard = SignalGuard(SystemClock::elapsedRealtime, { GuardSettings.minutes.value }, ::excused, ::unlocked)
        var told = GuardSettings.minutes.value
        while (true) {
            if (GuardSettings.minutes.value != told) {
                told = GuardSettings.minutes.value
                getSystemService(NotificationManager::class.java).notify(NOTE_WATCHING, watchingNote())
            }
            val sims = GuardSettings.sims(this)
            if (sims.isEmpty() && finish()) return
            awake.acquire(CHECK_MS)
            try {
                val done = ModemAccess.use(this) { guard.check(sims, it) }
                if (done.isNotEmpty()) GuardSettings.setSims(this, GuardSettings.sims(this) - done)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { AppLog.w(TAG, "check failed: ${e.message}") }
            scheduleAlarm()
            if (guard.counting) awake.acquire(COUNTING_MS) else if (awake.isHeld) awake.release()
            withTimeoutOrNull(if (guard.counting) LOST_POLL_MS else POLL_MS) { wake.receive() }
        }
    }

    /** On the main thread, as [resume] is: a lock set at this moment either finds the service running or starts a new one. */
    private suspend fun finish(): Boolean = withContext(Dispatchers.Main) {
        if (GuardSettings.sims(this@SignalGuardService).isNotEmpty()) return@withContext false
        AppLog.i(TAG, "nothing locked, stopping")
        running = null
        stopSelf()
        true
    }

    private fun excused() = Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0 ||
        getSystemService(AudioManager::class.java).mode == AudioManager.MODE_IN_CALL

    private fun alarm() = PendingIntent.getBroadcast(this, 0, Intent(this, GuardReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
    private fun scheduleAlarm() = getSystemService(AlarmManager::class.java)
        .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ALARM_MS, alarm())

    override fun onDestroy() {
        if (running === this) running = null
        scope.cancel()
        getSystemService(AlarmManager::class.java).cancel(alarm())
        if (awake.isHeld) awake.release()
        CoroutineScope(Dispatchers.IO).launch { if (running == null) ModemAccess.close() }
        super.onDestroy()
    }

    // ── Notifications ──

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
    private fun channel(id: String, name: Int, importance: Int) = getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(id, AppLanguage.wrap(this).getString(name), importance))

    private fun watchingNote(): Notification {
        channel(CHANNEL_WATCHING, R.string.guard_channel, NotificationManager.IMPORTANCE_LOW)
        val text = AppLanguage.wrap(this)
        return Notification.Builder(this, CHANNEL_WATCHING).setSmallIcon(R.drawable.ic_stat_guard)
            .setContentTitle(text.getString(R.string.guard_watching)).setContentText(text.getString(R.string.guard_watching_text, GuardSettings.minutes.value.toString()))
            .setContentIntent(open()).setOngoing(true).build()
    }

    private fun unlocked(sim: Int, minutes: Int, left: List<StockItem>) {
        channel(CHANNEL_UNLOCKED, R.string.guard_channel_unlocked, NotificationManager.IMPORTANCE_DEFAULT)
        val text = AppLanguage.wrap(this)
        val body = if (left.isEmpty()) text.getString(R.string.guard_unlocked_text, sim.toString(), minutes.toString())
            else text.getString(R.string.guard_partly_text, sim.toString(), minutes.toString(), left.joinToString(", ") { it.name.replace('_', ' ') })
        getSystemService(NotificationManager::class.java).notify(NOTE_UNLOCKED + sim, Notification.Builder(this, CHANNEL_UNLOCKED)
            .setSmallIcon(R.drawable.ic_stat_guard).setContentTitle(text.getString(R.string.guard_unlocked))
            .setContentText(body).setStyle(Notification.BigTextStyle().bigText(body)).setContentIntent(open()).setAutoCancel(true).build())
    }

    companion object {
        private const val TAG = "SignalGuard"
        private const val CHANNEL_WATCHING = "signal_guard"
        private const val CHANNEL_UNLOCKED = "signal_guard_unlocked"
        private const val NOTE_WATCHING = 2
        private const val NOTE_UNLOCKED = 10
        private const val POLL_MS = 60_000L
        private const val LOST_POLL_MS = 15_000L
        private const val ALARM_MS = 5 * 60_000L
        /** Longest a check may keep the CPU awake; unlocking takes well under a minute. */
        private const val CHECK_MS = 2 * 60_000L
        private const val COUNTING_MS = 60_000L

        @Volatile private var running: SignalGuardService? = null

        /** Watches [sims], or stops with none. */
        fun watch(context: Context, sims: Set<Int>) {
            if (sims != GuardSettings.sims(context)) GuardSettings.setSims(context, sims)
            resume(context)
        }

        /** Goes on with the SIMs on disk. Never stopService: that crashes a service that was only just started. */
        fun resume(context: Context) {
            running?.let { it.wake.trySend(Unit); return }
            if (GuardSettings.sims(context).isEmpty()) return
            runCatching { context.startForegroundService(Intent(context, SignalGuardService::class.java)) }
                .onFailure { AppLog.w(TAG, "can't start: ${it.message}") }
        }

        fun needsPermission(c: Context) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && GuardSettings.askOnce(c)
    }
}

/** The guard's alarm; also starts it again after a reboot or an update of the app. */
class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // Until the service's own wake lock takes over.
        context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qbm:guard-alarm").acquire(5_000)
        SignalGuardService.resume(context)
    }
}
