package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
abstract class RemoteRepositoryFixture {
    internal val local = RemoteLocalIds.encode("hermes:相同/session")

    internal val scope = ConversationScope("profile", "endpoint", "account", "install")

    internal fun key(workspace: String, backend: String = "hermes") = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin("https://remote.example"), "account", "host", BackendId(backend), workspace)
}
