package li.gkd.app.learning

import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import li.gkd.app.learning.provider.*
import li.gkd.app.storage.appStorage

/** One application-owned persistence boundary. Sessions never replace global repositories. */
object LearningRepository {
    private val store by lazy {
        CandidateStore(appStorage().learningCandidates, LearningPolicy.experiment().validation())
    }
    private val persistence = Mutex()
    fun initialize() { appStorage().learningCandidates }
    fun open(policy: LearningPolicy): LearningSession {
        policy.check()
        return LearningSession(policy, store, persistence)
    }
}

/** Explicit page session owns credentials and client; no secret reaches persistence. */
class LearningSession(val policy: LearningPolicy, private val store: CandidateStore,
    private val persistence: Mutex = Mutex(),
    private val transport: ProviderTransport = CompatibleApiTransport(policy.timeouts(), policy.provider())) : AutoCloseable {
    private var closed = false
    private val credentials = ProviderCredentialStore()
    fun provider(tokenBudgetField: String): CandidateProvider =
        CandidateProvider(credentials, transport, policy.validation(), policy.provider(tokenBudgetField))
    private val transitions = CandidateTransitions(policy.validation())
    fun credential(key: String) { check(!closed); credentials.put("page-session", key) }
    suspend fun list(): List<CandidateLoad> = withContext(Dispatchers.IO) { persistence.withLock { store.list() } }
    suspend fun save(proposal: kotlinx.serialization.json.JsonObject, target: CandidateTarget): CandidateRecord =
        withContext(Dispatchers.IO) {
            persistence.withLock {
                transitions.create(UUID.randomUUID().toString(), target, proposal).also { store.save(it, null) }
            }
        }
    override fun close() { closed = true; credentials.clear(); (transport as? AutoCloseable)?.close() }
}
