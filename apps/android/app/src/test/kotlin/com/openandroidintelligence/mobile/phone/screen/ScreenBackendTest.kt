package com.openandroidintelligence.screen

import com.openandroidintelligence.control.*
import com.openandroidintelligence.gateway.schema.Json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ScreenBackendTest {
    @Before fun mainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restoreDispatcher() { Dispatchers.resetMain() }

    @Test fun multiWindowSearchPreservesRevisionAndRedactsPassword() {
        val runtime = FakeRuntime().apply {
            roots = listOf(Spec(text = "应用", children = listOf(Spec(text = "secret", password = true))),
                Spec(text = "权限弹窗", resourceId = "android:id/button1"))
        }
        val backend = AndroidScreenBackend(runtime)
        val all = backend.read()
        val search = backend.read(ScreenReadQuery(operation = "search", text = "弹窗"))
        assertEquals(2, all.windows.size)
        assertEquals(1, search.nodes.size)
        assertEquals("w2:0", search.nodes.single().nodeId)
        assertEquals(all.revision, search.revision)
        assertNull(all.nodes.single { it.password }.text)
        assertNull(all.nodes.single { it.password }.description)
        assertEquals(runtime.created, runtime.closed)
    }

    @Test fun boundedByteBudgetIncludesUnicodeEscapesAndMetadata() {
        val runtime = FakeRuntime().apply { roots = listOf(Spec(children = List(512) { Spec(text = "中文\n\"".repeat(100)) })) }
        val result = AndroidScreenBackend(runtime).read(ScreenReadQuery(maxNodes = 512, maxBytes = 4096))
        val bytes = Json.canonical(Json.of(result.toMap())).toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size <= 4096)
        assertTrue(result.truncated)
        assertTrue(result.nodes.isNotEmpty())
        assertEquals(runtime.created, runtime.closed)
    }

    @Test fun 字节上限附近的选点与逐次完整序列化一致() {
        val runtime = FakeRuntime().apply {
            roots = listOf(Spec(children = List(36) { index ->
                Spec(text = "控件\n\r\t\"\\🧭$index", resourceId = "fixture:id/control")
            }), Spec(text = "第二个窗口"))
        }
        val reader = ScreenTreeReader()
        val windows = runtime.windows().windows
        val snapshot = try { reader.observe(windows, runtime.display(), runtime.generation(), "fixture", 1).snapshot }
        finally { windows.forEach { it.root.close() } }
        assertFalse(snapshot.truncated)
        assertEquals(runtime.created, runtime.closed)

        fun bytes(value: ScreenSnapshot) = Json.canonical(Json.of(value.toMap())).toByteArray(Charsets.UTF_8).size
        for (truncated in listOf(false, true)) {
            val base = snapshot.copy(changed = true, truncated = truncated)
            val boundary = bytes(base.copy(nodes = base.nodes.take(15)))
            for (maxBytes in (boundary - 1)..(boundary + 1)) {
                val expectedNodes = (0..base.nodes.size).map { base.nodes.take(it) }
                    .takeWhile { bytes(base.copy(nodes = it)) <= maxBytes }.last()
                val expected = base.copy(nodes = expectedNodes, truncated = truncated || expectedNodes.size < base.nodes.size)
                val actual = reader.select(base, ScreenReadQuery(maxNodes = 128, maxBytes = maxBytes, previousHash = "previous"))
                assertEquals(expected, actual)
                assertTrue(bytes(actual) <= maxBytes)
            }
        }
        val nodeBound = reader.select(snapshot, ScreenReadQuery(maxNodes = 7))
        assertEquals(snapshot.nodes.take(7), nodeBound.nodes)
        assertTrue(nodeBound.truncated)
    }

    @Test fun deeplyNestedAndInvisibleContainersHaveHardVisitAndDepthLimits() {
        var deep = Spec(text = "deep")
        repeat(200) { deep = Spec(children = listOf(deep), visible = false) }
        val runtime = FakeRuntime().apply { roots = listOf(deep) }
        val snapshot = AndroidScreenBackend(runtime).read(ScreenReadQuery(maxDepth = 32))
        assertTrue(snapshot.truncated)
        assertTrue(runtime.created <= 33)
        assertEquals(runtime.created, runtime.closed)
        runtime.created = 0; runtime.closed = 0
        runtime.roots = listOf(Spec(children = List(10_000) { Spec(visible = false) }))
        assertTrue(AndroidScreenBackend(runtime).read().truncated)
        assertTrue(runtime.created <= 2048)
        assertEquals(runtime.created, runtime.closed)
    }

    @Test fun 无关内容更新保留按钮目标但真实读取反映变化() = runTest {
        val target = Spec(text = "确认", bounds = ScreenBounds(10, 100, 80, 150))
        val clock = Spec(text = "剩余三秒", interactive = false)
        val page = Spec(text = null, children = listOf(target, clock))
        val runtime = FakeRuntime().apply { roots = listOf(page) }
        val backend = AndroidScreenBackend(runtime)
        val original = backend.read()
        runtime.roots = listOf(page.copy(children = listOf(target, clock.copy(text = "剩余两秒"))))
        assertTrue(backend.executeLeased(original.revision, ScreenAction.Click("w1:0.0")).performed)
        val current = backend.read(ScreenReadQuery(previousHash = original.hash))
        assertTrue(current.changed == true)
        assertNotEquals(original.hash, current.hash)
        assertEquals("剩余两秒", current.nodes.last().text)
        assertEquals(listOf("node:CLICK"), runtime.effects)
    }

    @Test fun 按钮原位变更用途移动或成为密码框时拒绝旧节点和坐标() = runTest {
        val original = Spec(text = "预览")
        val runtime = FakeRuntime().apply { roots = listOf(original) }
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        for (changed in listOf(original.copy(text = "删除"), original.copy(password = true),
            original.copy(bounds = ScreenBounds(0, 25, 50, 50)), original.copy(visible = false))) {
            runtime.roots = listOf(changed)
            fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(revision, ScreenAction.Click("w1:0")) }
            fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(revision, ScreenAction.Click(x = 15, y = 20)) }
        }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun 坐标和路径不得跨越已存在的密码字段() = runTest {
        val runtime = FakeRuntime().apply { roots = listOf(Spec(password = true)) }
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        fails("SCREEN_TARGET_NOT_INTERACTABLE") { backend.executeLeased(revision, ScreenAction.Click(x = 5, y = 20)) }
        fails("SCREEN_TARGET_NOT_INTERACTABLE") { backend.executeLeased(revision, ScreenAction.Swipe(5, 25, 85, 25)) }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun 可点击容器内的文字改成另一项操作时也需要新快照() = runTest {
        val label = Spec(text = "预览", interactive = false, bounds = ScreenBounds(30, 10, 50, 30))
        val button = Spec(text = null, children = listOf(label))
        val runtime = FakeRuntime().apply { roots = listOf(button) }
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        runtime.roots = listOf(button.copy(children = listOf(label.copy(text = "删除"))))
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(revision, ScreenAction.Click("w1:0")) }
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(revision, ScreenAction.Click(x = 5, y = 20)) }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun 两个窗口同时可读时只能控制本机确认的前台() = runTest {
        val runtime = FakeRuntime().apply { roots = listOf(Spec(), Spec()) }
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(revision, ScreenAction.Scroll("w2:0", "forward")) }
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(revision, ScreenAction.Click("w2:0")) }
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(revision, ScreenAction.SetText("w2:0", "输入")) }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun windowAndRotationChangesInvalidateReferencesEvenWhenNodeIdsMatch() = runTest {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val original = backend.read()
        runtime.currentDisplay = ScreenDisplay(1920, 1080, 1)
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(original.revision, ScreenAction.Click("w1:0")) }
        val rotated = backend.read()
        runtime.sequence++
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(rotated.revision, ScreenAction.Global("back")) }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun 有缺失子节点的树必须按原始代次拦截旧操控引用() = runTest {
        val runtime = FakeRuntime().apply { roots = listOf(Spec(children = listOf(null))) }
        val backend = AndroidScreenBackend(runtime)
        val partial = backend.read()
        assertTrue(partial.truncated)
        runtime.sequence++

        assertEquals(partial.hash, backend.read().hash)
        fails("SCREEN_STALE_REFERENCE") { backend.executeLeased(partial.revision, ScreenAction.Global("home")) }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun semanticClickInputScrollLongPressAndGlobalUseNativeActions() = runTest {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        assertTrue(backend.executeLeased(revision, ScreenAction.Click("w1:0")).performed)
        backend.executeLeased(revision, ScreenAction.SetText("w1:0", "真实输入"))
        backend.executeLeased(revision, ScreenAction.Scroll("w1:0", "down"))
        backend.executeLeased(revision, ScreenAction.LongPress("w1:0"))
        backend.executeLeased(revision, ScreenAction.Global("back"))
        assertEquals(listOf("node:CLICK", "node:SET_TEXT:真实输入", "node:SCROLL_DOWN", "node:LONG_CLICK", "global:back"), runtime.effects)
        assertEquals(runtime.created, runtime.closed)
    }

    @Test fun coordinatesSwipeDragAndLaunchAreValidatedBeforeDispatch() = runTest {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        fails("SCREEN_COORDINATES_INVALID") { backend.executeLeased(revision, ScreenAction.Click(x = 1080, y = 10)) }
        fails("SCHEMA_INVALID") { backend.executeLeased(revision, ScreenAction.Click("w1:0", 20, 20)) }
        fails("SCHEMA_INVALID") { backend.executeLeased(revision, ScreenAction.Swipe(0, 0, 50, 50, 5000)) }
        assertTrue(runtime.effects.isEmpty())
        backend.executeLeased(revision, ScreenAction.Click(x = 20, y = 30))
        backend.executeLeased(revision, ScreenAction.Swipe(0, 1, 50, 60))
        backend.executeLeased(revision, ScreenAction.Drag(20, 30, 60, 70))
        backend.executeLeased(revision, ScreenAction.LaunchApp("org.example.app"))
        assertEquals(listOf("gesture:false:100", "gesture:false:400", "gesture:true:800", "launch:org.example.app"), runtime.effects)
    }

    @Test fun localAuthorizationIsRecheckedImmediatelyBeforeEffectAndBeforeResult() = runTest {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        fails("SCREEN_SESSION_EXPIRED") {
            backend.executeLeased(revision, ScreenAction.Click("w1:0")) { throw ScreenOperationException("SCREEN_SESSION_EXPIRED") }
        }
        assertTrue(runtime.effects.isEmpty())
        val result = backend.executeLeased(revision, ScreenAction.Click("w1:0")) {
            if (runtime.effects.isNotEmpty()) throw ScreenAuthorizationException("SCREEN_SESSION_EXPIRED")
        }
        assertTrue(result.performed)
        assertNull(result.screen)
        assertEquals("SCREEN_SESSION_EXPIRED", result.stateError)
    }

    @Test fun permissionLossAndUnavailableNodeFailWithoutAnyEffect() = runTest {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        fails("SCREEN_NODE_NOT_FOUND") { backend.executeLeased(revision, ScreenAction.Click("w1:9")) }
        runtime.denial = "ACCESSIBILITY_SERVICE_UNAVAILABLE"
        fails("ACCESSIBILITY_SERVICE_UNAVAILABLE") { backend.executeLeased(revision, ScreenAction.Global("back")) }
        runtime.denial = "SCREEN_DEVICE_LOCKED"
        fails("SCREEN_DEVICE_LOCKED") { backend.executeLeased(revision, ScreenAction.Global("home")) }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun cancellationStopsWaitingAndNeverDispatchesTheQueuedOperation() = runTest {
        val runtime = FakeRuntime().apply { gestureCompletion = CompletableDeferred() }
        val backend = AndroidScreenBackend(runtime)
        val revision = backend.read().revision
        val first = launch { backend.executeLeased(revision, ScreenAction.Swipe(0, 0, 50, 50)) }
        val queued = launch { backend.executeLeased(revision, ScreenAction.Global("back")) }
        queued.cancelAndJoin()
        first.cancelAndJoin()
        assertEquals(listOf("gesture:false:400"), runtime.effects)
    }

    @Test fun controlWithoutLeaseIsRejectedButReadingRemainsAvailable() = runTest {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val snapshot = backend.read()
        fails("SCREEN_CONTROL_LEASE_REQUIRED") { backend.execute(snapshot.revision, ScreenAction.Global("back")) }
        assertEquals(snapshot.revision, backend.read().revision)
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun readDoesNotWaitForControlAndQueuedControlRunsInOrder() = runTest {
        val runtime = FakeRuntime().apply { gestureCompletion = CompletableDeferred() }
        val backend = AndroidScreenBackend(runtime)
        val manager = ScreenControlLeaseManager({ 1_000_000L + testScheduler.currentTime }, testScheduler.timeSource)
        val revision = backend.read().revision
        val first = async {
            manager.withLease("first", 1_060_000, {}) { backend.execute(revision, ScreenAction.Swipe(0, 0, 50, 50)) }
        }
        runCurrent()
        val queued = async {
            manager.withLease("queued", 1_060_000, {}) { backend.execute(revision, ScreenAction.Global("back")) }
        }
        runCurrent()
        assertEquals(listOf("gesture:false:400"), runtime.effects)
        assertEquals(revision, backend.read().revision)
        assertFalse(queued.isCompleted)
        checkNotNull(runtime.gestureCompletion).complete(true)
        first.await(); queued.await()
        assertEquals(listOf("gesture:false:400", "global:back"), runtime.effects)
    }

    @Test fun queuedControlRechecksSnapshotAfterOtherControllerChangesScreen() = runTest {
        val runtime = FakeRuntime().apply { gestureCompletion = CompletableDeferred() }
        val backend = AndroidScreenBackend(runtime)
        val manager = ScreenControlLeaseManager({ 1_000_000L + testScheduler.currentTime }, testScheduler.timeSource)
        val revision = backend.read().revision
        val first = async {
            manager.withLease("first", 1_060_000, {}) { backend.execute(revision, ScreenAction.Swipe(0, 0, 50, 50)) }
        }
        runCurrent()
        val queued = async {
            fails("SCREEN_STALE_REFERENCE") {
                manager.withLease("queued", 1_060_000, {}) { backend.execute(revision, ScreenAction.Global("back")) }
            }
        }
        runCurrent()
        runtime.sequence++
        checkNotNull(runtime.gestureCompletion).complete(true)
        first.await(); queued.await()
        assertEquals(listOf("gesture:false:400"), runtime.effects)
    }

    @Test fun finalNativeDispatchRechecksLeaseAuthorization() = runTest {
        var allowed = true
        val runtime = FakeRuntime().apply { beforeNative = { allowed = false } }
        val backend = AndroidScreenBackend(runtime)
        val manager = ScreenControlLeaseManager({ 1_000_000L }, testScheduler.timeSource)
        val revision = backend.read().revision
        try {
            manager.withLease("request", 1_060_000, {
                if (!allowed) throw ScreenAuthorizationException("SCREEN_CONTROL_REVOKED")
            }) { backend.execute(revision, ScreenAction.Global("back")) }
            fail("expected revocation")
        } catch (failure: ScreenAuthorizationException) {
            assertEquals("SCREEN_CONTROL_REVOKED", failure.code)
        }
        assertTrue(runtime.effects.isEmpty())
    }

    @Test fun 持久写入期间旋转时明确拒绝原坐标() = runTest {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val manager = ScreenControlLeaseManager({ 1_000_000L }, testScheduler.timeSource)
        val revision = backend.read().revision
        var records = 0
        val failure = runCatching {
            manager.withLease("rotation-during-fence", 1_060_000, {}, recordDispatch = {
                records++
                runtime.currentDisplay = ScreenDisplay(1920, 1080, 1)
            }) { backend.execute(revision, ScreenAction.Click(x = 20, y = 20), observeAfterAction = false) }
        }.exceptionOrNull()

        assertEquals(1, records)
        assertTrue(runtime.effects.isEmpty())
        assertEquals("实际异常为 $failure", "SCREEN_STALE_REFERENCE", (failure as? ScreenEffectNotStartedException)?.code)
    }

    @Test fun expiredQueuedNativeActionNeverDispatchesAfterOwnerCompletes() = runTest {
        val runtime = FakeRuntime().apply { gestureCompletion = CompletableDeferred() }
        val backend = AndroidScreenBackend(runtime)
        val manager = ScreenControlLeaseManager({ 1_000_000L + testScheduler.currentTime }, testScheduler.timeSource)
        val revision = backend.read().revision
        val first = async {
            manager.withLease("first", 1_060_000, {}) { backend.execute(revision, ScreenAction.Swipe(0, 0, 50, 50)) }
        }
        runCurrent()
        val queued = async {
            fails("SCREEN_REQUEST_EXPIRED") {
                manager.withLease("queued", 1_001_000, {}) { backend.execute(revision, ScreenAction.Global("back")) }
            }
        }
        runCurrent()
        advanceTimeBy(1_000); runCurrent()
        queued.await()
        checkNotNull(runtime.gestureCompletion).complete(true)
        first.await()
        assertEquals(listOf("gesture:false:400"), runtime.effects)
    }

    @Test fun stateHashIsStableAcrossQueriesAndChangesOnContentOrGeometry() {
        val runtime = FakeRuntime()
        val backend = AndroidScreenBackend(runtime)
        val original = backend.read()
        val state = backend.read(ScreenReadQuery(operation = "state", previousHash = original.hash))
        assertEquals(original.hash, state.hash)
        assertEquals(false, state.changed)
        assertTrue(state.nodes.isEmpty())
        runtime.roots = listOf(Spec(text = "changed"))
        assertEquals(true, backend.read(ScreenReadQuery(previousHash = original.hash)).changed)
    }

    private suspend fun ScreenBackend.executeLeased(
        expectedRevision: String,
        action: ScreenAction,
        beforeDispatch: () -> Unit = {},
    ): ScreenActionResult = ScreenHostRegistry.controlLeases.withLease(
        java.util.UUID.randomUUID().toString(), System.currentTimeMillis() + 60_000L, {},
    ) { execute(expectedRevision, action, beforeDispatch = beforeDispatch) }

    @Test fun remoteNodeCoordinateAndCrossingGestureCannotHitLocalApprovalArea() = runTest {
        val localUi = object : com.openandroidintelligence.control.remote.PhoneLocalControlUi {
            override val protectedBounds = ScreenBounds(0, 0, 50, 50)
            override suspend fun confirm(requestId: String, capability: String, localParameters: String?) = false
            override suspend fun executing(requestId: String) {}
            override suspend fun finish(requestId: String) {}
            override fun emergencyStop() {}
        }
        com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.current = localUi
        try {
            val runtime = FakeRuntime(); val backend = AndroidScreenBackend(runtime); val revision = backend.read().revision
            fails("SCREEN_LOCAL_UI_PROTECTED") { backend.executeLeased(revision, ScreenAction.Click("w1:0")) }
            fails("SCREEN_LOCAL_UI_PROTECTED") { backend.executeLeased(revision, ScreenAction.Click(x = 20, y = 20)) }
            fails("SCREEN_LOCAL_UI_PROTECTED") { backend.executeLeased(revision, ScreenAction.Swipe(0, 75, 100, 0)) }
            assertTrue(runtime.effects.isEmpty())
        } finally { com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.current = null }
    }

    @Test fun 前台列表与胶囊重叠时仍可通过已核对节点滚动() = runTest {
        val localUi = object : com.openandroidintelligence.control.remote.PhoneLocalControlUi {
            override val protectedBounds = ScreenBounds(570, 40, 1080, 310)
            override suspend fun confirm(requestId: String, capability: String, localParameters: String?) = false
            override suspend fun executing(requestId: String) {}
            override suspend fun finish(requestId: String) {}
            override fun emergencyStop() {}
        }
        val registry = com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
        registry.current = localUi
        try {
            val list = Spec(text = "应用列表", bounds = ScreenBounds(0, 277, 1080, 1920))
            val runtime = FakeRuntime().apply { roots = listOf(list, list) }
            val backend = AndroidScreenBackend(runtime)
            val revision = backend.read().revision
            fails("SCREEN_LOCAL_UI_PROTECTED") { backend.executeLeased(revision, ScreenAction.Scroll("w2:0", "forward")) }
            fails("SCREEN_LOCAL_UI_PROTECTED") { backend.executeLeased(revision, ScreenAction.Click("w1:0")) }
            assertTrue(backend.executeLeased(revision, ScreenAction.Scroll("w1:0", "forward")).performed)
            assertEquals(listOf("node:SCROLL_FORWARD"), runtime.effects)
            val verified = runtime.lastProtectedScrollWindow
            assertEquals(1, verified?.id)
            assertEquals("org.example.app", verified?.packageName)
        } finally { registry.current = null }
    }

    private suspend fun fails(code: String, action: suspend () -> Unit) {
        try { action(); fail("expected $code") }
        catch (failure: ScreenOperationException) { assertEquals(code, failure.code) }
    }
}

private data class Spec(
    val text: String? = "target", val resourceId: String? = null, val password: Boolean = false,
    val visible: Boolean = true, val children: List<Spec?> = emptyList(),
    val interactive: Boolean = true, val bounds: ScreenBounds = ScreenBounds(0, 0, 50, 50),
)

private class FakeRuntime : ScreenRuntime {
    var roots = listOf(Spec())
    var created = 0
    var closed = 0
    var denial: String? = null
    var sequence = 1L
    var currentDisplay = ScreenDisplay(1080, 1920, 0)
    val effects = mutableListOf<String>()
    var gestureCompletion: CompletableDeferred<Boolean>? = null
    var beforeNative: () -> Unit = {}
    var lastProtectedScrollWindow: ScreenWindowState? = null
    override fun availability() = denial
    override fun generation() = sequence
    override fun display() = currentDisplay
    override fun windows(): ScreenWindowCapture {
        val packageName = "org.example.app"
        val windows = roots.mapIndexed { index, spec ->
            // 唯一活动的前台窗位于后台窗口之上。
            val window = ScreenWindow(index + 1, 1, roots.size - index, index == 0, index == 0, ScreenBounds(0, 0, 1080, 1920))
            ScreenTreeWindow(window, tree(spec), packageName)
        }
        val states = windows.map {
            ScreenWindowState(it.window.id, it.window.type, it.window.layer, it.window.active, it.window.focused,
                it.window.bounds, it.packageName)
        }
        return ScreenWindowCapture(windows, buildObservedWindows(states, packageName))
    }
    private fun tree(spec: Spec): ScreenTreeNode {
        created++
        return object : ScreenTreeNode {
            override val text = spec.text
            override val description = if (spec.password) "secret description" else null
            override val resourceId = spec.resourceId
            override val className = if (spec.interactive) "android.widget.Button" else "android.widget.TextView"
            override val bounds = spec.bounds
            override val visible = spec.visible
            override val clickable = spec.interactive
            override val longClickable = spec.interactive
            override val scrollable = spec.interactive
            override val editable = spec.interactive
            override val focused = false
            override val selected = false
            override val enabled = true
            override val password = spec.password
            override val childCount = spec.children.size
            override fun child(index: Int) = spec.children.getOrNull(index)?.let(::tree)
            override fun close() { closed++ }
        }
    }
    override fun nodeAction(expected: ScreenNode, action: NativeNodeAction, text: String?, generation: Long,
        dispatch: ScreenDispatch, applicationWindow: ScreenWindowState?): Boolean {
        beforeNative()
        return dispatch.perform(checkTarget = {}) {
            lastProtectedScrollWindow = applicationWindow
            effects += "node:$action" + (text?.let { ":$it" } ?: "")
            true
        }
    }
    override suspend fun gesture(points: List<Pair<Int, Int>>, durationMs: Long, generation: Long,
        dispatch: ScreenDispatch, drag: Boolean): Boolean {
        beforeNative()
        dispatch.perform(checkTarget = {}) { effects += "gesture:$drag:$durationMs"; true }
        return gestureCompletion?.await() ?: true
    }
    override fun global(action: String, generation: Long, dispatch: ScreenDispatch): Boolean { beforeNative(); return dispatch.perform(checkTarget = {}) { effects += "global:$action"; true } }
    override fun launch(packageName: String, generation: Long, dispatch: ScreenDispatch): Boolean { beforeNative(); return dispatch.perform(checkTarget = {}) { effects += "launch:$packageName"; true } }
}
