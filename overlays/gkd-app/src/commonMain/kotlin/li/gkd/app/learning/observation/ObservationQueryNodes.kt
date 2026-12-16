package li.gkd.app.learning.observation

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import li.gkd.app.learning.CandidateException
import li.gkd.app.matching.query.*
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.ResolvedRule
import li.gkd.selector.*

/** Immutable tree snapshot; the adapter supplies structure/attributes, never matching decisions. */
class ObservationQueryNodes<N : Any>(
    private val snapshotRoot: N?,
    private val packageName: (N) -> String?,
    delegate: NodeAdapter<N>,
    private val maxNodeReads: Int,
) : RuleQueryNodes<N> {
    private var reads = 0
    private fun checkRead() {
        if (++reads > maxNodeReads) throw CandidateException("BUDGET_EXCEEDED")
    }
    private val adapter = object : NodeAdapter<N>() {
        override fun getAttr(target: Any, name: String): Any? { checkRead(); return delegate.getAttr(target, name) }
        override fun getName(node: N): String? { checkRead(); return delegate.getName(node) }
        override fun getChildCount(node: N): Int { checkRead(); return delegate.getChildCount(node) }
        override fun getChild(node: N, index: Int): N? { checkRead(); return delegate.getChild(node, index) }
        override fun getParent(node: N): N? { checkRead(); return delegate.getParent(node) }
        override fun getNodeKey(node: N): Any { checkRead(); return delegate.getNodeKey(node) }
        override fun getInvoke(target: Any, name: String, args: List<Any>): Any? {
            checkRead(); return delegate.getInvoke(target, name, args)
        }
    }
    init { require(maxNodeReads > 0) }
    override suspend fun root(): N? { currentCoroutineContext().ensureActive(); return snapshotRoot }
    override fun appId(node: N): String? = packageName(node)
    override suspend fun refresh(node: N): N = node
    override suspend fun match(rule: ResolvedRule, node: N): N? {
        currentCoroutineContext().ensureActive()
        return matchRuleSelectors(rule, node, { snapshotRoot }, { target, selector ->
            querySingleSelector(target, selector, { snapshotRoot }, adapter, MatchOptions.default, false)
        })
    }
    override suspend fun perform(rule: ResolvedRule, node: N): ActionResult =
        throw CandidateException("OBSERVATION_EXECUTION_FORBIDDEN")
}
