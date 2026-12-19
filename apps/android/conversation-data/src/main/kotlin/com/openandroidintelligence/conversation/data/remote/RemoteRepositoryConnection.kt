package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal suspend inline fun <T> RemoteConversationRepository.withSessionLock(id: String, crossinline block: suspend () -> T): T =
    sessionLocks.computeIfAbsent(id) { Mutex() }.withLock {
        inFlightEventBarriers.update { it + 1 }
        try {
            block()
        } finally {
            inFlightEventBarriers.update { (it - 1).coerceAtLeast(0) }
        }
    }
