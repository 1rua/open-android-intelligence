package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.ReasoningEffortOption
import com.openandroidintelligence.conversation.remote.SessionModelOption
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessModelContractTest {
    private val first = ModelKey("同一模型", "provider-a")
    private val second = ModelKey("同一模型", "provider-b")
    private val default = obj("provider" to first.providerId, "model" to first.modelId)
    private val next = obj("provider" to second.providerId, "model" to second.modelId, "reasoningEffort" to "high")

    @Test fun `原生目录不带会话参数并按提供商保留同名模型和推理强度`() = runTest {
        val channel = Channel { endpoint, args -> when (endpoint) {
            "session/modelCatalog" -> {
                assertEquals(obj(), args)
                catalog(listOf(
                    obj("id" to first.providerId, "name" to "提供商甲", "models" to listOf(
                        obj("id" to first.modelId, "name" to "同名模型"),
                    )),
                    obj("id" to second.providerId, "name" to "提供商乙", "models" to listOf(
                        obj("id" to second.modelId, "name" to "同名模型", "reasoning" to obj(
                            "efforts" to listOf(obj("id" to "high", "name" to "高")),
                        )),
                    )),
                ))
            }
            "session/projections" -> {
                assertEquals(obj("request" to obj("sessionId" to "会话一")), args)
                projections(obj("next" to next, "lastUsed" to default))
            }
            else -> error("固定上游不接受 $endpoint")
        } }

        val result = HarnessSessionCarrier(channel).models("会话一")

        assertEquals(listOf(
            SessionModelOption(first, "同名模型 (provider-a/同一模型)", providerName = "提供商甲"),
            SessionModelOption(second, "同名模型 (provider-b/同一模型)", providerName = "提供商乙"),
        ), result.models)
        assertEquals(listOf(ReasoningEffortOption("high", "高")), result.efforts[second])
        assertEquals(RemoteModelSelection(second, "high"), result.selected)
        assertEquals(listOf("session/modelCatalog", "session/projections"), channel.calls)
    }

    @Test fun `会话按最近实际使用的模型或宿主默认值回显且空目录不造选项`() = runTest {
        val channel = Channel { endpoint, args -> when (endpoint) {
            "session/modelCatalog" -> catalog(emptyList())
            "session/projections" -> when (args.at("request")?.text("sessionId")) {
                "曾经发送" -> projections(obj("next" to null, "lastUsed" to next))
                "直接投影" -> projections(next)
                "全新会话" -> JsonValue.JNull
                else -> error("未知会话")
            }
            else -> error("固定上游不接受 $endpoint")
        } }
        val carrier = HarnessSessionCarrier(channel)

        assertEquals(RemoteModelSelection(second, "high"), carrier.models("曾经发送").selected)
        assertEquals(RemoteModelSelection(second, "high"), carrier.models("直接投影").selected)
        val blank = carrier.models("全新会话")
        assertEquals(RemoteModelSelection(first), blank.selected)
        assertTrue(blank.models.isEmpty())
        assertTrue(blank.efforts.isEmpty())
    }

    @Test fun `模型目录显式空值保留选项且空的当前值不遮挡新会话默认值`() = runTest {
        val groups = listOf(obj("id" to first.providerId, "models" to listOf(obj("id" to first.modelId))))
        var directory = obj("groups" to groups, "default" to null)
        val channel = Channel { endpoint, _ -> when (endpoint) {
            "session/modelCatalog" -> directory
            "session/projections" -> JsonValue.JNull
            else -> error("未预期的请求 $endpoint")
        } }
        val carrier = HarnessSessionCarrier(channel)
        val noDefault = carrier.models("新会话")
        assertEquals(listOf(first), noDefault.models.map { it.key })
        assertEquals(null, noDefault.selected)
        directory = obj("groups" to groups, "current" to null, "default" to default)
        assertEquals(RemoteModelSelection(first), carrier.models("新会话").selected)
    }

    @Test fun `模型由宿主选择回执确认并在后续每条消息沿用会话状态`() = runTest {
        var hostSelection = default
        val lastUsed = mutableListOf<JsonValue>()
        val content = listOf(obj("type" to "text", "text" to "测试原生模型"))
        val channel = Channel { endpoint, args -> when (endpoint) {
            "session/selectModel" -> {
                assertEquals(obj("request" to obj("sessionId" to "会话一", "provider" to second.providerId,
                    "model" to second.modelId)), args)
                hostSelection = next
                obj("selected" to hostSelection)
            }
            "session/prompt" -> {
                val requestId = "消息${lastUsed.size + 1}"
                assertEquals(obj("request" to obj("sessionId" to "会话一", "requestId" to requestId,
                    "mode" to "queue", "content" to content)), args)
                lastUsed.add(hostSelection)
                obj("accepted" to true)
            }
            else -> error("固定上游不接受 $endpoint")
        } }
        val carrier = HarnessSessionCarrier(channel)

        assertEquals(RemoteModelSelection(second, "high"), carrier.selectModel("会话一", RemoteModelSelection(second)))
        carrier.prompt("会话一", "消息1", content)
        carrier.prompt("会话一", "消息2", content, RemoteModelSelection(first))
        assertEquals(listOf(next, next), lastUsed)
        assertEquals(listOf("session/selectModel", "session/prompt", "session/prompt"), channel.calls)
    }

    @Test fun `进行中的模型切换先于同会话读回和发送`() = runTest {
        val switching = CompletableDeferred<Unit>()
        val confirm = CompletableDeferred<Unit>()
        val sent = mutableMapOf<String, JsonValue>()
        var hostSelection = default
        val channel = Channel { endpoint, args -> when (endpoint) {
            "session/selectModel" -> {
                switching.complete(Unit)
                confirm.await()
                hostSelection = next
                obj("selected" to next)
            }
            "session/modelCatalog" -> catalog(emptyList())
            "session/projections" -> projections(obj("next" to hostSelection))
            "session/prompt" -> {
                val sessionId = requireNotNull(args.at("request")).requiredText("sessionId")
                sent[sessionId] = if (sessionId == "会话一") hostSelection else default
                obj("accepted" to true)
            }
            else -> error("固定上游不接受 $endpoint")
        } }
        val carrier = HarnessSessionCarrier(channel)
        val content = listOf(obj("type" to "text", "text" to "测试消息"))
        val write = async { carrier.selectModel("会话一", RemoteModelSelection(second)) }
        switching.await()
        val read = async { carrier.models("会话一") }
        val prompt = async { carrier.prompt("会话一", "消息一", content) }
        carrier.prompt("会话二", "消息二", content)
        runCurrent()
        assertEquals(mapOf("会话二" to default), sent)
        assertEquals(listOf("session/selectModel", "session/prompt", "session/modelCatalog"), channel.calls)

        confirm.complete(Unit)
        assertEquals(RemoteModelSelection(second, "high"), write.await())
        assertEquals(RemoteModelSelection(second, "high"), read.await().selected)
        prompt.await()
        assertEquals(next, sent["会话一"])
    }

    @Test fun `宿主拒绝切换时等待中的消息没有发出且后续提交可使用当前模型`() = runTest {
        val switching = CompletableDeferred<Unit>()
        val reject = CompletableDeferred<Unit>()
        val channel = Channel { endpoint, _ -> when (endpoint) {
            "session/selectModel" -> {
                switching.complete(Unit)
                reject.await()
                obj("ok" to false, "error" to obj("code" to "session/model-unavailable"))
            }
            "session/prompt" -> obj("accepted" to true)
            else -> error("固定上游不接受 $endpoint")
        } }
        val carrier = HarnessSessionCarrier(channel)
        val content = listOf(obj("type" to "text", "text" to "测试消息"))
        val write = async {
            assertFailsWith<RemoteSessionException> { carrier.selectModel("会话一", RemoteModelSelection(second)) }
        }
        switching.await()
        val waiting = async(Dispatchers.Unconfined) {
            val failure = assertFailsWith<RemoteSessionException> { carrier.prompt("会话一", "未发送消息", content) }
            assertEquals(listOf("session/selectModel"), channel.calls)
            carrier.prompt("会话一", "新消息", content)
            failure
        }
        reject.complete(Unit)

        assertEquals("session/model-unavailable", write.await().code)
        val sendFailure = waiting.await()
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, sendFailure.deliveryOutcome)
        assertEquals("session/model-unavailable", sendFailure.failure?.code)
        assertEquals(listOf("session/selectModel", "session/prompt"), channel.calls)
    }

    @Test fun `连续切换后提交的消息等待最后一次确认`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val confirmFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val confirmSecond = CompletableDeferred<Unit>()
        var hostSelection = default
        val channel = Channel { endpoint, args -> when (endpoint) {
            "session/selectModel" -> {
                when (args.at("request")?.text("provider")) {
                    second.providerId -> {
                        firstStarted.complete(Unit)
                        confirmFirst.await()
                        hostSelection = next
                    }
                    first.providerId -> {
                        secondStarted.complete(Unit)
                        confirmSecond.await()
                        hostSelection = default
                    }
                    else -> error("未注册的提供商")
                }
                obj("selected" to hostSelection)
            }
            "session/prompt" -> {
                assertEquals(default, hostSelection)
                obj("accepted" to true)
            }
            else -> error("固定上游不接受 $endpoint")
        } }
        val carrier = HarnessSessionCarrier(channel)
        val firstWrite = async { carrier.selectModel("会话一", RemoteModelSelection(second)) }
        firstStarted.await()
        val secondWrite = async { carrier.selectModel("会话一", RemoteModelSelection(first)) }
        runCurrent()
        val prompt = async { carrier.prompt("会话一", "消息一", listOf(obj("type" to "text", "text" to "测试消息"))) }
        confirmFirst.complete(Unit)
        secondStarted.await()
        runCurrent()
        assertEquals(listOf("session/selectModel", "session/selectModel"), channel.calls)
        confirmSecond.complete(Unit)
        firstWrite.await()
        secondWrite.await()
        assertTrue(prompt.await().flag("accepted") == true)
    }

    @Test fun `取消排队切换仍等待前一切换且不发送这条消息`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val confirmFirst = CompletableDeferred<Unit>()
        val channel = Channel { endpoint, args ->
            assertEquals("session/selectModel", endpoint)
            assertEquals(second.providerId, args.at("request")?.text("provider"))
            firstStarted.complete(Unit)
            confirmFirst.await()
            obj("selected" to next)
        }
        val carrier = HarnessSessionCarrier(channel)
        val firstWrite = async { carrier.selectModel("会话一", RemoteModelSelection(second)) }
        firstStarted.await()
        val cancelled = async { carrier.selectModel("会话一", RemoteModelSelection(first)) }
        runCurrent()
        cancelled.cancelAndJoin()
        val prompt = async {
            assertFailsWith<RemoteSessionException> {
                carrier.prompt("会话一", "消息一", listOf(obj("type" to "text", "text" to "测试消息")))
            }
        }
        runCurrent()
        assertTrue(!prompt.isCompleted)
        confirmFirst.complete(Unit)
        firstWrite.await()
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, prompt.await().deliveryOutcome)
        assertEquals(listOf("session/selectModel"), channel.calls)
    }

    @Test fun `切换要求提供商并拒绝不完整的宿主回执`() = runTest {
        val channel = Channel { endpoint, args ->
            assertEquals("session/selectModel", endpoint)
            assertEquals(obj("request" to obj("sessionId" to "会话一", "provider" to second.providerId,
                "model" to second.modelId, "reasoningEffort" to "high")), args)
            obj("selected" to obj("model" to second.modelId))
        }
        val carrier = HarnessSessionCarrier(channel)

        assertFailsWith<RemoteSessionException> {
            carrier.selectModel("会话一", RemoteModelSelection(ModelKey("无提供商")))
        }
        assertTrue(channel.calls.isEmpty())
        val exception = assertFailsWith<RemoteSessionException> {
            carrier.selectModel("会话一", RemoteModelSelection(second, "high"))
        }
        assertEquals("REMOTE_MODEL_NOT_CONFIRMED", exception.code)
    }

    private fun catalog(groups: List<JsonValue>) = obj(
        "default" to default,
        "routableProviders" to groups.mapNotNull { it.text("id") },
        "groups" to groups,
        "failures" to listOf(obj("id" to "离线提供商", "name" to "离线提供商", "message" to "无法载入")),
    )

    private fun projections(selection: JsonValue) = obj("kind" to "sequenced", "asOfSeq" to 19,
        "values" to obj("modelSelection" to selection))

    private class Channel(private val result: suspend (String, JsonValue.JObject) -> JsonValue) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("harness.remote.v3")
        override val events: Flow<RemoteRpcEvent> = emptyFlow()
        val calls = mutableListOf<String>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            assertEquals("harness.remote.call", method)
            val endpoint = params.requiredText("endpoint")
            calls += endpoint
            val args = checkNotNull(params.at("payload")?.at("args")) as JsonValue.JObject
            val value = result(endpoint, args)
            val business = if (value.flag("ok") == false) value else obj("ok" to true, "value" to value)
            return obj("ok" to true, "value" to business)
        }

        override suspend fun close() = Unit
    }
}
