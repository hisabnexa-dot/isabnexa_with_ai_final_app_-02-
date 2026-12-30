package com.example

import com.example.core.model.ProductDto
import com.example.core.util.InventoryValidationUtils
import com.example.core.util.ProductSpecUtils
import com.example.core.util.StockValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InventoryValidationUtilsTest {

    private fun sampleProduct(): ProductDto {
        val desc = ProductSpecUtils.encodeDescription(
            brand = "Samsung",
            model = "Galaxy A15",
            color = "Black, Blue",
            ram = "8GB",
            rom = "128GB",
            details = "",
            date = "2026-01-01",
            imei = "Black: 111111111111111, 222222222222222, Blue: 333333333333333",
            colorStock = linkedMapOf("Black" to 2, "Blue" to 1),
            includeRamRom = true
        )
        return ProductDto(
            id = "p-1",
            businessId = "b-1",
            name = "Samsung Galaxy A15",
            description = desc,
            stockQuantity = 3.0,
            sellingPrice = 22000.0
        )
    }

    private fun otherProduct(): ProductDto {
        val desc = ProductSpecUtils.encodeDescription(
            brand = "Xiaomi",
            model = "Redmi Note 13",
            color = "Green",
            ram = "8GB",
            rom = "256GB",
            details = "",
            date = "2026-01-02",
            imei = "Green: 999999999999999",
            colorStock = linkedMapOf("Green" to 1),
            includeRamRom = true
        )
        return ProductDto(
            id = "p-2",
            businessId = "b-1",
            name = "Xiaomi Redmi Note 13",
            description = desc,
            stockQuantity = 1.0,
            sellingPrice = 25000.0
        )
    }

    @Test
    fun `detects duplicate IMEIs in batch same product and across business`() {
        val p1 = sampleProduct()
        val p2 = otherProduct()
        val sameMap = InventoryValidationUtils.parseDisplayColorImeis(ProductSpecUtils.parseSpec(p1.description).imei)

        val batchDup = InventoryValidationUtils.findDuplicateImeis(
            candidateImeis = listOf("444444444444444", "444444444444444"),
            existingSameProductImeis = sameMap,
            allProducts = listOf(p1, p2),
            excludeProductId = p1.id
        )
        assertEquals("input", batchDup.first().scope)

        val sameProdDup = InventoryValidationUtils.findDuplicateImeis(
            candidateImeis = listOf("111111111111111"),
            existingSameProductImeis = sameMap,
            allProducts = listOf(p1, p2),
            excludeProductId = p1.id
        )
        assertEquals("same_product", sameProdDup.first().scope)

        val crossDup = InventoryValidationUtils.findDuplicateImeis(
            candidateImeis = listOf("999999999999999"),
            existingSameProductImeis = sameMap,
            allProducts = listOf(p1, p2),
            excludeProductId = p1.id
        )
        assertEquals("other_product", crossDup.first().scope)
    }

    @Test
    fun `stock_in updates color quantity total stock and merges new IMEI`() {
        val p1 = sampleProduct()
        val result = InventoryValidationUtils.planColorWiseStockAdjustment(
            product = p1,
            existingColorStock = linkedMapOf("Black" to 2, "Blue" to 1),
            movementType = "stock_in",
            selectedColor = "Black",
            quantityInput = 1.0,
            imeisToAdd = listOf("555555555555555"),
            allProducts = listOf(p1),
            isBn = false
        )
        assertTrue(result is StockValidationResult.Valid)
        val plan = (result as StockValidationResult.Valid).plan
        assertEquals(4.0, plan.newTotalStock, 0.001)
        assertEquals(3, plan.newColorQty)
        val parsedDesc = ProductSpecUtils.parseSpec(plan.updatedProductDescription)
        assertEquals(3, ProductSpecUtils.findColorStockQty("Black", parsedDesc.colorStock))
        assertEquals(1, ProductSpecUtils.findColorStockQty("Blue", parsedDesc.colorStock))
        val blackImeis = ProductSpecUtils.findColorImeis("Black", ProductSpecUtils.parseColorImeis(parsedDesc.imei))
        assertEquals(3, blackImeis.size)
        assertTrue(blackImeis.contains("555555555555555"))
    }

    @Test
    fun `stock_out blocks over deduction and removes selected IMEI`() {
        val p1 = sampleProduct()
        val overColor = InventoryValidationUtils.planColorWiseStockAdjustment(
            product = p1,
            existingColorStock = linkedMapOf("Black" to 2, "Blue" to 1),
            movementType = "stock_out",
            selectedColor = "Blue",
            quantityInput = 2.0,
            isBn = false
        )
        assertTrue(overColor is StockValidationResult.Invalid)

        val validOut = InventoryValidationUtils.planColorWiseStockAdjustment(
            product = p1,
            existingColorStock = linkedMapOf("Black" to 2, "Blue" to 1),
            movementType = "stock_out",
            selectedColor = "Black",
            quantityInput = 1.0,
            imeisToRemove = listOf("111111111111111"),
            isBn = false
        )
        assertTrue(validOut is StockValidationResult.Valid)
        val plan = (validOut as StockValidationResult.Valid).plan
        assertEquals(2.0, plan.newTotalStock, 0.001)
        assertEquals(1, plan.newColorQty)
        val blackImeis = ProductSpecUtils.findColorImeis(
            "Black",
            ProductSpecUtils.parseColorImeis(ProductSpecUtils.parseSpec(plan.updatedProductDescription).imei)
        )
        assertEquals(listOf("222222222222222"), blackImeis)
    }

    @Test
    fun `adjustment rejects color target below remaining IMEI count`() {
        val p1 = sampleProduct()
        val invalid = InventoryValidationUtils.planColorWiseStockAdjustment(
            product = p1,
            existingColorStock = linkedMapOf("Black" to 2, "Blue" to 1),
            movementType = "adjustment",
            selectedColor = "Black",
            quantityInput = 1.0,
            targetAdjustmentQty = 1,
            imeisToRemove = emptyList(),
            isBn = false
        )
        assertTrue(invalid is StockValidationResult.Invalid)

        val valid = InventoryValidationUtils.planColorWiseStockAdjustment(
            product = p1,
            existingColorStock = linkedMapOf("Black" to 2, "Blue" to 1),
            movementType = "adjustment",
            selectedColor = "Black",
            quantityInput = 1.0,
            targetAdjustmentQty = 1,
            imeisToRemove = listOf("222222222222222"),
            isBn = false
        )
        assertTrue(valid is StockValidationResult.Valid)
    }

    @Test
    fun `buildInventoryColorStockNote preserves both colorStock and IMEIs`() {
        val p1 = sampleProduct()
        val note = InventoryValidationUtils.buildInventoryColorStockNote(p1.description)
        assertNotNull(note)
        val parsed = ProductSpecUtils.parseSpec(note!!)
        assertEquals(2, ProductSpecUtils.findColorStockQty("Black", parsed.colorStock))
        assertEquals(1, ProductSpecUtils.findColorStockQty("Blue", parsed.colorStock))
        assertTrue(parsed.imei.contains("111111111111111"))
        assertTrue(parsed.imei.contains("333333333333333"))
    }
}
