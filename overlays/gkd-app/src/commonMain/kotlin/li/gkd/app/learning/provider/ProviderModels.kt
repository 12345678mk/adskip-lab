package li.gkd.app.learning.provider

import java.net.URI
import li.gkd.app.learning.CandidateTarget

/** No endpoint/model or numerical production defaults. Query parameters are deliberately unsupported. */
class ProviderConfig(val endpoint: String, val model: String, val credentialRef: String) {
    init {
        val uri = try { URI(endpoint) } catch (_: Exception) { throw ProviderException("CONFIG_INVALID") }
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.rawFragment != null || uri.rawQuery != null || uri.port !in -1..65535 || uri.port == 0 ||
            model.isBlank() || model.any { it.isISOControl() } || credentialRef.isBlank())
            throw ProviderException("CONFIG_INVALID")
    }
    override fun toString() = "ProviderConfig(redacted)"
}

data class ProviderPolicy(
    val maxRequestBytes: Int,
    val maxResponseBytes: Int,
    val totalTimeoutMillis: Long,
    val maxCompletionTokens: Int,
    val tokenBudgetField: String,
    val responseJson: StrictProposalPolicy,
    val proposalJson: StrictProposalPolicy,
) {
    init {
        require(maxRequestBytes > 0 && maxResponseBytes > 0 && totalTimeoutMillis > 0 && maxCompletionTokens > 0)
        require(tokenBudgetField in setOf("max_tokens", "max_completion_tokens"))
    }
}

/** Payload is exactly the previewed body. No credential is included in this object. */
class ProviderPreview private constructor(
    val endpoint: String,
    val model: String,
    val payload: String,
    val target: CandidateTarget,
) {
    companion object {
        fun displayOnly(endpoint: String, model: String, payload: String, target: CandidateTarget) =
            ProviderPreview(endpoint, model, payload, target)
    }
    override fun toString() = "ProviderPreview(redacted)"
}

class ProviderException(val code: String) : Exception(code)

/** Implementations must disable redirects/retries, honor cancellation and bound streaming reads.
 * This slice supplies no HTTP implementation. Header/body must never be logged or retained.
 */
fun interface ProviderTransport {
    suspend fun execute(request: ProviderRequest): ProviderResponse
}
class ProviderRequest(
    val endpoint: String,
    val body: ByteArray,
    val headers: Map<String, String>,
    val maxResponseBytes: Int,
) {
    override fun toString() = "ProviderRequest(redacted)"
}
class ProviderResponse(val status: Int, val body: ByteArray) {
    override fun toString() = "ProviderResponse(redacted)"
}
