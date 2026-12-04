package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.JOB_ID
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.NEXT_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.child
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.job
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.jobRows
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteRuntimeRedesignBackgroundJobTest : RemoteRuntimeRedesignTestSupport() {
    @Test
    fun `后台任务日志累加并保留截断标记 停止和终止使用当前会话`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val jobs = channel.awaitStream("job/list")
        assertEquals(obj("sessionId" to MAIN_SESSION), jobs.args.child("request"))
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION), job("foreign", NEXT_SESSION)))
        awaitQuick { it.snapshot.jobs.map { job -> job.id } == listOf(JOB_ID) }

        runtime.followBackgroundJob(JOB_ID)
        val log = channel.awaitStream("job/follow")
        assertEquals(obj("sessionId" to MAIN_SESSION, "jobId" to JOB_ID), log.args.child("request"))
        assertTrue(requireNotNull(runtime.quickControlState.value.activeJobLog).loading)
        channel.emitFrame(log, obj("type" to "opened", "from" to 4))
        val opened = requireNotNull(awaitQuick { it.activeJobLog?.nextOffset == 4L }.activeJobLog)
        assertTrue(opened.truncatedBefore)
        assertFalse(opened.loading)

        channel.emitFrame(log, jobOutput("第一行\n", 11, lossy = true))
        channel.emitFrame(log, jobOutput("第二行\n", 19))
        val output = requireNotNull(awaitQuick { it.activeJobLog?.nextOffset == 19L }.activeJobLog)
        assertEquals("第一行\n第二行\n", output.content)
        assertTrue(output.truncatedBefore)
        assertTrue(output.lossy)

        runtime.stopFollowingBackgroundJob()
        channel.awaitClosed(log)
        assertNull(runtime.quickControlState.value.activeJobLog)

        runtime.followBackgroundJob(JOB_ID)
        val reopened = channel.awaitStream("job/follow")
        channel.failStream(reopened, "JOB_OUTPUT_UNAVAILABLE")
        val failed = requireNotNull(awaitQuick { it.activeJobLog?.error == "JOB_OUTPUT_UNAVAILABLE" }.activeJobLog)
        assertFalse(failed.loading)
        runtime.stopFollowingBackgroundJob()
        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals(obj("request" to obj("sessionId" to MAIN_SESSION, "jobId" to JOB_ID)),
            channel.calls.single { it.endpoint == "job/kill" }.args)
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION, status = "killed")))
        awaitQuick { it.snapshot.jobs.singleOrNull()?.status == BackgroundJobStatus.KILLED }
        assertNull(runtime.quickControlState.value.activeJobLog)
    }

    @Test
    fun `日志收起时后台任务停止失败仍可见且重试期间只发送一次请求`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val jobs = channel.awaitStream("job/list")
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION)))
        awaitQuick { it.snapshot.jobs.singleOrNull()?.id == JOB_ID }
        val entered = CompletableDeferred<Unit>()
        val reject = CompletableDeferred<Unit>()
        connection.jobKillHook = {
            entered.complete(Unit)
            reject.await()
            throw RemoteRpcException("JOB_KILL_DENIED")
        }
        val first = runtime.killBackgroundJob(JOB_ID)
        try {
            withTimeout(TEST_TIMEOUT) { entered.await() }
            assertEquals(setOf(JOB_ID), runtime.quickControlState.value.killingJobIds)
            assertNull(runtime.quickControlState.value.activeJobLog)
            assertNull(runtime.quickControlState.value.jobError)
            runtime.killBackgroundJob(JOB_ID).finish()
            assertEquals(1, channel.calls.count { it.endpoint == "job/kill" })
        } finally {
            reject.complete(Unit)
        }
        first.finish()
        val failed = runtime.quickControlState.value
        assertNull(failed.activeJobLog)
        assertEquals("JOB_KILL_DENIED", failed.jobError)
        assertEquals(mapOf(JOB_ID to "JOB_KILL_DENIED"), failed.jobErrorsById)
        assertTrue(failed.killingJobIds.isEmpty())

        runtime.clearJobError()
        assertNull(runtime.quickControlState.value.jobError)
        assertTrue(runtime.quickControlState.value.jobErrorsById.isEmpty())
        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals("JOB_KILL_DENIED", runtime.quickControlState.value.jobErrorsById[JOB_ID])
        connection.jobKillHook = {}
        runtime.killBackgroundJob(JOB_ID).finish()
        assertNull(runtime.quickControlState.value.jobError)
        assertTrue(runtime.quickControlState.value.jobErrorsById.isEmpty())
        assertTrue(runtime.quickControlState.value.killingJobIds.isEmpty())
    }

    @Test
    fun `任务停止错误独立清除并随任务列表与会话更新回收`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val jobs = channel.awaitStream("job/list")
        val other = "job-2"
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION), job(other, MAIN_SESSION)))
        awaitQuick { it.snapshot.jobs.size == 2 }
        connection.jobKillHook = { throw RemoteRpcException(if (it == JOB_ID) "JOB_KILL_DENIED" else "JOB_BUSY") }
        runtime.killBackgroundJob(JOB_ID).finish()
        runtime.killBackgroundJob(other).finish()
        runtime.clearJobError(other)
        assertEquals(mapOf(JOB_ID to "JOB_KILL_DENIED"), runtime.quickControlState.value.jobErrorsById)
        assertEquals("JOB_KILL_DENIED", runtime.quickControlState.value.jobError)

        runtime.killBackgroundJob(other).finish()
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION), job(other, MAIN_SESSION, status = "killed")))
        val latest = awaitQuick { it.snapshot.jobs.lastOrNull()?.status == BackgroundJobStatus.KILLED }
        assertEquals(mapOf(JOB_ID to "JOB_KILL_DENIED"), latest.jobErrorsById)
        assertEquals("JOB_KILL_DENIED", latest.jobError)
        channel.emitFrame(jobs, jobRows())
        val empty = awaitQuick { it.snapshot.jobs.isEmpty() }
        assertNull(empty.jobError)
        assertTrue(empty.jobErrorsById.isEmpty())

        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals("JOB_KILL_DENIED", runtime.quickControlState.value.jobError)
        requireNotNull(runtime.controller.value).openThread(local(NEXT_SESSION))
        val next = awaitQuick { it.conversationId == local(NEXT_SESSION) }
        assertNull(next.jobError)
        assertTrue(next.jobErrorsById.isEmpty())
        assertTrue(next.killingJobIds.isEmpty())
    }

    @Test
    fun `取消停止请求会清理等待标记并允许重新请求`(): Unit = runBlocking {
        openPrimary()
        val entered = CompletableDeferred<Unit>()
        connection.jobKillHook = {
            entered.complete(Unit)
            awaitCancellation()
        }
        val stopping = runtime.killBackgroundJob(JOB_ID)
        withTimeout(TEST_TIMEOUT) { entered.await() }
        assertEquals(setOf(JOB_ID), runtime.quickControlState.value.killingJobIds)
        stopping.cancelAndJoin()
        assertTrue(runtime.quickControlState.value.killingJobIds.isEmpty())
        assertNull(runtime.quickControlState.value.jobError)
        connection.jobKillHook = {}
        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals(2, connection.channel(PRIMARY).calls.count { it.endpoint == "job/kill" })
    }

    private fun jobOutput(text: String, next: Int, lossy: Boolean = false) = obj(
        "type" to "output", "chunks" to listOf(obj("text" to text)), "next" to next, "lossy" to lossy,
    )
}
