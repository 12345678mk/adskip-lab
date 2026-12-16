package li.gkd.app.learning

import java.io.File
import java.nio.file.Files
import kotlin.test.*

class CandidateStoreTest {
    private fun isolated(block: (File) -> Unit) {
        val root = Files.createTempDirectory("gkd-learning-test-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    @Test fun actualDiskReopenAndStaleCas() = isolated { root ->
        val validation = learningValidation()
        val transitions = CandidateTransitions(validation)
        val first = transitions.create("candidate", learningTarget(), learningProposal())
        CandidateStore(root, validation).save(first, null)
        val reopened = CandidateStore(root, validation)
        assertEquals(first, reopened.load(first.id).candidate)
        assertEquals(listOf(CandidateLoad(first, false)), reopened.list())
        val next = transitions.edit(first, 1, learningProposal())
        reopened.save(next, 1)
        assertEquals("REVIEW_CONFLICT", assertFailsWith<CandidateException> {
            reopened.save(next, 1)
        }.code)
        assertEquals(next, CandidateStore(root, validation).load(first.id).candidate)
    }

    @Test fun stagingWriteFailureKeepsCommittedBytes() = isolated { root ->
        val validation = learningValidation()
        val transitions = CandidateTransitions(validation)
        val first = transitions.create("candidate", learningTarget(), learningProposal())
        val store = CandidateStore(root, validation)
        store.save(first, null)
        // A directory at staging creates a real file-open failure, without test-only production hooks.
        assertTrue(root.resolve("candidate.staging").mkdir())
        assertFails { store.save(transitions.edit(first, 1, learningProposal()), 1) }
        assertEquals(first, CandidateStore(root, validation).load(first.id).candidate)
    }

    @Test fun corruptTargetRecoversBackupVisiblyAndPreservesDamage() = isolated { root ->
        val validation = learningValidation()
        val transitions = CandidateTransitions(validation)
        val first = transitions.create("candidate", learningTarget(), learningProposal())
        val store = CandidateStore(root, validation)
        store.save(first, null)
        store.save(transitions.edit(first, 1, learningProposal()), 1)
        root.resolve("candidate.json").writeText("partial {")
        root.resolve("candidate.staging").writeText("uncommitted {")
        val recovered = CandidateStore(root, validation).load(first.id)
        assertTrue(recovered.recoveredFromBackup)
        assertEquals(first, recovered.candidate)
        assertEquals("partial {", root.resolve("candidate.json").readText())
        assertEquals("RECOVERY_REQUIRED", assertFailsWith<CandidateException> {
            store.save(transitions.edit(first, 1, learningProposal()), 1)
        }.code)
    }

    @Test fun corruptWithoutBackupIsNotEmpty() = isolated { root ->
        root.resolve("candidate.json").writeText("bad")
        assertEquals("CORRUPT_STORE", assertFailsWith<CandidateException> {
            CandidateStore(root, learningValidation()).load("candidate")
        }.code)
    }

    @Test fun backupOnlyIsListedWithRecoveryFlag() = isolated { root ->
        val validation = learningValidation()
        val first = CandidateTransitions(validation).create("candidate", learningTarget(), learningProposal())
        val store = CandidateStore(root, validation)
        store.save(first, null)
        // Model a lost target using a rename, preserving the only verified bytes.
        Files.move(root.resolve("candidate.json").toPath(), root.resolve("candidate.backup").toPath())
        assertEquals(listOf(CandidateLoad(first, true)), CandidateStore(root, validation).list())
    }
}
