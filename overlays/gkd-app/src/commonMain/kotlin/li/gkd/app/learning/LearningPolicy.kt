package li.gkd.app.learning

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import li.gkd.app.learning.observation.ObservationBudget
import li.gkd.app.learning.provider.*

/** Every budget is explicit. No experimental proposal becomes a production default. */
@Serializable
data class LearningPolicy(
    val requestBytes: Int, val responseBytes: Int, val totalMillis: Long,
    val connectMillis: Long, val readMillis: Long, val tokens: Int,
    val maxGroups: Int, val maxRules: Int, val maxSelectors: Int,
    val selectorLength: Int, val documentBytes: Int, val ruleTimeMillis: Long,
    val maxActions: Int, val jsonDepth: Int, val jsonStringLength: Int,
    val jsonMembers: Int, val fixtureBytes: Int, val fixtureNodes: Int,
    val observationMillis: Long, val observationQueries: Int, val nodeReads: Int,
) {
    fun validation() = CandidateValidation(CandidatePolicy(setOf("clickNode"), maxGroups,
        maxRules, maxSelectors, selectorLength, documentBytes, ruleTimeMillis, maxActions))
    fun json(bytes: Int) = StrictProposalPolicy(bytes, jsonDepth, jsonStringLength, jsonMembers)
    fun provider(tokenBudgetField: String = "max_tokens") = ProviderPolicy(requestBytes, responseBytes, totalMillis, tokens,
        tokenBudgetField, json(responseBytes), json(documentBytes))
    fun timeouts() = CompatibleApiTimeoutPolicy(connectMillis, readMillis, totalMillis)
    fun observation() = ObservationBudget(observationMillis, observationQueries, nodeReads)
    fun check() {
        require(fixtureBytes > 0 && fixtureNodes > 0)
        validation(); provider(); timeouts(); observation(); json(fixtureBytes)
    }
    companion object {
        /** User-confirmed request/observation caps; remaining values are displayed engineering limits. */
        fun experiment() = LearningPolicy(32768, 65536, 30000, 10000, 15000, 1024,
            1, 3, 3, 256, 32768, 60000, 1, 32, 32768, 4096, 65536, 512, 5000, 8, 4096)
        fun decode(text: String): LearningPolicy {
            // Parse duplicate keys before the typed decode. This is a fixed parser input cap,
            // not an effective provider/observation budget.
            StrictProposalDecoder(StrictProposalPolicy(8192, 4, 128, 64))
                .decode(text.toByteArray(Charsets.UTF_8))
            return Json.decodeFromString<LearningPolicy>(text).also { it.check() }
        }
    }
}
