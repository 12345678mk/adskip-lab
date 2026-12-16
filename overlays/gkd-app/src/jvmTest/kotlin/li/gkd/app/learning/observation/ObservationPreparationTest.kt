package li.gkd.app.learning.observation

import kotlin.test.*
import kotlinx.serialization.json.*
import li.gkd.app.learning.*
import li.gkd.app.model.AppInfo
import li.gkd.app.rule.RuleRuntime

/** Explicit synthetic fixture policy and in-memory ID; neither is a product default. */
fun observationFixture(delay: Long = 0, version: Int = 42, actionDelay: Long = 0): CandidateObservation {
    val validation = learningValidation()
    val original = learningProposal()
    val app = original.getValue("app").jsonObject
    val group = app.getValue("groups").jsonArray.single().jsonObject
    val altered = JsonObject(group + ("matchDelay" to JsonPrimitive(delay)) +
        ("actionDelay" to JsonPrimitive(actionDelay)))
    val proposal = JsonObject(original + ("app" to JsonObject(app +
        ("groups" to JsonArray(listOf(altered))))))
    val record = CandidateTransitions(validation).create("observation", learningTarget(), proposal)
    return CandidateObservation(ObservationIdentity(record.id, record.revision, record.ruleHash,
        "synthetic-engine", "synthetic-fixtures"), record, validation,
        AppInfo("example.target", "Fixture", version, "1", false, 0, false, 0), 1, 0, 987654321L)
}

class ObservationPreparationTest {
    @Test fun productionParserCompilerAndSummaryPrepareIndependentRule() {
        val firstRuntime = RuleRuntime(now = { 10_000 })
        val secondRuntime = RuleRuntime(now = { 10_000 })
        val first = observationFixture().prepare(firstRuntime)
        val second = observationFixture().prepare(secondRuntime)
        assertFalse(first.sameExecution(second))
        assertFalse(first.sharesState(second))
        assertTrue(first.matchActivity("example.target", "example.target.SplashActivity"))
        assertEquals(0L, firstRuntime.lastTriggerTime)
        assertEquals(0L, secondRuntime.lastTriggerTime)
    }

    @Test fun versionMismatchDoesNotYieldExecutableRule() {
        assertEquals("VERSION_MISMATCH", assertFailsWith<CandidateException> {
            observationFixture(version = 43).prepare(RuleRuntime())
        }.code)
    }
}
