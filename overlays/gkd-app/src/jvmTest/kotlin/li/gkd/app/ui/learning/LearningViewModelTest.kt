package li.gkd.app.ui.learning

import androidx.lifecycle.ViewModelStore
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import li.gkd.app.learning.*
import li.gkd.app.learning.provider.*

@OptIn(ExperimentalCoroutinesApi::class)
class LearningViewModelTest {
    private class Fake : ProviderTransport, AutoCloseable {
        var calls = 0
        var closed = false
        var payload: String? = null
        var action: suspend () -> Unit = {}
        override suspend fun execute(request: ProviderRequest): ProviderResponse {
            calls++; payload = request.body.toString(Charsets.UTF_8); action()
            return ProviderResponse(200, buildJsonObject {
                put("choices", buildJsonArray { add(buildJsonObject {
                    put("finish_reason", "stop")
                    put("message", buildJsonObject { put("content", learningProposal().toString()) })
                }) })
            }.toString().toByteArray())
        }
        override fun close() { closed = true }
    }
    private suspend fun isolated(block: suspend (LearningViewModel, Fake, java.io.File, Mutex, LearningSession) -> Unit) {
        val root = Files.createTempDirectory("learning-vm-").toFile()
        val fake = Fake()
        val lock = Mutex()
        val policy = LearningPolicy.experiment()
        val session = LearningSession(policy, CandidateStore(root, policy.validation()), lock, fake)
        Dispatchers.setMain(Dispatchers.Unconfined)
        val owner = ViewModelStore()
        val vm = LearningViewModel(session)
        owner.put("learning", vm)
        try { block(vm, fake, root, lock, session) }
        finally { vm.close(); owner.clear(); Dispatchers.resetMain(); root.deleteRecursively() }
    }
    private fun fill(vm: LearningViewModel) {
        listOf("example.target", "example.target.SplashActivity", "42", "redacted sample",
            "https://provider.example.test/v1/chat/completions", "fixture", "synthetic-secret")
            .forEachIndexed(vm::setField)
    }
    private suspend fun <T> bounded(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        withTimeout(5000) { block() }
    }
    private suspend fun settle(vm: LearningViewModel) = bounded { vm.busy.first { !it } }

    @Test fun previewEditsInvalidateAndBothTokenFieldsBindActualPayload() = runTest {
        isolated { vm, fake, _, _, _ ->
            fill(vm)
            repeat(7) { index ->
                vm.prepare(); assertNotNull(vm.preview.value)
                vm.setField(index, vm.fields.value[index]); assertNull(vm.preview.value)
            }
            for (field in listOf("max_tokens", "max_completion_tokens")) {
                vm.setTokenBudgetField(field); vm.prepare()
                val body = Json.parseToJsonElement(vm.preview.value!!.payload).jsonObject
                assertEquals(1024, body[field]!!.jsonPrimitive.int)
                assertFalse(body.containsKey(if (field == "max_tokens") "max_completion_tokens" else "max_tokens"))
                vm.setTokenBudgetField(field); assertNull(vm.preview.value)
            }
            vm.prepare(); val approved = vm.preview.value!!.payload
            vm.submit(); vm.submit()
            settle(vm)
            assertEquals(1, fake.calls)
            assertEquals(approved, fake.payload)
            assertNotNull(vm.savedDraftId.value)
        }
    }
    @Test fun cancellingGenerationDoesNotClaimPotentialLocalSave() = runTest {
        isolated { vm, fake, root, _, _ ->
            val entered = CompletableDeferred<Unit>()
            fake.action = { entered.complete(Unit); awaitCancellation() }
            fill(vm); vm.prepare(); vm.submit(); entered.await()
            vm.cancel(); settle(vm)
            assertEquals("REQUEST_CANCELLED", vm.outcome.value)
            assertNull(vm.savedDraftId.value)
            assertFalse(root.listFiles()!!.any { it.extension == "json" })
            vm.submit(); assertEquals(1, fake.calls)
        }
    }
    @Test fun cancellingLocalCommitKeepsSavedIdAndWarnsToReload() = runTest {
        isolated { vm, _, root, lock, _ ->
            lock.lock()
            fill(vm); vm.prepare(); vm.submit()
            bounded { vm.savingDraft.first { it } }
            vm.cancel()
            lock.unlock()
            settle(vm)
            assertEquals("REQUEST_CANCELLED_DRAFT_POSSIBLE", vm.outcome.value)
            val id = assertNotNull(vm.savedDraftId.value)
            assertTrue(root.resolve("$id.json").isFile)
        }
    }
    @Test fun listFailureNeverReclassifiesSuccessfulSave() = runTest {
        isolated { vm, fake, root, _, _ ->
            root.resolve("broken.json").writeText("corrupt")
            fill(vm); vm.prepare(); vm.submit(); settle(vm)
            assertEquals("DRAFT_SAVED", vm.outcome.value)
            val id = assertNotNull(vm.savedDraftId.value)
            assertEquals(id, vm.selected.value!!.candidate!!.id)
            assertTrue(root.resolve("$id.json").isFile)
            assertEquals("CORRUPT_STORE", vm.listError.value)
            assertEquals(1, fake.calls)
        }
    }
    private val matchingFixture = """{"schemaVersion":1,"packageName":"example.target","activityId":"example.target.SplashActivity","versionCode":42,"nodes":[{"id":1,"parentId":null,"attrs":{"packageName":"example.target","id":"example.target:id/skip","text":"跳过","name":"Button"}}]}"""

