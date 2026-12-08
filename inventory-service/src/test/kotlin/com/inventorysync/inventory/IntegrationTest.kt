package com.inventorysync.inventory

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/**
 * Base class for tests that need the full application + a real database.
 * All subclasses share the same Spring context (and therefore one Postgres container),
 * because Spring caches contexts with an identical configuration.
 *
 * Each test creates its own uniquely named products, so tests never interfere with each other
 * and we don't need to clean the database between tests.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfiguration::class)
abstract class IntegrationTest {

    @Autowired
    protected lateinit var jdbc: JdbcTemplate

    /** Creates a product with [quantity] units in a fresh warehouse and returns (sku, warehouseCode). */
    protected fun givenStock(quantity: Int): Pair<String, String> {
        val suffix = UUID.randomUUID().toString().take(8)
        val sku = "SKU-$suffix"
        val warehouseCode = "WH-$suffix"
        val productId = jdbc.queryForObject(
            "insert into products (sku, name) values (?, ?) returning id", Long::class.java, sku, "Test product $suffix",
        )
        val warehouseId = jdbc.queryForObject(
            "insert into warehouses (code, name) values (?, ?) returning id", Long::class.java, warehouseCode, "Test warehouse",
        )
        jdbc.update("insert into stock (product_id, warehouse_id, quantity) values (?, ?, ?)", productId, warehouseId, quantity)
        return sku to warehouseCode
    }

    protected fun quantityOf(sku: String, warehouseCode: String): Int = jdbc.queryForObject(
        """
        select s.quantity from stock s
        join products p on p.id = s.product_id
        join warehouses w on w.id = s.warehouse_id
        where p.sku = ? and w.code = ?
        """.trimIndent(),
        Int::class.java, sku, warehouseCode,
    )!!

    protected fun reservationCount(sku: String): Int = jdbc.queryForObject(
        "select count(*) from reservations r join products p on p.id = r.product_id where p.sku = ?",
        Int::class.java, sku,
    )!!
}
