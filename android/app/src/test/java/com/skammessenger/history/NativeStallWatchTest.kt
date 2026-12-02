package com.skammessenger.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class NativeStallWatchTest {
    @Test fun aTaskPutFirstRunsRightAfterTheRunningOne() {
        val lane=NativeStallWatch.singleThread("test","SKAM test lane")
        val order=Collections.synchronizedList(ArrayList<String>())
        val running=CountDownLatch(1);val release=CountDownLatch(1);val done=CountDownLatch(4)
        lane.execute { running.countDown();release.await(5,TimeUnit.SECONDS);order.add("running");done.countDown() }
        assertTrue(running.await(5,TimeUnit.SECONDS))
        lane.execute { order.add("background 1");done.countDown() }
        lane.execute { order.add("background 2");done.countDown() }
        NativeStallWatch.executeFirst(lane) { order.add("chat read");done.countDown() }
        release.countDown()
        assertTrue(done.await(5,TimeUnit.SECONDS))
        assertEquals(listOf("running","chat read","background 1","background 2"),order)
        lane.shutdown()
    }
    @Test fun aLongTaskRunsTheTasksPutFirstAtItsSteps() {
        val lane=NativeStallWatch.singleThread("test","SKAM test lane")
        val order=Collections.synchronizedList(ArrayList<String>())
        val running=CountDownLatch(1);val release=CountDownLatch(1);val done=CountDownLatch(4)
        lane.execute {
            running.countDown();release.await(5,TimeUnit.SECONDS);order.add("step 1")
            NativeStallWatch.yieldFirst(lane) // the taps' reads now, the plain task after the pass
            order.add("step 2");done.countDown()
        }
        assertTrue(running.await(5,TimeUnit.SECONDS))
        lane.execute { order.add("background");done.countDown() }
        NativeStallWatch.executeFirst(lane) { order.add("tap 1");done.countDown() }
        NativeStallWatch.executeFirst(lane) { order.add("tap 2");done.countDown();throw IllegalStateException("its own failure") }
        release.countDown()
        assertTrue(done.await(5,TimeUnit.SECONDS))
        assertEquals(listOf("step 1","tap 2","tap 1","step 2","background"),order)
        lane.shutdown()
    }
    @Test fun anIdleLaneRunsItAndAShutLaneRefusesIt() {
        val lane=NativeStallWatch.singleThread("test","SKAM test lane")
        val ran=CountDownLatch(1)
        NativeStallWatch.executeFirst(lane) { ran.countDown() } // no worker yet: started as execute would
        assertTrue(ran.await(5,TimeUnit.SECONDS))
        lane.shutdown()
        var refused=false
        try { NativeStallWatch.executeFirst(lane) {} } catch(_:RejectedExecutionException) { refused=true }
        assertTrue(refused)
    }
}
