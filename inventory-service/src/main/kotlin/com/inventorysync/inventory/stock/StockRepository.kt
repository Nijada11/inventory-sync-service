package com.inventorysync.inventory.stock

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

/** Read model for the GET endpoint: a flat row, no entities, no lazy loading surprises. */
data class StockLevel(val sku: String, val warehouseCode: String, val quantity: Int)

interface StockRepository : JpaRepository<Stock, StockId> {

    @Query(
        """
        select s from Stock s
        join fetch s.product p
        join fetch s.warehouse w
        where p.sku = :sku and w.code = :warehouseCode
        """
    )
    fun findBySkuAndWarehouseCode(sku: String, warehouseCode: String): Stock?

    @Query(
        """
        select new com.inventorysync.inventory.stock.StockLevel(p.sku, w.code, s.quantity)
        from Stock s join s.product p join s.warehouse w
        where p.sku = :sku
        order by w.code
        """
    )
    fun findLevelsBySku(sku: String): List<StockLevel>
}
