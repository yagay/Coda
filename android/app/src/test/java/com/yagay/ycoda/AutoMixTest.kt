package com.yagay.ycoda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoMixTest {
    @Test fun fixedCrossfadeMaintainsEqualPower() {
        val (out, incoming) = fixedFade(0.5)
        assertEquals(1f, out * out + incoming * incoming, 0.00001f)
    }

    @Test fun findsTransientPeriodAndPhase() {
        val energy = DoubleArray(1200) { if (it % 50 == 9) 0.8 else 0.05 }
        assertEquals(BeatGrid(500, 90), BeatAlignment.analyze(energy))
        assertNull(BeatAlignment.analyze(DoubleArray(1200) { 0.5 }))
    }
}
