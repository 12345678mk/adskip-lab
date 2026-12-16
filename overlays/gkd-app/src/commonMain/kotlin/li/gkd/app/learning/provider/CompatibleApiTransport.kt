package li.gkd.app.learning.provider

import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancel

/** No production timeout defaults. The provider's outer timeout remains an additional upper bound. */
data class CompatibleApiTimeoutPolicy(val connectMillis: Long, val readMillis: Long, val totalMillis: Long) {
    init { require(connectMillis > 0 && readMillis > 0 && totalMillis > 0) }
}

/**
 * Dedicated non-streaming compatible API transport. Caller owns this instance and closes it.
 * Engine injection changes transport mechanics only, never endpoint/TLS validation policy.
 * No response, endpoint, header, body or original exception is retained in error objects.
 */
class CompatibleApiTransport(
    private val timeouts: CompatibleApiTimeoutPolicy,
    private val providerPolicy: ProviderPolicy,
    engine: HttpClientEngine = OkHttp.create {
        config {
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
        }
    },
) : ProviderTransport, AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val client = HttpClient(engine) {
        followRedirects = false
        expectSuccess = false
        // HttpRequestRetry and Logging are deliberately not installed.
        install(HttpTimeout) {
            connectTimeoutMillis = timeouts.connectMillis
            socketTimeoutMillis = timeouts.readMillis
            requestTimeoutMillis = minOf(timeouts.totalMillis, providerPolicy.totalTimeoutMillis)
        }
    }

    override suspend fun execute(request: ProviderRequest): ProviderResponse {
        if (closed.get()) throw ProviderException("TRANSPORT_CLOSED")
        validate(request)
        try {
            return withTimeoutOrNull(minOf(timeouts.totalMillis, providerPolicy.totalTimeoutMillis)) {
                client.preparePost(request.endpoint) {
                    contentType(ContentType.Application.Json)
                    request.headers["Authorization"]?.let { header(HttpHeaders.Authorization, it) }
                    setBody(request.body)
                }.execute { response ->
                    val limit = minOf(request.maxResponseBytes, providerPolicy.maxResponseBytes)
                    val channel = response.bodyAsChannel()
                    try {
                        val declared = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                        if (declared != null && declared > limit) throw ProviderException("RESPONSE_LIMIT_EXCEEDED")
                        val output = ByteArrayOutputStream(minOf(limit, 8192))
                        val buffer = ByteArray(minOf(limit.toLong() + 1, 8192L).toInt())
                        var count = 0
                        while (true) {
                            val allowed = minOf(buffer.size.toLong(), limit.toLong() - count + 1).toInt()
                            val read = channel.readAvailable(buffer, 0, allowed)
                            if (read == -1) break
                            if (read == 0) continue
                            if (count.toLong() + read > limit) throw ProviderException("RESPONSE_LIMIT_EXCEEDED")
                            output.write(buffer, 0, read)
                            count += read
                        }
                        ProviderResponse(response.status.value, output.toByteArray())
                    } finally { channel.cancel() }
                }
            } ?: throw ProviderException("PROVIDER_TIMEOUT")
        } catch (error: CancellationException) {
            throw error
        } catch (error: ProviderException) {
            throw error
        } catch (_: HttpRequestTimeoutException) {
            throw ProviderException("PROVIDER_TIMEOUT")
        } catch (_: ConnectTimeoutException) {
            throw ProviderException("PROVIDER_TIMEOUT")
        } catch (_: SocketTimeoutException) {
            throw ProviderException("PROVIDER_TIMEOUT")
        } catch (_: Exception) {
            throw ProviderException("TRANSPORT_FAILED")
        }
    }

    private fun validate(request: ProviderRequest) {
        val uri = try { URI(request.endpoint) } catch (_: Exception) { throw ProviderException("CONFIG_INVALID") }
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.rawPath.isNullOrBlank() ||
            uri.port !in -1..65535 || uri.port == 0) throw ProviderException("CONFIG_INVALID")
        if (request.body.size > providerPolicy.maxRequestBytes) throw ProviderException("REQUEST_LIMIT_EXCEEDED")
        if (request.maxResponseBytes <= 0) throw ProviderException("CONFIG_INVALID")
        if (request.headers.keys.any { it !in setOf("Authorization", "Content-Type") } ||
            request.headers["Content-Type"] != "application/json") throw ProviderException("CONFIG_INVALID")
        val authorization = request.headers["Authorization"] ?: throw ProviderException("CONFIG_INVALID")
        if (!authorization.startsWith("Bearer ") || authorization.length <= 7 ||
            authorization.any { it.isISOControl() }) throw ProviderException("CONFIG_INVALID")
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            client.coroutineContext.cancel()
            client.close()
        }
    }
}