    @Test fun generatingNewDraftClearsPreviousDraftHitWithoutEditingFixture() = runTest {
        isolated { vm, fake, root, _, _ ->
            fill(vm); vm.prepare(); vm.submit(); settle(vm)
            val firstId = assertNotNull(vm.selected.value?.candidate?.id)
            vm.setFixture(matchingFixture)
            vm.observe("1", "0")
            val hits = bounded { vm.results.first { it.any { r -> r.wouldMatch } } }
            assertEquals(firstId, hits.first { it.wouldMatch }.identity.candidateId)

            vm.prepare()
            val replacement = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                val selected = vm.selected.first { load -> load?.candidate?.id?.let { it != firstId } == true }
                assertTrue(vm.results.value.isEmpty())
                assertNotNull(selected?.candidate?.id)
            }
            vm.submit()
            val secondId = bounded { replacement.await() }
            settle(vm)
            assertTrue(vm.results.value.isEmpty())
            assertEquals(matchingFixture, vm.fixture.value)
            assertEquals(secondId, vm.savedDraftId.value)
            assertTrue(root.resolve("$firstId.json").isFile)
            assertTrue(root.resolve("$secondId.json").isFile)
            assertEquals(2, fake.calls)
        }
    }
    @Test fun fixtureEditAndInvalidReplacementClearHitAndCloseErasesSession() = runTest {
        isolated { vm, fake, _, _, session ->
            fill(vm); vm.prepare(); vm.submit(); settle(vm)
            vm.setFixture(matchingFixture)
            vm.observe("1", "0")
            bounded { vm.results.first { it.any { r -> r.wouldMatch } } }
            vm.setFixture("invalid")
            assertTrue(vm.results.value.isEmpty())
            vm.observe("1", "0"); runCurrent()
            assertTrue(vm.results.value.isEmpty())
            vm.close()
            assertTrue(fake.closed)
            assertTrue(vm.fields.value.all { it.isEmpty() })
            assertNull(vm.preview.value)
            assertFailsWith<IllegalStateException> { session.credential("another") }
        }
    }
    @Test fun entryOwnerClearCancelsPendingRequestAndClosesTransport() = runTest {
        isolated { vm, fake, _, _, _ ->
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            fake.action = { entered.complete(Unit); try { awaitCancellation() } finally { cancelled.complete(Unit) } }
            fill(vm); vm.prepare(); vm.submit(); entered.await()
            vm.close()
            cancelled.await(); settle(vm)
            assertTrue(fake.closed)
            assertTrue(vm.fields.value.all { it.isEmpty() })
            vm.prepare(); vm.submit()
            assertEquals(1, fake.calls)
        }
    }
}
