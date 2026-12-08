package com.inventorysync.inventory

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * A tiny fake 3PL HTTP server for tests, built on the JDK's own HttpServer (no extra library).
 * Tests decide which status codes it answers with, and can inspect what it received.
 */
class ThreePlStub {
    data class Request(val method: String, val path: String, val body: String, val idempotencyKey: String?)

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val plannedStatuses = ConcurrentLinkedQueue<Int>()
    val requests = ConcurrentLinkedQueue<Request>()

    /** Body returned for GET /stock (the full stock list used by reconciliation). */
    @Volatile
    var stockListJson: String = """{"warehouseCode":"none","generatedAt":"2026-01-01T00:00:00Z","items":[]}"""

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { exchange ->
            requests += Request(
                method = exchange.requestMethod,
                path = exchange.requestURI.path,
                body = exchange.requestBody.readAllBytes().decodeToString(),
                idempotencyKey = exchange.requestHeaders.getFirst("Idempotency-Key"),
            )
            val status = plannedStatuses.poll() ?: 200
            val isStockList = exchange.requestMethod == "GET" && exchange.requestURI.path == "/stock"
            val body = (if (isStockList && status == 200) stockListJson else """{"status":$status}""").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    /** The next requests get these statuses, in order; after that the stub answers 200. */
    fun respondWith(vararg statuses: Int) {
        plannedStatuses.addAll(statuses.toList())
    }

    fun reset() {
        plannedStatuses.clear()
        requests.clear()
    }
}
