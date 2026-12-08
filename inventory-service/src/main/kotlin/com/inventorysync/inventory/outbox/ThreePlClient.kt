package com.inventorysync.inventory.outbox

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant

/** The 3PL's full stock list for one warehouse, as of [generatedAt] (the 3PL's clock). */
data class ThreePlStockList(val warehouseCode: String, val generatedAt: Instant, val items: List<Item>) {
    data class Item(val sku: String, val quantity: Int)
}

@ConfigurationProperties("inventory.three-pl")
data class ThreePlProperties(
    val baseUrl: String,
    val connectTimeout: Duration = Duration.ofSeconds(1),
    val readTimeout: Duration = Duration.ofSeconds(2),
)

/** Result of one delivery attempt. The dispatcher decides what to do based on the kind of failure. */
sealed interface DeliveryResult {
    data object Delivered : DeliveryResult

    /** Worth trying again later: partner down (5xx), timeout, connection refused, rate limited. */
    data class RetryableFailure(val reason: String) : DeliveryResult

    /** Retrying won't help: the partner rejected the message itself (4xx, e.g. unknown order). */
    data class PermanentFailure(val reason: String) : DeliveryResult
}

@Component
class ThreePlClient(properties: ThreePlProperties) {

    // Timeouts are essential: without them a hanging partner would block our dispatcher thread forever.
    private val restClient = RestClient.builder()
        .baseUrl(properties.baseUrl)
        .requestFactory(
            JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(properties.connectTimeout).build())
                .apply { setReadTimeout(properties.readTimeout) },
        )
        .build()

    fun send(message: OutboxMessage): DeliveryResult {
        val path = when (message.type) {
            OutboxMessageType.ORDER_PLACED -> "/orders"
            OutboxMessageType.ORDER_CANCELLED -> "/orders/${message.aggregateId}/cancel"
        }
        return try {
            restClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                // The partner uses this to detect a message we send twice (e.g. we timed out but it
                // had actually processed it). Same message => same key, on every retry.
                .header("Idempotency-Key", "outbox-${message.id}")
                .body(message.payloadJson)
                .retrieve()
                .toBodilessEntity()
            DeliveryResult.Delivered
        } catch (e: RestClientResponseException) {
            val status = e.statusCode
            val reason = "HTTP ${status.value()}: ${e.responseBodyAsString.take(500)}"
            if (status.is5xxServerError || status.value() == HttpStatus.TOO_MANY_REQUESTS.value() ||
                status.value() == HttpStatus.REQUEST_TIMEOUT.value()
            ) {
                DeliveryResult.RetryableFailure(reason)
            } else {
                DeliveryResult.PermanentFailure(reason)
            }
        } catch (e: ResourceAccessException) { // connection refused, timeout, DNS, ...
            DeliveryResult.RetryableFailure("I/O error: ${e.message}")
        }
    }

    /** Throws on any failure: the reconciliation job records the run as FAILED. */
    fun fetchStockList(): ThreePlStockList =
        restClient.get().uri("/stock").retrieve().body(ThreePlStockList::class.java)
            ?: error("3PL returned an empty stock list")
}
