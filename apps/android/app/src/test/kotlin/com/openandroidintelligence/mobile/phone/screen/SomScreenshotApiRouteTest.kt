package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import org.robolectric.annotation.GraphicsMode
import android.graphics.Rect
import android.os.SystemClock
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.util.ReflectionHelpers

/** 系统只回错误，不伪造硬件帧；验证生产壳在各 API 选择的真实系统入口。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [31, 32, 33, 34], shadows = [SomScreenshotApiRouteTest.RouteShadow::class,
    SomScreenshotApiRouteTest.WindowShadow::class])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SomScreenshotApiRouteTest {
    @Before fun prepare() { Dispatchers.setMain(UnconfinedTestDispatcher()); displayCalls = 0; windowCalls = 0 }
    @After fun restore() {
        windowFailure = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
        windowsForRead = null
        activeRootFallback = null
        PhoneLocalControlUiRegistry.current = null
        Dispatchers.resetMain()
    }
    @Implements(AccessibilityService::class)
    class RouteShadow {
        @Implementation protected fun getWindows(): List<AccessibilityWindowInfo> = windowsForRead?.invoke().orEmpty()
        @Implementation protected fun getRootInActiveWindow(): AccessibilityNodeInfo? = activeRootFallback?.invoke()
        @Implementation protected fun getServiceInfo(): AccessibilityServiceInfo = AccessibilityServiceInfo().also {
            ReflectionHelpers.setField(it, "mCapabilities", AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT)
        }
        @Implementation(minSdk = 30) protected fun takeScreenshot(displayId: Int, executor: Executor,
            callback: AccessibilityService.TakeScreenshotCallback) {
            displayCalls++; executor.execute { callback.onFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR) }
        }
        @Implementation(minSdk = 34) protected fun takeScreenshotOfWindow(windowId: Int, executor: Executor,
            callback: AccessibilityService.TakeScreenshotCallback) {
            assertEquals(17, windowId)
            windowCalls++
            executor.execute { callback.onFailure(windowFailure) }
        }
    }

    @Implements(AccessibilityWindowInfo::class)
    class WindowShadow : ShadowAccessibilityWindowInfo() {
        @RealObject private lateinit var window: AccessibilityWindowInfo
        private var recycled = false

        @Implementation override fun getBoundsInScreen(outBounds: Rect) = super.getBoundsInScreen(outBounds)

        @Implementation override fun recycle() {
            // 合成窗口不进入系统对象池，防止其他测试取得仍绑定本影子的窗口。
            assertFalse("合成窗口不能重复回收", recycled)
            recycled = true
        }

        @Implementation override fun getRoot(): AccessibilityNodeInfo? {
            if (window.id == UNREADABLE_WINDOW) throw IllegalStateException("合成根读取失败")
            return super.getRoot()
        }
    }

    @Test @Config(sdk = [34]) fun 指定窗口受保护时保留系统原因且不重试整屏() = runTest {
        withService { service ->
            // 系统错误码 6 对应无法截取受保护窗口。
            windowFailure = 6
            windowsForRead = { listOf(window(17, targetRoot())) }
            assertEquals("SCREEN_SECURE_WINDOW", captureFailure(service))
            assertEquals(1, windowCalls)
            assertEquals(0, displayCalls)
        }
    }

    @Test @Config(sdk = [33]) fun 读取窗口期间取消不得改写成截图失败() = runTest {
        withService { service ->
            windowsForRead = { throw CancellationException("cancelled") }
            val failure = runCatching { captureFailure(service) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(0, displayCalls)
            assertEquals(0, windowCalls)
        }
    }

    @Test @Config(sdk = [31, 32, 33]) fun 缺失的业务窗根阻止整屏取帧() = runTest {
        assertRejectedBeforeCapture { listOf(window(17, targetRoot()), window(18)) }
    }

    @Test @Config(sdk = [31, 32, 33]) fun 不可读的业务窗根阻止整屏取帧() = runTest {
        assertRejectedBeforeCapture { listOf(window(17, targetRoot()), window(UNREADABLE_WINDOW, targetRoot())) }
    }

    @Test @Config(sdk = [33]) fun 活动根回退不能证明整屏窗口完整() = runTest {
        activeRootFallback = { targetRoot() }
        assertRejectedBeforeCapture { emptyList() }
    }

    @Test @Config(sdk = [31, 32, 33]) fun 已声明却取不到的后代阻止整屏取帧() = runTest {
        assertRejectedBeforeCapture {
            val root = targetRoot()
            val parent = targetRoot()
            // 默认节点影子按列表长度报告子节点数，空槽模拟系统已声明却取不到的后代。
            ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(parent), "children",
                listOf<AccessibilityNodeInfo?>(null))
            Shadow.extract<ShadowAccessibilityNodeInfo>(root).addChild(parent)
            listOf(window(17, root))
        }
    }

    @Test @Config(sdk = [31, 32, 33]) fun 卸载编号不能证明归属且本机浮层还需核实几何才允许整屏取帧() = runTest {
        val overlayType = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        withService { service ->
            windowsForRead = { listOf(window(17, targetRoot()), window(18, type = overlayType, bounds = Rect(10, 5, 30, 25))) }
            assertEquals("SCREEN_REDACTION_UNPROVABLE", captureFailure(service))
            assertEquals(0, displayCalls)

            ScreenAccessibilityConnection.overlayDetached(18)
            assertEquals("SCREEN_REDACTION_UNPROVABLE", captureFailure(service))
            assertEquals(0, displayCalls)

            fun own(bottom: Int) = window(18, targetRoot().apply { packageName = service.packageName }, overlayType,
                Rect(10, 5, 30, bottom))
            windowsForRead = { listOf(window(17, targetRoot()), own(65)) }
            assertEquals("SCREEN_REDACTION_UNPROVABLE", captureFailure(service))
            assertEquals(0, displayCalls)

            windowsForRead = { listOf(window(17, targetRoot()), own(25)) }
            assertEquals("SCREEN_CAPTURE_FAILED", captureFailure(service))
            assertEquals(1, displayCalls)
            assertEquals(0, windowCalls)
        }
    }

    @Test @Config(sdk = [34]) fun 其他窗口无根时仍向系统请求指定业务窗截图() = runTest {
        withService { service ->
            PhoneLocalControlUiRegistry.current = null
            windowsForRead = { listOf(window(17, targetRoot()), window(18)) }
            assertEquals("SCREEN_CAPTURE_FAILED", captureFailure(service))
            assertEquals(0, displayCalls)
            assertEquals(1, windowCalls)
        }
    }

    @Test
    @Config(sdk = [33, 34])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 导出超出字节预算时仍核实并遮蔽末尾的密码框() = runTest {
        withService { service ->
            windowsForRead = { listOf(window(17, longTree())) }
            val backend = AndroidScreenBackend(runtime(service))
            val dump = backend.read(ScreenReadQuery(maxNodes = 512, maxDepth = 32))
            assertTrue(dump.truncated)
            assertFalse(dump.nodes.any { it.password })
            assertFalse(backend.read(ScreenReadQuery(operation = "state")).truncated)
            val excluded = android.os.Build.VERSION.SDK_INT >= 34
            val offset = if (excluded) 40 else 0
            val port = NativePhoneScreen(service, backend, SomFrameSource { snapshot ->
                assertTrue(snapshot.nodes.last().password)
                assertFalse(snapshot.truncated)
                val bitmap = Bitmap.createBitmap(100, 200 - offset, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.GREEN)
                SomFrame(bitmap, SystemClock.uptimeMillis(), snapshot.display, ScreenBounds(0, offset, 100, 200), excluded)
            })
            val request = ScreenRequest("owner", "capture-with-large-tree", {})
            val result = port.execute(request, ScreenCommand.CaptureSom(), {}, { true })
            val bytes = checkNotNull(result.image)
            val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            try {
                assertEquals(Color.BLACK, image.getPixel(45, 155 - offset))
                assertEquals(Color.GREEN, image.getPixel(65, 110 - offset))
                if (!excluded) assertEquals(Color.BLACK, image.getPixel(15, 20))
                assertEquals(true, result.result["truncated"])
                assertEquals(151, result.result["semanticNodeCount"])
                assertEquals(dump.nodes.size, (result.result["nodes"] as List<*>).size)
                assertEquals(dump.revision, result.result["revision"])
            } finally { image.recycle() }
        }
    }

    private fun longTree(): AccessibilityNodeInfo = targetRoot().also { parent ->
        val root = Shadow.extract<ShadowAccessibilityNodeInfo>(parent)
        repeat(150) {
            root.addChild(targetRoot().apply {
                text = "a".repeat(220)
                setBoundsInScreen(Rect(2, 50, 20, 80))
            })
        }
        root.addChild(targetRoot().apply {
            isPassword = true
            setBoundsInScreen(Rect(35, 145, 55, 165))
        })
    }

    @Test
    @Config(sdk = [33])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 侧边系统条缺子节点时遮蔽整窗并保留可验证的应用区域() = runTest {
        withService { service ->
            windowsForRead = {
                val status = Rect(0, 0, 100, 10)
                val password = targetRoot().apply {
                    isPassword = true
                    setBoundsInScreen(Rect(40, 80, 60, 110))
                }
                val active = targetRoot().apply { Shadow.extract<ShadowAccessibilityNodeInfo>(this).addChild(password) }
                listOf(
                    edge(51, -1, Rect(94, 15, 100, 190)),
                    edge(52, -1, Rect(0, 15, 6, 190)),
                    edge(53, AccessibilityWindowInfo.TYPE_SYSTEM, Rect(92, 50, 100, 70)),
                    window(54, targetRoot().apply { setBoundsInScreen(status) }, AccessibilityWindowInfo.TYPE_SYSTEM, status),
                    window(17, active),
                )
            }
            val backend = AndroidScreenBackend(runtime(service))
            val dump = backend.read(ScreenReadQuery(operation = "state"))
            assertTrue(dump.truncated)
            val port = NativePhoneScreen(service, backend, SomFrameSource { snapshot -> displayFrame(snapshot) })
            val result = port.execute(ScreenRequest("owner", "masked-edge", {}), ScreenCommand.CaptureSom(), {}, { true })
            assertEquals(true, result.result["truncated"])
            assertEquals(dump.revision, result.result["revision"])
            assertEquals(1, (result.result["nodes"] as List<*>).size)
            val image = checkNotNull(result.image)
            val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size)
            try {
                assertEquals(Color.BLACK, bitmap.getPixel(2, 160))
                assertEquals(Color.BLACK, bitmap.getPixel(99, 160))
                assertEquals(Color.BLACK, bitmap.getPixel(93, 65))
                assertEquals(Color.BLACK, bitmap.getPixel(45, 95))
                assertEquals(Color.BLACK, bitmap.getPixel(50, 25))
                assertEquals(Color.GREEN, bitmap.getPixel(65, 150))
            } finally { bitmap.recycle() }
        }
    }

    @Test @Config(sdk = [33]) fun 背景应用缺子节点或系统条几何无法证明时仍拒绝整屏() = runTest {
        for ((type, rect) in listOf(
            AccessibilityWindowInfo.TYPE_APPLICATION to Rect(0, 15, 6, 190),
            AccessibilityWindowInfo.TYPE_INPUT_METHOD to Rect(0, 15, 6, 190),
            AccessibilityWindowInfo.TYPE_SYSTEM to Rect(0, 0, 100, 200),
            -1 to Rect(1, 15, 6, 190),
            -1 to Rect(0, 10, 0, 90),
        )) {
            assertRejectedBeforeCapture { listOf(edge(51, type, rect), window(17, targetRoot())) }
        }
    }

    @Test @Config(sdk = [33]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 系统条可见子节点超出窗口时一并遮挡且不泄露节点() = runTest {
        withService { service ->
            windowsForRead = { listOf(overhangingEdge(Rect(88, 48, 106, 72)), window(17, targetRoot())) }
            val port = NativePhoneScreen(service, AndroidScreenBackend(runtime(service)), SomFrameSource(::displayFrame))
            val result = port.execute(ScreenRequest("owner", "edge-overhang", {}), ScreenCommand.CaptureSom(false), {}, { true })
            assertTrue((result.result["nodes"] as List<*>).isEmpty())
            assertEquals(true, result.result["truncated"])
            val image = checkNotNull(result.image)
            val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size)
            try {
                assertEquals(Color.BLACK, bitmap.getPixel(89, 49))
                assertEquals(Color.BLACK, bitmap.getPixel(99, 70))
                assertEquals(Color.GREEN, bitmap.getPixel(87, 60))
                assertEquals(Color.GREEN, bitmap.getPixel(45, 80))
            } finally { bitmap.recycle() }
        }
    }

    @Test @Config(sdk = [33]) fun 越界到前台中心的系统条不能按侧边范围处理() = runTest {
        assertRejectedBeforeCapture { listOf(overhangingEdge(Rect(10, 25, 98, 190)), window(17, targetRoot())) }
        assertRejectedBeforeCapture {
            val container = targetRoot().apply {
                setBoundsInScreen(Rect(14, 50, 99, 70))
                ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children",
                    listOf<AccessibilityNodeInfo?>(null))
            }
            listOf(overhangingEdge(Rect(88, 50, 100, 70), container), window(17, targetRoot()))
        }
    }

    private fun overhangingEdge(childBounds: Rect, container: AccessibilityNodeInfo? = null): AccessibilityWindowInfo {
        val bounds = Rect(92, 50, 100, 70)
        val root = targetRoot().apply {
            packageName = "org.example.widget"
            setBoundsInScreen(bounds)
            val label = targetRoot().apply {
                packageName = "org.example.widget"
                text = "侧边文字"
                setBoundsInScreen(childBounds)
            }
            ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children", listOf(label, container))
        }
        return window(53, root, AccessibilityWindowInfo.TYPE_SYSTEM, bounds).also {
            Shadow.extract<WindowShadow>(it).setLayer(2)
        }
    }

    @Test @Config(sdk = [33]) fun 截图后缺失节点转移到另一窗口时拒绝交付() = runTest {
        withService { service ->
            var switched = false
            windowsForRead = {
                listOf(edge(51, -1, Rect(94, 15, 100, 190), !switched),
                    edge(52, -1, Rect(0, 15, 6, 190), switched), window(17, targetRoot()))
            }
            lateinit var frame: SomFrame
            val port = NativePhoneScreen(service, AndroidScreenBackend(runtime(service)), SomFrameSource { snapshot ->
                switched = true
                displayFrame(snapshot).also { frame = it }
            })
            assertEquals("SNAPSHOT_STALE", captureFailure(port))
            assertTrue(frame.bitmap.isRecycled)
        }
    }

    private fun displayFrame(snapshot: ScreenSnapshot): SomFrame {
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        return SomFrame(bitmap, SystemClock.uptimeMillis(), snapshot.display, ScreenBounds(0, 0, 100, 200), false)
    }

    private fun edge(id: Int, type: Int, bounds: Rect, missing: Boolean = true): AccessibilityWindowInfo {
        val root = targetRoot().apply {
            packageName = "org.example.widget"
            text = "系统侧边条"
            setBoundsInScreen(bounds)
            if (missing) ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children",
                listOf<AccessibilityNodeInfo?>(null))
        }
        return window(id, root, type, bounds).also { Shadow.extract<WindowShadow>(it).setLayer(1) }
    }

    @Test @Config(sdk = [33]) fun 整屏取帧后根节点丢失时回收位图并拒绝交付() = runTest {
        withService { service ->
            windowsForRead = { listOf(window(17, targetRoot())) }
            lateinit var bitmap: Bitmap
            val port = NativePhoneScreen(service, AndroidScreenBackend(runtime(service)), SomFrameSource { snapshot ->
                windowsForRead = { listOf(window(17, targetRoot()), window(18)) }
                val display = snapshot.display
                bitmap = Bitmap.createBitmap(display.widthPixels, display.heightPixels, Bitmap.Config.ARGB_8888)
                SomFrame(bitmap, SystemClock.uptimeMillis(), display,
                    ScreenBounds(0, 0, display.widthPixels, display.heightPixels), false)
            })
            assertEquals("SCREEN_REDACTION_UNPROVABLE", captureFailure(port))
            assertTrue(bitmap.isRecycled)
        }
    }

    @Test @Config(sdk = [33]) fun 取帧期间窗口切换即使画面恢复也拒绝交付() = runTest {
        withService { service ->
            windowsForRead = { listOf(window(17, targetRoot())) }
            lateinit var bitmap: Bitmap
            val port = NativePhoneScreen(service, AndroidScreenBackend(runtime(service)), SomFrameSource { snapshot ->
                ScreenAccessibilityConnection.changed()
                val display = snapshot.display
                bitmap = Bitmap.createBitmap(display.widthPixels, display.heightPixels, Bitmap.Config.ARGB_8888)
                SomFrame(bitmap, SystemClock.uptimeMillis(), display,
                    ScreenBounds(0, 0, display.widthPixels, display.heightPixels), false)
            })
            assertEquals("SNAPSHOT_STALE", captureFailure(port))
            assertTrue(bitmap.isRecycled)
        }
    }

    private suspend fun assertRejectedBeforeCapture(windows: () -> List<AccessibilityWindowInfo>) = withService { service ->
        windowsForRead = windows
        var dispatches = 0
        assertEquals("SCREEN_REDACTION_UNPROVABLE", captureFailure(service) { dispatches++ })
        assertEquals(0, dispatches)
        assertEquals(0, displayCalls)
        assertEquals(0, windowCalls)
    }

    private suspend fun captureFailure(service: ScreenAccessibilityService, beforeDispatch: () -> Unit = {}): String =
        captureFailure(NativePhoneScreen(service, AndroidScreenBackend(runtime(service)), AndroidSomFrameSource(service)), beforeDispatch)

    private suspend fun captureFailure(port: NativePhoneScreen, beforeDispatch: () -> Unit = {}): String {
        val request = ScreenRequest("owner", "som-capture-request-01", beforeDispatch)
        try {
            port.execute(request, ScreenCommand.CaptureSom(), {}, { true })
        } catch (failure: ControlRequestException) {
            return failure.code
        }
        error("预期截图请求失败")
    }

    @Suppress("DEPRECATION")
    private fun runtime(service: ScreenAccessibilityService): AndroidAccessibilityRuntime {
        val manager = object : WindowManager by service.getSystemService(WindowManager::class.java) {
            override fun getMaximumWindowMetrics() = WindowMetrics(Rect(0, 0, 100, 200), WindowInsets.Builder().build())
        }
        val context = object : ContextWrapper(service) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) manager else super.getSystemService(name)
        }
        return AndroidAccessibilityRuntime(context)
    }

    private suspend fun withService(block: suspend (ScreenAccessibilityService) -> Unit) {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        ScreenAccessibilityConnection.connect(service)
        try {
            val display = runtime(service).display()
            PhoneLocalControlUiRegistry.current = object : PhoneLocalControlUi {
                override val protectedBounds = ScreenBounds(0, 0, display.widthPixels, 40)
                override fun captureProtection() = LocalUiCaptureProtection(1, display, 0, listOf(protectedBounds), true)
                override suspend fun confirm(requestId: String, capability: String, localParameters: String?) = error("无远端确认入口")
                override suspend fun executing(requestId: String) = Unit
                override suspend fun finish(requestId: String) = Unit
                override fun emergencyStop() = Unit
            }
            block(service)
        } finally { ScreenAccessibilityConnection.disconnect(service) }
    }

    @Suppress("DEPRECATION")
    private fun targetRoot() = AccessibilityNodeInfo.obtain().apply {
        packageName = "org.example.synthetic"
        isVisibleToUser = true
        setBoundsInScreen(Rect(0, 40, 100, 200))
    }

    private fun window(id: Int, root: AccessibilityNodeInfo? = null, type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
        bounds: Rect = Rect(0, 40, 100, 200)): AccessibilityWindowInfo =
        ReflectionHelpers.callConstructor(AccessibilityWindowInfo::class.java).also {
            Shadow.extract<WindowShadow>(it).apply {
                setId(id)
                setType(type)
                setActive(id == 17)
                setFocused(id == 17)
                setBoundsInScreen(bounds)
                if (root != null) setRoot(root)
            }
            assertEquals(bounds, Rect().also(it::getBoundsInScreen))
        }
    @Test fun api31To33UsesDisplayAndApi34KeepsOverlayExcludingWindowCapture() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        ScreenAccessibilityConnection.connect(service)
        try {
            val snapshot = ScreenSnapshot("revision", "hash", null, ScreenDisplay(100, 200, 0), "target", 17,
                listOf(ScreenWindow(17, 1, 1, true, true, ScreenBounds(0, 10, 100, 190))), emptyList(), false)
            val failure = runCatching { AndroidSomFrameSource(service).capture(snapshot) }.exceptionOrNull()
            assertTrue(failure is ControlRequestException)
            assertEquals(if (android.os.Build.VERSION.SDK_INT < 34) 1 else 0, displayCalls)
            assertEquals(if (android.os.Build.VERSION.SDK_INT >= 34) 1 else 0, windowCalls)
        } finally { ScreenAccessibilityConnection.disconnect(service) }
    }

    @Test @Config(sdk = [34]) fun 精确目标未知时在系统取帧前拒绝截图() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        ScreenAccessibilityConnection.connect(service)
        try {
            val snapshot = ScreenSnapshot("revision", "hash", null, ScreenDisplay(100, 200, 0), null, null,
                listOf(ScreenWindow(17, 1, 1, false, true, ScreenBounds(0, 0, 100, 200))), emptyList(), false)
            val failure = runCatching { AndroidSomFrameSource(service).capture(snapshot) }.exceptionOrNull()
            assertEquals(0, displayCalls)
            assertEquals(0, windowCalls)
            assertEquals("SCREEN_WINDOW_UNAVAILABLE", (failure as? ControlRequestException)?.code)
        } finally { ScreenAccessibilityConnection.disconnect(service) }
    }
    companion object {
        private const val UNREADABLE_WINDOW = 19
        private var windowsForRead: (() -> List<AccessibilityWindowInfo>)? = null
        private var activeRootFallback: (() -> AccessibilityNodeInfo)? = null
        private var windowFailure = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
        private var displayCalls = 0
        private var windowCalls = 0
    }
}
