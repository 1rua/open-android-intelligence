package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRefresher
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemotePeerPin
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentityFactory
import com.openandroidintelligence.gateway.remote.identity.RemoteTokenPair
import com.openandroidintelligence.gateway.remote.network.RemoteServerApi
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteHistoryPrefetchCredentialsTest {
    @Test fun `冷启动用原有普通客户端续票并保留固定公钥与主机凭据`() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val origin = "http://127.0.0.1:${server.port}"
            val fixture = Fixture(origin)
            val resumedVault = fixture.openVault()
            val fresh = tokens("renewed", NOW + 3_600_000L)
            server.enqueue(MockResponse().setBody(tokenResponse(fresh)))

            val credential = fixture.load(RemoteServerApi(origin), resumedVault)

            val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/api/v1/auth/refresh", request.path)
            assertNull(request.getHeader("Authorization"))
            assertEquals(Json.canonical(Json.of(mapOf(
                "deviceId" to fixture.client.identity.deviceId.value,
                "refreshToken" to fixture.client.tokens.refreshToken,
            ))), request.body.readUtf8())
            assertEquals(1, server.requestCount)
            assertEquals(fresh, credential.tokens)
            assertEquals(fixture.account, resumedVault.activeAccount())
            val saved = fixture.readClient()
            assertEquals(fresh, saved.tokens)
            assertNotEquals(fixture.client.revision, saved.revision)
            assertTrue(saved.identity.sameIdentity(fixture.client.identity))
            assertTrue(saved.peers.single().matches(fixture.host.identity.publicKey))
            assertEquals(fixture.host.revision, fixture.readHost().revision)
        }
    }

    @Test fun `有足够有效期的访问票直接复用`() = runBlocking {
        val fixture = Fixture(clientTokens = tokens("usable", NOW + 3_600_000L))

        val credential = fixture.load(RemoteTokenRefresher { _, _, _ -> error("UNEXPECTED_REFRESH") })

        assertEquals(fixture.client.tokens, credential.tokens)
        assertEquals(fixture.client.revision, fixture.readClient().revision)
    }

    @Test fun `已过期的恢复回执先保存再用直接后继刷新票续期`() = runBlocking {
        val fixture = Fixture()
        val recovered = tokens("recovered", NOW - 1)
        val fresh = tokens("renewed", NOW + 3_600_000L)
        val requests = mutableListOf<String>()

        val credential = fixture.load(RemoteTokenRefresher { _, _, previous ->
            requests += previous
            if (previous == fixture.client.tokens.refreshToken) recovered else {
                assertEquals(recovered, fixture.readClient().tokens)
                fresh
            }
        })

        assertEquals(listOf(fixture.client.tokens.refreshToken, recovered.refreshToken), requests)
        assertEquals(fresh, credential.tokens)
        assertEquals(fresh, fixture.readClient().tokens)
    }

    @Test fun `任务取消后迟到的续票回执无法写盘`() = runBlocking {
        val fixture = Fixture()
        val started = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<RemoteTokenPair>()
        val delivered = CompletableDeferred<Unit>()
        val task = launch {
            fixture.load(RemoteTokenRefresher { _, _, _ ->
                // 模拟远端已轮换，响应在任务取消后才交给续票代码。
                withContext(NonCancellable) {
                    started.complete(Unit)
                    withTimeout(5_000) { reply.await() }
                }.also { delivered.complete(Unit) }
            })
        }

        withTimeout(5_000) { started.await() }
        task.cancel()
        reply.complete(tokens("late", NOW + 3_600_000L))
        withTimeout(5_000) { task.join() }

        assertTrue(delivered.isCompleted)
        assertTrue(task.isCancelled)
        assertEquals(fixture.client.revision, fixture.readClient().revision)
    }

    @Test fun `续票加密时换回同一账号也无法提交旧代次回执`() = runBlocking {
        val fixture = Fixture()
        val otherVault = fixture.openVault()
        fixture.onClientSeal {
            val epoch = otherVault.revokeActive()
            otherVault.activate(fixture.account.origin, fixture.account.accountId, epoch)
        }

        val result = runCatching {
            fixture.load(RemoteTokenRefresher { _, _, _ -> tokens("late", NOW + 3_600_000L) })
        }

        assertEquals("REMOTE_AUTHORIZATION_SUPERSEDED", result.exceptionOrNull()?.message)
        assertNotEquals(fixture.account.epoch, otherVault.activeAccount()?.epoch)
        assertEquals(fixture.client.revision, fixture.readClient().revision)
        assertEquals(fixture.host.revision, fixture.readHost().revision)
    }

    @Test fun `刷新被拒后结束本批且保留角色状态`() = runBlocking {
        val fixture = Fixture()
        var requests = 0

        val result = runCatching {
            fixture.load(RemoteTokenRefresher { _, _, _ ->
                requests++
                throw RemoteRpcException("TOKEN_REUSED")
            })
        }

        assertEquals("TOKEN_REUSED", (result.exceptionOrNull() as? RemoteRpcException)?.code)
        assertEquals(1, requests)
        assertEquals(fixture.client.revision, fixture.readClient().revision)
        assertEquals(fixture.host.revision, fixture.readHost().revision)
        assertNull(fixture.vault.roleFailures(fixture.account).clientStop)
        assertNull(fixture.vault.roleFailures(fixture.account).hostStop)
    }

    private class Fixture(origin: String = "https://remote.example", clientTokens: RemoteTokenPair = tokens("old", NOW - 1)) {
        private val directory = Files.createTempDirectory("remote-history-refresh").toFile()
        private val protector = TestProtector()
        val vault = openVault()
        private val store = RemoteIdentityStore(vault, protector)
        private val clientScope = RemoteIdentityScope(origin, "owner", RemoteRole.CLIENT)
        private val hostScope = clientScope.copy(role = RemoteRole.HOST)
        val host = store.save(hostScope, RemoteRoleCredential(identity("00000000-0000-4000-8000-000000000001"), tokens("host", NOW + 3_600_000L)))
        val client = store.save(clientScope, RemoteRoleCredential(identity("00000000-0000-4000-8000-000000000002"), clientTokens,
            listOf(RemotePeerPin(RemoteRole.HOST, host.identity.deviceId, host.identity.publicKey))))
        val account = vault.activate(origin, clientScope.accountId, vault.revokeActive())

        fun openVault() = RemoteCredentialVault(directory, protector)
        fun readClient() = requireNotNull(store.load(clientScope))
        fun readHost() = requireNotNull(store.load(hostScope))
        fun onClientSeal(action: () -> Unit) {
            protector.beforeSeal = { if (it == clientScope.storageKey) action() }
        }

        suspend fun load(refresher: RemoteTokenRefresher, activeVault: RemoteCredentialVault = vault): RemoteRoleCredential =
            RemoteHistoryPrefetchCredentials(activeVault, RemoteIdentityStore(activeVault, protector), protector) { NOW }
                .load(account, refresher) {}
    }

    private class TestProtector : RemoteIdentityProtector {
        private val keys = ConcurrentHashMap.newKeySet<String>()
        var beforeSeal: (String) -> Unit = {}
        override fun hasKey(scopeKey: String) = scopeKey in keys
        override fun seal(scopeKey: String, plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            beforeSeal(scopeKey)
            return plaintext.copyOf().also { keys += scopeKey }
        }
        override fun open(scopeKey: String, ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        fun identity(id: String) = RemoteStaticIdentityFactory.generate(RemoteDeviceId(id))
        fun tokens(label: String, accessExpiry: Long) =
            RemoteTokenPair("test-access-$label-0000", accessExpiry, "test-refresh-$label-0000", NOW + 7_200_000L)

        fun tokenResponse(tokens: RemoteTokenPair) = Json.canonical(Json.of(mapOf(
            "accessToken" to tokens.accessToken,
            "accessTokenExpiresAt" to tokens.accessTokenExpiresAt,
            "refreshToken" to tokens.refreshToken,
            "refreshTokenExpiresAt" to tokens.refreshTokenExpiresAt,
        )))
    }
}
