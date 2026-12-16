package li.gkd.app.learning.observation

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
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
    private val owner = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + owner)
    private val key = Any()
    private var generation = 0L
    private var queries = 0
    private var closed = false
    private var rule: AppRule? = null
    private val coordinator = MatchCoordinator(scope, workerContext, nowMillis = now, onFailure = { error ->
        close()
        onFailure(error)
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

    fun submit(root: N?, packageName: String, activityId: String?, adapter: NodeAdapter<N>) {
        val expected = synchronized(lock) {
            if (closed) return
            generation
        }
        val selected = checkNotNull(rule)
        val snapshot = ForegroundRuleSnapshot(TopActivity(packageName, activityId), false,
            RuleSummary(appIdToRules = mapOf(candidate.candidate.target.packageName to listOf(selected))))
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
        if (exhausted) { close(); onFailure(CandidateException("BUDGET_EXCEEDED")); return }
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
            onResult(SelectorWouldMatch(candidate.identity, expected, reason, matched))
    }

    fun snapshot(): MatchEngineSnapshot = coordinator.snapshot()

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
        }
        coordinator.close()
        owner.cancel()
    }

    suspend fun stop() { close(); owner.join() }
}
