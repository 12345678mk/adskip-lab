package li.gkd.app.learning.observation

import kotlin.test.*
import li.gkd.app.learning.*
import li.gkd.app.model.AppInfo
import kotlinx.coroutines.test.*

class ObservationFixtureTest {
    private val target = learningTarget()
    private fun fixture(nodes: String) = """{"schemaVersion":1,"packageName":"${target.packageName}","activityId":"${target.activityId}","versionCode":${target.versionCode},"nodes":[$nodes]}"""
    private fun node(id: Int, parent: String = "null") = """{"id":$id,"parentId":$parent,"attrs":{"packageName":"${target.packageName}","id":"${target.packageName}:id/skip","clickable":true}}"""
    @Test fun stableSnapshotAdapterAndBinding() {
        val f = ObservationFixture.decode(fixture("${node(1)},${node(2, "1")}"), LearningPolicy.experiment(), target)
        val child = f.adapter.getChild(f.root, 0)!!
        assertEquals(1, f.adapter.getChildCount(f.root))
        assertEquals(f.root, f.adapter.getParent(child))
        assertEquals(true, f.adapter.getAttr(child, "clickable"))
        assertEquals(64, f.hash.length)
        assertFailsWith<CandidateException> {
            ObservationFixture.decode(fixture(node(1)), LearningPolicy.experiment(), target.copy(versionCode = target.versionCode + 1))
        }
    }
    @Test fun duplicateIdsCyclesDanglingParentsAndBudgetsFailClosed() {
        for (nodes in listOf("${node(1)},${node(1)}", "${node(1)},${node(2, "2")}", "${node(1)},${node(2, "9")}")) {
            assertFailsWith<CandidateException> { ObservationFixture.decode(fixture(nodes), LearningPolicy.experiment(), target) }
        }
        assertFailsWith<CandidateException> {
            ObservationFixture.decode(fixture("${node(1)},${node(2, "1")}"), LearningPolicy.experiment().copy(fixtureNodes = 1), target)
        }
        assertFails { ObservationFixture.decode(fixture(node(1)).replace("\"id\":1", "\"id\":1,\"id\":2"), LearningPolicy.experiment(), target) }
        assertFails { ObservationFixture.decode(fixture(node(1)).replace("\"clickable\":true", "\"secret\":true"), LearningPolicy.experiment(), target) }
    }
    @Test fun decodedFixtureRunsRealObservationAndStopRejectsFurtherDelivery() = runTest {
        val policy = LearningPolicy.experiment()
        val f = ObservationFixture.decode(fixture(node(1)), policy, target)
        val record = CandidateTransitions(policy.validation()).create("draft", target,
            learningProposal("[id=\"${target.packageName}:id/skip\"][clickable=true]"))
        val candidate = CandidateObservation(ObservationIdentity(record.id, record.revision,
            record.ruleHash, "synthetic-engine", f.hash), record, policy.validation(),
            AppInfo(target.packageName, "Synthetic", target.versionCode, null, false, 0, false, 0), 1, 0, -9000001L)
        val output = mutableListOf<SelectorWouldMatch>()
        val session = ObservationSession<ObservationFixture.Node>(this, StandardTestDispatcher(testScheduler),
            candidate, policy.observation(), { 10000L + testScheduler.currentTime }, output::add, { throw it })
        session.submit(f.root, target.packageName, target.activityId, f.adapter)
        runCurrent()
        assertTrue(output.single().wouldMatch)
        assertTrue(output.single().timingNotSimulated)
        session.stop()
        session.submit(f.root, target.packageName, target.activityId, f.adapter)
        advanceUntilIdle()
        assertEquals(1, output.size)
    }
}
