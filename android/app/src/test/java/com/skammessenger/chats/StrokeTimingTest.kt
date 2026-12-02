package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The «Росчерк»'s timing (StrokeTiming): the moment it may fade is one where the whole S stands. */
class StrokeTimingTest {
    private val cycle=3100L;private val step=79L;private val start=-1210L
    private fun allStand(age:Long)=StrokeTiming.STROKE.indices.all { k ->
        StrokeTiming.opacity(Math.floorMod(age-start-k*step,cycle).toFloat()/cycle)>=.849f }

    @Test fun theFirstFrameIsTheWholeLetter() = assertTrue(allStand(0))
    @Test fun theWaitAlwaysEndsOnTheWholeLetter() {
        for(age in 0L..9300L step 17) {
            val wait=StrokeTiming.untilWhole(age)
            assertTrue("age $age wait $wait",wait in 0L..cycle)
            assertTrue("age $age wait $wait",allStand(age+wait))
        }
    }
    @Test fun opacityKeepsTheCssKeyframes() {
        assertEquals(0f,StrokeTiming.opacity(0f),1e-4f)
        assertEquals(1f,StrokeTiming.opacity(.02f),1e-4f)
        assertEquals(.85f,StrokeTiming.opacity(.3f),1e-4f)
        assertEquals(0f,StrokeTiming.opacity(.6f),1e-4f)
    }
}
