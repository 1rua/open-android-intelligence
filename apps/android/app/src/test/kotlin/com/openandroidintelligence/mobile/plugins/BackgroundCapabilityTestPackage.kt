package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.plugin.wasm.KernelAbi
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.HexFormat

/** 签名测试插件，查询只访问测试替身提供的插件存储记录。 */
internal object BackgroundCapabilityTestPackage {
    const val ID = "org.example.background-records"
    const val READ = "kernel.store.read"
    const val BACKGROUND = "kernel.background.run"
    const val SCHEDULE = "kernel.scheduler.set"
    const val CANCEL = "kernel.scheduler.cancel"
    const val JOB_STATUS = "kernel.scheduler.read"
    const val ANDROID_PERMISSION_PRIMITIVE = "kernel.call-log.read"
    private const val VERSION = "1.0.0"
    private const val PAYLOAD = "payload/background-records.wasm"
    private const val SCHEMA = "schemas/background-records.json"
    private const val QUERY_PROPERTIES = """"limit":{"type":"integer","minimum":1},"query":{"type":"string"}"""

    fun query(id: String = ID, requiresAndroidPermission: Boolean = false): ByteArray {
        val primitives = setOf(READ, BACKGROUND) +
            if (requiresAndroidPermission) setOf(ANDROID_PERMISSION_PRIMITIVE) else emptySet()
        return pack(id, "query", READ, primitives, schema(QUERY_PROPERTIES))
    }

    fun scheduling(id: String): ByteArray = pack(
        id, "schedule", SCHEDULE, setOf(SCHEDULE, BACKGROUND),
        schema(
            """"runAt":{"type":"string"},"capabilityId":{"type":"string"},"capabilityVersion":{"type":"string"},"query":{"type":"object","additionalProperties":false,"properties":{$QUERY_PROPERTIES}}""",
            "runAt", "capabilityId", "capabilityVersion", "query",
        ),
    )

    fun cancellation(id: String): ByteArray = pack(
        id, "cancel", CANCEL, setOf(CANCEL, BACKGROUND), schema(""""jobId":{"type":"string"}""", "jobId"),
    )

    private fun schema(properties: String, vararg required: String): ByteArray =
        """{"type":"object","additionalProperties":false,"properties":{$properties},"required":${Json.canonical(Json.of(required.toList()))}}"""
            .encodeToByteArray()

    private fun pack(id: String, operation: String, primitive: String, primitives: Set<String>, schema: ByteArray): ByteArray {
        val author = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(author.public.encoded.copyOfRange(12, 44))
        // UI 回归使用独立系统权限，后台开关只更新插件自己的后台授权。
        val manifest = Json.of(mapOf(
            "schemaVersion" to "1.0",
            "plugin" to mapOf("id" to id, "version" to VERSION, "name" to "示例记录插件", "description" to "后台任务测试"),
            "author" to mapOf("algorithm" to "Ed25519", "publicKey" to publicKey),
            "runtime" to mapOf("type" to "protected-wasm", "abiVersion" to "1.0", "entrypoint" to KernelAbi.ENTRYPOINT, "payload" to PAYLOAD),
            "compatibility" to mapOf("androidHost" to ">=2.0.0 <3.0.0"),
            "capabilities" to mapOf(
                "provides" to listOf(mapOf("id" to "$id.$operation", "version" to VERSION, "schema" to SCHEMA)),
                "depends" to emptyList<String>(),
                "kernelPrimitives" to primitives.map { mapOf("id" to it, "version" to VERSION, "purpose" to "后台任务测试") },
            ),
            "security" to mapOf(
                "network" to emptyList<String>(),
                "background" to mapOf("requested" to true, "minimumIntervalSeconds" to 60),
                "resources" to mapOf("maxInvocationMillis" to 5000, "maxMemoryBytes" to 16_777_216,
                    "maxStorageBytes" to 10_485_760, "maxConcurrentInvocations" to 1, "maxDailyNetworkBytes" to 0),
            ),
            "ui" to mapOf("settings" to emptyList<String>(), "cards" to emptyList<String>()),
            "state" to mapOf("schemaVersion" to 1, "portableExport" to false),
        )) as JsonValue.JObject
        return TestAlpPackages.signedWasmFixture(manifest, listOf(PAYLOAD to primitiveBridge(primitive), SCHEMA to schema), author)
    }

    private fun primitiveBridge(primitive: String): ByteArray {
        val name = primitive.encodeToByteArray()
        // 原语名放在第二页，避开宿主的交换区。入口把输入交给内核，原样返回交换区中的响应。
        val call = hex("004180800441") + byteArrayOf(name.size.toByte()) + hex("2000200141004180201000ad0b")
        return hex("0061736d01000000") +
            section(1, hex("0260067f7f7f7f7f7f017f60027f7f017e")) +
            section(2, hex("01") + sized(KernelAbi.MODULE.encodeToByteArray()) + sized(KernelAbi.CALL.encodeToByteArray()) + hex("0000")) +
            section(3, hex("0101")) + section(5, hex("01010202")) +
            section(7, hex("02") + sized("memory".encodeToByteArray()) + hex("0200") +
                sized(KernelAbi.ENTRYPOINT.encodeToByteArray()) + hex("0001")) +
            section(10, hex("01") + sized(call)) +
            section(11, hex("0100418080040b") + sized(name))
    }

    private fun section(id: Int, bytes: ByteArray): ByteArray = byteArrayOf(id.toByte()) + sized(bytes)

    private fun sized(bytes: ByteArray): ByteArray {
        // 此小模块的名称、段和函数体长度都只需一个无符号 LEB128 字节。
        require(bytes.size < 128)
        return byteArrayOf(bytes.size.toByte()) + bytes
    }

    private fun hex(value: String): ByteArray = HexFormat.of().parseHex(value)
}
