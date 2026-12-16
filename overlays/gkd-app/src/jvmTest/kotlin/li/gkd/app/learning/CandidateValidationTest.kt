package li.gkd.app.learning

import kotlin.test.*
import kotlinx.serialization.json.*

/** All budgets/actions here are synthetic fixture choices, not product defaults. */
fun learningValidation() = CandidateValidation(CandidatePolicy(
    setOf("clickNode"), 2, 2, 4, 500, 20_000, 10_000, 1,
))

fun learningTarget() = CandidateTarget("example.target", "example.target.SplashActivity", 42)

fun learningProposal(selector: String = "[id=\"example.target:id/skip\"][text=\"跳过\"]"): JsonObject =
    buildJsonObject {
        put("proposalSchemaVersion", 1)
        put("evidence", buildJsonArray { })
        put("uncertainties", buildJsonArray { })
        put("app", buildJsonObject {
            put("id", "example.target")
            put("groups", buildJsonArray { add(buildJsonObject {
                put("key", 1); put("name", "Synthetic splash"); put("enable", false)
                put("activityIds", buildJsonArray { add("example.target.SplashActivity") })
                put("versionCode", buildJsonObject { put("include", buildJsonArray { add(42) }) })
                put("rules", buildJsonArray { add(buildJsonObject {
                    put("key", 0); put("action", "clickNode")
                    put("matches", buildJsonArray { add(selector) })
                }) })
            }) })
        })
    }

class CandidateValidationTest {
    @Test fun validStructuredCandidateUsesProductionCompilation() {
        assertEquals(64, learningValidation().validate(learningProposal(), learningTarget()).length)
    }

    @Test fun invalidSelectorFailsRealGroupCompilation() {
        val error = assertFailsWith<CandidateException> {
            learningValidation().validate(learningProposal("[id=\"example.target:id/skip\"][nonexistentProperty=1]"), learningTarget())
        }
        assertEquals("INVALID_SELECTOR", error.code)
    }

    @Test fun modelCannotSupplyStatusApprovalSubscriptionOrCounts() {
        for (field in listOf("state", "approved", "subscriptionId", "observationCount", "updateUrl")) {
            val input = JsonObject(learningProposal() + (field to JsonPrimitive("injected")))
            assertEquals("UNKNOWN_FIELD", assertFailsWith<CandidateException> {
                learningValidation().validate(input, learningTarget())
            }.code)
        }
    }

    @Test fun wrongTypeVersionAndBudgetFail() {
        val input = JsonObject(learningProposal() + ("proposalSchemaVersion" to JsonPrimitive("1")))
        assertFailsWith<CandidateException> { learningValidation().validate(input, learningTarget()) }
        assertEquals("VERSION_MISMATCH", assertFailsWith<CandidateException> {
            learningValidation().validate(learningProposal(), learningTarget().copy(versionCode = 43))
        }.code)
        assertFailsWith<CandidateException> {
            learningValidation().validate(learningProposal("x".repeat(501)), learningTarget())
        }
    }

    @Test fun textAndDuplicateTextNeverBypassStructuredEntry() {
        for (input in listOf("{}", "{app:{},app:{}}", "{proposalSchemaVersion:1}")) {
            assertEquals("TEXT_ENTRY_NOT_IMPLEMENTED", assertFailsWith<CandidateException> {
                learningValidation().validateText(input)
            }.code)
        }
    }

    @Test fun quotedFakeAnchorAndRelatedTargetAreRejected() {
        for (selector in listOf(
            "[text='[id=\"example.target:id/skip\"]']",
            "[id=\"example.target:id/skip\"] > [text=\"other\"]",
            "([id=\"example.target:id/skip\"]) || (*)",
        )) {
            assertEquals("SCHEMA_INVALID", assertFailsWith<CandidateException> {
                learningValidation().validate(learningProposal(selector), learningTarget())
            }.code)
        }
    }
}
