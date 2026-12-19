package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchFolderCreationTest : WorkbenchConversationManagementFixture() {
    @Test fun agentPresenceDisablesRemoteDeletionWithoutRebuildingOrLosingTheDraft() = runTest {
        val host = Host()
        val controller = controller(host)
        runCurrent()
        controller.editDraft("保留尚未发送的草稿")
        controller.setRemoteConversationOnline(false)
        assertFalse(controller.state.value.conversationDeleteSupported)
        assertFalse(controller.state.value.conversationArchiveSupported)
        assertEquals("保留尚未发送的草稿", controller.state.value.draft)
        controller.deleteThread("a")
        runCurrent()
        assertEquals(0, host.deletes)
        assertTrue(rows(controller).any { it.id.value == "a" })
        assertEquals("CONVERSATION_MANAGEMENT_FAILED:AGENT_OFFLINE", controller.state.value.notice)
        controller.setRemoteConversationOnline(true)
        assertTrue(controller.state.value.conversationDeleteSupported)
        assertEquals("保留尚未发送的草稿", controller.state.value.draft)
        controller.close()
    }

    @Test fun archiveOnlyAgentCannotPretendToRestoreAnArchivedConversation() = runTest {
        val host = Host().apply { threads = listOf(summary("a", 1).copy(archived = true)) }
        val controller = controller(host, unarchiveSupported = false)
        runCurrent()
        controller.archiveThread("a", false)
        runCurrent()
        assertEquals(0, host.archives)
        assertTrue(rows(controller).single().archived)
        assertFalse(controller.state.value.conversationUnarchiveSupported)
        assertEquals("CONVERSATION_MANAGEMENT_FAILED:CONVERSATION_ARCHIVE_UNSUPPORTED", controller.state.value.notice)
        controller.close()
    }

    @Test fun localOrganizationDoesNotGrantTheAgentDeleteCapability() = runTest {
        val host = Host()
        val controller = controller(host, deleteSupported = false)
        runCurrent()
        controller.createFolder("工作")
        runCurrent()
        assertEquals("工作", controller.state.value.organization.folders.single().name)
        controller.deleteThread("a")
        runCurrent()
        assertEquals(0, host.deletes)
        assertTrue(rows(controller).any { it.id.value == "a" })
        assertFalse(controller.state.value.conversationDeleteSupported)
        assertTrue(controller.state.value.conversationManagementSupported)
        assertEquals("CONVERSATION_MANAGEMENT_FAILED:CONVERSATION_DELETE_UNSUPPORTED", controller.state.value.notice)
        controller.close()
    }

    @Test fun folderReadOrWriteFailureKeepsTheConfirmedConversationAndRetriesOnlyItsAssignmentAfterRestart() = runTest {
        for (readFailure in listOf(false,true)) {
            val host=Host().apply { organization=ConversationOrganization(4,folders=listOf(ConversationFolder("work","Work"))) }
            val saved=MemoryPersistence()
            val first=controller(host,saved)
            runCurrent()
            first.selectFolder("work")
            if (readFailure) host.organizationReadFailure="read failed" else host.organizationUpdateFailure="ORGANIZATION_UPDATE_FAILED:OUTCOME_UNKNOWN"
            first.createThread(); runCurrent()
            assertEquals("created",first.state.value.activeThreadId)
            assertTrue(rows(first).any { it.id.value=="created" })
            assertEquals("work",first.state.value.browserOrganization.assignments["created"])
            assertFalse(first.state.value.creatingThread)
            assertFalse(first.state.value.notice.orEmpty().startsWith("CONVERSATION_CREATE_FAILED:"))
            first.flushPendingPersistence()
            assertNull(saved.checkpoint!!.pendingConversationCreation)
            assertEquals(listOf(SavedFolderAssignment("created","work")),saved.checkpoint!!.pendingFolderAssignments)
            first.close()
            host.organizationReadFailure=null; host.organizationUpdateFailure=null
            val restarted=controller(host,saved)
            runCurrent()
            assertEquals("created",restarted.state.value.activeThreadId)
            assertEquals("work",host.organization.assignments["created"])
            assertTrue(restarted.state.value.pendingFolderAssignments.isEmpty())
            assertEquals(1,host.creationIds.size)
            restarted.createThread(); runCurrent()
            assertEquals("created_2",restarted.state.value.activeThreadId)
            assertEquals(2,host.creationIds.toSet().size)
            assertEquals("work",host.organization.assignments["created"])
            restarted.close()
        }
    }

    @Test fun lostFolderCommitResponseIsReconciledWithoutRepeatingEitherSuccessfulWriteOrCreation() = runTest {
        val host=Host().apply {
            organization=ConversationOrganization(4,folders=listOf(ConversationFolder("work","Work")))
            loseOrganizationCommitResponse=true
        }
        val controller=controller(host,MemoryPersistence())
        runCurrent()
        controller.selectFolder("work"); controller.createThread(); runCurrent()
        assertEquals("created",controller.state.value.activeThreadId)
        assertEquals("work",host.organization.assignments["created"])
        assertTrue(controller.state.value.pendingFolderAssignments.isNotEmpty())
        host.loseOrganizationCommitResponse=false
        controller.refreshThreads(); runCurrent()
        assertTrue(controller.state.value.pendingFolderAssignments.isEmpty())
        assertEquals(1,host.expectedRevisions.size)
        assertEquals(1,host.creationIds.size)
        controller.close()
    }

    @Test fun anUncertainCreationRetainsItsIdempotencyIdentityAcrossRestart() = runTest {
        val host=Host().apply { loseCreationResponse=true }
        val saved=MemoryPersistence()
        val first=controller(host,saved)
        runCurrent()
        first.createThread(); runCurrent()
        first.flushPendingPersistence()
        val originalId=saved.checkpoint!!.pendingConversationCreation!!.clientId
        first.close()
        host.loseCreationResponse=false
        val restarted=controller(host,saved)
        runCurrent()
        restarted.createThread(); runCurrent()
        assertEquals(listOf(originalId,originalId),host.creationIds)
        assertEquals(1,host.createdConversations.size)
        assertEquals("created",restarted.state.value.activeThreadId)
        restarted.close()
    }

    @Test fun nativeCreationAfterRestartUsesTheSavedIdToQueryWithoutAnotherCreate() = runTest {
        val host = Host().apply { loseCreationResponse = true }
        val queries = mutableListOf<String>()
        val native = object : ConversationRepository by host, ConversationCreationRecovery {
            override suspend fun recoverConversationCreation(scope: ConversationScope, clientConversationId: String): Conversation {
                queries += clientConversationId
                return host.createdConversations.getValue(clientConversationId)
            }
        }
        val saved = MemoryPersistence()
        val first = controller(native, saved)
        runCurrent(); first.createThread(); runCurrent(); first.flushPendingPersistence()
        val originalId = saved.checkpoint!!.pendingConversationCreation!!.clientId
        first.close()
        val restarted = controller(native, saved)
        runCurrent(); restarted.createThread(); runCurrent()
        assertEquals(listOf(originalId), host.creationIds)
        assertEquals(listOf(originalId), queries)
        assertEquals("created", restarted.state.value.activeThreadId)
        restarted.close()
    }

    @Test fun firstMessageCanSendInTheConfirmedConversationWhileFolderAssignmentIsUnavailable() = runTest {
        val host=Host().apply {
            threads=emptyList()
            organization=ConversationOrganization(4,folders=listOf(ConversationFolder("work","Work")))
            sendGate.complete(Unit)
        }
        val controller=controller(host,MemoryPersistence())
        runCurrent()
        controller.selectFolder("work")
        host.organizationUpdateFailure="ORGANIZATION_UPDATE_FAILED:OUTCOME_UNKNOWN"
        controller.editDraft("第一条消息"); controller.sendDraft(); runCurrent()
        assertEquals("created",controller.state.value.activeThreadId)
        assertEquals(listOf("created"),host.sentConversations)
        assertEquals(1,host.creationIds.size)
        assertEquals(ComposerState.EDITING,controller.state.value.composer)
        host.organizationUpdateFailure=null
        controller.refreshThreads(); runCurrent()
        assertEquals("work",host.organization.assignments["created"])
        assertEquals(1,host.sentConversations.size)
        assertEquals(1,host.creationIds.size)
        controller.close()
    }

    @Test fun anotherCreationCanOpenAndQueueItsFolderWhileAnEarlierAssignmentIsInFlight() = runTest {
        val host=Host().apply { organization=ConversationOrganization(4,folders=listOf(ConversationFolder("work","Work"))) }
        val controller=controller(host,MemoryPersistence())
        runCurrent()
        controller.selectFolder("work")
        val assignmentGate=CompletableDeferred<Unit>()
        host.organizationUpdateGate=assignmentGate
        controller.createThread(); runCurrent()
        assertEquals("created",controller.state.value.activeThreadId)
        assertFalse(controller.state.value.creatingThread)
        controller.createThread(); runCurrent()
        assertEquals("created_2",controller.state.value.activeThreadId)
        assignmentGate.complete(Unit); runCurrent()
        assertEquals(mapOf("created" to "work","created_2" to "work"),host.organization.assignments)
        assertEquals(2,host.creationIds.toSet().size)
        assertTrue(controller.state.value.pendingFolderAssignments.isEmpty())
        controller.close()
    }

    @Test fun manualMoveOverridesPendingAutomaticAssignment() = runTest {
        val host=Host().apply { organization=ConversationOrganization(4,folders=listOf(ConversationFolder("work","Work"),ConversationFolder("home","Home"))) }
        val controller=controller(host,MemoryPersistence())
        runCurrent()
        controller.selectFolder("work")
        host.organizationUpdateFailure="ORGANIZATION_UPDATE_FAILED:OUTCOME_UNKNOWN"
        controller.createThread(); runCurrent()
        host.organizationUpdateFailure=null
        controller.assignThreadToFolder("created","home"); runCurrent()
        controller.refreshThreads(); runCurrent()
        assertEquals("home",host.organization.assignments["created"])
        assertTrue(controller.state.value.pendingFolderAssignments.isEmpty())
        controller.close()
    }

    @Test fun newConversationsInheritTheSelectedFolderUsingTheExistingOrganizationStore() = runTest {
        val host = Host().apply {
            organization = ConversationOrganization(4, folders = listOf(ConversationFolder("work", "Work")))
        }
        val controller = controller(host)
        runCurrent()
        controller.selectFolder("work")
        controller.createThread(); runCurrent()
        assertEquals("work", host.organization.assignments["created"])
        assertEquals(host.organization, controller.state.value.organization)
        assertEquals("created", controller.state.value.activeThreadId)
        assertTrue(rows(controller).any { it.id.value == "created" })
        controller.assignThreadToFolder("created", null); runCurrent()
        assertNull(host.organization.assignments["created"])
        controller.close()
    }

    @Test fun allConversationsViewKeepsTheDefaultAssignment() = runTest {
        val host = Host().apply {
            organization = ConversationOrganization(4, folders = listOf(ConversationFolder("work", "Work")))
        }
        val controller = controller(host)
        runCurrent()
        controller.selectFolder("work")
        controller.selectFolder(null)
        controller.createThread(); runCurrent()
        assertTrue(host.expectedRevisions.isEmpty())
        assertTrue(host.organization.assignments.isEmpty())
        controller.close()
    }

    @Test fun creationRetainsTheFolderSelectedAtClickTimeAcrossNavigationAndConflicts() = runTest {
        val host = Host().apply {
            organization = ConversationOrganization(4, folders = listOf(ConversationFolder("work", "Work"), ConversationFolder("home", "Home")))
            creationGate = CompletableDeferred()
        }
        val controller = controller(host)
        runCurrent()
        controller.selectFolder("work")
        controller.createThread()
        controller.selectFolder("home"); runCurrent()
        val updateGate = CompletableDeferred<Unit>()
        host.organizationUpdateGate = updateGate
        host.creationGate!!.complete(Unit); runCurrent()
        host.organization = host.organization.copy(revision = 5, assignments = mapOf("b" to "home"))
        updateGate.complete(Unit); runCurrent()
        assertEquals(mapOf("created" to "work", "b" to "home"), host.organization.assignments)
        assertEquals(listOf(4L, 5L), host.expectedRevisions)
        assertEquals("home", controller.state.value.selectedFolderId)
        controller.close()
    }

    @Test fun deletingTheSelectedFolderDuringCreationDoesNotRestoreIt() = runTest {
        val host = Host().apply {
            organization = ConversationOrganization(4, folders = listOf(ConversationFolder("work", "Work")))
            creationGate = CompletableDeferred()
        }
        val controller = controller(host)
        runCurrent()
        controller.selectFolder("work")
        controller.createThread(); runCurrent()
        host.organization = ConversationOrganization(5)
        host.creationGate!!.complete(Unit); runCurrent()
        assertTrue(host.organization.folders.isEmpty())
        assertTrue(host.organization.assignments.isEmpty())
        assertNull(controller.state.value.selectedFolderId)
        controller.close()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class WorkbenchConversationManagementFixture {
    internal fun TestScope.controller(host:ConversationRepository,persistence:WorkbenchPersistence?=null,supported:Boolean=true,external:() -> Set<String> = {emptySet()},
        deleteSupported:Boolean=supported,
        unarchiveSupported:Boolean=supported,
        scope:() -> ConversationScope = {ConversationScope("profile","gateway","account","install")})=
        WorkbenchController(workbenchTestScope(),host,object:AgentCommandCatalogRepository {
            override suspend fun get(gatewayId:String,languageCode:String)=AgentCommandCatalog(CatalogVersion("v1"),emptyList())
        },scope,persistence=persistence,
            persistenceDispatcher=StandardTestDispatcher(testScheduler),replyTimeouts=WorkbenchController.ReplyTimeouts(enabled=false),
            supportsConversationManagement=supported,supportsConversationDelete=deleteSupported,
            supportsConversationUnarchive=unarchiveSupported,externalBusyThreadIds=external)

    internal fun rows(controller:WorkbenchController)=(controller.state.value.threads as Loadable.Ready).value

    internal class MemoryPersistence:WorkbenchPersistence {
        var checkpoint:WorkbenchCheckpoint?=null
        private val atoms=mutableMapOf<String,List<LocalSendAtom>>()
        override fun load()=checkpoint
        override fun save(checkpoint:WorkbenchCheckpoint) { this.checkpoint=checkpoint }
        override fun loadSendAtoms(conversationId:String)=atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId:String,atoms:List<LocalSendAtom>) { this.atoms[conversationId]=atoms }
    }

    internal class Host:ConversationRepository {
        var threads=listOf(summary("a",2),summary("b",1))
        var organization=ConversationOrganization()
        val cursors=mutableListOf<String?>()
        val expectedRevisions=mutableListOf<Long>()
        val submittedOrganizations=mutableListOf<ConversationOrganization>()
        val events=MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity=16)
        val sendGate=CompletableDeferred<Unit>()
        var listGate:CompletableDeferred<Unit>?=null
        var snapshotRevision:Long?=null
        var organizationReadGate:CompletableDeferred<Unit>?=null
        var creationGate:CompletableDeferred<Unit>?=null
        var ignoreOrganizationReadCancellation=false
        var organizationUpdateGate:CompletableDeferred<Unit>?=null
        var alwaysConflict=false
        var organizationUpdateFailure:String?=null
        var organizationReadFailure:String?=null
        var loseOrganizationCommitResponse=false
        var loseCreationResponse=false
        val creationIds=mutableListOf<String>()
        val createdConversations=linkedMapOf<String,Conversation>()
        val sentConversations=mutableListOf<String>()
        var archives=0
        var deletes=0
        var authoritative=true
        override suspend fun listConversations(scope:ConversationScope,page:PageRequest):ConversationPage {
            val snapshot=threads
            val revision=snapshotRevision
            cursors+=page.cursor
            listGate?.let { gate -> listGate=null; gate.await() }
            val offset=page.cursor?.toInt() ?: 0
            val tail=(offset+page.limit).takeIf { it < snapshot.size }?.toString()
            return ConversationPage(snapshot.drop(offset).take(page.limit),tail,snapshotRevision=revision,authoritative=authoritative)
        }
        override suspend fun readOrganization():ConversationOrganization {
            organizationReadFailure?.let { error(it) }
            val snapshot=organization
            organizationReadGate?.let { gate ->
                organizationReadGate=null
                if (ignoreOrganizationReadCancellation) withContext(NonCancellable) { gate.await() } else gate.await()
            }
            return snapshot
        }
        override suspend fun updateOrganization(expectedRevision:Long,organization:ConversationOrganization):ConversationOrganization {
            expectedRevisions+=expectedRevision
            submittedOrganizations+=organization
            organizationUpdateGate?.let { gate -> organizationUpdateGate=null; gate.await() }
            organizationUpdateFailure?.let { error(it) }
            if(alwaysConflict) {
                this.organization=this.organization.copy(revision=this.organization.revision+1)
                error("ORGANIZATION_UPDATE_FAILED:ORGANIZATION_CONFLICT")
            }
            check(expectedRevision==this.organization.revision) { "ORGANIZATION_UPDATE_FAILED:ORGANIZATION_CONFLICT" }
            this.organization=organization.copy(revision=expectedRevision+1)
            if (loseOrganizationCommitResponse) throw java.io.IOException("lost organization response")
            return this.organization
        }
        override suspend fun setArchived(conversationId:String,archived:Boolean) { archives++; threads=threads.map { if(it.id.value==conversationId) it.copy(archived=archived) else it } }
        override suspend fun deleteConversation(conversationId:String) { deletes++; threads=threads.filterNot { it.id.value==conversationId } }
        override fun observeEvents(scope:ConversationScope)=events
        override suspend fun timeline(conversationId:String,page:PageRequest)=TimelinePage(emptyList(),null)
        override suspend fun submitMessage(message:OutgoingMessage):MessageAcceptance=error("thread required")
        override suspend fun submitMessage(conversationId:String,message:OutgoingMessage):MessageAcceptance { sentConversations+=conversationId; sendGate.await(); return MessageAcceptance("server",message.clientMessageId.value) }
        override suspend fun submitBatch(batch:MessageBatch):BatchAcceptance=error("not used")
        override suspend fun createConversation(scope:ConversationScope,clientConversationId:String): Conversation {
            creationIds+=clientConversationId
            creationGate?.await()
            val conversation=createdConversations.getOrPut(clientConversationId) {
                val id=if (createdConversations.isEmpty()) "created" else "created_${createdConversations.size+1}"
                threads=threads+summary(id,3)
                Conversation(ConversationId(id),"Created",3)
            }
            if (loseCreationResponse) throw java.io.IOException("lost create response")
            return conversation
        }
        override suspend fun cancelGeneration(generationId:String,requestId:String)=CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }

    internal companion object { fun summary(id:String,updatedAt:Long)=ConversationSummary(ConversationId(id),id,updatedAt) }
}
