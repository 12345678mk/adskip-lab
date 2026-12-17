package li.gkd.app.ui.learning

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import li.gkd.app.META
import li.gkd.app.learning.*
import li.gkd.app.learning.observation.*
import li.gkd.app.learning.provider.*
import li.gkd.app.model.AppInfo
import li.gkd.app.ui.state.BaseViewModel

class LearningViewModel(private val session: LearningSession = LearningRepository.open(LearningPolicy.experiment())) : BaseViewModel() {
    val policy = session.policy
    val budgetText = Json.encodeToString(policy)
    private var provider = session.provider("max_tokens")
    val tokenBudgetField: StateFlow<String>
        field = MutableStateFlow("max_tokens")
    val savedDraftId: StateFlow<String?>
        field = MutableStateFlow(null)
    val savingDraft: StateFlow<Boolean>
        field = MutableStateFlow(false)
    val listError: StateFlow<String>
        field = MutableStateFlow("")
    val fields: StateFlow<List<String>>
        field = MutableStateFlow(List(7) { "" })
    val preview: StateFlow<ProviderPreview?>
        field = MutableStateFlow(null)
    val drafts: StateFlow<List<CandidateLoad>?>
        field = MutableStateFlow(null)
    val busy: StateFlow<Boolean>
        field = MutableStateFlow(false)
    val outcome: StateFlow<String>
        field = MutableStateFlow("")
    val selected: StateFlow<CandidateLoad?>
        field = MutableStateFlow(null)
    val fixture: StateFlow<String>
        field = MutableStateFlow("")
    val results: StateFlow<List<SelectorWouldMatch>>
        field = MutableStateFlow(emptyList())
    private var request: Job? = null
    private var observation: ObservationSession<ObservationFixture.Node>? = null
    private var closed = false
    private var observationEpoch = 0L
    private val observationChanges = Mutex()
    init { refresh() }

    private fun code(error: Exception): String = when (error) {
        is CandidateException -> error.code
        is ProviderException -> error.code
        is StrictProposalException -> error.code
        else -> "OPERATION_FAILED"
    }
    fun setField(index: Int, text: String) {
        if (closed || busy.value) return
        fields.value = fields.value.toMutableList().also { it[index] = text }
        preview.value = null
    }
    fun setTokenBudgetField(value: String) {
        require(value in setOf("max_tokens", "max_completion_tokens"))
        if (closed || busy.value) return
        tokenBudgetField.value = value
        preview.value = null
        provider = session.provider(value)
    }
    fun prepare() {
        if (closed || busy.value) return
        preview.value = null
        try {
            val f = fields.value
            require(!java.net.URI(f[4]).rawPath.isNullOrBlank())
            val target = CandidateTarget(f[0], f[1], f[2].toInt())
            require(target.packageName.isNotBlank() && target.activityId.isNotBlank() && target.versionCode >= 0)
            session.credential(f[6])
            preview.value = provider.preview(ProviderConfig(f[4], f[5], "page-session"), target, f[3])
            outcome.value = ""
        } catch (e: Exception) { outcome.value = code(e) }
    }
    fun submit() {
        val p = preview.value ?: return
        if (busy.value || closed) return
        preview.value = null
        busy.value = true
        savedDraftId.value = null
        request = scope.launch {
            var saving = false
            try {
                val proposal = provider.generate(p, provider.approve(p))
                ensureActive()
                saving = true
                savingDraft.value = true
                // Once a valid response exists, finish the small atomic disk write despite UI cancel.
                val record = withContext(NonCancellable) {
                    session.save(proposal, p.target).also { savedDraftId.value = it.id }
                }
                if (closed) return@launch
                observationEpoch++
                observation?.close()
                results.value = emptyList()
                selected.value = CandidateLoad(record, false)
                outcome.value = "DRAFT_SAVED"
                saving = false
                observationChanges.withLock { stop() }
                reloadDrafts()
            } catch (e: CancellationException) {
                outcome.value = if (saving || savedDraftId.value != null) "REQUEST_CANCELLED_DRAFT_POSSIBLE" else "REQUEST_CANCELLED"
                throw e
            } catch (e: Exception) { outcome.value = if (saving) "DRAFT_SAVE_FAILED" else code(e) }
            finally { savingDraft.value = false; busy.value = false }
        }
    }
    fun cancel() { request?.cancel() }
    private suspend fun reloadDrafts() {
        try { drafts.value = session.list(); listError.value = "" }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { listError.value = code(e); if (drafts.value == null) drafts.value = emptyList() }
    }
    fun refresh() { scope.launch { reloadDrafts() } }
    fun select(value: CandidateLoad) {
        observationEpoch++
        observation?.close()
        scope.launch { observationChanges.withLock { stop(); selected.value = value; results.value = emptyList() } }
    }
    fun setFixture(text: String) {
        fixture.value = text
        results.value = emptyList()
        observationEpoch++
        observation?.close()
        scope.launch { observationChanges.withLock { stop() } }
    }
    fun observe(groupKey: String, ruleKey: String) {
        results.value = emptyList()
        val epoch = ++observationEpoch
        scope.launch { observationChanges.withLock {
            stop()
            if (closed || epoch != observationEpoch) return@withLock
            try {
                val load = selected.value ?: return@withLock
                if (load.recoveredFromBackup) throw CandidateException("RECOVERY_REQUIRED")
                val record = load.candidate ?: return@withLock
                val f = ObservationFixture.decode(fixture.value, policy, record.target)
                val identity = ObservationIdentity(record.id, record.revision, record.ruleHash, META.commitId, f.hash)
                val target = record.target
                val candidate = CandidateObservation(identity, record, policy.validation(),
                    AppInfo(target.packageName, target.packageName, target.versionCode, null, false, 0, false, 0),
                    groupKey.toInt(), ruleKey.toInt(), -9000001L)
                results.value = emptyList()
                val running = ObservationSession<ObservationFixture.Node>(scope, Dispatchers.Default,
                    candidate, policy.observation(), { System.nanoTime() / 1000000 },
                    { result -> scope.launch { if (!closed && epoch == observationEpoch) results.value = (results.value + result).takeLast(policy.observationQueries) } },
                    { failure -> scope.launch { if (!closed && epoch == observationEpoch) outcome.value = if (failure is CandidateException) failure.code else "OBSERVATION_FAILED" } })
                observation = running
                running.submit(f.root, target.packageName, target.activityId, f.adapter)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { outcome.value = code(e) }
        } }
    }
    private suspend fun stop() { val previous = observation; observation = null; previous?.stop() }
    fun stopObservation() { observationEpoch++; observation?.close(); scope.launch { observationChanges.withLock { stop() } } }
    fun close() {
        if (closed) return
        closed = true
        observationEpoch++
        request?.cancel()
        val previous = observation
        observation = null
        previous?.close()
        li.gkd.app.app.applicationScope().launch { previous?.stop() }
        session.close()
        fields.value = List(7) { "" }
        preview.value = null
        fixture.value = ""
    }
    override fun onCleared() { close(); super.onCleared() }
}
