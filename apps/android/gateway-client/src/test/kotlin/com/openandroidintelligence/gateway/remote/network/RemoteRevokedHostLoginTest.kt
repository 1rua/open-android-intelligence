package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemotePeerPin
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteTokenPair
import com.openandroidintelligence.gateway.remote.network.FixedRemoteServerTest.PlainProtector
import com.openandroidintelligence.gateway.remote.network.FixedRemoteServerTest.Server
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountRuntime
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteRevokedHostLoginTest {
    @Test fun 新主机登记失败时保留撤销终态且不恢复残留旧票据() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = server.url("/").toString().removeSuffix("/")
            val protector = PlainProtector()
            val vault = RemoteCredentialVault(Files.createTempDirectory("revoked-retry").toFile(), protector)
            val installation = vault.installationIdentityStore { "手机" }
            val original = installation.loadOrCreate().host
            val scope = RemoteIdentityScope(origin, "owner", RemoteRole.HOST)
            val store = RemoteIdentityStore(vault, protector)
            val expiry = System.currentTimeMillis() + 600000
            store.save(scope, RemoteRoleCredential(original, RemoteTokenPair("a".repeat(16), expiry, "r".repeat(16), expiry)))
            server.enqueue(MockResponse().setBody(Json.canonical(obj("account" to "owner", "token" to "w".repeat(32), "expiresAt" to expiry))))
            server.enqueue(MockResponse().setBody(Json.canonical(obj("accessToken" to "b".repeat(16),
                "accessTokenExpiresAt" to expiry, "refreshToken" to "s".repeat(16), "refreshTokenExpiresAt" to expiry))))
            server.enqueue(MockResponse().setResponseCode(403).setBody(Json.canonical(obj("error" to obj("code" to "DEVICE_REVOKED")))))
            server.enqueue(MockResponse().setResponseCode(429).setBody(Json.canonical(obj("error" to obj("code" to "RATE_LIMITED")))))
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runtime = RemoteAccountRuntime(RuntimeEnvironment.getApplication(), parent, vault = vault, protector = protector)
            try {
                val result = runtime.login(origin, "owner", "password")
                assertEquals(RemoteRoleRegistrationState.REGISTERED, result.client.state)
                assertEquals("DEVICE_REVOKED", result.host.errorCode)
                assertNull(store.load(scope))
                assertTrue(original.sameIdentity(installation.loadOrCreate().host))
                assertEquals("DEVICE_REVOKED", vault.roleFailures(requireNotNull(vault.activeAccount())).hostRegistration)
            } finally {
                parent.cancel()
            }
        }
    }

    @Test fun 未激活的旧主机凭据不能向重新登记的身份传递设备信任() = runBlocking {
        Server().use { server ->
            val protector = PlainProtector()
            val vault = RemoteCredentialVault(Files.createTempDirectory("uncommitted-host").toFile(), protector)
            val identities = vault.installationIdentityStore { "手机" }.loadOrCreate()
            val login = server.login()
            val scope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val revoked = server.api.registerAccountRole(scope, identities.host, login.token)
            val previousPeer = RemotePeerPin(RemoteRole.CLIENT, identities.client.deviceId, identities.client.publicKey)
            // 模拟角色写盘后、激活账号前进程退出，旧记录仍在本机。
            val store = RemoteIdentityStore(vault, protector)
            store.save(scope, revoked.pin(previousPeer))
            server.api.revoke(revoked.tokens.accessToken)
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runtime = RemoteAccountRuntime(RuntimeEnvironment.getApplication(), parent, vault = vault, protector = protector)
            try {
                val replacement = requireNotNull(server.login(runtime).host.credential)
                assertNotEquals(revoked.identity.deviceId, replacement.identity.deviceId)
                assertTrue(replacement.peers.isEmpty())
                val saved = requireNotNull(store.load(scope))
                assertTrue(saved.peers.isEmpty())
                assertTrue(saved.identity.sameIdentity(replacement.identity))
                assertNotEquals(revoked.tokens, saved.tokens)
            } finally {
                parent.cancel()
            }
        }
    }

    @Test fun 主动登录仅重新登记被撤销的主机且保留工作台和设备名() = runBlocking {
        Server().use { server ->
            val protector = PlainProtector()
            val vault = RemoteCredentialVault(Files.createTempDirectory("revoked-host").toFile(), protector)
            val installation = vault.installationIdentityStore { "手机" }
            installation.updateDeviceName("常用手机")
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runtime = RemoteAccountRuntime(RuntimeEnvironment.getApplication(), parent, vault = vault, protector = protector)
            try {
                val first = server.login(runtime)
                val revoked = requireNotNull(first.host.credential)
                val client = requireNotNull(first.client.credential)
                server.api.revoke(revoked.tokens.accessToken)

                val second = server.login(runtime)
                assertEquals("hostError=${second.host.errorCode}", RemoteRoleRegistrationState.REGISTERED, second.host.state)
                val replacement = requireNotNull(second.host.credential)
                assertTrue(client.identity.sameIdentity(requireNotNull(second.client.credential).identity))
                assertNotEquals(revoked.identity.deviceId, replacement.identity.deviceId)
                assertFalse(revoked.identity.publicKey.contentEquals(replacement.identity.publicKey))
                assertTrue(replacement.peers.isEmpty())
                val visible = server.api.listHosts(requireNotNull(second.client.credential).tokens.accessToken).single()
                assertEquals("常用手机", visible.name)
                assertEquals(replacement.identity.deviceId.value, visible.deviceId)

                val scope = RemoteIdentityScope(server.api.origin, first.accountId, RemoteRole.HOST)
                val failure = runCatching { server.api.registerAccountRole(scope, revoked.identity, server.login().token) }.exceptionOrNull()
                assertEquals("DEVICE_REVOKED", (failure as? RemoteRpcException)?.code)
                runtime.logout()
                val third = server.login(runtime)
                assertTrue(replacement.identity.sameIdentity(requireNotNull(third.host.credential).identity))
            } finally {
                parent.cancel()
            }
        }
    }
}
