package com.openandroidintelligence.conversation.reducer

import com.openandroidintelligence.conversation.model.*

object ConversationReducer {
    fun reduce(state: ConversationSessionState, event: ConversationEvent): ConversationSessionState = when (event) {
        ConversationEvent.OpenSurface, ConversationEvent.CloseSurface, ConversationEvent.DockSurface,
        ConversationEvent.ExpandSurface, ConversationEvent.StartScreenSelection, ConversationEvent.PreviewCrop,
        ConversationEvent.TerminateSurface -> updateSurface(state, event)

        ConversationEvent.EditInput, ConversationEvent.AttachmentsPending, ConversationEvent.AllAttachmentsReady,
        is ConversationEvent.PrepareSubmit, ConversationEvent.SubmitStarted, ConversationEvent.SubmitAccepted,
        is ConversationEvent.SubmitFailed -> updateComposer(state, event)

        ConversationEvent.GenerationQueued, ConversationEvent.GenerationStarted, ConversationEvent.RequestCancelGeneration,
        ConversationEvent.GenerationCancelled, ConversationEvent.GenerationCompleted, is ConversationEvent.GenerationFailed,
        ConversationEvent.GenerationUnsupported, ConversationEvent.GenerationOutcomeUnknown -> updateGeneration(state, event)

        is ConversationEvent.SyncStateChanged -> state.copy(mirrorSync = event.syncState)
    }

    private fun updateSurface(state: ConversationSessionState, event: ConversationEvent): ConversationSessionState {
        val surface = when (event) {
            ConversationEvent.OpenSurface -> openSurface(state.surface)
            ConversationEvent.CloseSurface -> SurfaceState.HIDDEN
            ConversationEvent.DockSurface -> SurfaceState.DOCKED
            ConversationEvent.ExpandSurface -> SurfaceState.EXPANDED
            ConversationEvent.StartScreenSelection -> SurfaceState.SELECTING_SCREEN
            ConversationEvent.PreviewCrop -> SurfaceState.CROP_PREVIEW
            ConversationEvent.TerminateSurface -> SurfaceState.TERMINATED
            else -> error("INVALID_SURFACE_EVENT")
        }
        return state.copy(surface = surface)
    }

    private fun openSurface(previous: SurfaceState): SurfaceState {
        if (previous == SurfaceState.TERMINATED) {
            throw InvalidConversationTransition("Cannot open surface from TERMINATED state")
        }
        return SurfaceState.EXPANDED
    }

    private fun updateComposer(state: ConversationSessionState, event: ConversationEvent): ConversationSessionState = when (event) {
        ConversationEvent.EditInput -> state.copy(composer = ComposerState.EDITING, pendingSubmissionIntent = null)
        ConversationEvent.AttachmentsPending -> waitForAttachments(state)
        ConversationEvent.AllAttachmentsReady -> sealAttachments(state)
        is ConversationEvent.PrepareSubmit -> state.copy(composer = ComposerState.SEALED, pendingSubmissionIntent = event.intentId)
        ConversationEvent.SubmitStarted -> startSubmission(state)
        ConversationEvent.SubmitAccepted -> state.copy(composer = ComposerState.ACCEPTED, pendingSubmissionIntent = null)
        is ConversationEvent.SubmitFailed -> state.copy(composer = ComposerState.FAILED, lastError = event.reason)
        else -> error("INVALID_COMPOSER_EVENT")
    }

    private fun waitForAttachments(state: ConversationSessionState): ConversationSessionState {
        if (state.composer == ComposerState.ACCEPTED || state.composer == ComposerState.SUBMITTING) {
            throw InvalidConversationTransition("Cannot transition composer to WAITING_ATTACHMENTS from ${state.composer}")
        }
        return state.copy(composer = ComposerState.WAITING_ATTACHMENTS)
    }

    private fun sealAttachments(state: ConversationSessionState) =
        if (state.composer == ComposerState.WAITING_ATTACHMENTS) state.copy(composer = ComposerState.SEALED) else state

    private fun startSubmission(state: ConversationSessionState): ConversationSessionState {
        if (state.composer != ComposerState.SEALED && state.composer != ComposerState.EDITING) {
            throw InvalidConversationTransition("Cannot start submission from composer state ${state.composer}")
        }
        return state.copy(composer = ComposerState.SUBMITTING)
    }

    private fun updateGeneration(state: ConversationSessionState, event: ConversationEvent): ConversationSessionState = when (event) {
        ConversationEvent.GenerationQueued -> state.copy(generation = GenerationState.QUEUED)
        ConversationEvent.GenerationStarted -> state.copy(generation = GenerationState.RUNNING)
        ConversationEvent.RequestCancelGeneration -> requestCancel(state)
        ConversationEvent.GenerationCancelled -> settle(state, GenerationState.CANCELLED)
        ConversationEvent.GenerationCompleted -> settle(state, GenerationState.COMPLETED)
        is ConversationEvent.GenerationFailed -> settle(state, GenerationState.FAILED).copy(lastError = event.reason)
        ConversationEvent.GenerationUnsupported -> settle(state, GenerationState.UNSUPPORTED)
        ConversationEvent.GenerationOutcomeUnknown -> settle(state, GenerationState.OUTCOME_UNKNOWN)
        else -> error("INVALID_GENERATION_EVENT")
    }

    private fun requestCancel(state: ConversationSessionState) =
        if (state.generation == GenerationState.RUNNING || state.generation == GenerationState.QUEUED) {
            state.copy(generation = GenerationState.CANCEL_REQUESTED)
        } else state

    private fun settle(state: ConversationSessionState, target: GenerationState): ConversationSessionState {
        val previous = state.generation
        val final = previous == GenerationState.COMPLETED || previous == GenerationState.CANCELLED
        val uncertain = previous == GenerationState.FAILED || previous == GenerationState.OUTCOME_UNKNOWN
        val needsStableResult = target != GenerationState.UNSUPPORTED && target != GenerationState.OUTCOME_UNKNOWN
        if (previous != target && (final || uncertain && needsStableResult)) {
            throw InvalidConversationTransition("Cannot transition to $target from terminal state $previous")
        }
        return state.copy(generation = target)
    }
}
