package com.openandroidintelligence.mobile.phone.transport

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneProbeScheduleTest {
    @Test fun 等待脚本时低频且活动窗口内一次只发一条探测() = runTest {
        var visible = true
        val schedule = PhoneProbeSchedule({ visible }, { currentTime })
        val calls = mutableListOf<Long>()
        backgroundScope.launch {
            schedule.collect {
                calls += currentTime
                if (currentTime == 10_000L) true else throw RemoteRpcException("LOOPBACK_UNAVAILABLE")
            }
        }
        runCurrent()
        assertEquals(listOf(0L), calls)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(listOf(0L, 10_000L), calls)
        visible = false
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals((10_000L..40_000L step 1_000L).toList(), calls.drop(1))
        advanceTimeBy(19_999L)
        runCurrent()
        assertEquals(40_000L, calls.last())
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(60_000L, calls.last())
    }
}
