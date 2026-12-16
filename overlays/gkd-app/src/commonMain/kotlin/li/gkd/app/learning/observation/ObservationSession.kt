package li.gkd.app.learning.observation

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import li.gkd.app.learning.CandidateException
import li.gkd.app.matching.*
import li.gkd.app.matching.query.queryRules
import li.gkd.app.rule.*
import li.gkd.selector.NodeAdapter

/** Owns every delayed re-entry. No production runtime, repository, actions or logging side effects. */
class ObservationSession<N : Any>(
    parentScope: CoroutineScope,
    workerContext: CoroutineContext,
    private val candidate: CandidateObservation,
    private val budget: ObservationBudget,
    private val now: () -> Long,
    private val onResult: (SelectorWouldMatch) -> Unit,
    private val onFailure: (Throwable) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private val submissionLock = Any()
    private val owner = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + owner)
    private val key = Any()
    private var generation = 0L
    private var queries = 0
    private var closed = false
    private var exhausted = false
    private var rule: AppRule? = null
    private data class Delivery(val generation: Long, val result: SelectorWouldMatch?, val error: Throwable?)
    private val deliveries = Channel<Delivery>(Channel.UNLIMITED)
    private val inCallback = ThreadLocal<Boolean>()
    // Not an engine child: close cancels engine work but lets an already started callback finish.
    private val deliveryJob = parentScope.launch(workerContext + inCallback.asContextElement(true)) {
        for (delivery in deliveries) {
            val accepted = synchronized(lock) {
                // The acceptance point marks a callback as started. close may follow this point;
                // stop joins this job before returning. No user code runs under this lock.
                (!closed || delivery.error != null) && delivery.generation == generation
            }
            if (!accepted) continue
            delivery.result?.let(onResult)
            delivery.error?.let(onFailure)
        }
    }
    private val coordinator = MatchCoordinator(scope, workerContext, nowMillis = now, onFailure = { error ->
        fail(error)
    })
    private val runtime = RuleRuntime(now = now, cancelPending = coordinator::cancelRuleDelays)

    init {
        try {
            rule = candidate.prepare(runtime)
            coordinator.attach(key)
            scope.launch { delay(budget.durationMillis); close() }
        } catch (error: Throwable) { close(); throw error }
    }

    /** A page replacement invalidates the old session; create a new one for the new page. */
    fun replacePage() = close()

    fun submit(root: N?, packageName: String, activityId: String?, adapter: NodeAdapter<N>) = synchronized(submissionLock) submission@{
        val expected = synchronized(lock) {
            if (closed || exhausted) return@submission
            ++generation
        }
        val selected = checkNotNull(rule)
        val snapshot = ForegroundRuleSnapshot(TopActivity(packageName, activityId), false,
            RuleSummary(appIdToRules = mapOf(candidate.candidate.target.packageName to listOf(selected))))
        coordinator.invalidate(MatchInvalidationReason.PageChanged)
        coordinator.updateRules(snapshot)
        coordinator.request(key) { query(snapshot, root, packageName, activityId, adapter, expected) }
    }

    private suspend fun MatchWork.query(
        snapshot: ForegroundRuleSnapshot, root: N?, packageName: String, activityId: String?,
        adapter: NodeAdapter<N>, expected: Long,
    ) {
        val exhausted = synchronized(lock) {
            if (closed || expected != generation) return
            ++queries > budget.queries
        }
        if (exhausted) { fail(CandidateException("BUDGET_EXCEEDED")); return }
        ensureCurrent()
        val selected = checkNotNull(rule)
        if (!selected.matchActivity(packageName, activityId)) {
            emit(expected, "activity_mismatch", false)
            return
        }
        trackRules(snapshot)
        val nodes = ObservationQueryNodes(root,
            { node: N -> adapter.getAttr(node, "packageName") as? String }, adapter, budget.nodeReads)
        queryRules(this, snapshot, nodes, null, false,
            isCurrent = { synchronized(lock) { !closed && generation == expected } },
            schedule = { delayed, kind, millis ->
                check(kind == RuleDelayKind.Match) { "OBSERVATION_ACTION_DELAY_FORBIDDEN" }
                if (synchronized(lock) { !closed && generation == expected })
                    coordinator.scheduleRule(key, delayed, kind, millis) {
                        query(snapshot, root, packageName, activityId, adapter, expected)
                    }
            },
            correctApp = { close() },
            completed = { _, _, _ -> throw CandidateException("OBSERVATION_EXECUTION_FORBIDDEN") },
            execute = false,
            observed = { _, reason, matched, _ -> emit(expected, reason, matched) })
    }

    private fun emit(expected: Long, reason: String, matched: Boolean) = synchronized(lock) {
        if (!closed && generation == expected)
            deliveries.trySend(Delivery(expected, SelectorWouldMatch(candidate.identity, expected, reason, matched), null))
    }

    fun snapshot(): MatchEngineSnapshot = coordinator.snapshot()

    private fun fail(error: Throwable) {
        synchronized(lock) {
            if (closed || exhausted) return
            exhausted = true
            deliveries.trySend(Delivery(generation, null, error))
        }
        coordinator.close()
        owner.cancel()
        deliveries.close()
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
        }
        coordinator.close()
        owner.cancel()
        deliveries.close()
    }

    /**
     * Synchronous callbacks may call close. Calling stop from a callback fails explicitly rather
     * than joining itself. Already-started callbacks may finish; after stop returns none can start.
     */
    suspend fun stop() {
        check(inCallback.get() != true) { "OBSERVATION_STOP_FROM_CALLBACK" }
        close()
        owner.join()
        deliveryJob.join()
    }
}
