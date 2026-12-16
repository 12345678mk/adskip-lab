package li.gkd.app.learning.provider

import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import li.gkd.app.learning.learningProposal
import li.gkd.app.learning.learningTarget
import li.gkd.app.learning.learningValidation

/** Fake transport only: no HTTP implementation, supplier, screen data or real credential. */
class CandidateProviderTest {
    private val policy = ProviderPolicy(30_000, 40_000, 1_000, 500, "max_tokens",
        StrictProposalPolicy(40_000, 40, 30_000, 1_000), StrictProposalPolicy(20_000, 32, 2_000, 200))
    private fun config(endpoint: String = "https://provider.example.test/v1/chat/completions", model: String = "fixture") =
        ProviderConfig(endpoint, model, "fixture-key")
    private fun response(content: String = learningProposal().toString()): ProviderResponse = ProviderResponse(200,
        buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject {
            put("finish_reason", "stop"); put("message", buildJsonObject { put("content", content) })
        }) }) }.toString().toByteArray())
    private class Fake(var result: ProviderResponse) : ProviderTransport {
        var calls = 0
        var action: (suspend (ProviderRequest) -> ProviderResponse)? = null
        override suspend fun execute(request: ProviderRequest): ProviderResponse {
            calls++
            return action?.invoke(request) ?: result
        }
    }
    private fun credentials() = ProviderCredentialStore().apply { put("fixture-key", "synthetic-secret") }
    private fun makeProvider(fake: Fake, store: ProviderCredentialStore = credentials()) =
        CandidateProvider(store, fake, learningValidation(), policy)

    @Test fun noApprovalNoCallAndApprovedResultIsOnlyProposal() = runTest {
        val fake = Fake(response()); val provider = makeProvider(fake)
        val preview = provider.preview(config(), learningTarget(), "synthetic redacted sample")
        assertFalse(preview.payload.contains("synthetic-secret"))
        assertEquals("APPROVAL_REQUIRED", assertFailsWith<ProviderException> { provider.generate(preview, null) }.code)
        assertEquals(0, fake.calls)
        assertEquals(learningProposal(), provider.generate(preview, provider.approve(preview)))
        assertEquals(1, fake.calls)
    }

    @Test fun newEndpointModelOrInputInvalidatesOldApprovalAndTokensAreOneShot() = runTest {
        for (next in listOf(config("https://other.example.test/api"), config(model = "other"), config())) {
            val fake = Fake(response()); val provider = makeProvider(fake)
            val old = provider.preview(config(), learningTarget(), "one")
            val approved = provider.approve(old)
            val fresh = provider.preview(next, learningTarget(), "two")
            assertEquals("PREVIEW_STALE", assertFailsWith<ProviderException> { provider.generate(old, approved) }.code)
            assertEquals(0, fake.calls)
            val token = provider.approve(fresh)
            provider.generate(fresh, token)
            assertFailsWith<ProviderException> { provider.generate(fresh, token) }
            assertEquals(1, fake.calls)
        }
    }

    @Test fun forgedAndCrossProviderApprovalsNeverCallTransport() = runTest {
        val fake = Fake(response()); val first = makeProvider(fake); val second = makeProvider(fake)
        val p = first.preview(config(), learningTarget(), "sample")
        val other = second.preview(config(), learningTarget(), "sample")
        assertFailsWith<ProviderException> { first.generate(p, object : CandidateProvider.Approval {}) }
        assertFailsWith<ProviderException> { first.generate(p, second.approve(other)) }
        val displayOnly = ProviderPreview.displayOnly(p.endpoint, p.model, p.payload, p.target)
        assertFailsWith<ProviderException> { first.approve(displayOnly) }
        assertEquals(0, fake.calls)
    }

    @Test fun credentialsAreSessionOnlyBoundToPreviewAndOnlyInRequestHeader() = runTest {
        val fake = Fake(response()); val store = credentials(); val provider = makeProvider(fake, store)
        val preview = provider.preview(config(), learningTarget(), "sample")
        fake.action = { request ->
            assertEquals(preview.endpoint, request.endpoint)
            assertEquals(preview.payload, request.body.toString(Charsets.UTF_8))
            assertEquals("Bearer synthetic-secret", request.headers["Authorization"])
            assertFalse(request.toString().contains("synthetic-secret"))
            response()
        }
        val result = provider.generate(preview, provider.approve(preview))
        assertFalse(result.toString().contains("synthetic-secret"))
        val old = provider.preview(config(), learningTarget(), "sample")
        store.put("fixture-key", "replacement-secret")
        assertEquals("PREVIEW_STALE", assertFailsWith<ProviderException> { provider.generate(old, provider.approve(old)) }.code)
        assertEquals(1, fake.calls)
        store.clear()
        assertFalse(store.toString().contains("replacement-secret"))
    }

    @Test fun endpointValidationRejectsAmbiguityAndSecrets() {
        for (endpoint in listOf("http://example.test", "https://user:secret@example.test/api",
            "https://example.test/api#fragment", "https://example.test/api?key=secret", "not a url")) {
            assertEquals("CONFIG_INVALID", assertFailsWith<ProviderException> { config(endpoint) }.code)
        }
    }

    @Test fun httpErrorsAreStructuredAndNeverEchoRemoteBodyOrTransportCause() = runTest {
        for ((status, code) in listOf(401 to "PROVIDER_ACCESS_DENIED", 402 to "PROVIDER_QUOTA",
            429 to "PROVIDER_RATE_LIMITED", 503 to "PROVIDER_UNAVAILABLE", 302 to "PROVIDER_HTTP_ERROR")) {
            val fake = Fake(ProviderResponse(status, "synthetic-secret".toByteArray())); val provider = makeProvider(fake)
            val p = provider.preview(config(), learningTarget(), "sample")
            val error = assertFailsWith<ProviderException> { provider.generate(p, provider.approve(p)) }
            assertEquals(code, error.code); assertFalse(error.message.orEmpty().contains("synthetic-secret"))
            assertNull(error.cause); assertEquals(1, fake.calls)
        }
        val fake = Fake(response()).apply { action = { throw IllegalStateException("synthetic-secret") } }
        val provider = makeProvider(fake); val p = provider.preview(config(), learningTarget(), "sample")
        assertEquals("TRANSPORT_FAILED", assertFailsWith<ProviderException> { provider.generate(p, provider.approve(p)) }.code)
    }

    @Test fun typedTransportErrorsPreserveOnlyPublicCodesAndConsumeApprovalOnFailure() = runTest {
        val cases = listOf(
            ProviderException("PROVIDER_TIMEOUT") to "PROVIDER_TIMEOUT",
            ProviderException("RESPONSE_LIMIT_EXCEEDED") to "RESPONSE_LIMIT_EXCEEDED",
            ProviderException("synthetic-secret") to "TRANSPORT_FAILED",
            ProviderException("PROVIDER_TIMEOUT synthetic-secret") to "TRANSPORT_FAILED",
            IllegalStateException("synthetic-secret") to "TRANSPORT_FAILED",
        )
        for ((failure, expected) in cases) {
            val fake = Fake(response()).apply { action = { throw failure } }
            val provider = makeProvider(fake)
            val p = provider.preview(config(), learningTarget(), "sample")
            val approval = provider.approve(p)
            val error = assertFailsWith<ProviderException> { provider.generate(p, approval) }
            assertEquals(expected, error.code)
            assertFalse(error === failure)
            assertNull(error.cause)
            assertFalse(error.message.orEmpty().contains("synthetic-secret"))
            assertEquals(1, fake.calls)
            assertEquals("PREVIEW_STALE", assertFailsWith<ProviderException> {
                provider.generate(p, approval)
            }.code)
            assertEquals(1, fake.calls)
        }
    }

    @Test fun exactQuotaCodeOverridesRateLimitButMalformedErrorFallsBack() = runTest {
        for ((body, expected) in listOf(
            "{\"error\":{\"code\":\"insufficient_quota\"}}" to "PROVIDER_QUOTA",
            "{\"error\":{\"code\":\"rate_limit_exceeded\"}}" to "PROVIDER_RATE_LIMITED",
            "{\"error\":{\"code\":\"insufficient_quota\",\"code\":\"other\"}}" to "PROVIDER_RATE_LIMITED",
            "{\"error\":{\"message\":\"insufficient_quota synthetic-secret\"}}" to "PROVIDER_RATE_LIMITED",
            "<html>synthetic-secret</html>" to "PROVIDER_RATE_LIMITED",
        )) {
            val fake = Fake(ProviderResponse(429, body.toByteArray())); val provider = makeProvider(fake)
            val p = provider.preview(config(), learningTarget(), "sample")
            val error = assertFailsWith<ProviderException> { provider.generate(p, provider.approve(p)) }
            assertEquals(expected, error.code)
            assertFalse(error.message.orEmpty().contains("synthetic-secret"))
            assertNull(error.cause); assertEquals(1, fake.calls)
        }
    }

    @Test fun quotaStatusPrecedenceAndErrorBodyBudgetsAreExplicit() = runTest {
        val quota = "{\"error\":{\"code\":\"insufficient_quota\"}}".toByteArray()
        val cases = listOf(
            Triple(ProviderResponse(400, quota), policy, "PROVIDER_QUOTA"),
            Triple(ProviderResponse(401, quota), policy, "PROVIDER_ACCESS_DENIED"),
            Triple(ProviderResponse(403, quota), policy, "PROVIDER_ACCESS_DENIED"),
            // Error JSON exceeds its explicit decoder budget but not total body budget.
            Triple(ProviderResponse(429, quota), policy.copy(
                responseJson = policy.responseJson.copy(maxBytes = quota.size - 1)), "PROVIDER_RATE_LIMITED"),
            // Total response-body limit is enforced before HTTP status or quota inspection.
            Triple(ProviderResponse(402, quota), policy.copy(maxResponseBytes = quota.size - 1), "RESPONSE_LIMIT_EXCEEDED"),
        )
        for ((response, selectedPolicy, expected) in cases) {
            val fake = Fake(response)
            val provider = CandidateProvider(credentials(), fake, learningValidation(), selectedPolicy)
            val p = provider.preview(config(), learningTarget(), "sample")
            val error = assertFailsWith<ProviderException> { provider.generate(p, provider.approve(p)) }
            assertEquals(expected, error.code)
            assertNull(error.cause)
            assertFalse(error.message.orEmpty().contains("insufficient_quota"))
            assertEquals(1, fake.calls)
        }
    }

    @Test fun cancellationPropagatesAndTimeoutDoesNotRetry() = runTest {
        val stopped = CancellationException("fixture cancellation")
        val fake = Fake(response()).apply { action = { throw stopped } }
        val provider = makeProvider(fake); val p = provider.preview(config(), learningTarget(), "sample")
        val cancellation = assertFailsWith<CancellationException> { provider.generate(p, provider.approve(p)) }
        // kotlinx-coroutines 1.11 JVM stacktrace recovery may clone the exception and link
        // the original as cause. Cancellation semantics, not top-level identity, are the contract.
        assertEquals(stopped::class, cancellation::class)
        assertEquals(stopped.message, cancellation.message)
        assertTrue(generateSequence<Throwable>(cancellation) { it.cause }.any { it === stopped })
        assertEquals(1, fake.calls)
        assertFailsWith<ProviderException> { provider.generate(p, provider.approve(p)) }
        assertEquals(1, fake.calls)
        val pending = Fake(response()).apply { action = { awaitCancellation() } }
        val timed = makeProvider(pending); val q = timed.preview(config(), learningTarget(), "sample")
        assertEquals("PROVIDER_TIMEOUT", assertFailsWith<ProviderException> { timed.generate(q, timed.approve(q)) }.code)
        assertEquals(1, pending.calls)
    }

    @Test fun strictOuterAndInnerJsonMultipleChoicesAndUnknownProposalFail() = runTest {
        val unknown = JsonObject(learningProposal() + ("approved" to JsonPrimitive(true))).toString()
        val bodies = listOf(
            ProviderResponse(200, "<html>bad</html>".toByteArray()),
            ProviderResponse(200, "{\"choices\":[],\"choices\":[]}".toByteArray()),
            response("{\"id\":1,\"\\u0069d\":2}"),
            ProviderResponse(200, "{\"choices\":[{},{}]}".toByteArray()),
            response(unknown), response("```json\n{}\n```"),
        )
        for (result in bodies) {
            val fake = Fake(result); val provider = makeProvider(fake)
            val p = provider.preview(config(), learningTarget(), "sample")
            assertFailsWith<ProviderException> { provider.generate(p, provider.approve(p)) }
            assertEquals(1, fake.calls)
        }
    }
}
