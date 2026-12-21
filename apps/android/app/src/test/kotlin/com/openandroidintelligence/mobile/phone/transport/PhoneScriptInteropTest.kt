package com.openandroidintelligence.mobile.phone.transport

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.phone.PhoneActions
import com.openandroidintelligence.mobile.phone.PhoneResult
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 仅替换字节传输和手机屏幕，RPC、脚本、上游回环、状态和分片均经过实际入口。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneScriptInteropTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val clientId = UUID.randomUUID().toString()
    private val connection = RemoteRpcConnectionScope("https://remote.example", "owner", "desktop", clientId, "session", 1L)
    private val sameName = "同名: 手机📱"

    @Test fun 原版回环领取真实脚本任务且分片图片与聊天共享连接() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            PhoneRequestBook(context).use { book ->
                Script(pauseImageUpload = true).use { script -> verify(scope, script, book) }
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun 原版回环发现两台同名手机并核对各自绑定() = runBlocking {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return@runBlocking
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            Script().use { script ->
                val first = InteropPhone(scope, connection, script) { sameName }
                val other = connection.copy(clientDeviceId = UUID.randomUUID().toString(), connectionId = "other", generation = 2)
                val second = InteropPhone(scope, other, script) { sameName }
                try {
                    verifyDiscovery(script, first, second)
                } finally {
                    first.close()
                    second.close()
                }
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private suspend fun verifyDiscovery(script: Script, first: InteropPhone, second: InteropPhone) {
        assertEquals(mapOf(first.id to "unbound", second.id to "unbound"), discover(script, first, second))
        for ((target, other) in listOf(first to second, second to first, first to second)) {
            start(script, "phone.status", deviceId = target.id)
            assertFalse(other.probe { error("未选中的手机不能接收任务") })
            assertTrue(target.probe { request ->
                assertEquals("phone.status", request.operation)
                PhoneReply("completed", PhoneResult(fields("ready" to true)))
            })
            val reply = script.command(fields("op" to "finish"))
            assertEquals("completed", reply.text("state"))
            assertEquals(target.id, reply.text("deviceId"))
        }
        assertEquals(mapOf(first.id to "verified", second.id to "verified"), discover(script, first, second))
    }

    private suspend fun discover(script: Script, first: InteropPhone, second: InteropPhone): Map<String, String> {
        start(script, "devices")
        val probes = coroutineScope {
            val firstResult = async { first.probe { error("发现不能执行控制任务") } }
            val secondResult = async { second.probe { error("发现不能执行控制任务") } }
            listOf(firstResult.await(), secondResult.await())
        }
        assertEquals(listOf(false, false), probes)
        val reply = script.command(fields("op" to "finish"))
        assertEquals("completed", reply.text("state"))
        assertEquals("phone_probes", reply.text("scope"))
        val devices = JsonFields.objects(reply, "devices")
        assertEquals(2, devices.size)
        return devices.associate { row ->
            assertEquals(sameName, row.text("name"))
            assertEquals(true, JsonFields.bool(row, "responded"))
            row.text("deviceId") to row.text("binding")
        }
    }

    private class InteropPhone(
        scope: CoroutineScope, connection: RemoteRpcConnectionScope, script: Script, deviceName: suspend () -> String,
    ) {
        val id = connection.clientDeviceId
        private val client = Wire()
        private val host = Wire().also { it.peer = client; client.peer = it }
        private val channel = RemoteRpcSession(connection, emptySet(), client, scope)
        private val server = RemoteRpcSession(connection, emptySet(), host, scope, script)
        private var binding: ByteArray? = null
        private val phone = PhoneProtocol(PhoneLoopback(channel) { check(!client.closed) }, id, System::currentTimeMillis,
            { binding?.copyOf() }, { key -> check(binding == null); binding = key.copyOf() }, deviceName)

        suspend fun probe(handle: suspend (PhoneRequest) -> PhoneReply) = phone.receive(handle)

        suspend fun close() {
            channel.close()
            server.close()
        }
    }

    private suspend fun verify(scope: CoroutineScope, script: Script, book: PhoneRequestBook) {
        val client = Wire()
        val host = Wire()
        client.peer = host
        host.peer = client
        val channel = RemoteRpcSession(connection, emptySet(), client, scope)
        val server = RemoteRpcSession(connection, emptySet(), host, scope, script)
        try {
            val image = png()
            val dispatcher = dispatcher(scope, book, image)
            var binding: ByteArray? = null
            val phone = PhoneProtocol(PhoneLoopback(channel) { check(!client.closed) }, clientId, System::currentTimeMillis,
                { binding?.copyOf() }, { key -> check(binding == null); binding = key.copyOf() },
                deviceName = { error("普通控制请求不应读取设备名称") })
            val status = execute(script, phone, dispatcher, "phone.status")
            assertEquals(32, binding?.size)
            assertStatus(status)
            if (!BuildConfig.ALLOW_PHONE_CONTROL) return
            val screenshot = coroutineScope {
                val transfer = async { execute(script, phone, dispatcher, "ui.capture_som") }
                withTimeout(10_000) { script.firstChunk.await() }
                val chat = channel.invoke("harness.transport.describe", fields())
                assertEquals(fields("capabilities" to listOf("harness.remote.v3")), chat)
                script.continueUpload.complete(Unit)
                transfer.await()
            }
            assertEquals("completed", screenshot.text("state"))
            assertTrue(script.chunks >= 3)
            assertArrayEquals(image, File(screenshot.text("imagePath")).readBytes())
            val target = screenshot.uuid("requestId")
            val receipt = execute(script, phone, dispatcher, "request.status", fields("targetRequestId" to target))
            assertEquals("completed", receipt.text("state"))
            assertEquals(target, receipt.text("targetRequestId"))
            assertNotEquals(target, receipt.uuid("requestId"))
            assertFalse(client.closed)
            checkBackgroundReceipts(script, phone, book, target)
            binding = null
            start(script, "phone.status", deviceId = clientId)
            assertFalse(phone.receive(dispatcher::handle))
            val lost = script.command(fields("op" to "finish"))
            assertEquals("PHONE_REBIND_REQUIRED", lost.text("error"))
            assertEquals(clientId, lost.text("deviceId"))
        } finally {
            channel.close()
            server.close()
        }
    }

    /** 另一任务维持连接时，后台可以取同一主体的既有状态，不能新建任务或撤销已完成的任务。 */
    private suspend fun checkBackgroundReceipts(
        script: Script, phone: PhoneProtocol, book: PhoneRequestBook, target: String,
    ) = coroutineScope {
        val released = CompletableDeferred<Unit>()
        val activity = PhoneRequestActivity({ false }) { released.complete(Unit) }
        val dispatcher = PhoneDispatcher(this, "owner", book, System::currentTimeMillis, { ensureActive() }, activity) {
            _, _, _, _, waiting ->
            waiting(true)
            awaitCancellation()
        }
        val pending = PhoneRequest(UUID.randomUUID().toString(), "ui.tap", fields(), System.currentTimeMillis() + 30_000)
        assertEquals("awaiting_confirmation", dispatcher.handle(pending).state)
        try {
            suspend fun receive(op: String, targetId: String): JsonValue.JObject {
                val args = fields("targetRequestId" to targetId)
                script.command(fields("op" to "start", "action" to op, "args" to args))
                assertTrue(activity.receive(phone, dispatcher))
                val reply = script.command(fields("op" to "finish"))
                assertEquals(targetId, reply.uuid("targetRequestId"))
                assertNotEquals(targetId, reply.uuid("requestId"))
                assertTrue(activity.busy)
                return reply
            }
            val found = receive("request.status", target)
            assertEquals("completed", found.text("state"))
            assertEquals(false, JsonFields.bool(found, "resultAvailable"))
            val missing = receive("request.status", UUID.randomUUID().toString())
            val retired = receive("request.cancel", target)
            for (denied in listOf(missing, retired)) {
                assertEquals("denied", denied.text("state"))
                assertEquals("PHONE_BACKGROUND_DISABLED", denied.text("error"))
            }
        } finally {
            val args = fields("targetRequestId" to pending.id)
            dispatcher.handle(PhoneRequest(UUID.randomUUID().toString(), "request.cancel", args, pending.expires))
        }
        withTimeout(5_000) { released.await() }
    }

    private fun assertStatus(status: JsonValue.JObject) {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) {
            assertEquals("denied", status.text("state"))
            return
        }
        assertEquals("completed", status.text("state"))
        val result = JsonFields.obj(JsonFields.field(status, "result"))
        assertNotNull(JsonFields.obj(JsonFields.field(result, "policies")))
        assertNotNull(JsonFields.obj(JsonFields.field(result, "permissions")))
    }

    private fun dispatcher(scope: CoroutineScope, book: PhoneRequestBook, image: ByteArray): PhoneDispatcher {
        val actions = PhoneActions(context)
        return PhoneDispatcher(scope, "owner", book, System::currentTimeMillis, { scope.ensureActive() }) {
            request, owner, current, effect, waiting ->
            when (request.operation) {
                "phone.status" -> actions.execute(request.operation, request.args, owner, current, effect, waiting, connection.hostDeviceId)
                "ui.capture_som" -> PhoneResult(fields("snapshotId" to "snapshot"), image)
                else -> error("未预期的系统动作")
            }
        }
    }

    private suspend fun execute(
        script: Script, phone: PhoneProtocol, dispatcher: PhoneDispatcher, operation: String, args: JsonValue.JObject = fields(),
    ): JsonValue.JObject {
        start(script, operation, args, clientId)
        assertTrue(phone.receive(dispatcher::handle))
        val result = script.command(fields("op" to "finish"))
        assertEquals(clientId, result.text("deviceId"))
        return result
    }

    private fun start(script: Script, operation: String, args: JsonValue.JObject = fields(), deviceId: String? = null) {
        val target = if (deviceId == null) emptyArray() else arrayOf("deviceId" to deviceId)
        val start = script.command(fields("op" to "start", "action" to operation, "args" to args, *target))
        assertEquals(true, JsonFields.bool(start, "ready"))
        assertEquals("fixture", start.text("source"))
    }

    private fun png(): ByteArray {
        val bitmap = BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB)
        val random = Random(357)
        repeat(bitmap.height) { y -> repeat(bitmap.width) { x -> bitmap.setRGB(x, y, random.nextInt()) } }
        return ByteArrayOutputStream().use { output ->
            check(ImageIO.write(bitmap, "png", output))
            output.toByteArray()
        }
    }

    private class Wire : RemoteMessageTransport {
        lateinit var peer: Wire
        private var receiver: ((ByteArray) -> Unit)? = null
        private var onEnd: ((String) -> Unit)? = null
        @Volatile var closed = false
        override suspend fun send(bytes: ByteArray) = requireNotNull(peer.receiver).invoke(bytes)
        override fun onMessage(handler: (ByteArray) -> Unit) = AutoCloseable { receiver = null }.also { receiver = handler }
        override fun onClose(handler: (String) -> Unit) = AutoCloseable { onEnd = null }.also { onEnd = handler }
        override suspend fun close() {
            closed = true
            onEnd?.invoke("CLIENT_CLOSED")
        }
    }

    internal class Script(private val pauseImageUpload: Boolean = false) : RemoteRpcHostHandler, AutoCloseable {
        private val path = "tools/remote-interop/phone-loopback.mjs"
        private val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, path).isFile }
        private val node = System.getenv("OAI_NODE") ?: "node"
        private val process = ProcessBuilder(node, "--experimental-vm-modules", path)
            .directory(root).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val input = process.outputStream.bufferedWriter()
        private val output = process.inputStream.bufferedReader()
        val firstChunk = CompletableDeferred<Unit>()
        val continueUpload = CompletableDeferred<Unit>()
        var chunks = 0

        @Synchronized
        fun command(body: JsonValue.JObject): JsonValue.JObject {
            input.write(Json.canonical(body))
            input.newLine()
            input.flush()
            return requireNotNull(JsonFields.obj(RemoteWireJson.parse(requireNotNull(output.readLine()))))
        }

        fun loopback(scope: RemoteRpcConnectionScope, params: JsonValue.JObject) =
            command(JsonValue.JObject(params.fields + ("peer" to JsonValue.JString(scope.connectionId))))

        override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()

        override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject): JsonValue {
            if (method == "harness.transport.describe") return fields("capabilities" to listOf("harness.remote.v3"))
            check(method == "loopback.call")
            if (pauseImageUpload && JsonFields.string(params, "path") == "/oai/result") {
                chunks++
                if (chunks == 2) {
                    firstChunk.complete(Unit)
                    withTimeout(10_000) { continueUpload.await() }
                }
            }
            return loopback(scope, params)
        }

        override fun close() {
            input.close()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        }
    }
}
