package com.openandroidintelligence.screen

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowAccessibilityWindowInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NativePhoneScreenTest {
    @Before fun prepare() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restore() { Dispatchers.resetMain() }
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private fun request(id: String, taskId: String = "task") = ControlAccessBinding(RemoteControlPrincipal(
        ControlOrigin.fromCanonical("https://remote.example"), "account", "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)),
        1, "connection", 1).let { access -> PhoneExecutionContext(ControlRequestScope(ControlTaskScope(access.principal, taskId, 1, "process"), id),
        access, "sha256:" + "c".repeat(64), {}, {}) }
    private fun snapshotId(result: PhoneControlResult) = (result.result.values.getValue("snapshotId") as ControlValue.Text).value
    private class Backend : ScreenBackend {
        var reads = 0; val effects = mutableListOf<String>()
        var afterRead: () -> Unit = {}
        var afterEffect: () -> Unit = {}
        override fun availability(): String? = null
        override fun read(query: ScreenReadQuery): ScreenSnapshot {
            reads++
            afterRead()
            return ScreenSnapshot("revision", "hash", null, ScreenDisplay(100, 200, 0), "example", 1, emptyList(), emptyList(), false)
        }
        override suspend fun execute(
            expectedRevision: String, action: ScreenAction, observeAfterAction: Boolean, beforeDispatch: () -> Unit,
        ): ScreenActionResult {
            beforeDispatch()
            checkNotNull(currentCoroutineContext()[ScreenControlLease]).dispatchSystemEffect { true }
            effects += (action as ScreenAction.Global).globalAction
            afterEffect()
            return ScreenActionResult(true, null)
        }
    }
    @Test fun entireActionQuietWaitAndObservationRetainsGlobalLease() = runTest {
        val backend = Backend(); val port = NativePhoneScreen(app, backend)
        val a = request("native-request-00001"); val b = request("native-request-00002")
        val snapshot = snapshotId(port.execute(a, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        val first = async { port.execute(a, ControlOperation.Screen(snapshot, ScreenAction.Global("back")), {}, { true }) }
        runCurrent(); val second = async { port.execute(b, ControlOperation.Screen(snapshot, ScreenAction.Global("home")), {}, { true }) }
        runCurrent(); assertEquals(listOf("back"), backend.effects)
        advanceTimeBy(399); runCurrent(); assertEquals(listOf("back"), backend.effects)
        advanceTimeBy(1); runCurrent(); assertTrue(first.isCompleted); assertEquals(listOf("back", "home"), backend.effects)
        advanceTimeBy(400); runCurrent(); assertTrue(second.isCompleted)
    }
    @Test fun 本机同意后须等执行浮层首帧再复核触控() = runTest {
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val protected = ScreenBounds(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
        val ui = object : PhoneLocalControlUi {
            override val protectedBounds get() = if (ready.isCompleted) ScreenBounds(80, 0, 100, 40) else protected
            override suspend fun confirm(requestId: String, capability: String, localParameters: String?) = error("本用例已批准")
            override suspend fun executing(requestId: String) = error("本用例由内核进入执行态")
            override suspend fun finish(requestId: String) = error("本用例仅验证端口")
            override fun emergencyStop() = error("本用例不触发急停")
        }
        val previous = PhoneLocalControlUiRegistry.current
        PhoneLocalControlUiRegistry.current = ui
        try {
            val backend = Backend()
            val port = NativePhoneScreen(app, backend, SomFrameSource { error("操作未请求截图") }, nextLayoutFrame = { ready.await() })
            val request = request("approved-control-layout")
            val id = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
            val job = async { port.execute(request, ControlOperation.Screen(id, ScreenAction.Global("back")), {}, { true }) }
            runCurrent()
            assertTrue(backend.effects.isEmpty())
            ready.complete(Unit)
            advanceUntilIdle()
            job.await()
            assertEquals(listOf("back"), backend.effects)
        } finally { PhoneLocalControlUiRegistry.current = previous }
    }
    @Test fun controlDoesNotReturnTreeWithoutIndependentReadPermission() = runTest {
        val backend = Backend(); val port = NativePhoneScreen(app, backend); val request = request("native-request-00003")
        val snapshot = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        val action = async { port.execute(request, ControlOperation.Screen(snapshot, ScreenAction.Global("back")), {}, { false }) }
        advanceUntilIdle()
        assertEquals(1, backend.reads)
        assertEquals(ControlValue.Text("SCREEN_READ_PERMISSION_REQUIRED"), action.await().ui!!.values["observationError"])
        assertEquals(ControlValue.Null, action.await().ui!!.values["snapshotId"])
    }
    @Test fun 动作确认后撤销读屏许可保留动作且不读取树() = runTest {
        val backend = Backend()
        val port = NativePhoneScreen(app, backend)
        val context = request("action-before-read-revoked")
        val snapshot = snapshotId(port.execute(context, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        var readAllowed = true
        var confirmations = 0
        backend.afterEffect = { readAllowed = false }
        val actionContext = context.copy(confirmScreenEffect = {
            assertEquals(listOf("home"), backend.effects)
            confirmations++
        })

        val action = port.execute(actionContext, ControlOperation.Screen(snapshot, ScreenAction.Global("home")),
            revalidate = { if (!readAllowed) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED") },
            mayRead = { assertEquals(1, confirmations); readAllowed })

        assertEquals(1, confirmations)
        assertEquals(listOf("home"), backend.effects)
        assertEquals(1, backend.reads)
        assertEquals(ControlValue.Boolean(true), action.result.values["performed"])
        val observation = requireNotNull(action.ui).values
        assertEquals(ControlValue.Null, observation["snapshotId"])
        assertEquals(ControlValue.Text("SCREEN_READ_PERMISSION_REQUIRED"), observation["observationError"])
    }

    @Test fun 取消静默等待时动作已确认且只上报一次() = runTest {
        val backend = Backend()
        val port = NativePhoneScreen(app, backend)
        val context = request("action-observation-cancelled")
        val snapshot = snapshotId(port.execute(context, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        var confirmations = 0
        var observations = 0
        val actionContext = context.copy(confirmScreenEffect = {
            assertEquals(listOf("home"), backend.effects)
            confirmations++
        })
        val action = async {
            port.execute(actionContext, ControlOperation.Screen(snapshot, ScreenAction.Global("home")), {}, {
                observations++
                true
            })
        }

        runCurrent()
        assertEquals(1, confirmations)
        assertFalse(action.isCompleted)
        action.cancelAndJoin()

        assertEquals(1, confirmations)
        assertEquals(0, observations)
        assertEquals(1, backend.reads)
        assertEquals(listOf("home"), backend.effects)
    }

    @Test fun 动作确认写入失败时向上游传播异常() = runTest {
        val backend = Backend()
        val port = NativePhoneScreen(app, backend)
        val context = request("action-confirmation-failed")
        val snapshot = snapshotId(port.execute(context, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        val actionContext = context.copy(confirmScreenEffect = { throw ControlRequestException("TEST_LEDGER_WRITE_FAILED") })

        val failure = runCatching {
            port.execute(actionContext, ControlOperation.Screen(snapshot, ScreenAction.Global("home")), {}, {
                error("确认写入失败后应停止观察")
            })
        }.exceptionOrNull()

        assertEquals("TEST_LEDGER_WRITE_FAILED", (failure as? ControlRequestException)?.code)
        assertEquals(listOf("home"), backend.effects)
        assertEquals(1, backend.reads)
    }

    @Test fun 动作后读取期间撤权时丢弃新树和前台包名() = runTest {
        val backend = Backend()
        val port = NativePhoneScreen(app, backend)
        val context = request("action-read-revoked")
        val snapshot = snapshotId(port.execute(context, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        var readAllowed = true
        backend.afterRead = { readAllowed = false }

        val action = port.execute(context, ControlOperation.Screen(snapshot, ScreenAction.Global("home")),
            revalidate = {}, mayRead = { readAllowed })

        assertEquals(2, backend.reads)
        assertEquals(listOf("home"), backend.effects)
        assertEquals(ControlValue.Boolean(true), action.result.values["performed"])
        val observation = requireNotNull(action.ui).values
        assertEquals(ControlValue.Null, observation["snapshotId"])
        assertEquals(ControlValue.Null, observation["foregroundPackage"])
        assertEquals(ControlValue.Null, observation["packageName"])
        assertEquals(ControlValue.Text("SCREEN_READ_PERMISSION_REQUIRED"), observation["observationError"])
    }

    @Test fun 首次派发记录写入期间撤权时向上游明确返回未执行() = runTest {
        val backend = Backend()
        val port = NativePhoneScreen(app, backend)
        val context = request("action-before-system-revoked")
        val snapshot = snapshotId(port.execute(context, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        var records = 0
        val failure = runCatching {
            port.execute(context.copy(beforeDispatch = { records++ }), ControlOperation.Screen(snapshot, ScreenAction.Global("home")),
                revalidate = { if (records != 0) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED") },
                mayRead = { true })
        }.exceptionOrNull()

        assertEquals(1, records)
        assertTrue(backend.effects.isEmpty())
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", (failure as? ScreenEffectNotStartedException)?.code)
    }

    @Suppress("DEPRECATION")
    @Test fun 持久写入期间窗口代次变化时真实原生路径返回未执行() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val shadowService = Shadow.extract<ShadowAccessibilityService>(service)
        ScreenAccessibilityConnection.connect(service)
        fun installWindow() {
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "org.example.target"; isVisibleToUser = true; isEnabled = true
                setBoundsInScreen(Rect(0, 0, 100, 100))
            }
            val window = AccessibilityWindowInfo.obtain()
            Shadow.extract<ShadowAccessibilityWindowInfo>(window).apply {
                setId(9); setType(AccessibilityWindowInfo.TYPE_APPLICATION); setActive(true); setRoot(root)
                setBoundsInScreen(Rect(0, 0, 100, 100))
            }
            shadowService.setWindows(listOf(window))
        }
        try {
            val runtime = AndroidAccessibilityRuntime(app)
            val port = NativePhoneScreen(app, AndroidScreenBackend(runtime))
            val context = request("window-generation-during-fence")
            installWindow()
            val snapshot = snapshotId(port.execute(context, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
            installWindow()
            val generation = runtime.generation()
            var records = 0
            val failure = runCatching {
                port.execute(context.copy(beforeDispatch = {
                    records++
                    ScreenAccessibilityConnection.changed(AccessibilityEvent.TYPE_WINDOWS_CHANGED)
                }), ControlOperation.Screen(snapshot, ScreenAction.Global("home")), {}, { false })
            }.exceptionOrNull()

            assertEquals("实际异常为 $failure", 1, records)
            assertTrue(runtime.generation() > generation)
            assertTrue(shadowService.globalActionsPerformed.isEmpty())
            assertEquals("实际异常为 $failure", "SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        } finally { ScreenAccessibilityConnection.disconnect(service) }
    }

    @Test fun 纯读取完成时撤权仍拒绝交付() = runTest {
        val backend = Backend()
        val port = NativePhoneScreen(app, backend)
        var readAllowed = true
        backend.afterRead = { readAllowed = false }
        val failure = runCatching {
            port.execute(request("dump-read-revoked"), ControlOperation.DumpTree(ScreenReadQuery()),
                revalidate = { if (!readAllowed) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED") },
                mayRead = { readAllowed })
        }.exceptionOrNull()

        assertEquals(1, backend.reads)
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", (failure as? ControlRequestException)?.code)
    }

    @Test fun snapshotFromAnotherTaskAndLockScreenRefuseBeforeEffect() = runTest {
        val backend = Backend(); val port = NativePhoneScreen(app, backend); val request = request("native-request-00004")
        val snapshot = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        try { port.execute(request("native-request-00005", "other-task"), ControlOperation.Screen(snapshot, ScreenAction.Global("back")), {}, { true }); fail("应拒绝跨任务快照") }
        catch (failure: ControlRequestException) { assertEquals("SNAPSHOT_STALE", failure.code) }
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        try { port.execute(request, ControlOperation.Screen(snapshot, ScreenAction.Global("back")), {}, { true }); fail("应拒绝锁屏") }
        catch (failure: ControlRequestException) { assertEquals("SCREEN_DEVICE_LOCKED", failure.code) }
        assertTrue(backend.effects.isEmpty())
    }
    @Test @Config(sdk = [31]) fun missingLocalProtectionRefusesLegacyCaptureBeforeReadingPixels() = runTest {
        val backend = Backend(); val port = NativePhoneScreen(app, backend)
        try { port.execute(request("native-request-00006"), ControlOperation.CaptureSom, {}, { true }); fail("低版本不能伪称排除胶囊") }
        catch (failure: ControlRequestException) { assertEquals("SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED", failure.code) }
        assertEquals(0, backend.reads)
    }
}

// 端口测试用直接提交，只在内核接线测试中使用真实安装授权。
internal suspend fun NativePhoneScreen.execute(
    context: PhoneExecutionContext,
    operation: ControlOperation,
    revalidate: () -> Unit,
    mayRead: () -> Boolean,
): PhoneControlResult = execute(context, operation, revalidate, ScreenEffectAuthority { it() }, mayRead)
