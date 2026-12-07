package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

internal fun RemoteSessionPage.toConversationPage() = ConversationPage(
    conversations = items.map { row ->
        ConversationSummary(ConversationId(RemoteLocalIds.encode(row.id)), ContextInjectionFilter.sanitizeTitleText(row.title),
            row.updatedAt, row.archived)
    },
    nextCursor = nextCursor,
)
