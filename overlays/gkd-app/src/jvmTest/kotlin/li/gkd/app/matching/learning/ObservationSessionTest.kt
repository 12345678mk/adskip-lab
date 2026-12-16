package li.gkd.app.matching.learning

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import li.gkd.app.learning.CandidateException
import li.gkd.app.learning.observation.*
import li.gkd.app.rule.RuleRuntime
import li.gkd.selector.NodeAdapter

private class TreeNode(val id: String, val text: String, val children: List<TreeNode> = emptyList())

/** Attribute/structure adapter only: all selector logic belongs to the production library. */
private open class TreeAdapter : NodeAdapter<TreeNode>() {
    override fun getAttr(target: Any, name: String): Any? = (target as TreeNode).let {
        when (name) { "id" -> it.id; "text" -> it.text; "packageName" -> "example.target"; else -> null }
    }
    override fun getName(node: TreeNode) = "TextView"
    override fun getChildCount(node: TreeNode) = node.children.size
    override fun getChild(node: TreeNode, index: Int) = node.children.getOrNull(index)
    override fun getParent(node: TreeNode): TreeNode? = null
    override fun getNodeKey(node: TreeNode): Any = node
}

class ObservationSessionTest {
    @Test fun realSelectorPositiveAndNegativeNeverExecuteOrChangeStableRuntime() = runTest {
        val stable = RuleRuntime(now = { 10_000 + testScheduler.currentTime })
        val stableRule = observationFixture().prepare(stable)
        val output = mutableListOf<SelectorWouldMatch>()
        val failures = mutableListOf<Throwable>()
        val session = ObservationSession<TreeNode>(this, StandardTestDispatcher(testScheduler),
            observationFixture(), ObservationBudget(1000, 10, 1000),
            { 10_000 + testScheduler.currentTime }, output::add, failures::add)
        session.submit(TreeNode("root", "", listOf(TreeNode("example.target:id/skip", "跳过"))),
            "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        assertTrue(output.any { it.wouldMatch && it.reason == "matched_without_execution" })
        session.submit(TreeNode("wrong:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        assertEquals("not_matched", output.last().reason)
        session.submit(TreeNode("example.target:id/skip", "确认支付"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        assertFalse(output.last().wouldMatch)
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "OtherActivity", TreeAdapter())
        runCurrent()
        assertEquals("activity_mismatch", output.last().reason)
        assertEquals(0L, stable.lastTriggerTime)
        assertNull(stable.lastTriggerRule)
        assertEquals(li.gkd.app.rule.RuleStatus.Ready, stableRule.status)
        assertTrue(failures.isEmpty())
        session.stop()
        assertEquals(0, session.snapshot().ruleDeadlines)
    }

    @Test fun matchDelayReentryStaysObservationAndStopClearsTimers() = runTest {
        val output = mutableListOf<SelectorWouldMatch>()
        val failures = mutableListOf<Throwable>()
        val session = ObservationSession<TreeNode>(this, StandardTestDispatcher(testScheduler),
            observationFixture(delay = 100), ObservationBudget(1000, 10, 1000),
            { 10_000 + testScheduler.currentTime }, output::add, failures::add)
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        assertFalse(output.any { it.wouldMatch })
        advanceTimeBy(100); runCurrent()
        assertTrue(output.any { it.wouldMatch })
        assertTrue(failures.isEmpty())
        session.stop()
        val count = output.size
        advanceTimeBy(2000); runCurrent()
        assertEquals(count, output.size)
        assertEquals(0, session.snapshot().ruleDeadlines)
        assertNull(session.snapshot().nextWakeMillis)
    }

    @Test fun replacePageBeforeDelayAndBudgetPreventLateResults() = runTest {
        val output = mutableListOf<SelectorWouldMatch>()
        val failures = mutableListOf<Throwable>()
        val session = ObservationSession<TreeNode>(this, StandardTestDispatcher(testScheduler),
            observationFixture(delay = 100), ObservationBudget(1000, 1, 1000),
            { 10_000 + testScheduler.currentTime }, output::add, failures::add)
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        session.replacePage()
        session.stop()
        val count = output.size
        advanceTimeBy(2000); runCurrent()
        assertEquals(count, output.size)
        assertFalse(output.any { it.wouldMatch })
        assertEquals(0, session.snapshot().ruleDeadlines)
    }

    @Test fun queryBudgetFailureStopsSession() = runTest {
        val failures = mutableListOf<Throwable>()
        val session = ObservationSession<TreeNode>(this, StandardTestDispatcher(testScheduler),
            observationFixture(delay = 100), ObservationBudget(1000, 1, 1000),
            { 10_000 + testScheduler.currentTime }, {}, failures::add)
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent(); advanceTimeBy(100); runCurrent()
        assertEquals("BUDGET_EXCEEDED", (failures.single() as CandidateException).code)
        session.stop()
        assertEquals(0, session.snapshot().ruleDeadlines)
    }

    @Test fun performTrapFailsInsteadOfFakingActionSuccess() = runTest {
        val node = TreeNode("example.target:id/skip", "跳过")
        val nodes = ObservationQueryNodes(node, { _: TreeNode -> "example.target" }, TreeAdapter(), 100)
        val rule = observationFixture().prepare(RuleRuntime())
        val error = assertFailsWith<CandidateException> { nodes.perform(rule, node) }
        assertEquals("OBSERVATION_EXECUTION_FORBIDDEN", error.code)
    }

    @Test fun stopWaitsForInFlightRealSelectorAndDiscardsLateMatch() = runTest {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val output = mutableListOf<SelectorWouldMatch>()
        val failures = mutableListOf<Throwable>()
        val adapter = object : TreeAdapter() {
            override fun getAttr(target: Any, name: String): Any? {
                if (name == "id") {
                    entered.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                return super.getAttr(target, name)
            }
        }
        val session = ObservationSession<TreeNode>(this, Dispatchers.Default,
            observationFixture(), ObservationBudget(1000, 10, 1000),
            { 10_000L }, output::add, failures::add)
        try {
            session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", adapter)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            session.replacePage() // invalidate before allowing the real selector to finish
            val stopped = async { session.stop() }
            runCurrent()
            assertFalse(stopped.isCompleted)
            release.countDown()
            stopped.await()
            assertTrue(output.isEmpty())
            assertTrue(failures.isEmpty())
            assertEquals(0, session.snapshot().ruleDeadlines)
        } finally { release.countDown(); session.stop() }
    }

    @Test fun actionDelayIsNotSimulatedAndDeadlineStopsObservation() = runTest {
        val output = mutableListOf<SelectorWouldMatch>()
        val failures = mutableListOf<Throwable>()
        val session = ObservationSession<TreeNode>(this, StandardTestDispatcher(testScheduler),
            observationFixture(actionDelay = 200), ObservationBudget(100, 10, 1000),
            { 10_000 + testScheduler.currentTime }, output::add, failures::add)
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        assertTrue(output.single().wouldMatch)
        assertTrue(output.single().timingNotSimulated)
        assertEquals(0, session.snapshot().ruleDeadlines)
        advanceTimeBy(100); runCurrent()
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        assertEquals(1, output.size)
        assertTrue(failures.isEmpty())
        session.stop()
    }

    @Test fun newInputInvalidatesOldRootDelayAndNeverPublishesOldHit() = runTest {
        val output = mutableListOf<SelectorWouldMatch>()
        val failures = mutableListOf<Throwable>()
        val session = ObservationSession<TreeNode>(this, StandardTestDispatcher(testScheduler),
            observationFixture(delay = 100), ObservationBudget(1000, 10, 1000),
            { 10_000 + testScheduler.currentTime }, output::add, failures::add)
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        session.submit(TreeNode("wrong:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        advanceTimeBy(100); runCurrent()
        assertFalse(output.any { it.wouldMatch })
        assertEquals(2L, output.last().pageGeneration)
        assertEquals("not_matched", output.last().reason)
        assertTrue(failures.isEmpty())
        session.stop()
    }

    @Test fun resultCallbackMayCloseAndStopFromCallbackFailsExplicitly() = runTest {
        var callbacks = 0
        lateinit var session: ObservationSession<TreeNode>
        session = ObservationSession(this, StandardTestDispatcher(testScheduler),
            observationFixture(), ObservationBudget(1000, 10, 1000),
            { 10_000 + testScheduler.currentTime }, {
                callbacks++
                val error = assertFailsWith<IllegalStateException> { runBlocking { session.stop() } }
                assertEquals("OBSERVATION_STOP_FROM_CALLBACK", error.message)
                session.close()
            }, { throw it })
        session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
        runCurrent()
        session.stop()
        assertEquals(1, callbacks)
        assertEquals(0, session.snapshot().ruleDeadlines)
    }

    @Test fun stopWaitsForAlreadyStartedCallbackAndNoNewCallbackStartsAfterward() = runTest {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val callbacks = java.util.concurrent.atomic.AtomicInteger()
        val session = ObservationSession<TreeNode>(this, Dispatchers.Default,
            observationFixture(), ObservationBudget(1000, 10, 1000), { 10_000L }, {
                callbacks.incrementAndGet()
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }, { throw it })
        try {
            session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val stopped = async { session.stop() }
            runCurrent()
            assertFalse(stopped.isCompleted)
            release.countDown()
            stopped.await()
            session.submit(TreeNode("example.target:id/skip", "跳过"), "example.target", "example.target.SplashActivity", TreeAdapter())
            assertEquals(1, callbacks.get())
        } finally { release.countDown(); session.stop() }
    }
}
