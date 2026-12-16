package li.gkd.app.learning.observation

import kotlinx.serialization.json.jsonObject
import li.gkd.app.learning.*
import li.gkd.app.model.AppInfo
import li.gkd.app.rule.*
import li.gkd.app.subscription.*
import li.gkd.db.SubsItem

data class ObservationIdentity(
    val candidateId: String, val revision: Long, val ruleHash: String,
    val engineSha: String, val fixtureHash: String,
)

data class ObservationBudget(val durationMillis: Long, val queries: Int, val nodeReads: Int) {
    init { require(durationMillis > 0 && queries > 0 && nodeReads > 0) }
}

data class SelectorWouldMatch(
    val identity: ObservationIdentity, val pageGeneration: Long,
    val reason: String, val wouldMatch: Boolean,
    val timingNotSimulated: Boolean = true,
)

/** An in-memory projection, never a persisted subscription or an approval. */
class CandidateObservation(
    val identity: ObservationIdentity,
    val candidate: CandidateRecord,
    private val validation: CandidateValidation,
    private val appInfo: AppInfo,
    private val groupKey: Int,
    private val ruleKey: Int,
    private val memorySubscriptionId: Long,
) {
    init {
        require(identity.candidateId == candidate.id && identity.revision == candidate.revision)
        require(identity.ruleHash == candidate.ruleHash && identity.engineSha.isNotBlank() && identity.fixtureHash.isNotBlank())
    }

    fun prepare(runtime: RuleRuntime): AppRule {
        if (validation.validate(candidate.proposal, candidate.target) != identity.ruleHash)
            throw CandidateException("REVIEW_CONFLICT")
        if (appInfo.id != candidate.target.packageName || appInfo.versionCode != candidate.target.versionCode)
            throw CandidateException("VERSION_MISMATCH")
        val app = RawSubscriptionParser.parseApp(candidate.proposal.getValue("app").jsonObject)
        val selectedGroup = app.groups.singleOrNull { it.key == groupKey }
            ?: throw CandidateException("SCHEMA_INVALID")
        val selectedRule = selectedGroup.rules.singleOrNull { it.key == ruleKey }
            ?: throw CandidateException("SCHEMA_INVALID")
        val group = selectedGroup.copy(enable = true, rules = listOf(selectedRule))
        if (group.validationError != null) throw CandidateException("INVALID_SELECTOR")
        val raw = RawSubscription(memorySubscriptionId, "Observation only", 0,
            apps = listOf(app.copy(groups = listOf(group))))
        // Complete production round-trip as well as group compilation.
        val parsed = RawSubscriptionParser.parse(SubscriptionJson.json.encodeToString(RawSubscription.serializer(), raw), json5 = false)
        return RuleSummaryBuilder.build(runtime,
            listOf(UsedSubsEntry(SubsItem(memorySubscriptionId, enable = true, order = 0), parsed)),
            mapOf(appInfo.id to appInfo), emptyList(), emptyList(), emptyList())
            .appIdToRules[appInfo.id]?.singleOrNull()?.let { it as? AppRule }
            ?.also { it.resetState(runtime.now()) }
            ?: throw CandidateException("NO_ELIGIBLE_RULE")
    }
}
