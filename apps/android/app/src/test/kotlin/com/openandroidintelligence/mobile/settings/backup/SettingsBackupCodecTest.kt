package com.openandroidintelligence.mobile.settings.backup

import com.openandroidintelligence.gateway.schema.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupCodecTest {

    private fun decode(text: String) = SettingsBackupCodec.decode(text)

    private val appearance = AppearanceSection(
        theme = ThemeValue.DARK,
        dynamicColor = true,
        dynamicIconColor = false,
        palette = "INDIGO",
        reduceMotion = true,
        streamingHapticFeedback = true,
    )

    private val push = DevicePushSection(
        scope = PushScopeValue(
            packageIds = listOf("com.example.chat"),
            notificationKeywords = listOf("提醒"),
            senderAddresses = emptyList(),
            smsScopeMode = "ALL",
            smsKeywords = emptyList(),
        ),
        retentionHours = 24,
        maxEvents = 500,
        maxQueueBytes = 2 * 1_024 * 1_024,
    )

    @Test
    fun roundTripKeepsEverySupportedSetting() {
        val sections = SettingsBackupSections(
            appearance = appearance,
            notifications = NotificationsSection(replyAlertsEnabled = false),
            messageProcessing = MessageProcessingSection(delayMillis = 2_000),
            conversation = ConversationSection(
                listOf(
                    ConversationOrganizationValue(
                        profileId = "b".repeat(64),
                        agentId = "hermes",
                        sortMode = ConversationSection.SORT_CUSTOM,
                        customOrder = listOf("conv_b", "conv_a"),
                        folders = listOf(ConversationFolderValue("folder_x", "工作")),
                        assignments = mapOf("conv_a" to "folder_x"),
                    ),
                ),
            ),
            connection = ConnectionSection("https://core.example.test"),
            agents = AgentsSection(mapOf("b".repeat(64) to "hermes")),
            capabilities = CapabilitiesSection(
                mapOf(
                    "plugin:org.example:${"c".repeat(64)}:capability:read" to CapabilityPolicyValue(com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY),
                ),
            ),
            updates = UpdatesSection("STABLE"),
            notificationCollection = NotificationCollectionSection(packageIds = listOf("com.example.mail")),
            devicePush = push,
        )
        val text = SettingsBackupCodec.encode(
            sections = sections.encode(),
            appVersionName = "1.2.3",
            appVersionCode = 45,
            exportedAt = "2026-11-08T10:00:00Z",
        )
        val document = decode(text)
        assertEquals(SettingsBackupSchema.CURRENT_VERSION, document.schemaVersion)
        assertEquals("2026-11-08T10:00:00Z", document.exportedAt)
        assertEquals("1.2.3", document.appVersionName)
        assertEquals(45L, document.appVersionCode)
        assertTrue(document.ignoredFields.isEmpty())
        assertTrue("devicePushFilters" in document.sections)
        assertFalse("devicePush" in document.sections)
        assertFalse(text.contains("\"notificationContent\""))
        assertFalse(text.contains("\"smsContent\""))
        assertFalse(text.contains("\"allowedSources\""))
        assertFalse(text.contains("\"includeContent\""))
        val collection = document.sections.getValue(BackupSection.NOTIFICATION_COLLECTION.wireName)
        assertEquals(listOf("packageIds" to Json.of(listOf("com.example.mail"))), collection.fields)

        val restored = SettingsBackupSections.decode(document, setOf("EMBER", "INDIGO"))
        assertEquals(sections, restored)
    }

    @Test
    fun legacyPushSectionIsIgnoredWhileOtherSettingsRestore() {
        val text = """
            {"schemaVersion":1,"exportedAt":"2026-11-08T10:00:00Z","appVersionName":"1.0.0","appVersionCode":1,
             "settings":{"updates":{"channel":"PREVIEW"},"devicePush":{
               "scope":{"packageIds":["com.example.chat"],"senderAddresses":[],"smsScopeMode":"ALL",
                        "smsKeywords":[],"notificationContent":true,"smsContent":true},
               "retentionHours":24,"maxEvents":500,"maxQueueBytes":4194304}}}
        """.trimIndent()

        val document = decode(text)
        assertEquals(listOf("settings.devicePush"), document.ignoredFields)
        assertEquals(setOf("updates"), document.sections.keys)
        assertEquals(SettingsBackupSections(updates = UpdatesSection("PREVIEW")), SettingsBackupSections.decode(document))
    }

    @Test
    fun oldReaderCannotRestoreTheNewPushSectionWithoutItsKeywordFilter() {
        val sections = SettingsBackupSections(updates = UpdatesSection("PREVIEW"), devicePush = push)
        val text = SettingsBackupCodec.encode(sections.encode(), "1.2.3", 45, "2026-11-08T10:00:00Z")
        // 用旧版已知节名单验证新版推送节会被整节忽略，其他节仍能读取。
        val document = SettingsBackupCodec.decode(text, knownSections = setOf("devicePush", "updates"))

        assertEquals(1, document.schemaVersion)
        assertEquals(setOf("updates"), document.sections.keys)
        assertEquals(listOf("settings.devicePushFilters"), document.ignoredFields)
    }

    @Test
    fun exportRejectsPushKeywordsThatExceedTheImportByteBudget() {
        // 字符数低于 2 MiB，UTF-8 编码后的字节数超限。
        val keyword = "\u901a".repeat(700_000)
        val failure = assertThrows(SettingsBackupFormatException::class.java) { encodePush(keyword) }

        assertEquals(BackupFormatErrorCode.FILE_TOO_LARGE, failure.errorCode)
        assertEquals(listOf("2"), failure.detailArgs)
    }

    @Test
    fun pushOnlyBackupAtTheByteLimitCanBeReadAndTheNextByteIsRejected() {
        val limit = 2 * 1_024 * 1_024
        val seed = "\u901a"
        val keyword = seed + "a".repeat(limit - encodePush(seed).toByteArray(Charsets.UTF_8).size)
        val bytes = encodePush(keyword).toByteArray(Charsets.UTF_8)

        assertEquals(limit, bytes.size)
        val read = bytes.inputStream().use(SettingsBackupFile::readText)
        val restored = requireNotNull(SettingsBackupSections.decode(decode(read)).devicePush)
        assertEquals(listOf(keyword), restored.scope.notificationKeywords)

        val exportFailure = assertThrows(SettingsBackupFormatException::class.java) { encodePush(keyword + "a") }
        assertEquals(BackupFormatErrorCode.FILE_TOO_LARGE, exportFailure.errorCode)

        // 合法 JSON 加一个空格会越过文件上限，由文件入口拒绝。
        val importFailure = assertThrows(SettingsBackupFormatException::class.java) {
            (bytes + ' '.code.toByte()).inputStream().use(SettingsBackupFile::readText)
        }
        assertEquals(BackupFormatErrorCode.FILE_TOO_LARGE, importFailure.errorCode)
        assertEquals("文件过大，不是本 App 导出的设置文件。", importFailure.message)
    }

    @Test
    fun largeConversationBackupStillExportsWithOrWithoutPushFilters() {
        val folder = ConversationFolderValue("folder", "a".repeat(2 * 1_024 * 1_024))
        val conversation = ConversationSection(listOf(
            ConversationOrganizationValue("profile", "agent", ConversationSection.SORT_CUSTOM, emptyList(), listOf(folder), emptyMap()),
        ))
        listOf(null, push).forEach { pushSection ->
            val sections = SettingsBackupSections(conversation = conversation, devicePush = pushSection)
            val text = SettingsBackupCodec.encode(sections.encode(), "1.2.3", 45, "2026-11-08T10:00:00Z")
            assertEquals(sections, SettingsBackupSections.decode(decode(text)))

            val importFailure = assertThrows(SettingsBackupFormatException::class.java) {
                text.byteInputStream().use(SettingsBackupFile::readText)
            }
            assertEquals(BackupFormatErrorCode.FILE_TOO_LARGE, importFailure.errorCode)
        }
    }

    private fun encodePush(keyword: String): String {
        val section = push.copy(scope = push.scope.copy(notificationKeywords = listOf(keyword)))
        val sections = SettingsBackupSections(devicePush = section)
        return SettingsBackupCodec.encode(sections.encode(), "1.2.3", 45, "2026-11-08T10:00:00Z")
    }

    @Test
    fun olderAppearanceSectionWithoutStreamingHapticFeedbackDefaultsOff() {
        val text = Json.canonical(
            Json.of(
                mapOf(
                    "schemaVersion" to 1,
                    "exportedAt" to "2026-11-08T10:00:00Z",
                    "appVersionName" to "1.0.0",
                    "appVersionCode" to 1,
                    "settings" to mapOf(
                        "appearance" to mapOf(
                            "theme" to "SYSTEM",
                            "palette" to "EMBER",
                            "reduceMotion" to false,
                        ),
                    ),
                ),
            ),
        )

        val restored = SettingsBackupSections.decode(decode(text), setOf("EMBER")).appearance
        assertFalse(requireNotNull(restored).streamingHapticFeedback)
        assertEquals(1, decode(text).schemaVersion)
    }

    @Test
    fun exportedFileNeverContainsCredentialsOrIdentifiers() {
        val text = SettingsBackupCodec.encode(
            sections = SettingsBackupSections(appearance = appearance).encode(),
            appVersionName = "1.0.0",
            appVersionCode = 1,
            exportedAt = "2026-11-08T10:00:00Z",
        ).lowercase()
        // 这些是真实敏感字段名：文件里出现任何一个都意味着导出面被扩大。
        listOf(
            "password", "refresh", "credential", "token", "privatekey", "private_key",
            "installation_id", "installid", "keystore", "secret", "pairinggrant",
            "screenselection", "granted", "tls", "spki",
        ).forEach { forbidden ->
            assertFalse("备份文件不得包含 $forbidden：$text", text.contains(forbidden))
        }
    }

    @Test
    fun newerSchemaIsRejectedWithActionableMessage() {
        val text = Json.canonical(
            Json.of(
                mapOf(
                    "schemaVersion" to 99,
                    "exportedAt" to "2026-11-08T10:00:00Z",
                    "appVersionName" to "9.0.0",
                    "appVersionCode" to 900,
                    "settings" to mapOf("appearance" to mapOf("theme" to "DARK")),
                ),
            ),
        )
        val failure = assertThrows(SettingsBackupFormatException::class.java) { decode(text) }
        assertTrue(failure.message!!.contains("schemaVersion=99"))
        assertEquals(BackupFormatErrorCode.SCHEMA_VERSION_NEWER, failure.errorCode)
        assertEquals(listOf("99"), failure.detailArgs)
    }

    @Test
    fun malformedJsonCarriesAStableCodeAndKeepsTheCompatibleMessage() {
        val failure = assertThrows(SettingsBackupFormatException::class.java) { decode("{invalid") }
        assertEquals(BackupFormatErrorCode.INVALID_JSON, failure.errorCode)
        assertEquals("备份文件不是有效的 JSON。", failure.message)
    }

    @Test
    fun fieldTypeFailureCarriesTheFieldNameWithoutLosingTheCompatibleMessage() {
        val text = SettingsBackupCodec.encode(
            sections = mapOf("messageProcessing" to Json.of(mapOf("delayMillis" to "2500"))
                as com.openandroidintelligence.gateway.schema.JsonValue.JObject),
            appVersionName = "1.0.0",
            appVersionCode = 1,
            exportedAt = "2026-11-08T10:00:00Z",
        )
        val failure = assertThrows(SettingsBackupFormatException::class.java) {
            SettingsBackupSections.decode(decode(text))
        }
        assertEquals(BackupFormatErrorCode.FIELD_INTEGER_REQUIRED, failure.errorCode)
        assertEquals(listOf("delayMillis"), failure.detailArgs)
        assertEquals("字段 delayMillis 必须是整数。", failure.message)
    }

    @Test
    fun unknownSectionsAndFieldsAreReportedNotApplied() {
        val text = Json.canonical(
            Json.of(
                mapOf(
                    "schemaVersion" to 1,
                    "exportedAt" to "2026-11-08T10:00:00Z",
                    "appVersionName" to "1.0.0",
                    "appVersionCode" to 1,
                    "futureRoot" to true,
                    "settings" to mapOf(
                        "appearance" to mapOf(
                            "theme" to "DARK",
                            "dynamicColor" to true,
                            "dynamicIconColor" to false,
                            "palette" to "EMBER",
                            "reduceMotion" to false,
                            "futureField" to "x",
                        ),
                        "unknownSection" to mapOf("a" to 1),
                    ),
                ),
            ),
        )
        val document = decode(text)
        assertEquals(setOf("futureRoot", "settings.unknownSection", "settings.appearance.futureField"), document.ignoredFields.toSet())
        assertTrue("unknownSection" !in document.sections)
        assertEquals(setOf("appearance"), document.sections.keys)
    }

    @Test
    fun missingSectionsDecodeToAbsentSettingsInsteadOfDefaults() {
        val text = Json.canonical(
            Json.of(
                mapOf(
                    "schemaVersion" to 1,
                    "exportedAt" to "2026-11-08T10:00:00Z",
                    "appVersionName" to "1.0.0",
                    "appVersionCode" to 1,
                    "settings" to mapOf("updates" to mapOf("channel" to "PREVIEW")),
                ),
            ),
        )
        val sections = SettingsBackupSections.decode(decode(text))
        assertEquals(UpdatesSection("PREVIEW"), sections.updates)
        assertEquals(null, sections.appearance)
        assertEquals(null, sections.notifications)
        assertEquals(null, sections.capabilities)
    }

    @Test
    fun exportsBeyondAnyArbitraryCountAreStillImportable() {
        // 导出侧不设条数上限，导入侧就不能设：否则用户导出的文件自己读不回来。
        val organizations = ConversationSection(
            (1..80).map { index ->
                ConversationOrganizationValue(
                    profileId = index.toString().padStart(64, '0'),
                    agentId = "agent-$index",
                    sortMode = ConversationSection.SORT_UPDATED,
                    customOrder = emptyList(),
                    folders = emptyList(),
                    assignments = emptyMap(),
                )
            },
        )
        val messageProcessing = MessageProcessingSection(delayMillis = 30_000)
        val policies = CapabilitiesSection(
            (1..400).associate { index ->
                "plugin:example:$index" to CapabilityPolicyValue(com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL)
            },
        )
        val text = SettingsBackupCodec.encode(
            sections = SettingsBackupSections(
                conversation = organizations,
                messageProcessing = messageProcessing,
                capabilities = policies,
            ).encode(),
            appVersionName = "1.0.0",
            appVersionCode = 1,
            exportedAt = "2026-11-08T10:00:00Z",
        )
        val restored = SettingsBackupSections.decode(decode(text))
        assertEquals(80, restored.conversation!!.organizations.size)
        assertEquals(30_000, restored.messageProcessing!!.delayMillis)
        assertEquals(400, restored.capabilities!!.policies.size)
    }

    @Test
    fun invalidValuesRejectTheWholeFile() {
        fun reject(settings: Map<String, Any?>): Throwable {
            val text = Json.canonical(
                Json.of(
                    mapOf(
                        "schemaVersion" to 1,
                        "exportedAt" to "2026-11-08T10:00:00Z",
                        "appVersionName" to "1.0.0",
                        "appVersionCode" to 1,
                        "settings" to settings,
                    ),
                ),
            )
            return assertThrows(SettingsBackupFormatException::class.java) {
                SettingsBackupSections.decode(decode(text), setOf("EMBER", "INDIGO"))
            }
        }
        assertTrue(
            reject(mapOf("appearance" to mapOf("theme" to "NEON", "palette" to "EMBER"))).message!!.contains("theme"),
        )
        assertTrue(
            reject(mapOf("appearance" to mapOf("theme" to "DARK", "palette" to "UNKNOWN"))).message!!.contains("palette"),
        )
        assertTrue(reject(mapOf("messageProcessing" to mapOf("delayMillis" to 60_000))).message!!.contains("delayMillis"))
        assertTrue(
            reject(mapOf("connection" to mapOf("gatewayUrl" to "ftp://nope"))).message!!.contains("gatewayUrl"),
        )
        assertTrue(
            reject(mapOf("updates" to mapOf("channel" to "NIGHTLY"))).message!!.contains("channel"),
        )
        assertTrue(reject(mapOf("notifications" to mapOf("replyAlertsEnabled" to "yes"))).message!!.contains("replyAlertsEnabled"))
    }

    @Test
    fun brokenJsonAndMissingMetadataFailWithReadableErrors() {
        assertTrue(
            assertThrows(SettingsBackupFormatException::class.java) { decode("{not json") }.message!!.contains("JSON"),
        )
        assertTrue(
            assertThrows(SettingsBackupFormatException::class.java) {
                decode("""{"schemaVersion":1,"settings":{}}""")
            }.message!!.contains("导出时间"),
        )
    }

    @Test
    fun canonicalEncodingIsStableAcrossKeyOrder() {
        val first = SettingsBackupCodec.encode(
            sections = SettingsBackupSections(
                connection = ConnectionSection("https://a.example"),
                notifications = NotificationsSection(true),
            ).encode(),
            appVersionName = "1.0.0",
            appVersionCode = 1,
            exportedAt = "2026-11-08T10:00:00Z",
        )
        val second = SettingsBackupCodec.encode(
            sections = SettingsBackupSections(
                notifications = NotificationsSection(true),
                connection = ConnectionSection("https://a.example"),
            ).encode(),
            appVersionName = "1.0.0",
            appVersionCode = 1,
            exportedAt = "2026-11-08T10:00:00Z",
        )
        assertEquals(first, second)
    }
}
