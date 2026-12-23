package com.openandroidintelligence.mobile.phone.transport

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneProbeScheduleTest {
    @Test fun 前后台空闲均能在两秒内领取请求且处理后保持短时快速探测() = runTest {
        val schedule = PhoneProbeSchedule { currentTime }
        val calls = mutableListOf<Long>()
        backgroundScope.launch {
            schedule.collect {
                calls += currentTime
                if (currentTime == 2_000L) true else throw RemoteRpcException("LOOPBACK_UNAVAILABLE")
            }
        }
        runCurrent()
        assertEquals(listOf(0L), calls)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(listOf(0L, 2_000L), calls)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals((2_000L..32_000L step 1_000L).toList(), calls.drop(1))
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(32_000L, calls.last())
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(34_000L, calls.last())
    }
}
