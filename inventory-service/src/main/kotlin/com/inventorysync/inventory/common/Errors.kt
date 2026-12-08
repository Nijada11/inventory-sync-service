package com.inventorysync.inventory.common

import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

class NotFoundException(message: String) : RuntimeException(message)

class InsufficientStockException(
    val sku: String,
    val warehouseCode: String,
    val requested: Int,
    val available: Int,
) : RuntimeException("Insufficient stock for '$sku' in '$warehouseCode': requested $requested, available $available")

/** We retried several times but other requests kept changing the same row. The client may retry. */
class ConcurrentUpdateException(message: String) : RuntimeException(message)

/**
 * Turns exceptions into RFC 9457 "problem details" JSON responses, e.g.
 * { "type": "about:blank", "title": "Conflict", "status": 409, "detail": "...", "available": 0 }
 * Extending ResponseEntityExceptionHandler gives the same format for Spring's own errors (400s).
 */
@RestControllerAdvice
class ApiExceptionHandler : ResponseEntityExceptionHandler() {

    @ExceptionHandler
    fun handle(e: NotFoundException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.message ?: "Not found")

    @ExceptionHandler
    fun handle(e: InsufficientStockException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.message ?: "Insufficient stock").apply {
            title = "Insufficient stock"
            setProperty("sku", e.sku)
            setProperty("warehouseCode", e.warehouseCode)
            setProperty("requested", e.requested)
            setProperty("available", e.available)
        }

    @ExceptionHandler
    fun handle(e: ConcurrentUpdateException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.message ?: "Concurrent update").apply {
            title = "Concurrent update, please retry"
        }
}
