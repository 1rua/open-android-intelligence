package com.openandroidintelligence.mobile

import android.Manifest
import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CopyOnWriteArrayList

internal abstract class NativeConversationNotificationFixture {
    protected lateinit var context: Application
    protected lateinit var coordinator: NativeConversationNotifications
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    protected val publications = CopyOnWriteArrayList<Pair<NativeConversationSession, Boolean>>()
    protected var clock = System.currentTimeMillis()
    protected var sequence = 0

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        replyCompletionPreferences(context, "profile", "account").edit().clear().commit()
        context.getSharedPreferences("agent-reply-alert-settings", 0).edit().clear().commit()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }
        coordinator = coordinator()
        coordinator.bind("profile", "account")
    }

    @After fun close() { scope.cancel() }

    protected fun agentMessage(agent: String, messageId: String, text: String, revision: Long) = event(
        "conversation.message.completed",
        """{"agentId":"$agent","conversationId":"conversation","messageId":"$messageId","generationId":"generation","sender":"assistant","parts":[{"type":"text","text":"$text"}],"revision":$revision}""",
    )

    protected fun agentStatus(agent: String, messageId: String, status: String, revision: Long) = event(
        "conversation.message.status",
        """{"agentId":"$agent","conversationId":"conversation","messageId":"$messageId","clientMessageId":"client-$agent","generationId":"generation","status":"$status","revision":$revision,"errorCode":null}""",
    )

    protected fun coordinator() = NativeConversationNotifications(context, scope, { session, alert -> publications += session to alert }, now = { clock }, throttleMillis = 40)
    protected fun presencePage(vararg ids: String, authoritative: Boolean = true, nextCursor: String? = null) =
        ConversationPage(ids.map { ConversationSummary(ConversationId(it), it, clock) }, nextCursor, authoritative = authoritative)
    protected fun accept(input: NativeNotificationInput?) { input?.let(coordinator::accept) }
    protected fun message(type: String, text: String, revision: Long, generation: String? = "generation", sender: String = "assistant", messageId: String = "reply", channel: String? = null) = event(type,
        """{"conversationId":"conversation","messageId":"$messageId",${generationField(generation)}"sender":"$sender","parts":[{"type":"text","text":"$text"}],"revision":$revision${channel?.let { ",\"channel\":\"$it\"" }.orEmpty()}}""")
    protected fun status(
        status: String,
        revision: Long,
        generation: String? = "generation",
        messageId: String = "user-${generation ?: "legacy"}",
        clientMessageId: String = "client-${generation ?: "legacy"}",
    ) = event("conversation.message.status",
        """{"conversationId":"conversation","messageId":"$messageId","clientMessageId":"$clientMessageId",${generationField(generation)}"status":"$status","revision":$revision,"errorCode":${if (status == "failed") "\"AGENT_UNAVAILABLE\"" else "null"}}""")
    protected fun generationField(generation: String?) = generation?.let { "\"generationId\":\"$it\"," }.orEmpty()
    protected fun event(type: String, payload: String): NativeNotificationInput? {
        clock++
        return notificationFact("profile", "account", "realtime-${++sequence}", clock, type, payload)
    }

    protected class RealtimeCountingPreferences(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        var allReads = 0
        var applies = 0
        override fun getAll(): MutableMap<String, *> { allReads++; return delegate.all }
        override fun edit(): SharedPreferences.Editor = CountingEditor(delegate.edit())
        private inner class CountingEditor(private val editor: SharedPreferences.Editor) : SharedPreferences.Editor by editor {
            override fun putLong(key: String, value: Long): SharedPreferences.Editor { editor.putLong(key, value); return this }
            override fun remove(key: String): SharedPreferences.Editor { editor.remove(key); return this }
            override fun apply() { applies++; editor.apply() }
        }
    }
}
