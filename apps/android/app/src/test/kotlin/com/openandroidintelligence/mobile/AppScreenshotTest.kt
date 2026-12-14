package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.mobile.onboarding.buildVisiblePermissions
import com.openandroidintelligence.mobile.onboarding.PermissionStatus
import com.openandroidintelligence.mobile.onboarding.screens.PermissionsScreen
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityProviderSelector
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryAuditSink
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.mobile.onboarding.screens.WelcomeScreen
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.push.PushConfiguration
import com.openandroidintelligence.mobile.push.SmsPushSection
import com.openandroidintelligence.mobile.push.SmsPushSettings
import com.openandroidintelligence.mobile.settings.capabilities.CapabilityDetailLayout
import com.openandroidintelligence.mobile.settings.capabilities.DeviceCapabilityReadiness
import com.openandroidintelligence.mobile.settings.capabilities.DeviceCapabilitiesScreen
import com.openandroidintelligence.mobile.settings.capabilities.NotificationReadScopeInlineSection
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val SCREENSHOT_ROOT = "app-screenshot-surface"
private const val PRESS_SETTLE_MILLIS = 320L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w393dp-h850dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppScreenshotTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var contentView: View

    @Test
    fun compactLoginKeepsTheProviderIdleUntilRelease() {
        val providers = mutableListOf<String>()
        mount {
            RemoteLoginScreen(
                busy = false, connected = false, signedIn = false, initialOrigin = "", error = null,
                onOpenSettings = {}, onLogin = { _, _, _ -> }, onScanPairing = {},
                onOAuthLogin = { providers.add(it) },
            )
        }
        val action = compose.onNodeWithText(context.getString(UiR.string.remote_login_github))
        captureGesture("login-light-compact", action) { providers.size }
        assertEquals(listOf("github"), providers)
    }

    @Test
    fun largeTextWelcomeKeepsTheStartActionVisibleBelowTheScrollablePage() {
        var starts = 0
        mount(dark = true, fontScale = 1.5f) { WelcomeScreen(onStart = { starts++ }) }
        compose.onNodeWithText(context.getString(UiR.string.conn_onboarding_welcome_hero_title)).assertIsDisplayed()
        captureGesture("welcome-dark-large-text", compose.onNodeWithTag("onboarding-welcome-start")) { starts }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h540dp-mdpi")
    fun compactBubbleKeepsItsDraftUntilReleaseAndSendsInTheOpenSession() {
        captureBubble("bubble-dark-compact", 1f)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h540dp-mdpi")
    fun compactBubbleKeepsSendReachableWithLargeText() {
        captureBubble("bubble-dark-compact-large", 1.5f)
    }

    private fun captureBubble(name: String, fontScale: Float) {
        val job = SupervisorJob()
        val host = BubbleHistory()
        val controller = WorkbenchController(
            CoroutineScope(job + Dispatchers.Unconfined), host, host,
            { ConversationScope("profile", "gateway", "account", "installation") },
            supportsApprovalCards = true,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
            mediaDispatcher = Dispatchers.Unconfined,
        )
        val pickers = ConversationAttachmentPickers(camera = {}, gallery = {}, document = {}, receive = { false }, paste = {})
        try {
            controller.openThread("planning")
            controller.editDraft("再加一份行李清单。")
            mount(dark = true, fontScale = fontScale) {
                BubbleChat(
                    controller, status = null, pickers = pickers, modifier = Modifier.fillMaxSize(), title = "周末计划",
                    onClose = {}, onLogout = {}, settings = { _, _, _ -> },
                )
            }
            compose.onNodeWithText("上午逛公园", substring = true).assertIsDisplayed()
            captureGesture(name, compose.onNodeWithTag("chat-composer-send")) { host.sent.size }
            assertEquals(listOf("planning" to "再加一份行李清单。"), host.sent)
        } finally {
            controller.close()
            job.cancel()
        }
    }

    @Test
    fun permissionsOfferAPreviewWithoutRequestingAnything() {
        var advances = 0
        mount {
            PermissionsScreen(
                entries = buildVisiblePermissions(setOf("kernel.sms.send")),
                statuses = mapOf("camera" to PermissionStatus.DENIED, "sms-send" to PermissionStatus.BLOCKED),
                onRequestPermission = { error("翻页不能申请权限") },
                onOpenSystemSettings = { error("翻页不能打开系统设置") },
                onNext = { advances++ }, onSkipOptional = { error("未点击跳过") }, onBack = {},
            )
        }
        captureGesture("permissions-light-compact", compose.onNodeWithTag("onboarding-permissions-next")) { advances }
    }

    @Test
    fun compactSettingsGroupsKeepEveryDestinationReachable() {
        val environment = settingsEnvironment()
        mount { SettingsScreen(environment, onBack = {}) }
        val category = compose.onNodeWithText(context.getString(UiR.string.settings_title_appearance))
        captureGesture("settings-light-compact", category) {
            compose.onAllNodesWithText(context.getString(UiR.string.settings_color_dynamic)).fetchSemanticsNodes().size
        }
        compose.onNodeWithText(context.getString(UiR.string.settings_color_dynamic)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1100dp-h880dp-mdpi")
    fun wideSettingsKeepTheSelectedDetailVisibleWhilePressingAnotherCategory() {
        val environment = settingsEnvironment()
        mount(dynamic = true) { SettingsScreen(environment, onBack = {}) }
        compose.onNodeWithText(context.getString(UiR.string.settings_title_appearance)).performClick()
        val category = compose.onNodeWithText(context.getString(UiR.string.conn_screen_title)).assertIsDisplayed()
        val detail = compose.onNodeWithText(context.getString(UiR.string.settings_color_dynamic)).assertIsDisplayed()
        assertTrue(category.fetchSemanticsNode().boundsInRoot.right < detail.fetchSemanticsNode().boundsInRoot.left)
        val disconnected = context.getString(UiR.string.remote_conversation_not_ready)
        captureGesture("settings-dynamic-wide", category) {
            compose.onAllNodesWithText(disconnected).fetchSemanticsNodes().size
        }
        compose.onNodeWithText(disconnected).assertIsDisplayed()
    }

    @Test fun smsModesKeepTheSwitchOnWhileChoosingAnAction() {
        val policy = androidx.compose.runtime.mutableStateOf(CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY))
        var changes = 0
        val config = PushConfiguration(sms = SmsPushSettings(enabled = true))
        mount(dark = true, dynamic = true) {
            CapabilityDetailLayout(
                BuiltInDeviceCapability.SMS, policy.value, DeviceCapabilityReadiness(true, setOf("sms")),
                editable = true, presentation = SettingsPresentation.SCREEN, onBack = {},
                onPolicyChange = { changes++; policy.value = it },
            ) {
                SmsPushSection(config, directory = null, saving = false, onConfigurationChange = { error("不应触发推送") })
            }
        }
        captureGesture("capability-sms-dark", compose.onNodeWithTag("capability-mode:sms:AUTOMATIC")) { changes }
        assertEquals(CapabilityAuthorizationMode.AUTOMATIC, policy.value.mode)
        assertTrue(policy.value.enabled)
    }

    @Test fun notificationReadScopeHasOneApplicationPicker() {
        mount {
            CapabilityDetailLayout(
                BuiltInDeviceCapability.NOTIFICATION, CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY),
                DeviceCapabilityReadiness(true, setOf("notifications")), editable = true,
                presentation = SettingsPresentation.SCREEN, onBack = {}, onPolicyChange = {},
                coreFooter = { NotificationReadScopeInlineSection(SettingsPresentation.SCREEN) },
                configuration = {},
            )
        }
        compose.onNodeWithTag("notification-select-apps").assertIsDisplayed()
        capture(drawPage(), "capability-notification-light")
    }

    @Test fun deviceCapabilityRowsOpenOnlyTheirOwnCategory() {
        val environment = settingsEnvironment()
        val selected = mutableListOf<BuiltInDeviceCapability>()
        mount {
            DeviceCapabilitiesScreen(environment, SettingsPresentation.SCREEN, {}, { selected.add(it) }, {})
        }
        captureGesture("capability-list-light", compose.onNodeWithTag("capability-entry:sms")) { selected.size }
        assertEquals(listOf(BuiltInDeviceCapability.SMS), selected)
    }

    private fun settingsEnvironment(): PlatformSettingsEnvironment {
        val trustMode = DeveloperTrustMode()
        val sink = InMemoryAuditSink()
        val audit = AndroidAuditStore(sink)
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        return PlatformSettingsEnvironment(
            trustMode = trustMode, audit = audit, auditSink = sink, allowDeveloperTrustMode = false,
            kernel = PluginKernel(
                hostEnvelope = HostEnvelope(primitives = emptySet()), phoneLimits = PhoneLimits(primitives = emptySet()),
                runtimes = emptyMap(), audit = audit, trustMode = trustMode, nativeLoader = NativePluginLoader(trustMode),
                providerSelector = CapabilityProviderSelector(phoneDefaults = emptyMap()),
                grants = { grants.currentKernelGrant(it) },
            ),
            pairingGrants = grants, appearance = AppearancePreferences(context),
        )
    }

    private fun mount(
        dark: Boolean = false,
        dynamic: Boolean = false,
        fontScale: Float = 1f,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            contentView = LocalView.current
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                OpenAndroidIntelligenceTheme(darkTheme = dark, dynamicColor = dynamic) {
                    Surface(Modifier.fillMaxSize().testTag(SCREENSHOT_ROOT), content = content)
                }
            }
        }
        compose.onNodeWithTag(SCREENSHOT_ROOT).assertIsDisplayed()
    }

    private fun captureGesture(name: String, action: SemanticsNodeInteraction, count: () -> Int) {
        action.assertIsDisplayed()
        val resting = drawPage()
        compose.mainClock.autoAdvance = false
        val pressed = try {
            action.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(PRESS_SETTLE_MILLIS)
            compose.waitForIdle()
            assertEquals("按住时不得执行操作", 0, count())
            drawPage()
        } finally {
            action.performTouchInput { up() }
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        assertEquals("松手后只执行一次操作", 1, count())
        assertFalse("静息和按住时的截图必须有可见差异", resting.sameAs(pressed))
        capture(resting, "$name-resting")
        capture(pressed, "$name-pressed")
    }

    private fun drawPage(): Bitmap {
        val bounds = compose.onNodeWithTag(SCREENSHOT_ROOT).fetchSemanticsNode().boundsInRoot
        return compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.roundToInt(), bounds.height.roundToInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            contentView.draw(canvas)
            bitmap
        }
    }

    private fun capture(bitmap: Bitmap, name: String) {
        val golden = File("src/test/resources/screenshots/$name.png")
        if (System.getProperty("roborazzi.test.record") != "true") {
            check(System.getProperty("roborazzi.test.verify") == "true") { "截图测试必须启用比对" }
            assertTrue("缺少截图基准 ${golden.path}", golden.isFile)
        }
        bitmap.captureRoboImage(golden, RoborazziOptions(captureType = RoborazziOptions.CaptureType.Screenshot()))
    }
}

/** 只替换外部会话与目录服务，历史加载和草稿发送仍经过真实控制器。 */
private class BubbleHistory : ConversationRepository, AgentCommandCatalogRepository {
    // 固定墙上时钟，在本地与使用 UTC 的 CI 上都展示同一时间。
    private val start = LocalDateTime.of(2026, 1, 1, 8, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    val sent = mutableListOf<Pair<String, String>>()
    override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("local"), emptyList())
    override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
    override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
        listOf(
            TimelineMessage("question", "user", listOf(MessagePart.Text("周末怎么安排？")), start),
            TimelineMessage("reply", "assistant", listOf(MessagePart.Text("上午逛公园，下午去美术馆。")), start + 5_000),
        ),
        null,
    )

    override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
        sent += conversationId to message.text
        return MessageAcceptance("sent", message.clientMessageId.value)
    }

    override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("意外创建会话")
    override suspend fun submitBatch(batch: MessageBatch) = error("意外发送一批消息")
    override suspend fun submitMessage(message: OutgoingMessage) = error("未指定会话")
    override suspend fun cancelGeneration(generationId: String, requestId: String) = error("意外停止生成")
}
