package com.example.core.util

import com.example.core.model.ProductDto
import kotlin.math.abs

/**
 * Describes where a duplicate IMEI was found so validation messages are actionable.
 */
data class DuplicateImeiHit(
    val imei: String,
    val scope: String, // "input" | "same_product" | "other_product"
    val ownerName: String = "",
    val colorLabel: String = ""
)

/**
 * Computed atomic stock adjustment plan with synchronized total stock, color-wise stock,
 * IMEI assignments, product description metadata, and movement note.
 */
data class StockAdjustmentPlan(
    val productId: String,
    val movementType: String,
    val quantityDelta: Double,
    val previousTotalStock: Double,
    val newTotalStock: Double,
    val selectedColor: String,
    val previousColorQty: Int?,
    val newColorQty: Int?,
    val updatedColorStock: LinkedHashMap<String, Int>,
    val updatedColorImeis: LinkedHashMap<String, MutableList<String>>,
    val updatedProductDescription: String,
    val movementNote: String,
    val addedImeis: List<String> = emptyList(),
    val removedImeis: List<String> = emptyList()
)

sealed class StockValidationResult {
    data class Valid(val plan: StockAdjustmentPlan) : StockValidationResult()
    data class Invalid(val message: String) : StockValidationResult()
}

/**
 * Centralized validation & synchronization rules for color-wise inventory and IMEI tracking.
 * Reused across Add/Edit Product, Master Stock Management Form, Repository, and ViewModel.
 */
object InventoryValidationUtils {

    private fun normalizeImeiKey(raw: String): String =
        raw.trim().replace(Regex("\\s+"), "").uppercase()

