package li.gkd.app.learning.provider

import io.ktor.client.engine.mock.*
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import kotlin.test.*
import kotlinx.coroutines.*
// Ktor MockEngine owns real dispatcher work. Use one real-time, bounded coroutine test
// instead of letting a virtual TestScheduler advance timeout while that work is queued.
private fun boundedHttpTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
    withTimeout(5000) { block() }
}

/** Synthetic requests, credentials and MockEngine only; no model or external network call. */
class CompatibleApiTransportTest {
    private fun policy(limit: Int = 100) = ProviderPolicy(1000, limit, 1000, 20, "max_tokens",
        StrictProposalPolicy(1000, 10, 1000, 100), StrictProposalPolicy(1000, 10, 1000, 100))
    private fun request(token: String = "synthetic", limit: Int = 100) = ProviderRequest(
        "https://fixture.invalid/v1/chat/completions", "{\"stream\":false}".toByteArray(),
        mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json"), limit)
    private fun transport(engine: MockEngine, limit: Int = 100) = CompatibleApiTransport(
        CompatibleApiTimeoutPolicy(100, 100, 1000), policy(limit), engine)

    @Test fun exactPostBodyAndPerRequestAuthorization() = boundedHttpTest {
        val tokens = mutableListOf<String?>()
        val engine = MockEngine { data ->
            assertEquals(HttpMethod.Post, data.method)
            assertEquals("https://fixture.invalid/v1/chat/completions", data.url.toString())
            assertEquals("application/json", data.body.contentType.toString())
            assertEquals("{\"stream\":false}", (data.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
            tokens += data.headers[HttpHeaders.Authorization]
            respond("{}", HttpStatusCode.OK)
        }
        val client = transport(engine)
        try {
            assertEquals(200, client.execute(request()).status)
            client.execute(request("other-synthetic"))
            assertEquals<List<String?>>(listOf("Bearer synthetic", "Bearer other-synthetic"), tokens)
        } finally { client.close() }
    }

    @Test fun redirectIsNotFollowedOrRetried() = boundedHttpTest {
        var calls = 0
        val engine = MockEngine {
            calls++
            respond("redirect body", HttpStatusCode.TemporaryRedirect,
                headersOf(HttpHeaders.Location, "https://other.invalid/collect"))
        }
        val client = transport(engine)
        try {
            assertEquals(307, client.execute(request()).status)
            assertEquals(1, calls)
        } finally { client.close() }
    }

    @Test fun byteLimitAbortsWithoutReturningBodyOrSecret() = boundedHttpTest {
        val engine = MockEngine { respond(ByteReadChannel("secret-body".repeat(100)), HttpStatusCode.OK) }
        val client = transport(engine, 10)
        try {
            val error = assertFailsWith<ProviderException> { client.execute(request(limit = 10)) }
            assertEquals("RESPONSE_LIMIT_EXCEEDED", error.code)
            assertNull(error.cause)
            assertFalse(error.toString().contains("secret-body"))
        } finally { client.close() }
    }

    @Test fun invalidEndpointFailsBeforeEngineAndErrorsAreSanitized() = boundedHttpTest {
        var calls = 0
        val engine = MockEngine { calls++; error("synthetic-secret-body") }
        val client = transport(engine)
        try {
            val original = request()
            for (endpoint in listOf("http://fixture.invalid/x", "https://user:secret@fixture.invalid/x",
                "https://fixture.invalid/x?key=secret", "https://fixture.invalid")) {
                assertEquals("CONFIG_INVALID", assertFailsWith<ProviderException> {
                    client.execute(ProviderRequest(endpoint, original.body, original.headers, 10))
                }.code)
            }
            assertEquals(0, calls)
            val error = assertFailsWith<ProviderException> { client.execute(original) }
            assertEquals("TRANSPORT_FAILED", error.code)
            assertNull(error.cause)
            assertFalse(error.toString().contains("synthetic-secret"))
            assertEquals(1, calls)
        } finally { client.close() }
    }

    @Test fun cancellationPropagatesAndCloseRejectsNewRequests() = boundedHttpTest {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val engine = MockEngine {
            entered.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val client = transport(engine)
        try {
            val call = async { client.execute(request()) }
            entered.await()
            call.cancelAndJoin()
            cancelled.await()
            assertTrue(call.isCancelled)
            client.close()
            assertEquals("TRANSPORT_CLOSED", assertFailsWith<ProviderException> {
                client.execute(request())
            }.code)
        } finally { client.close() }
    }

    @Test fun totalTimeoutAndCloseAbortInFlightRequest() = boundedHttpTest {
        val entered = CompletableDeferred<Unit>()
        val engine = MockEngine {
            entered.complete(Unit)
            awaitCancellation()
        }
        val client = transport(engine)
        try {
            val call = async { client.execute(request()) }
            entered.await()
            client.close()
            assertFailsWith<CancellationException> { call.await() }
        } finally { client.close() }
        val slowEngine = MockEngine { delay(100); respond("{}") }
        val timed = CompatibleApiTransport(CompatibleApiTimeoutPolicy(10, 10, 1), policy(), slowEngine)
        try {
            assertEquals("PROVIDER_TIMEOUT", assertFailsWith<ProviderException> {
                timed.execute(request())
            }.code)
        } finally { timed.close() }
    }

    @Test fun connectTimeoutHasSanitizedTimeoutClassification() = boundedHttpTest {
        val client = transport(MockEngine { throw ConnectTimeoutException("synthetic-secret", null) })
        try {
            val error = assertFailsWith<ProviderException> { client.execute(request()) }
            assertEquals("PROVIDER_TIMEOUT", error.code)
            assertNull(error.cause)
            assertFalse(error.toString().contains("synthetic-secret"))
        } finally { client.close() }
    }

    @Test fun socketTimeoutHasSanitizedTimeoutClassification() = boundedHttpTest {
        val client = transport(MockEngine { throw SocketTimeoutException("synthetic-secret") })
        try {
            val error = assertFailsWith<ProviderException> { client.execute(request()) }
            assertEquals("PROVIDER_TIMEOUT", error.code)
            assertNull(error.cause)
            assertFalse(error.toString().contains("synthetic-secret"))
        } finally { client.close() }
    }
}
