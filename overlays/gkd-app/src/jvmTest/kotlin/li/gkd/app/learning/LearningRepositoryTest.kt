package li.gkd.app.learning

import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class LearningRepositoryTest {
    @Test fun generatedProposalPersistsAsDraftAndReopensWithoutCredential() = runBlocking {
        val directory = Files.createTempDirectory("learning-session-").toFile()
        val policy = LearningPolicy.experiment()
        val session = LearningSession(policy, CandidateStore(directory, policy.validation()))
        try {
            session.credential("synthetic-secret")
            val saved = session.save(learningProposal(), learningTarget())
            assertEquals(CandidateState.DRAFT, saved.state)
            assertNull(saved.reviewBinding)
            session.close()
            assertFailsWith<IllegalStateException> { session.credential("another-secret") }
            val reopened = CandidateStore(directory, policy.validation()).list().single()
            assertEquals(saved, reopened.candidate)
            assertFalse(reopened.recoveredFromBackup)
            assertFalse(directory.listFiles()!!.filter { it.extension == "json" }
                .any { it.readText().contains("synthetic-secret") })
        } finally { session.close(); directory.deleteRecursively() }
    }
    @Test fun invalidExplicitPolicyDoesNotOpenSession() {
        assertFailsWith<IllegalArgumentException> { LearningPolicy.experiment().copy(tokens = 0).check() }
        assertFails { LearningPolicy.decode("{\"requestBytes\":1,\"requestBytes\":2}") }
    }
    @Test fun saveFailureDoesNotClaimDraftAndRecoveryStaysReadOnly() = runBlocking {
        val directory = Files.createTempDirectory("learning-session-failure-").toFile()
        val policy = LearningPolicy.experiment()
        val store = CandidateStore(directory, policy.validation())
        val session = LearningSession(policy, store)
        try {
            assertFails { session.save(learningProposal("[text=\"unanchored\"]"), learningTarget()) }
            assertTrue(session.list().isEmpty())
            val first = session.save(learningProposal(), learningTarget())
            val next = CandidateTransitions(policy.validation()).validateStatic(first, first.revision)
            store.save(next, first.revision)
            directory.resolve("${first.id}.json").writeText("corrupt")
            val recovered = session.list().single()
            assertTrue(recovered.recoveredFromBackup)
            assertEquals(first, recovered.candidate)
            assertEquals("RECOVERY_REQUIRED", assertFailsWith<CandidateException> {
                store.save(next, first.revision)
            }.code)
        } finally { session.close(); directory.deleteRecursively() }
    }
}
