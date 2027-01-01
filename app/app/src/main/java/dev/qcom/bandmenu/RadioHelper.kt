package dev.qcom.bandmenu

import android.os.IBinder
import kotlin.system.exitProcess

/**
 * Root CLI entrypoint, run through `app_process` like [DataSimHelper]: turns the
 * mobile radio off and on again. Flight mode does the same to the modem, but it
 * takes Wi-Fi along, and with it a hotspot.
 *
 * Usage:
 *   CLASSPATH=<base.apk> app_process /system/bin dev.qcom.bandmenu.RadioHelper <restart|on>
 *
 * Both halves are in one process, so that the radio comes back even if the app
 * is closed in between. Kept by the rules in `proguard-rules.pro`.
 */
object RadioHelper {

    internal const val OK = "QBM_RADIO_OK"
    internal const val ERR_PREFIX = "QBM_RADIO_ERR:"

    /** The mobile radios, one for each SIM that is on. */
    internal interface Radios {
        /** False when Android refuses. */
        fun power(on: Boolean): Boolean
        /** All are off; null when it can't be told. */
        fun off(): Boolean?
        fun flightMode(): Boolean
        fun sleep(ms: Long)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val error = try {
            val radios = AndroidRadios()
            if (args.firstOrNull() == "on") { if (switchOn(radios)) null else "still off" } else restart(radios)
        } catch (t: Throwable) {
            DataSimHelper.unwrap(t).let { "${it.javaClass.simpleName} ${it.message.orEmpty()}" }
        }
        println(if (error == null) OK else ERR_PREFIX + error)
        System.out.flush()
        // Binder threads would otherwise keep the VM alive.
        exitProcess(if (error == null) 0 else 1)
    }

    /** Null when the radio was off and is on again, else what went wrong. */
    internal fun restart(r: Radios): String? {
        var error: String? = null
        try {
            if (!r.power(false)) error = "refused"
            else {
                // Android lets go of the data connection first, which can take a few seconds.
                var waited = 0L
                while (r.off() == false && waited < OFF_MS) { r.sleep(STEP_MS); waited += STEP_MS }
                when (r.off()) {
                    true -> r.sleep(REST_MS)
                    null -> r.sleep(BLIND_MS)
                    false -> error = "the radio stayed on"
                }
            }
        } catch (t: Throwable) {
            error = DataSimHelper.unwrap(t).let { "${it.javaClass.simpleName} ${it.message.orEmpty()}" }
        } finally {
            if (!switchOn(r) && error == null) error = "still off"
        }
        return error
    }

    private fun switchOn(r: Radios): Boolean {
        // Turned on by the user in these seconds: its end turns the radio on.
        if (runCatching { r.flightMode() }.getOrDefault(false)) return true
        repeat(5) {
            if (runCatching { r.power(true) }.getOrDefault(false)) return true
            r.sleep(1_000)
        }
        return false
    }

    private const val OFF_MS = 12_000L
    private const val STEP_MS = 250L
    private const val REST_MS = 1_500L
    private const val BLIND_MS = 4_000L

    private class AndroidRadios : Radios {
        private val iSub = DataSimHelper.getISubService()
        private val subs: IntArray = (
            runCatching { iSub.javaClass.getMethod("getActiveSubIdList", Boolean::class.javaPrimitiveType).invoke(iSub, false) as? IntArray }.getOrNull()
                ?: runCatching { iSub.javaClass.getMethod("getActiveSubIdList").invoke(iSub) as? IntArray }.getOrNull()
            )?.filter { it >= 0 }?.toIntArray()?.takeIf { it.isNotEmpty() } ?: error("no active SIM")

        private val api = Class.forName("com.android.internal.telephony.ITelephony")

        /** Asked for anew each time: the phone process may have been restarted. */
        private fun phone(): Any {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "phone") as? IBinder
                ?: error("phone service unavailable")
            return Class.forName("com.android.internal.telephony.ITelephony\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
        }

        override fun power(on: Boolean): Boolean {
            val phone = phone()
            val int = Int::class.javaPrimitiveType
            // Android 13 and later. Reason 0 is the one flight mode uses, so switching that on and off would clear it too.
            val vote = runCatching { api.getMethod(if (on) "clearRadioPowerOffForReason" else "requestRadioPowerOffForReason", int, int) }.getOrNull()
            val old = if (vote == null) api.getMethod("setRadioForSubscriber", int, Boolean::class.javaPrimitiveType) else null
            // Each of them, whatever the one before answered.
            return subs.map { sub -> (if (vote != null) vote.invoke(phone, sub, 0) else old!!.invoke(phone, sub, on)) as Boolean }.all { it }
        }

        override fun off(): Boolean? = runCatching {
            val phone = phone()
            val state = api.methods.first { it.name == "getRadioPowerState" }
            subs.map { sub ->
                var texts = 0
                // The slot, then the caller's package and feature.
                val args = state.parameterTypes.map<Class<*>, Any?> { t ->
                    if (t == Int::class.javaPrimitiveType) DataSimHelper.slotIndexOf(iSub, sub) else if (texts++ == 0) "root" else null
                }
                state.invoke(phone, *args.toTypedArray()) as Int
            }.let { s -> if (s.any { it == RADIO_UNAVAILABLE }) null else s.all { it == RADIO_OFF } }
        }.getOrNull()

        override fun flightMode() = DataSimHelper.runSettings("get", "global", "airplane_mode_on")?.trim() == "1"
        override fun sleep(ms: Long) = Thread.sleep(ms)

        private companion object {
            const val RADIO_OFF = 0
            const val RADIO_UNAVAILABLE = 2
        }
    }
}