    /**
     * Parses a user-entered IMEI text block (comma, semicolon, pipe, newline, or slash separated)
     * into distinct non-blank IMEI tokens while preserving entry order.
     */
    fun parseImeiInputList(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(Regex("[,;|\\n/]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "-" }
    }

    /**
     * Builds the compact `hn_color_stock_note` payload stored on `public.inventory` so both
     * color-wise quantities AND IMEI numbers stay synchronized across Web and Mobile.
     */
    fun buildInventoryColorStockNote(description: String): String? {
        val raw = description.trim()
        if (raw.isBlank()) return null
        val spec = ProductSpecUtils.parseSpec(raw)
        val hasColorStock = spec.colorStock.isNotEmpty()
        val hasImei = spec.imei.isNotBlank()
        val hasMeta = spec.color.isNotBlank() || spec.ram.isNotBlank() || spec.rom.isNotBlank()
        return when {
            hasColorStock || hasImei -> ProductSpecUtils.encodeDescription(
                brand = spec.brand,
                model = spec.model,
                color = spec.color.ifBlank { spec.colorStock.keys.joinToString(", ") },
                ram = spec.ram,
                rom = spec.rom,
                details = "",
                date = "",
                imei = spec.imei,
                colorStock = spec.colorStock,
                includeRamRom = spec.ram.isNotBlank() || spec.rom.isNotBlank()
            ).ifBlank { raw }
            hasMeta -> raw
            else -> null
        }
    }

    /**
     * Finds any duplicate IMEI across:
     * 1. The candidate list itself
     * 2. Existing IMEIs on the target product (when adding new IMEIs)
     * 3. Other active products in the same business
     */
    fun findDuplicateImeis(
        candidateImeis: List<String>,
        existingSameProductImeis: Map<String, List<String>> = emptyMap(),
        allProducts: List<ProductDto> = emptyList(),
        excludeProductId: String? = null
    ): List<DuplicateImeiHit> {
        val hits = mutableListOf<DuplicateImeiHit>()
        val seenInBatch = mutableSetOf<String>()

        val sameProductLookup = mutableMapOf<String, String>()
        existingSameProductImeis.forEach { (color, list) ->
            list.forEach { im ->
                val key = normalizeImeiKey(im)
                if (key.isNotBlank()) sameProductLookup.putIfAbsent(key, color)
            }
        }

        val otherProductLookup = mutableMapOf<String, Pair<String, String>>()
        allProducts.forEach { prod ->
            if (prod.id == excludeProductId) return@forEach
            if (prod.status.equals("inactive", ignoreCase = true)) return@forEach
            val spec = ProductSpecUtils.parseProductSpec(prod)
            if (spec.imei.isBlank()) return@forEach
            val parsed = ProductSpecUtils.parseColorImeis(spec.imei)
            val cleanName = ProductSpecUtils.stripSpecSuffix(prod.name)
            parsed.forEach { (color, list) ->
                list.forEach { im ->
                    val key = normalizeImeiKey(im)
                    if (key.isNotBlank()) {
                        otherProductLookup.putIfAbsent(key, cleanName to color)
                    }
                }
            }
        }

        candidateImeis.forEach { raw ->
            val key = normalizeImeiKey(raw)
            if (key.isBlank()) return@forEach
            when {
                !seenInBatch.add(key) ->
                    hits += DuplicateImeiHit(imei = raw.trim(), scope = "input")
                key in sameProductLookup ->
                    hits += DuplicateImeiHit(
                        imei = raw.trim(),
                        scope = "same_product",
                        colorLabel = sameProductLookup[key].orEmpty()
                    )
                key in otherProductLookup -> {
                    val (owner, color) = otherProductLookup.getValue(key)
                    hits += DuplicateImeiHit(
                        imei = raw.trim(),
                        scope = "other_product",
                        ownerName = owner,
                        colorLabel = color
                    )
                }
            }
        }
        return hits
    }

    /**
     * Formats a localized user-facing error message for a duplicate IMEI hit.
     */
    fun formatDuplicateImeiError(hit: DuplicateImeiHit, isBn: Boolean): String {
        return when (hit.scope) {
            "input" -> if (isBn) {
                "ডুপ্লিকেট IMEI পাওয়া গেছে: ${hit.imei}। একই IMEI একাধিকবার দেওয়া যাবে না।"
            } else {
                "Duplicate IMEI found: ${hit.imei}. Each IMEI must be unique."
            }
            "same_product" -> {
                val colorInfo = if (hit.colorLabel.isNotBlank()) " (${hit.colorLabel})" else ""
                if (isBn) {
                    "এই IMEI (${hit.imei})$colorInfo ইতিমধ্যে এই পণ্যে যুক্ত আছে।"
                } else {
                    "IMEI ${hit.imei}$colorInfo is already registered for this product."
                }
            }
            else -> {
                val owner = hit.ownerName.ifBlank { if (isBn) "অন্য পণ্য" else "another product" }
                if (isBn) {
                    "এই IMEI (${hit.imei}) ইতিমধ্যে \"$owner\" পণ্যে ব্যবহৃত হয়েছে।"
                } else {
                    "IMEI ${hit.imei} is already assigned to \"$owner\"."
                }
            }
        }
    }

    /**
     * Validates a Product Add/Edit form's IMEIs (per-color + general) for duplicates and count consistency.
     * Returns null when valid, or a localized error message.
     */
    fun validateProductImeis(
        isBn: Boolean,
        colorStockEntries: List<Pair<String, String>>,
        colorImeiValues: Map<String, String>,
        generalImeiInput: String,
        allProducts: List<ProductDto>,
        editingProductId: String?
    ): String? {
        val allEntered = mutableListOf<String>()
        colorStockEntries.forEach { (cName, qtyStr) ->
            val q = (CurrencyFormatter.parseAmount(qtyStr) ?: 0.0).toInt().coerceAtLeast(0)
            val prefix = cName.trim().lowercase()
            val slotImeis = (0 until q)
                .mapNotNull { slot -> colorImeiValues["$prefix#$slot"]?.trim()?.takeIf { it.isNotBlank() } }
            allEntered.addAll(slotImeis)
        }
        val generalList = parseImeiInputList(generalImeiInput)
        // Skip checking raw general list against color slots only if formatted as "Color: ..."
        val plainGeneral = if (generalImeiInput.contains(':')) {
            ProductSpecUtils.parseColorImeis(generalImeiInput).values.flatten()
        } else generalList
        allEntered.addAll(plainGeneral)

        if (allEntered.isEmpty()) return null
        val dupes = findDuplicateImeis(
            candidateImeis = allEntered,
            existingSameProductImeis = emptyMap(),
            allProducts = allProducts,
            excludeProductId = editingProductId
        )
        return dupes.firstOrNull()?.let { formatDuplicateImeiError(it, isBn) }
    }

    /**
     * Builds a display-label-preserving map of color -> mutable list of IMEIs from an encoded string.
     */
    fun parseDisplayColorImeis(rawImei: String): LinkedHashMap<String, MutableList<String>> {
        val out = linkedMapOf<String, MutableList<String>>()
        if (rawImei.isBlank()) return out
        val displayLabels = linkedMapOf<String, String>()
        if (!rawImei.trim().startsWith("{") && !rawImei.trim().startsWith("[")) {
            rawImei.split(Regex("[,;|\\n]+")).forEach { tok ->
                val idx = tok.indexOf(':')
                if (idx > 0) {
                    val lbl = tok.substring(0, idx).trim()
                    if (ProductSpecUtils.isKnownColorToken(lbl)) {
                        displayLabels.putIfAbsent(ProductSpecUtils.canonicalColorAliasKey(lbl), lbl)
                    }
                }
            }
        }
        ProductSpecUtils.parseColorImeis(rawImei).forEach { (canon, list) ->
            val label = if (canon.isBlank()) "" else displayLabels[canon] ?: canon.replaceFirstChar { it.uppercase() }
            out.getOrPut(label) { mutableListOf() }.addAll(list.distinct())
        }
        return out
    }

    /**
     * Plans and validates a color-wise stock adjustment (`stock_in`, `stock_out`, `damaged`, `adjustment`).
     * Reuses the product's existing `description` metadata (`colorStock`, `imei`, `brand`, `model`, `ram`, `rom`).
     */
    fun planColorWiseStockAdjustment(
        product: ProductDto,
        existingColorStock: Map<String, Int>,
        movementType: String,
        selectedColor: String,
        quantityInput: Double,
        targetAdjustmentQty: Int? = null,
        imeisToAdd: List<String> = emptyList(),
        imeisToRemove: List<String> = emptyList(),
        userNote: String = "",
        entryDateKey: String = "",
        modelOverride: String = "",
        ramOverride: String = "",
        romOverride: String = "",
        includeRamRom: Boolean = false,
        allProducts: List<ProductDto> = emptyList(),
        isBn: Boolean = true
    ): StockValidationResult {
        val normType = movementType.trim().lowercase()
        val existingSpec = ProductSpecUtils.parseProductSpec(product)
        val cleanColor = selectedColor.trim()
        val prevTotal = product.stockQuantity.coerceAtLeast(0.0)

        val updatedColorStock = linkedMapOf<String, Int>()
        existingColorStock.forEach { (k, v) -> updatedColorStock[k] = v.coerceAtLeast(0) }
        val updatedColorImeis = parseDisplayColorImeis(existingSpec.imei)

        fun findCanonicalKeyIn(map: Map<String, *>, color: String): String? {
            if (color.isBlank()) return null
            val alias = ProductSpecUtils.canonicalColorAliasKey(color)
            return map.keys.firstOrNull { ProductSpecUtils.canonicalColorAliasKey(it) == alias }
        }

        val existingColorKey = findCanonicalKeyIn(updatedColorStock, cleanColor)
        val resolvedColorKey = existingColorKey ?: cleanColor
        val prevColorQty = if (cleanColor.isNotBlank()) updatedColorStock[resolvedColorKey] else null

        val cleanImeisToAdd = imeisToAdd.map { it.trim() }.filter { it.isNotBlank() && it != "-" }
        val cleanImeisToRemove = imeisToRemove.map { it.trim() }.filter { it.isNotBlank() && it != "-" }

        val delta: Double
        val newColorQty: Int?
        val newTotal: Double

        when (normType) {
            "stock_in" -> {
                if (quantityInput <= 0.0) {
                    return StockValidationResult.Invalid(
                        if (isBn) "সঠিক পরিমাণ (০ এর বেশি) লিখুন।" else "Please enter a valid quantity (> 0)."
                    )
                }
                if (cleanImeisToAdd.size > quantityInput.toInt() && quantityInput % 1.0 == 0.0) {
                    return StockValidationResult.Invalid(
                        if (isBn) "IMEI সংখ্যা স্টক ইন পরিমাণের (${quantityInput.toInt()}) বেশি হতে পারবে না।"
                        else "IMEI count (${cleanImeisToAdd.size}) cannot exceed stock-in quantity (${quantityInput.toInt()})."
                    )
                }
                if (cleanImeisToAdd.isNotEmpty()) {
                    val dupes = findDuplicateImeis(
                        candidateImeis = cleanImeisToAdd,
                        existingSameProductImeis = updatedColorImeis,
                        allProducts = allProducts,
                        excludeProductId = product.id
                    )
                    dupes.firstOrNull()?.let {
                        return StockValidationResult.Invalid(formatDuplicateImeiError(it, isBn))
                    }
                }
                delta = quantityInput
                if (resolvedColorKey.isNotBlank()) {
                    val nextC = (prevColorQty ?: 0) + quantityInput.toInt()
                    updatedColorStock[resolvedColorKey] = nextC
                    newColorQty = nextC
                    if (cleanImeisToAdd.isNotEmpty()) {
                        val imKey = findCanonicalKeyIn(updatedColorImeis, resolvedColorKey) ?: resolvedColorKey
                        val bucket = updatedColorImeis.getOrPut(imKey) { mutableListOf() }
                        cleanImeisToAdd.forEach { if (it !in bucket) bucket.add(it) }
                    }
                } else {
                    newColorQty = null
                    if (cleanImeisToAdd.isNotEmpty()) {
                        val bucket = updatedColorImeis.getOrPut("") { mutableListOf() }
                        cleanImeisToAdd.forEach { if (it !in bucket) bucket.add(it) }
                    }
                }
                newTotal = if (updatedColorStock.isNotEmpty() && resolvedColorKey.isNotBlank()) {
                    val sum = updatedColorStock.values.sum().toDouble()
                    if (sum >= prevTotal + delta - 0.001) sum else prevTotal + delta
                } else {
                    prevTotal + delta
                }
            }

            "stock_out", "damaged" -> {
                if (quantityInput <= 0.0) {
                    return StockValidationResult.Invalid(
                        if (isBn) "সঠিক পরিমাণ (০ এর বেশি) লিখুন।" else "Please enter a valid quantity (> 0)."
                    )
                }
                if (quantityInput > prevTotal + 0.0001) {
                    return StockValidationResult.Invalid(
                        if (isBn) "মোট স্টক আছে ${prevTotal.toInt()} পিস। এর বেশি কমানো যাবে না।"
                        else "Only ${prevTotal.toInt()} unit(s) available in stock. Cannot deduct ${quantityInput.toInt()}."
                    )
                }
                if (resolvedColorKey.isNotBlank()) {
                    if (updatedColorStock.isNotEmpty() && existingColorKey == null) {
                        return StockValidationResult.Invalid(
                            if (isBn) "এই কালারটি ($resolvedColorKey) এই পণ্যে যুক্ত নেই।"
                            else "Color \"$resolvedColorKey\" is not mapped to this product."
                        )
                    }
                    val availColor = prevColorQty ?: prevTotal.toInt()
                    if (quantityInput.toInt() > availColor) {
                        return StockValidationResult.Invalid(
                            if (isBn) "$resolvedColorKey কালারে স্টক আছে মাত্র $availColor পিস।"
                            else "Only $availColor unit(s) available for color $resolvedColorKey."
                        )
                    }
                    if (cleanImeisToRemove.size > quantityInput.toInt()) {
                        return StockValidationResult.Invalid(
                            if (isBn) "বাছাইকৃত IMEI সংখ্যা পরিমাণের (${quantityInput.toInt()}) বেশি হতে পারবে না।"
                            else "Selected IMEIs (${cleanImeisToRemove.size}) cannot exceed deducted quantity (${quantityInput.toInt()})."
                        )
                    }
                    val nextC = (availColor - quantityInput.toInt()).coerceAtLeast(0)
                    updatedColorStock[resolvedColorKey] = nextC
                    newColorQty = nextC
                } else {
                    if (cleanImeisToRemove.size > quantityInput.toInt()) {
                        return StockValidationResult.Invalid(
                            if (isBn) "বাছাইকৃত IMEI সংখ্যা পরিমাণের (${quantityInput.toInt()}) বেশি হতে পারবে না।"
                            else "Selected IMEIs (${cleanImeisToRemove.size}) cannot exceed deducted quantity (${quantityInput.toInt()})."
                        )
                    }
                    newColorQty = null
                }
                if (cleanImeisToRemove.isNotEmpty()) {
                    val removeSet = cleanImeisToRemove.map { normalizeImeiKey(it) }.toSet()
                    updatedColorImeis.values.forEach { list ->
                        list.removeAll { normalizeImeiKey(it) in removeSet }
                    }
                    updatedColorImeis.entries.removeAll { it.value.isEmpty() }
                }
                delta = -quantityInput
                newTotal = (prevTotal - quantityInput).coerceAtLeast(0.0)
            }

            "adjustment" -> {
                val targetQty = targetAdjustmentQty ?: quantityInput.toInt()
                if (targetQty < 0) {
                    return StockValidationResult.Invalid(
                        if (isBn) "সমন্বয়কৃত স্টক ০ বা তার বেশি হতে হবে।" else "Adjusted quantity must be 0 or greater."
                    )
                }
                if (cleanImeisToAdd.isNotEmpty()) {
                    val dupes = findDuplicateImeis(
                        candidateImeis = cleanImeisToAdd,
                        existingSameProductImeis = updatedColorImeis,
                        allProducts = allProducts,
                        excludeProductId = product.id
                    )
                    dupes.firstOrNull()?.let {
                        return StockValidationResult.Invalid(formatDuplicateImeiError(it, isBn))
                    }
                }
                if (resolvedColorKey.isNotBlank()) {
                    val oldC = prevColorQty ?: 0
                    val diff = targetQty - oldC
                    updatedColorStock[resolvedColorKey] = targetQty
                    newColorQty = targetQty
                    delta = diff.toDouble()
                    newTotal = updatedColorStock.values.sum().toDouble()
                    if (cleanImeisToAdd.isNotEmpty()) {
                        val imKey = findCanonicalKeyIn(updatedColorImeis, resolvedColorKey) ?: resolvedColorKey
                        val bucket = updatedColorImeis.getOrPut(imKey) { mutableListOf() }
                        cleanImeisToAdd.forEach { if (it !in bucket) bucket.add(it) }
                    }
                    if (cleanImeisToRemove.isNotEmpty()) {
                        val removeSet = cleanImeisToRemove.map { normalizeImeiKey(it) }.toSet()
                        updatedColorImeis.values.forEach { list ->
                            list.removeAll { normalizeImeiKey(it) in removeSet }
                        }
                        updatedColorImeis.entries.removeAll { it.value.isEmpty() }
                    }
                    val colorImeiCount = ProductSpecUtils.findColorImeis(resolvedColorKey, updatedColorImeis.mapKeys {
                        ProductSpecUtils.canonicalColorAliasKey(it.key)
                    }).size
                    if (colorImeiCount > targetQty) {
                        return StockValidationResult.Invalid(
                            if (isBn) "$resolvedColorKey কালারে $colorImeiCount টি IMEI আছে; আগে অতিরিক্ত IMEI বাদ দিন অথবা স্টক কমপক্ষে $colorImeiCount করুন।"
                            else "$resolvedColorKey has $colorImeiCount IMEIs; remove extra IMEIs or set stock >= $colorImeiCount."
                        )
                    }
                } else {
                    newColorQty = null
                    delta = targetQty.toDouble() - prevTotal
                    newTotal = targetQty.toDouble()
                }
            }

            else -> return StockValidationResult.Invalid(
                if (isBn) "অকার্যকর স্টক অপারেশন।" else "Invalid stock operation."
            )
        }

        val mergedColorStr = ProductSpecUtils.mergeDistinctColors(
            existingSpec.color,
            updatedColorStock.keys.joinToString(", ")
        )
        val updatedImeiStr = ProductSpecUtils.encodeColorImeisMap(updatedColorImeis)
        val resolvedModel = modelOverride.trim().ifBlank { existingSpec.model.ifBlank { ProductSpecUtils.stripSpecSuffix(product.name) } }
        val resolvedRam = if (includeRamRom) ramOverride.trim().ifBlank { existingSpec.ram } else existingSpec.ram
        val resolvedRom = if (includeRamRom) romOverride.trim().ifBlank { existingSpec.rom } else existingSpec.rom

        val updatedProductDescription = ProductSpecUtils.encodeDescription(
            brand = existingSpec.brand,
            model = resolvedModel,
            color = mergedColorStr,
            ram = resolvedRam,
            rom = resolvedRom,
            details = existingSpec.details,
            date = existingSpec.date.ifBlank { entryDateKey },
            imei = updatedImeiStr,
            colorStock = updatedColorStock,
            includeRamRom = includeRamRom || resolvedRam.isNotBlank() || resolvedRom.isNotBlank()
        )

        val deltaImeiEncoded = when {
            cleanImeisToAdd.isNotEmpty() -> {
                if (resolvedColorKey.isNotBlank()) "$resolvedColorKey: ${cleanImeisToAdd.joinToString(", ")}"
                else cleanImeisToAdd.joinToString(", ")
            }
            cleanImeisToRemove.isNotEmpty() -> {
                if (resolvedColorKey.isNotBlank()) "$resolvedColorKey: ${cleanImeisToRemove.joinToString(", ")}"
                else cleanImeisToRemove.joinToString(", ")
            }
            else -> ""
        }
        val movementNote = ProductSpecUtils.encodeDescription(
            brand = existingSpec.brand,
            model = resolvedModel,
            color = resolvedColorKey,
            ram = if (includeRamRom) resolvedRam else "",
            rom = if (includeRamRom) resolvedRom else "",
            details = userNote.trim().ifBlank {
                when (normType) {
                    "stock_in" -> if (isBn) "স্টক ইন" else "Stock In"
                    "stock_out" -> if (isBn) "স্টক আউট" else "Stock Out"
                    "damaged" -> if (isBn) "নষ্ট/ক্ষতি" else "Damaged"
                    else -> if (isBn) "স্টক সমন্বয়" else "Stock Adjustment"
                }
            },
            date = entryDateKey,
            imei = deltaImeiEncoded,
            colorStock = if (normType == "stock_in" && resolvedColorKey.isNotBlank()) {
                mapOf(resolvedColorKey to abs(delta).toInt())
            } else {
                emptyMap()
            },
            includeRamRom = includeRamRom
        )

        return StockValidationResult.Valid(
            StockAdjustmentPlan(
                productId = product.id,
                movementType = normType,
                quantityDelta = delta,
                previousTotalStock = prevTotal,
                newTotalStock = newTotal,
                selectedColor = resolvedColorKey,
                previousColorQty = prevColorQty,
                newColorQty = newColorQty,
                updatedColorStock = updatedColorStock,
                updatedColorImeis = updatedColorImeis,
                updatedProductDescription = updatedProductDescription,
                movementNote = movementNote,
                addedImeis = cleanImeisToAdd,
                removedImeis = cleanImeisToRemove
            )
        )
    }
}
