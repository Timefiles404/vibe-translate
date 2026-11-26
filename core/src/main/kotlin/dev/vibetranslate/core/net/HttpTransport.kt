package dev.vibetranslate.core.net

import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HttpRequestSpec(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val timeoutMillis: Long = 8_000L,
)

data class HttpResponseData(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, List<String>> = emptyMap(),
) {
    val isSuccess: Boolean get() = statusCode in 200..299
}

/**
 * Minimal coroutine HTTP abstraction backed by JDK HttpClient (no Ktor/OkHttp dependencies).
 */
interface HttpTransport {
    suspend fun execute(request: HttpRequestSpec): HttpResponseData
}

class JdkHttpClientTransport(
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .proxy(ProxySelector.getDefault())
        .build(),
) : HttpTransport {

    override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create(request.url))
            .timeout(Duration.ofMillis(request.timeoutMillis.coerceAtLeast(100L)))

        request.headers.forEach { (k, v) -> builder.header(k, v) }

        val publisher = if (request.body != null) {
            HttpRequest.BodyPublishers.ofString(request.body, Charsets.UTF_8)
        } else {
            HttpRequest.BodyPublishers.noBody()
        }
        builder.method(request.method.uppercase(), publisher)

        val jdkRequest = builder.build()
        return suspendCancellableCoroutine { cont ->
            val future = client.sendAsync(jdkRequest, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
            cont.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { response, error ->
                if (error != null) {
                    val cause = error.cause ?: error
                    if (cont.isActive) cont.resumeWithException(cause)
                } else if (response != null) {
                    if (cont.isActive) {
                        cont.resume(
                            HttpResponseData(
                                statusCode = response.statusCode(),
                                body = response.body() ?: "",
                                headers = response.headers().map(),
                            ),
                        )
                    }
                }
            }
        }
    }
}
