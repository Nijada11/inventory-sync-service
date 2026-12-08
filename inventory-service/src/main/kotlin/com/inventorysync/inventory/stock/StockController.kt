package com.inventorysync.inventory.stock

import com.inventorysync.inventory.catalog.ProductRepository
import com.inventorysync.inventory.common.NotFoundException
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

data class WarehouseStock(val warehouseCode: String, val quantity: Int)
data class StockResponse(val sku: String, val totalQuantity: Int, val warehouses: List<WarehouseStock>)

@RestController
class StockController(
    private val productRepository: ProductRepository,
    private val stockRepository: StockRepository,
) {
    @GetMapping("/stock/{sku}")
    @Transactional(readOnly = true)
    fun getStock(@PathVariable sku: String): StockResponse {
        productRepository.findBySku(sku) ?: throw NotFoundException("Unknown SKU '$sku'")
        val levels = stockRepository.findLevelsBySku(sku)
        return StockResponse(
            sku = sku,
            totalQuantity = levels.sumOf { it.quantity },
            warehouses = levels.map { WarehouseStock(it.warehouseCode, it.quantity) },
        )
    }
}
