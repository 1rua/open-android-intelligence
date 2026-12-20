package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ScreenSnapshotInvalidationTest : ScreenSnapshotFixture() {
    private fun control(bounds: Rect, title: String, checked: Boolean? = null) = AccessibilityNodeInfo.obtain().apply {
        text = title
        packageName = TARGET_PACKAGE
        isVisibleToUser = true
        isEnabled = true
        isCheckable = checked != null
        setChecked(checked == true)
        setBoundsInScreen(bounds)
        ReflectionHelpers.setField(this, "mWindowId", TARGET_WINDOW_ID)
    }

    private enum class RowLabel { TEXT, CLICKABLE_TITLE, ROW_DESCRIPTION }

    private fun showRow(title: String, checked: Boolean = false, neighbor: Boolean = false,
        label: RowLabel = RowLabel.TEXT, onClick: () -> Unit = {}) {
        val page = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true, TARGET_PACKAGE) {
            isScrollable = true
            val row = control(Rect(0, 40, 100, 80), "").apply {
                if (label == RowLabel.ROW_DESCRIPTION) {
                    contentDescription = title
                    isClickable = true
                }
            }
            val button = control(Rect(50, 40, 90, 80), "操作", checked).apply {
                isClickable = true
                isLongClickable = true
                isEditable = true
                Shadow.extract<ShadowAccessibilityNodeInfo>(this).apply {
                    setRefreshReturnValue(true)
                    setOnPerformActionListener { _, _ -> onClick(); true }
                }
            }
            Shadow.extract<ShadowAccessibilityNodeInfo>(row).apply {
                addChild(control(Rect(0, 40, 35, 80), if (label == RowLabel.ROW_DESCRIPTION) "" else title).apply {
                    isClickable = label == RowLabel.CLICKABLE_TITLE
                })
                addChild(button)
                addChild(control(Rect(35, 40, 48, 80), "旁边", neighbor))
            }
            Shadow.extract<ShadowAccessibilityNodeInfo>(this).addChild(row)
        }
        shadowService.setWindows(listOf(page))
    }

    @Test @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 同窗同位置开关变化或复用列表行时不执行旧点击长按输入() = runTest {
        val id = "w$TARGET_WINDOW_ID:0.0.1"
        val port = realScreenPort(gestureContext())
        val operations = listOf(ScreenAction.Click(id), ScreenAction.LongPress(id), ScreenAction.SetText(id, "输入"),
            ScreenAction.Click(x = 60, y = 45), ScreenAction.LongPress(x = 60, y = 45))
        var count = 0
        val cases = RowLabel.entries.map { it to false } + (RowLabel.TEXT to true)
        for ((label, checked) in cases) {
            showRow("甲", label = label)
            val current = port.execute(request("before"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
            showRow(if (checked) "甲" else "乙", checked, label = label) { count++ }
            for ((index, action) in operations.withIndex()) {
                val result = runCatching {
                    port.execute(request("stale-$index"), ScreenCommand.Screen(snapshotId(current), action), {}, { false })
                }
                assertEquals("$label/$index", "SNAPSHOT_STALE", (result.exceptionOrNull() as? ControlRequestException)?.code)
            }
        }
        assertEquals(0, count)
        assertTrue(shadowService.gesturesDispatched.isEmpty())
    }

    @Test @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 同层附属窗或高层浮窗遮住按钮非中心区域也不能点击长按或输入() = runTest {
        val id = "w$TARGET_WINDOW_ID:0.0.1"
        val operations = listOf(ScreenAction.Click(id), ScreenAction.LongPress(id), ScreenAction.SetText(id, "输入"))
        val port = realScreenPort(gestureContext())
        var count = 0
        for (owner in listOf(service.packageName, AUXILIARY_PACKAGE)) {
            for (operation in operations) {
                showRow("甲") { count++ }
                val saved = port.execute(request("before"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
                val cover = window(58, AccessibilityWindowInfo.TYPE_SYSTEM, false, false, owner, Rect(50, 45, 62, 68))
                val layer = if (owner == service.packageName) 1 else 2
                Shadow.extract<ShadowAccessibilityWindowInfo>(cover).setLayer(layer)
                shadowService.setWindows(service.windows + cover)
                val result = runCatching {
                    port.execute(request("covered"), ScreenCommand.Screen(snapshotId(saved), operation), {}, { false })
                }
                assertEquals("SNAPSHOT_STALE", (result.exceptionOrNull() as? ControlRequestException)?.code)
            }
        }
        assertEquals(0, count)
    }

    @Test @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 已有的系统面板跨过屏幕中线时不能当成侧栏放行按钮() = runTest {
        val port = realScreenPort(gestureContext())
        var clicks = 0
        showRow("甲") { clicks++ }
        // 按钮中心位于横坐标 70。面板已覆盖屏幕中心及按钮左侧，但没有盖住按钮中心。
        val panel = window(58, AccessibilityWindowInfo.TYPE_SYSTEM, false, false, AUXILIARY_PACKAGE, Rect(0, 20, 65, 160))
        Shadow.extract<ShadowAccessibilityWindowInfo>(panel).setLayer(2)
        shadowService.setWindows(service.windows + panel)
        val saved = port.execute(request("before"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        val click = ScreenAction.Click("w$TARGET_WINDOW_ID:0.0.1")
        val result = runCatching {
            port.execute(request("panel"), ScreenCommand.Screen(snapshotId(saved), click), {}, { false })
        }
        assertEquals("SNAPSHOT_STALE", (result.exceptionOrNull() as? ControlRequestException)?.code)
        assertEquals(0, clicks)
    }

    @Test @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 坐标长按不足五百毫秒在派发前拒绝而合法时长原样提交() = runTest {
        val port = realScreenPort(gestureContext())
        shadowService.setCanDispatchGestures(true)
        installTargetWindow()
        val saved = port.execute(request("before"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        fun command(ms: Long) = ScreenCommand.Screen(snapshotId(saved), ScreenAction.LongPress(x = 30, y = 45, durationMs = ms))
        val short = async {
            runCatching { port.execute(request("short"), command(499), {}, { false }) }
        }
        runCurrent()
        assertTrue(shadowService.gesturesDispatched.isEmpty())
        assertEquals("SCHEMA_INVALID", (short.await().exceptionOrNull() as? ControlRequestException)?.code)
        val valid = async { port.execute(request("valid"), command(500), {}, { false }) }
        runCurrent()
        val gesture = shadowService.gesturesDispatched.single()
        assertEquals(500L, gesture.description().getStroke(0).duration)
        gesture.callback().onCompleted(gesture.description())
        assertEquals(true, valid.await().result["performed"])
    }

    @Test @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 相邻开关变化后仍可点击原目标() = runTest {
        val port = realScreenPort(gestureContext())
        var count = 0
        for (label in RowLabel.entries) {
            showRow("甲", label = label)
            val saved = port.execute(request("before"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
            showRow("甲", neighbor = true, label = label) { count++ }
            val click = ScreenCommand.Screen(snapshotId(saved), ScreenAction.Click("w$TARGET_WINDOW_ID:0.0.1"))
            assertEquals(true, port.execute(request("click"), click, {}, { false }).result["performed"])
        }
        assertEquals(RowLabel.entries.size, count)
    }

    @Test @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 纯图允许按钮文字更新但标号不能复用已替换的子标签() = runTest {
        withLocalProtection()
        fun show(title: String, child: Boolean) {
            val button = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true, TARGET_PACKAGE,
                text = if (child) null else title, clickable = true) {
                isEnabled = true
                setBoundsInScreen(Rect(10, 50, 90, 80))
                if (child) Shadow.extract<ShadowAccessibilityNodeInfo>(this).addChild(control(Rect(30, 55, 50, 70), title))
            }
            shadowService.setWindows(listOf(button))
        }
        for (annotate in listOf(false, true)) {
            show("预览", annotate)
            val port = realScreenPort(gestureContext(), SomFrameSource { snapshot ->
                show("删除", annotate)
                displayFrame(snapshot)
            })
            val result = runCatching { port.execute(request("capture"), ScreenCommand.CaptureSom(annotate), {}, { true }) }
            if (annotate) assertEquals("SNAPSHOT_STALE", (result.exceptionOrNull() as? ControlRequestException)?.code)
            else assertTrue(checkNotNull(result.getOrThrow().image).isNotEmpty())
        }
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 前台非目标内容更新不影响系统导航但更换应用后拒绝旧请求() = runTest {
        val port = realScreenPort()
        fun show(text: String, name: String = TARGET_PACKAGE) {
            shadowService.setWindows(listOf(window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
                true, true, name, text = text)))
        }
        show("进度一")
        val query = ScreenCommand.DumpTree(ScreenReadQuery())
        val initial = port.execute(request("read"), query, {}, { true })
        show("进度二")
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, TARGET_PACKAGE, TARGET_WINDOW_ID)
        val action = ScreenCommand.Screen(snapshotId(initial), ScreenAction.Global("home"))
        assertEquals(true, port.execute(request("home"), action, {}, { false }).result["performed"])
        val second = port.execute(request("read-again"), query, {}, { true })
        assertNotEquals(initial.result["hash"], second.result["hash"])
        show("进度二", "org.example.next")
        assertTapStale(port, request("old"), snapshotId(second))
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 系统页面作为前台时可以主动执行系统导航() = runTest {
        val port = realScreenPort()
        shadowService.setWindows(listOf(window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_SYSTEM,
            true, true, "org.example.settings")))
        val saved = port.execute(request("system"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        val back = ScreenCommand.Screen(snapshotId(saved), ScreenAction.Global("back"))
        assertEquals(true, port.execute(request("system-back"), back, {}, { false }).result["performed"])
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 正常附属窗文字与图标变化不裁掉画面也不丢失语义() = runTest {
        withLocalProtection()
        installPageAndWidget("1 %", missingChild = false)
        val port = realScreenPort(gestureContext(), SomFrameSource { snapshot ->
            val label = installPageAndWidget("9 %", missingChild = false)
            val updated = service.windows
            val bar = updated.single { it.id == AUXILIARY_WINDOW_ID }
            val root = checkNotNull(bar.root)
            Shadow.extract<ShadowAccessibilityNodeInfo>(root).addChild(AccessibilityNodeInfo.obtain().apply {
                packageName = AUXILIARY_PACKAGE
                isVisibleToUser = true
                contentDescription = "系统状态"
                setBoundsInScreen(Rect(5, 1, 10, 9))
            })
            Shadow.extract<ShadowAccessibilityWindowInfo>(bar).setRoot(root)
            shadowService.setWindows(updated)
            dispatchWidgetEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, label,
                AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION)
            displayFrame(snapshot)
        })
        val result = port.execute(request("masked-value-refresh"), ScreenCommand.CaptureSom(false), {}, { true })
        assertEquals(1, (result.result["nodes"] as List<*>).size)
        val image = checkNotNull(result.image)
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size)
        try {
            assertEquals(Color.GREEN, bitmap.getPixel(50, 5))
            assertEquals(Color.BLACK, bitmap.getPixel(50, 195))
            assertEquals(Color.GREEN, bitmap.getPixel(50, 15))
        } finally { bitmap.recycle() }
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 前台窗口切换及新增可操作目标或密码框时拒绝交付() = runTest {
        withLocalProtection()
        for (change in listOf("event", "active", "button", "password")) {
            installPageAndWidget("1 %", missingChild = false)
            lateinit var frame: SomFrame
            val port = realScreenPort(gestureContext(), SomFrameSource { snapshot ->
                dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, widgetControl = false))
                when (change) {
                    "event" -> dispatchEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, TARGET_PACKAGE, TARGET_WINDOW_ID)
                    "active" -> installTargetWindow(packageName = "org.example.other")
                    "password", "button" -> {
                        val privateInput = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true,
                            TARGET_PACKAGE) { isPassword = change == "password"; isClickable = change == "button" }
                        shadowService.setWindows(listOf(privateInput) + service.windows.filterNot { it.id == TARGET_WINDOW_ID })
                    }
                }
                displayFrame(snapshot).also { frame = it }
            })
            val failure = runCatching {
                port.execute(request("masked-change-$change"), ScreenCommand.CaptureSom(change == "button"), {}, { true })
            }.exceptionOrNull()
            assertEquals(change, "SNAPSHOT_STALE", (failure as? ControlRequestException)?.code)
            assertTrue(frame.bitmap.isRecycled)
        }
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 系统侧边栏外框比两个子节点窄二十五像素时遮蔽全部越界区域() = runTest {
        val display = ScreenDisplay(1080, 2316, 0)
        withLocalProtection(display)
        val edge = window(53, AccessibilityWindowInfo.TYPE_SYSTEM, false, false, "org.example.edge",
            Rect(1038, 439, 1080, 719)) {
            // 纯容器根不导出，两个子节点向左超出系统报告的可触区域，第三个槽无法读取。
            val labels = List(2) { index ->
                AccessibilityNodeInfo.obtain().apply {
                    isVisibleToUser = true
                    text = "系统条$index"
                    setBoundsInScreen(Rect(1013, 439, 1080, 719))
                }
            }
            ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children", labels + listOf(null))
        }
        Shadow.extract<ShadowAccessibilityWindowInfo>(edge).setLayer(2)
        val active = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true,
            TARGET_PACKAGE, Rect(0, 0, 1080, 2316), text = "页面")
        shadowService.setWindows(listOf(edge, active))
        val port = realScreenPort(screenContext(display), SomFrameSource(::displayFrame))
        val result = port.execute(request("edge-pixels"), ScreenCommand.CaptureSom(false), {}, { true })
        assertEquals(1, (result.result["nodes"] as List<*>).size)
        val image = checkNotNull(result.image)
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size)
        try {
            assertEquals(Color.GREEN, bitmap.getPixel(1012, 500))
            assertEquals(Color.BLACK, bitmap.getPixel(1013, 500))
            assertEquals(Color.BLACK, bitmap.getPixel(1079, 718))
            assertEquals(Color.GREEN, bitmap.getPixel(1013, 719))
        } finally { bitmap.recycle() }
    }

    private fun screenContext(display: ScreenDisplay): Context {
        val application = RuntimeEnvironment.getApplication()
        val manager = object : WindowManager by application.getSystemService(WindowManager::class.java) {
            override fun getMaximumWindowMetrics() =
                WindowMetrics(Rect(0, 0, display.widthPixels, display.heightPixels), WindowInsets.CONSUMED)
        }
        return object : ContextWrapper(application) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) manager else super.getSystemService(name)
        }
    }

    private fun withLocalProtection(display: ScreenDisplay = ScreenDisplay(100, 200, 0)) {
        PhoneLocalControlUiRegistry.current = object : PhoneLocalControlUi {
            override val protectedBounds = ScreenBounds(40, 190, 60, 200)
            override fun captureProtection() = LocalUiCaptureProtection(1, display, 0, listOf(protectedBounds), true)
            override suspend fun confirm(requestId: String, capability: String, localParameters: String?) = error("本用例只读")
            override suspend fun executing(requestId: String) = error("本用例只验证端口")
            override suspend fun finish(requestId: String) = error("本用例只验证端口")
            override fun emergencyStop() = error("本用例不触发急停")
        }
    }

    private fun displayFrame(snapshot: ScreenSnapshot): SomFrame {
        val (width, height) = snapshot.display
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        return SomFrame(bitmap, SystemClock.uptimeMillis(), snapshot.display, ScreenBounds(0, 0, width, height), false)
    }

    @Test
    @Config(sdk = [34], shadows = [SnapshotWindowServiceShadow::class])
    fun 截图期间切换应用再切回仍拒绝交付旧帧() = runTest {
        installTargetWindow()
        lateinit var frame: SomFrame
        val port = realScreenPort(gestureContext(), SomFrameSource { snapshot ->
            installTargetWindow(packageName = "org.example.other")
            dispatchWindowsChanged(TARGET_WINDOW_ID)
            installTargetWindow()
            dispatchWindowsChanged(TARGET_WINDOW_ID)
            unownedFrameSource().capture(snapshot).also { frame = it }
        })
        val failure = runCatching {
            port.execute(request("screen-round-trip"), ScreenCommand.CaptureSom(), {}, { true })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (failure as? ControlRequestException)?.code)
        assertTrue(frame.bitmap.isRecycled)
    }
}
