package com.openandroidintelligence.mobile.plugins

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.mobile.BuildConfig
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.example.crashrecovery.ResidentPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
class ProductionPluginCrashRecoveryTest {
    @Test
    fun restartQuarantinesResidentAndInFlightPluginsAfterCrashDuringReload() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val delegated = AtomicReference<Pair<Throwable, Boolean>>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, cause ->
            delegated.set(cause to Thread.currentThread().isInterrupted)
        }
        try {
            val host = boot(context)
            host.installStore.install(signedNativePackage())
            host.reload()
            host.enable(ResidentPlugin.ID, true)
            assertTrue(host.nativeLoader.isLoaded(ResidentPlugin.ID))
            assertFalse(host.isQuarantined(ResidentPlugin.ID))
            host.beginNativeFrame(IN_FLIGHT_ID)

            val reload = Thread(host::reload).apply { isDaemon = true }
            reload.start()
            try {
                assertTrue(ResidentPlugin.stopEntered.await(5, TimeUnit.SECONDS))
                crashWhileReloadWaits(reload, delegated)
                // 在途操作结束后会清除旧的加载标记，重启仍须恢复已提交的待隔离状态。
                host.completeNativeFrame(IN_FLIGHT_ID)
                assertRecoveryOnRestart(contextFromDisk(context))
            } finally {
                ResidentPlugin.releaseStop.countDown()
                reload.join(5_000)
            }
            assertFalse(reload.isAlive)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun startupKeepsAffectedPluginsDisabledWhenRecoveryCommitFails() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            val host = boot(context)
            host.installStore.install(signedNativePackage())
            host.reload()
            host.enable(ResidentPlugin.ID, true)
            val durable = context.getSharedPreferences(RECOVERY_PREFERENCES, Context.MODE_PRIVATE)
            check(durable.edit().putBoolean("pending:${ResidentPlugin.ID}", true)
                .putBoolean("loading:$IN_FLIGHT_ID", true).commit())

            var recoveryWritesFail = true
            val restarted = boot(contextWithRecoveryWriteFailure(contextFromDisk(context)) { recoveryWritesFail })
            assertTrue(restarted.isQuarantined(ResidentPlugin.ID))
            assertTrue(restarted.isQuarantined(IN_FLIGHT_ID))
            assertFalse(restarted.isEnabled(ResidentPlugin.ID))
            assertFalse(restarted.nativeLoader.isLoaded(ResidentPlugin.ID))

            val failed = assertThrows(IllegalStateException::class.java) { restarted.recoverNative(ResidentPlugin.ID) }
            assertEquals("NATIVE_PLUGIN_RECOVERY_WRITE_FAILED", failed.message)
            assertTrue(restarted.isQuarantined(ResidentPlugin.ID))
            assertTrue(durable.getBoolean("pending:${ResidentPlugin.ID}", false))
            assertTrue(durable.getBoolean("loading:$IN_FLIGHT_ID", false))
            val warning = ShadowLog.getLogsForTag("NativePluginRecovery").single()
            assertEquals("NATIVE_PLUGIN_RECOVERY_WRITE_FAILED", warning.msg)
            assertNull(warning.throwable)

            recoveryWritesFail = false
            restarted.recoverNative(ResidentPlugin.ID)
            assertFalse(restarted.isQuarantined(ResidentPlugin.ID))
            assertFalse(restarted.isEnabled(ResidentPlugin.ID))
            assertTrue(restarted.isQuarantined(IN_FLIGHT_ID))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    // 只更新磁盘副本，模拟 Android 返回失败时其进程内视图已更新、原盘状态仍保留。
    private fun contextWithRecoveryWriteFailure(context: Context, fails: () -> Boolean): Context = object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val preferences = super.getSharedPreferences(name, mode)
            if (name != RECOVERY_PREFERENCES) return preferences
            return object : SharedPreferences by preferences {
                override fun edit(): SharedPreferences.Editor =
                    if (fails()) failedCommitEditor(preferences.edit()) else preferences.edit()
            }
        }
    }

    private fun failedCommitEditor(editor: SharedPreferences.Editor): SharedPreferences.Editor =
        object : SharedPreferences.Editor by editor {
            override fun remove(key: String): SharedPreferences.Editor {
                editor.remove(key)
                return this
            }

            override fun commit(): Boolean {
                check(editor.commit())
                return false
            }
        }

    private fun crashWhileReloadWaits(reload: Thread, delegated: AtomicReference<Pair<Throwable, Boolean>>) {
        val cause = IllegalStateException()
        val crashing = Thread {
            Thread.currentThread().interrupt()
            throw cause
        }.apply { isDaemon = true }
        crashing.start()
        crashing.join(3_000)
        assertFalse(crashing.isAlive)
        assertTrue(reload.isAlive)
        assertEquals(cause to true, delegated.get())
    }

    private fun assertRecoveryOnRestart(context: Context) {
        val restarted = boot(context)
        for (id in listOf(ResidentPlugin.ID, IN_FLIGHT_ID)) {
            assertTrue(id, restarted.isQuarantined(id))
            assertEquals(1, restarted.nativeCrashCount(id))
        }
        assertFalse(restarted.nativeLoader.isLoaded(ResidentPlugin.ID))
        assertFalse(restarted.isEnabled(ResidentPlugin.ID))
        assertEquals(1, boot(context).nativeCrashCount(ResidentPlugin.ID))
        restarted.recoverNative(ResidentPlugin.ID)
        val recovered = boot(context)
        assertFalse(recovered.isQuarantined(ResidentPlugin.ID))
        assertFalse(recovered.isEnabled(ResidentPlugin.ID))
        assertEquals(1, recovered.nativeCrashCount(ResidentPlugin.ID))
    }

    private fun contextFromDisk(context: Context): Context {
        val directory = context.dataDir.resolve("shared_prefs")
        val names = listOf(RECOVERY_PREFERENCES, "verified-plugin-enablement-v1")
        // 从磁盘复制到新名称，确保模拟重启时不会读到旧进程的 SharedPreferences 缓存。
        val restored = names.associateWith { name ->
            val destination = "restarted-$name"
            directory.resolve("$name.xml").copyTo(directory.resolve("$destination.xml"))
            destination
        }
        return object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(restored[name] ?: name, mode)
        }
    }

    private fun boot(context: Context): ProductionPluginHost {
        val trust = DeveloperTrustMode().apply {
            assertTrue(enable(DeveloperTrustMode.Acknowledgement(DeveloperTrustMode.Acknowledgement.REQUIRED_TEXT)))
        }
        val audit = AndroidAuditStore()
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val loader = NativePluginLoader(trust)
        val host = thirdPartyOnlyHost(context, grants, trust, loader, "crash-recovery")
        host.attach(PluginKernel(
            HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities), host.runtimes, audit,
            trust, loader, host.selector, { grants.currentKernelGrant(it) },
        ))
        return host
    }

    // Robolectric 从父类加载器读取测试入口，包校验和宿主加载流程照常执行。
    private fun signedNativePackage(): ByteArray {
        val author = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val publicKey = encoder.encodeToString(author.public.encoded.takeLast(32).toByteArray())
        val manifest = """{
            "schemaVersion":"1.0",
            "plugin":{"id":"${ResidentPlugin.ID}","version":"1.0.0","name":"测试插件","description":"崩溃恢复测试"},
            "author":{"algorithm":"Ed25519","publicKey":"$publicKey"},
            "runtime":{"type":"developer-native","entrypointClass":"${ResidentPlugin::class.java.name}","payload":"payload/plugin.dex"},
            "compatibility":{"androidHost":">=2.0.0 <3.0.0"},
            "capabilities":{"provides":[],"depends":[],"kernelPrimitives":[]},
            "security":{"network":[],"background":{"requested":false,"minimumIntervalSeconds":null},
                "resources":{"maxInvocationMillis":5000,"maxMemoryBytes":16777216,"maxStorageBytes":10485760,
                    "maxConcurrentInvocations":1,"maxDailyNetworkBytes":0}},
            "ui":{"settings":[],"cards":[]},"state":{"schemaVersion":1,"portableExport":false}
        }""".trimIndent().encodeToByteArray()
        val payload = byteArrayOf(1)
        val hash = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val files = """[{"path":"payload/plugin.dex","sha256":"$hash","size":1}]""".encodeToByteArray()
        val signature = Signature.getInstance("Ed25519").run {
            initSign(author.private)
            update("OPEN-ANDROID-INTELLIGENCE-PLUGIN-PACKAGE-V1\n".encodeToByteArray())
            update(manifest)
            update('\n'.code.toByte())
            update(files)
            encoder.encode(sign())
        }
        return zip(mapOf("files.json" to files, "manifest.json" to manifest,
            "payload/plugin.dex" to payload, "signature.ed25519" to signature))
    }

    private fun zip(entries: Map<String, ByteArray>): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { output ->
            entries.toSortedMap().forEach { (path, bytes) ->
                output.putNextEntry(ZipEntry(path))
                output.write(bytes)
                output.closeEntry()
            }
        }
        return buffer.toByteArray()
    }

    private companion object {
        const val RECOVERY_PREFERENCES = "native-plugin-recovery-v1"
        const val IN_FLIGHT_ID = "org.example.other"
    }
}
