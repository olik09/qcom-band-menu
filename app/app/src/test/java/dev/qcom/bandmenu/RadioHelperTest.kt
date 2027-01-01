package dev.qcom.bandmenu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioHelperTest {

    /** Goes off [lag] ms after it is told to. */
    private class Fake(val lag: Long = 2_000, val known: Boolean = true, val refuses: Boolean = false, val failsOn: Int = 0, val throwsOff: Boolean = false) : RadioHelper.Radios {
        var ms = 0L
        var on = true
        var offAt = Long.MAX_VALUE
        var flight = false
        var restedMs = 0L
        private var tries = 0
        override fun power(on: Boolean): Boolean {
            if (!on) { if (throwsOff) error("gone"); if (refuses) return false; offAt = ms + lag; return true }
            if (tries++ < failsOn) error("phone process gone")
            if (ms > offAt) restedMs = ms - offAt
            offAt = Long.MAX_VALUE; this.on = true
            return true
        }
        override fun off() = if (known) ms >= offAt else null
        override fun flightMode() = flight
        override fun sleep(ms: Long) { this.ms += ms; if (this.ms >= offAt) on = false }
    }

    @Test
    fun itWaitsUntilTheRadioIsReallyOff() {
        val r = Fake(lag = 7_000)
        assertNull(RadioHelper.restart(r))
        assertTrue(r.on)
        assertTrue("${r.restedMs}", r.restedMs >= 1_500)
    }

    @Test
    fun withoutAStateToReadItWaitsAFixedTime() {
        val r = Fake(known = false)
        assertNull(RadioHelper.restart(r))
        assertEquals(4_000, r.ms)
        assertTrue(r.on)
    }

    @Test
    fun theRadioComesBackWhateverGoesWrong() {
        assertEquals("the radio stayed on", RadioHelper.restart(Fake(lag = 60_000).also { r -> r.on = true }))
        assertEquals("refused", RadioHelper.restart(Fake(refuses = true)))
        assertEquals("IllegalStateException gone", RadioHelper.restart(Fake(throwsOff = true)))
        val r = Fake(failsOn = 3)
        assertNull(RadioHelper.restart(r))
        assertTrue(r.on)
        assertEquals("still off", RadioHelper.restart(Fake(failsOn = 99)))
    }

    @Test
    fun flightModeTurnedOnMeanwhileIsLeftAlone() {
        val r = Fake().also { it.flight = true }
        assertNull(RadioHelper.restart(r))
        assertEquals(false, r.on)
    }
}
