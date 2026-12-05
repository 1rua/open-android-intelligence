package com.openandroidintelligence.plugin.wasm

import com.openandroidintelligence.plugin.pkg.PluginIdentity
import com.openandroidintelligence.kernel.ResourceBudget
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** 在 JVM 中通过 Chicory 的实际内核 ABI 运行 Cargo 构建产物。 */
class CompiledReferencePluginTest {
    private fun module(name:String):ByteArray {
        var directory=File(checkNotNull(System.getProperty("user.dir"))).absoluteFile
        while(true) {
            val file=File(directory,"plugins/target/wasm32-unknown-unknown/release/$name.wasm")
            if(file.isFile) return file.readBytes()
            directory=directory.parentFile ?: error("Compile Rust reference plugins before this integration test")
        }
    }
    private val budget=ResourceBudget(5000,16L*1024*1024,65536,1,0)
    @Test fun allReadPluginsReturnMediatedRecordsInsteadOfEchoingTheRequest() {
        for((name,primitive) in listOf("sms" to "kernel.sms.read","notifications" to "kernel.notifications.read","call_log" to "kernel.call-log.read")) {
            val identity=PluginIdentity("org.example.$name","author", "1.0.0")
            val input="{\"limit\":1}".toByteArray()
            val records="{\"records\":[{\"id\":\"actual-provider-record\"}]}".toByteArray()
            var calls=0
            val runtime=ChicoryPluginRuntime(InvocationBudget(5000,16L*1024*1024,65536),{module(name)},mediatedCall={ actual,id,args ->
                assertEquals(identity,actual);assertEquals(primitive,id);assertArrayEquals(input,args);calls++;records
            })
            assertArrayEquals(records,runtime.invoke(identity,budget,input));assertEquals(1,calls)
        }
    }
    @Test fun smsQueryTreatsFieldNamesInSenderValuesAsData() {
        val identity = PluginIdentity("org.example.sms", "author", "1.0.0")
        // 三个字段名作为合法发送方值出现，请求不使用查询 schema 禁止的 operation 字段。
        val input = """{"senders":["subscriptionId","recipient","text"]}""".toByteArray()
        // 这是内核应返回的查询记录，插件必须原样透传，不能回显请求参数。
        val expectedRecords = """
            {"records":[{"id":"42","sender":"recipient","text":"provider record","timestamp":1700000000000,"read":true}]}
        """.trimIndent().toByteArray()
        val calls = mutableListOf<String>()
        val runtime = ChicoryPluginRuntime(
            InvocationBudget(5000, 16L * 1024 * 1024, 65536),
            { module("sms") },
            mediatedCall = { _, primitive, request ->
                calls.add(primitive)
                assertArrayEquals(input, request)
                expectedRecords
            },
        )

        assertArrayEquals(expectedRecords, runtime.invoke(identity, budget, input))
        assertEquals(listOf("kernel.sms.read"), calls)
    }

    @Test fun smsSendsThroughKernelWithExplicitOrOmittedSubscription() {
        val identity = PluginIdentity("org.example.sms", "author", "1.0.0")
        val requests = listOf(
            """{"recipient":"+15550001","text":"example","subscriptionId":2}""",
            """{"recipient":"+15550001","text":"example"}""",
        ).map(String::encodeToByteArray)
        val receipt = """{"status":"sent"}""".encodeToByteArray()
        val observed = mutableListOf<String>()
        val runtime = ChicoryPluginRuntime(
            InvocationBudget(5000, 16L * 1024 * 1024, 65536), { module("sms") },
            mediatedCall = { actual, id, args ->
                assertEquals(identity, actual)
                assertEquals("kernel.sms.send", id)
                observed.add(args.decodeToString())
                receipt
            },
        )
        requests.forEach { input -> assertArrayEquals(receipt, runtime.invoke(identity, budget, input)) }
        assertEquals(requests.map(ByteArray::decodeToString), observed)
    }
    @Test fun aKernelDenialNeverProducesTheRequestedRecords() {
        val runtime=ChicoryPluginRuntime(InvocationBudget(5000,16L*1024*1024,65536),{module("sms")},mediatedCall={_,_,_ -> error("LOCAL_GRANT_DENIED")})
        val failure=runCatching { runtime.invoke(PluginIdentity("org.example.sms","author","1.0.0"),budget,"{}".toByteArray()) }.exceptionOrNull()
        assertNotNull(failure)
    }
}
