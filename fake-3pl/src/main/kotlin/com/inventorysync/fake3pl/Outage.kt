package com.inventorysync.fake3pl

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Simulates the partner being down. While down, its API answers 503 and it sends no webhooks. */
@Component
class Outage(private val clock: Clock) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var downUntil: Instant = Instant.MIN

    fun isDown(): Boolean = Instant.now(clock).isBefore(downUntil)

    fun start(duration: Duration) {
        downUntil = Instant.now(clock).plus(duration)
        log.warn("CHAOS: 3PL is DOWN for {}", duration)
    }

    fun stop() {
        downUntil = Instant.MIN
        log.warn("CHAOS: 3PL is back UP")
    }
}

/** Answers 503 for the partner API while an outage is active. Admin and actuator endpoints stay reachable. */
@Component
class OutageFilter(private val outage: Outage) : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        request.requestURI.startsWith("/admin") || request.requestURI.startsWith("/actuator")

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (outage.isDown()) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "3PL is down (simulated outage)")
            return
        }
        chain.doFilter(request, response)
    }
}
