package li.gkd.app.learning

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** No production defaults: callers must provide an explicitly selected policy. */
data class CandidatePolicy(
    val allowedActions: Set<String>,
    val maxGroups: Int,
    val maxRulesPerGroup: Int,
    val maxSelectorsPerRule: Int,
    val maxSelectorLength: Int,
    val maxDocumentBytes: Int,
    val maxTimeMillis: Long,
    val maxActions: Int,
) {
    init {
        require(allowedActions.isNotEmpty() && allowedActions.all { it == "clickNode" })
        require(listOf(maxGroups, maxRulesPerGroup, maxSelectorsPerRule,
            maxSelectorLength, maxDocumentBytes, maxActions).all { it > 0 })
        require(maxTimeMillis > 0)
    }
}

@Serializable
data class CandidateTarget(val packageName: String, val activityId: String, val versionCode: Int)

@Serializable
enum class CandidateState { DRAFT, VALIDATING, INVALID }

@Serializable
data class CandidateRevision(val revision: Long, val proposal: JsonObject, val ruleHash: String)

/** Static validation is not fixture validation, observation, approval or activation. */
@Serializable
data class CandidateRecord(
    val id: String,
    val revision: Long,
    val target: CandidateTarget,
    val proposal: JsonObject,
    val ruleHash: String,
    val state: CandidateState,
    val staticValidatedHash: String? = null,
    val reviewBinding: CandidateReviewBinding? = null,
    val history: List<CandidateRevision> = emptyList(),
)

/** A binding value only; this release has no command that grants approval. */
@Serializable
data class CandidateReviewBinding(
    val candidateId: String,
    val revision: Long,
    val canonicalRuleHash: String,
    val fixtureSetHash: String,
)

class CandidateException(val code: String, val fieldPath: String = "$", cause: Throwable? = null) :
    Exception("$code at $fieldPath", cause)

fun candidateHash(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
