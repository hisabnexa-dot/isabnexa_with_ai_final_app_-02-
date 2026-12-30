package com.example.core.util

import com.example.core.model.BusinessDto
import com.example.core.model.InvoiceDto
import com.example.core.model.InvoiceLineItemDto
import com.example.core.model.ProductDto
import com.example.core.model.PurchaseDto
import com.example.core.model.SaleDto
import com.example.core.model.SaleItemDto
import com.example.core.model.StockMovementDto

/**
 * Shared helpers to keep sales invoice lists and counts consistent across
 * Dashboard, Invoices, POS daily banner, Cash Ledger, and Sales Report —
 * including Web sales and Web manual sales whose `items_snapshot` or
 * `sale_items` may carry generic labels or store real name/color/IMEI in notes.
 */
object InvoiceSyncUtils {

    private const val SYSTEM_MANUAL_SALE_SKU = "HN-SYS-MANUAL-SALE"
    private const val LEGACY_MANUAL_SALE_SKU = "HN-MANUAL-SALE"

    private val GENERIC_PRODUCT_NAMES = setOf(
        "item", "items", "product", "products", "পণ্য", "unknown", "custom item",
        "custom product", "custom sale", "hand sale", "direct sale", "walk-in sale",
        "cash sale", "manual item", "manual product", "general", "n/a", "na", "none",
        "null", "undefined", "-", "—",
        "sale", "বিক্রি", "বিক্রয়", "বিক্রয়", "invoice",
        "manual sale", "manual sale entry", "manual sale stock", "manual entry", "manual stock",
        "manual cash sale", "hn-manual-sale", "hn-sys-manual-sale",
        "ম্যানুয়াল বিক্রি", "ম্যানুয়াল বিক্রি", "ম্যানুয়াল বিক্রয়", "ম্যানুয়াল বিক্রয়",
        "ম্যানুয়াল সেল", "ম্যানুয়াল সেল",
        "হাতে বিক্রি", "হাত বিক্রি", "হাতে যোগ", "হাতে যোগ বিক্রি",
        "হাতে বিক্রি যোগ", "হাতে যোগ করা বিক্রি",
        "walk-in", "walk-in customer", "cash", "bank", "bkash", "nagad", "rocket", "mixed"
    )

    private val GENERIC_PREFIXES = listOf(
        "sale (", "sale(", "বিক্রি (", "বিক্রি(", "বিক্রয় (", "বিক্রয়(",
        "বিক্রয় (", "বিক্রয়(", "বিক্রয় বিল (", "বিক্রি বিল (", "বিক্রয় বিল (",
        "invoice ", "inv-"
    )

    private val MANUAL_PREFIX_REGEX = Regex(
        "(?i)^\\s*(?:manual\\s*sale\\s*(?:purchase|invoice|stock|entry)?|manual\\s*(?:entry|item|product)|custom\\s*sale|hand\\s*sale|ম্যানু[য়য]াল\\s*(?:বিক্রি|বিক্রয়|বিক্রয়|সেল|এন্ট্রি)?|হাতে\\s*(?:যোগ\\s*করা\\s*)?বিক্রি(?:\\s*যোগ)?|হাত\\s*বিক্রি)\\s*(?:[A-Z]{2,5}-[A-Z0-9-]+)?\\s*[:\\-|•—]*\\s*"
    )

    private val DOC_PREFIX_REGEX = Regex(
        "(?i)^\\s*(?:purchase\\s*invoice|sale\\s*invoice|invoice|purchase|note|notes)\\s*(?:[A-Z]{2,5}-[A-Z0-9-]+)?\\s*[:\\-|•—]+\\s*"
    )

    private val PRODUCT_VALUE_PREFIX_REGEX = Regex(
        "(?i)^(?:product(?:\\s*name)?|item(?:\\s*name)?|custom\\s*name|name|পণ্য(?:\\s*নাম)?|পণ্যের\\s*নাম|প্রোডাক্ট(?:\\s*নাম)?)\\s*[:=]\\s*(.+)$"
    )

    private val META_KEY_PREFIX_REGEX = Regex(
        "^(?:color|colour|colorstock|ram|rom|storage|imei|emei|serial|serial_number|brand|company|model|date|details|detail|note|notes|supplier|source|payment|method|paid|due|total|price|rate|discount|vat|qty|quantity|customer|phone|কাস্টমার|কালার|রঙ|রং|র‍্যাম|র্যাম|রম|স্টোরেজ|ব্র্যান্ড|মডেল|তারিখ|পরিশোধ|জমা|বাকি|মোট|দাম|মূল্য|পরিমাণ|আইএমইআই|ইএমআই|সিরিয়াল|সিরিয়াল)\\s*[:=]",
        RegexOption.IGNORE_CASE
    )

    private val INVOICE_OR_PURCHASE_CODE_REGEX = Regex(
        "^(?:HN|INV|PUR|STK|RCP|MS|SKU)-[A-Z0-9-]+$",
        RegexOption.IGNORE_CASE
    )

    private val BARE_IMEI_REGEX = Regex("(?<!\\d)\\d{15}(?!\\d)")

    private fun normalizedKey(raw: String?): String = raw.orEmpty().trim().lowercase()

    fun isManualSaleCarrierSku(sku: String?): Boolean {
        val clean = sku.orEmpty().trim()
        return clean.equals(SYSTEM_MANUAL_SALE_SKU, ignoreCase = true) ||
            clean.equals(LEGACY_MANUAL_SALE_SKU, ignoreCase = true) ||
            clean.startsWith("MS-", ignoreCase = true)
    }

    /**
     * Returns true when a product record is a hidden carrier/helper created solely
     * to satisfy manual-sale accounting or Supabase RPC constraints. These records
     * must NEVER be displayed in the Stock list, POS catalog, or Stock counts.
     */
    fun isHiddenManualSaleProduct(product: ProductDto): Boolean {
        val sku = product.sku.trim()
        if (isManualSaleCarrierSku(sku)) return true
        if (product.status.equals("inactive", ignoreCase = true)) return true
        if (product.barcode.equals("HN-MS-000", ignoreCase = true)) return true
        if (product.qrCode.startsWith("HN-MS-", ignoreCase = true)) return true
        if (product.description.contains("Manual Sale Entry", ignoreCase = true) && product.stockQuantity <= 0.0) return true
        if (product.description.contains("System manual sale carrier", ignoreCase = true)) return true
        if (product.name.trim().equals("Manual Sale Entry", ignoreCase = true) && product.stockQuantity <= 0.0) return true
        return false
    }

    /**
     * Returns true when a product name is blank or a generic placeholder that should be
     * replaced by the real sold product name from `custom_name`, `sale_items`, `products`,
     * `sales.notes`, `stock_movements.note`, or `purchases.notes`.
     */
    fun isGenericProductName(raw: String?): Boolean {
        val clean = raw.orEmpty().trim()
        if (clean.isBlank()) return true
        val stripped = ProductSpecUtils.stripSpecSuffix(clean).trim().ifBlank { clean }
        val lower = stripped.lowercase()
        if (lower in GENERIC_PRODUCT_NAMES) return true
        if (GENERIC_PREFIXES.any { lower.startsWith(it) }) return true
        if (INVOICE_OR_PURCHASE_CODE_REGEX.matches(stripped)) return true
        // Strip leading manual-sale label only if nothing meaningful remains
        val withoutManual = stripManualSalePrefix(stripped)
        if (withoutManual != stripped) {
            val wLower = withoutManual.lowercase()
            if (wLower.isBlank() || wLower in GENERIC_PRODUCT_NAMES || META_KEY_PREFIX_REGEX.containsMatchIn(withoutManual)) {
                return true
            }
        }
        return false
    }

    /**
     * Returns true when text indicates a manual sale entry (English or Bengali).
     */
    fun isManualSaleText(raw: String?): Boolean {
        val lower = raw.orEmpty().trim().lowercase()
        if (lower.isEmpty()) return false
        return lower.contains("manual sale") ||
            lower.contains("manual_sale") ||
            lower.contains("manual-sale") ||
            lower.contains("manual entry") ||
            lower.contains("manual item") ||
            lower.contains("manual product") ||
            lower.contains("custom sale") ||
            lower.contains("hand sale") ||
            lower.contains("hn-manual-sale") ||
            lower.contains("hn-sys-manual-sale") ||
            lower.contains("ম্যানুয়াল") ||
            lower.contains("ম্যানুয়াল") ||
            lower.contains("হাতে বিক্রি") ||
            lower.contains("হাতে যোগ করা বিক্রি") ||
            lower.contains("হাতে যোগ বিক্রি") ||
            lower.contains("হাত বিক্রি")
    }

    /**
     * Canonical manual-sale detector across all sales invoice screens.
     */
    fun isManualSale(
        invoice: InvoiceDto,
        linkedSale: SaleDto? = null,
        saleItems: List<SaleItemDto> = emptyList(),
        stockMovements: List<StockMovementDto> = emptyList()
    ): Boolean {
        if (invoice.itemsSnapshot.any { line ->
                line.isManual == true ||
                    isManualSaleCarrierSku(line.sku) ||
                    isManualSaleText(line.productName) ||
                    isManualSaleText(line.customName) ||
                    isManualSaleText(line.notes)
            }
        ) return true
        if (linkedSale != null && (
                isManualSaleText(linkedSale.notes) ||
                    linkedSale.notes.contains("hn-manual-sale", ignoreCase = true)
                )
        ) return true
        if (saleItems.any { si ->
                isManualSaleCarrierSku(si.sku) ||
                    isManualSaleText(si.productName) ||
                    isManualSaleText(si.customName) ||
                    isManualSaleText(si.notes)
            }
        ) return true
        val invNo = invoice.invoiceNumber.trim().ifBlank { linkedSale?.invoiceNumber.orEmpty().trim() }
        if (invNo.isNotBlank() && stockMovements.any { mv ->
                mv.note.contains(invNo, ignoreCase = true) && isManualSaleText(mv.note)
            }
        ) return true
        return false
    }

    /**
     * Removes a leading manual-sale / document prefix (e.g. "হাতে যোগ করা বিক্রি | ",
     * "Manual Sale Invoice HN-123 - ") while preserving the real product name & specs.
     */
    fun stripManualSalePrefix(raw: String?): String {
        val text = raw.orEmpty().trim()
        if (text.isBlank()) return ""
        var cleaned = text
        repeat(2) {
            cleaned = cleaned
                .replace(MANUAL_PREFIX_REGEX, "")
                .replace(DOC_PREFIX_REGEX, "")
                .trim()
        }
        PRODUCT_VALUE_PREFIX_REGEX.matchEntire(cleaned)?.let { m ->
            cleaned = m.groupValues[1].trim()
        }
        return cleaned.trim('-', ':', '•', '—', '|', ' ')
    }

    private fun extractFirstBareImei(raw: String?): String {
        val text = raw.orEmpty()
        if (text.isBlank()) return ""
        return BARE_IMEI_REGEX.find(text)?.value.orEmpty()
    }

    private fun parseSpecWithBareImei(raw: String?): ProductSpecMeta {
        val text = raw.orEmpty().trim()
        if (text.isBlank()) return ProductSpecMeta()
        val parsed = ProductSpecUtils.parseSpec(text)
        if (parsed.imei.isNotBlank()) return parsed
        val bareImei = extractFirstBareImei(text)
        return if (bareImei.isNotBlank()) parsed.copy(imei = bareImei) else parsed
    }

    private fun filterImeiForSoldColor(rawImei: String, soldColor: String, soldQtyInt: Int): String {
        val trimmed = rawImei.trim().trim('"', '\'', '(', ')', '[', ']')
        if (trimmed.isBlank()) return ""
        val imeiMap = ProductSpecUtils.parseColorImeis(trimmed)
        return when {
            imeiMap.isEmpty() -> trimmed
            soldColor.isNotBlank() -> {
                val colorMatched = ProductSpecUtils.findColorImeis(soldColor, imeiMap)
                when {
                    colorMatched.isNotEmpty() -> colorMatched.take(soldQtyInt).joinToString(", ")
                    imeiMap.keys.all { it.isBlank() } -> {
                        ProductSpecUtils.findUnassignedImeis(imeiMap).take(soldQtyInt).joinToString(", ")
                    }
                    else -> ""
                }
            }
            imeiMap.keys.all { it.isBlank() } -> {
                ProductSpecUtils.findUnassignedImeis(imeiMap).take(soldQtyInt).joinToString(", ")
            }
            else -> ""
        }
    }

    /**
     * Extracts a human-readable product name (preserving inline specs when available)
     * from a free-text note such as:
     * - `"Manual Sale | Samsung Galaxy A15 (Black, 8/128GB)"`
     * - `"হাতে যোগ করা বিক্রি | iPhone 15 Pro | Color: Black | IMEI: 356938035643809"`
     * - `"হাতে বিক্রি\nপণ্য: Redmi Note 13\nকালার: Blue\nআইএমইআই: 356938035643809"`
     */
    fun extractProductNameFromNote(
        rawNote: String?,
        invoiceNumber: String = "",
        purchaseNumber: String = ""
    ): String {
        val text = rawNote.orEmpty().trim()
        if (text.isBlank()) return ""
        var cleaned = stripManualSalePrefix(text)
        if (invoiceNumber.isNotBlank()) {
            cleaned = cleaned.replace(invoiceNumber, "", ignoreCase = true)
        }
        if (purchaseNumber.isNotBlank()) {
            cleaned = cleaned.replace(purchaseNumber, "", ignoreCase = true)
        }
        val segments = cleaned.split(Regex("[|\\n\\r;]+"))
            .map { it.trim().trim('-', ':', '•', '—', ' ') }
            .filter { it.isNotBlank() }

        // Prefer explicit "Product:" / "পণ্য:" labeled value when present
        val explicitProdName = segments.firstNotNullOfOrNull { seg ->
            PRODUCT_VALUE_PREFIX_REGEX.matchEntire(seg)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotBlank() && !isGenericProductName(it) }
        }

        val candidateRaw = explicitProdName ?: segments.firstOrNull { seg ->
            val strippedSeg = stripManualSalePrefix(seg)
            strippedSeg.isNotBlank() &&
                !META_KEY_PREFIX_REGEX.containsMatchIn(strippedSeg) &&
                !isGenericProductName(strippedSeg) &&
                !INVOICE_OR_PURCHASE_CODE_REGEX.matches(strippedSeg) &&
                !BARE_IMEI_REGEX.matches(strippedSeg) &&
                !strippedSeg.equals("Manual Sale Stock", ignoreCase = true)
        }?.let { stripManualSalePrefix(it) }.orEmpty()

        // Also handle single-line "হাতে বিক্রি - Samsung A15, Black, IMEI: 123..." format
        val candidateBase = candidateRaw
            .split(Regex("\\s+-\\s+"))
            .firstOrNull { part ->
                val p = part.trim()
                p.isNotBlank() && !META_KEY_PREFIX_REGEX.containsMatchIn(p) && !isGenericProductName(p)
            }
            ?.trim()
            ?: candidateRaw.trim()

        if (candidateBase.isBlank() || isGenericProductName(candidateBase)) return ""

        val baseSpec = parseSpecWithBareImei(candidateBase)
        val fullSpec = parseSpecWithBareImei(text)
        val mergedColor = baseSpec.color.ifBlank { fullSpec.color }
            .split(",", "/", "|", ";")
            .firstOrNull { it.isNotBlank() && !ProductSpecUtils.isSpecNoiseColorLabel(it) }
            ?.trim()
            .orEmpty()
        val mergedRam = baseSpec.ram.ifBlank { fullSpec.ram }
        val mergedRom = baseSpec.rom.ifBlank { fullSpec.rom }
        val mergedImei = filterImeiForSoldColor(
            rawImei = baseSpec.imei.ifBlank { fullSpec.imei },
            soldColor = mergedColor,
            soldQtyInt = 1
        )
        return ProductSpecUtils.formatLineNameWithSpecs(
            baseName = ProductSpecUtils.stripSpecSuffix(candidateBase).ifBlank { candidateBase },
            color = mergedColor,
            ram = mergedRam,
            rom = mergedRom,
            includeRamRom = mergedRam.isNotBlank() || mergedRom.isNotBlank(),
            imei = mergedImei
        )
    }

    private fun findRelatedNoteTexts(
        saleNotes: String,
        invoiceNumber: String,
        saleDateKey: String,
        stockMovements: List<StockMovementDto>,
        purchases: List<PurchaseDto>
    ): List<String> = buildList {
        if (saleNotes.isNotBlank()) add(saleNotes)
        if (invoiceNumber.isNotBlank()) {
            stockMovements.forEach { mv ->
                if (mv.note.isNotBlank() && mv.note.contains(invoiceNumber, ignoreCase = true)) {
                    add(mv.note)
                }
            }
            purchases.forEach { pur ->
                if (pur.notes.isNotBlank() && pur.notes.contains(invoiceNumber, ignoreCase = true)) {
                    add(pur.notes)
                }
            }
        }
        if (saleDateKey.isNotBlank()) {
            stockMovements.forEach { mv ->
                if (mv.note.isNotBlank() &&
                    DateUtils.localDateKey(mv.createdAt) == saleDateKey &&
                    isManualSaleText(mv.note) &&
                    (invoiceNumber.isBlank() || mv.note.contains(invoiceNumber, ignoreCase = true))
                ) {
                    if (mv.note !in this) add(mv.note)
                }
            }
        }
    }

    /**
     * Resolves the best non-generic product name for an invoice/sale line using:
     * 1. Line's own name (or stripped manual prefix if it contains a real product name)
     * 2. Linked non-carrier product name (if `productId` matches)
     * 3. `saleNotes`
     * 4. Matching `stock_movements` notes (by invoice number or product/date)
     * 5. Matching `purchases` notes (by invoice number or manual-sale date)
     */
    fun resolveLineProductName(
        rawName: String,
        productId: String = "",
        sku: String = "",
        productById: Map<String, ProductDto> = emptyMap(),
        saleNotes: String = "",
        invoiceNumber: String = "",
        saleDateKey: String = "",
        stockMovements: List<StockMovementDto> = emptyList(),
        purchases: List<PurchaseDto> = emptyList(),
        fallbackLabel: String = ""
    ): String {
        val trimmedRaw = rawName.trim()
        if (!isGenericProductName(trimmedRaw)) {
            val extractedFromRaw = if (isManualSaleText(trimmedRaw)) {
                extractProductNameFromNote(trimmedRaw, invoiceNumber = invoiceNumber)
            } else ""
            return extractedFromRaw.ifBlank { trimmedRaw }
        }

        val matchedProd = productId.takeIf { it.isNotBlank() }?.let { productById[it] }
        if (matchedProd != null &&
            !isManualSaleCarrierSku(matchedProd.sku) &&
            !isManualSaleCarrierSku(sku) &&
            !isGenericProductName(matchedProd.name)
        ) {
            return matchedProd.name
        }

        val fromSaleNote = extractProductNameFromNote(saleNotes, invoiceNumber = invoiceNumber)
        if (fromSaleNote.isNotBlank() && !isGenericProductName(fromSaleNote)) return fromSaleNote

        if (invoiceNumber.isNotBlank()) {
            val mvMatch = stockMovements.firstOrNull { mv ->
                mv.note.contains(invoiceNumber, ignoreCase = true) &&
                    extractProductNameFromNote(mv.note, invoiceNumber = invoiceNumber).isNotBlank()
            }
            if (mvMatch != null) {
                val fromMv = extractProductNameFromNote(mvMatch.note, invoiceNumber = invoiceNumber)
                if (fromMv.isNotBlank() && !isGenericProductName(fromMv)) return fromMv
            }
            val purMatch = purchases.firstOrNull { pur ->
                pur.notes.contains(invoiceNumber, ignoreCase = true) &&
                    extractProductNameFromNote(pur.notes, invoiceNumber = invoiceNumber, purchaseNumber = pur.purchaseNumber).isNotBlank()
            }
            if (purMatch != null) {
                val fromPur = extractProductNameFromNote(purMatch.notes, invoiceNumber = invoiceNumber, purchaseNumber = purMatch.purchaseNumber)
                if (fromPur.isNotBlank() && !isGenericProductName(fromPur)) return fromPur
            }
        }

        if (saleDateKey.isNotBlank()) {
            val carrierMvMatch = stockMovements.firstOrNull { mv ->
                DateUtils.localDateKey(mv.createdAt) == saleDateKey &&
                    isManualSaleText(mv.note) &&
                    extractProductNameFromNote(mv.note, invoiceNumber = invoiceNumber).isNotBlank() &&
                    (invoiceNumber.isBlank() || mv.note.contains(invoiceNumber, ignoreCase = true))
            }
            if (carrierMvMatch != null) {
                val fromMv = extractProductNameFromNote(carrierMvMatch.note, invoiceNumber = invoiceNumber)
                if (fromMv.isNotBlank() && !isGenericProductName(fromMv)) return fromMv
            }
        }

        return if (trimmedRaw.isNotBlank() && !trimmedRaw.equals("হাতে যোগ করা বিক্রি", ignoreCase = true)) {
            trimmedRaw
        } else {
            fallbackLabel
        }
    }

    /**
     * Enriches a single invoice line by merging real product name, single sold color,
     * RAM/ROM, and matching-color IMEI from line fields, `sale_items`, `sales.notes`,
     * `stock_movements.note`, and `purchases.notes` — even when `matchedSaleItem != null`.
     */
    fun enrichInvoiceLine(
        line: InvoiceLineItemDto,
        matchedSaleItem: SaleItemDto? = null,
        linkedSale: SaleDto? = null,
        productById: Map<String, ProductDto> = emptyMap(),
        invoiceNumber: String = "",
        saleDateKey: String = "",
        stockMovements: List<StockMovementDto> = emptyList(),
        purchases: List<PurchaseDto> = emptyList(),
        isBn: Boolean = true
    ): InvoiceLineItemDto {
        val defaultManualLabel = if (isBn) "ম্যানুয়াল বিক্রি" else "Manual Sale"
        val defaultItemLabel = if (isBn) "পণ্য" else "Item"

        val isManualLine = line.isManual == true ||
            isManualSaleCarrierSku(line.sku) ||
            isManualSaleCarrierSku(matchedSaleItem?.sku) ||
            isManualSaleText(line.productName) ||
            isManualSaleText(line.customName) ||
            isManualSaleText(matchedSaleItem?.productName) ||
            isManualSaleText(matchedSaleItem?.customName) ||
            isManualSaleText(linkedSale?.notes)

        val candidateRawName = listOfNotNull(
            line.customName?.takeIf { !isGenericProductName(it) },
            line.productName.takeIf { !isGenericProductName(it) },
            matchedSaleItem?.customName?.takeIf { !isGenericProductName(it) },
            matchedSaleItem?.productName?.takeIf { !isGenericProductName(it) }
        ).firstOrNull()
            ?: matchedSaleItem?.customName?.takeIf { it.isNotBlank() }
            ?: matchedSaleItem?.productName?.takeIf { it.isNotBlank() }
            ?: line.customName?.takeIf { it.isNotBlank() }
            ?: line.productName

        val resolvedName = resolveLineProductName(
            rawName = candidateRawName,
            productId = matchedSaleItem?.productId.orEmpty(),
            sku = line.sku.orEmpty().ifBlank { matchedSaleItem?.sku.orEmpty() },
            productById = productById,
            saleNotes = linkedSale?.notes.orEmpty(),
            invoiceNumber = invoiceNumber,
            saleDateKey = saleDateKey,
            stockMovements = stockMovements,
            purchases = purchases,
            fallbackLabel = if (isManualLine) defaultManualLabel else defaultItemLabel
        )

        val soldQtyInt = line.quantity.toInt().coerceAtLeast(1)
        val lineSpec = parseSpecWithBareImei(line.productName)
        val lineNotesSpec = parseSpecWithBareImei(line.notes)
        val lineDetailsSpec = parseSpecWithBareImei(line.details)
        val lineVariantSpec = parseSpecWithBareImei(line.variant)
        val siSpec = parseSpecWithBareImei(matchedSaleItem?.productName)
        val siNotesSpec = parseSpecWithBareImei(matchedSaleItem?.notes)
        val siDetailsSpec = parseSpecWithBareImei(matchedSaleItem?.details)
        val siVariantSpec = parseSpecWithBareImei(matchedSaleItem?.variant)
        val relatedNoteSpecs = findRelatedNoteTexts(
            saleNotes = linkedSale?.notes.orEmpty(),
            invoiceNumber = invoiceNumber,
            saleDateKey = saleDateKey,
            stockMovements = stockMovements,
            purchases = purchases
        ).map { parseSpecWithBareImei(it) }

        val matchedCatalogProd: ProductDto? = run {
            val byId = matchedSaleItem?.productId?.takeIf { it.isNotBlank() }?.let { productById[it] }
            if (byId != null && !isManualSaleCarrierSku(byId.sku)) return@run byId
            val cleanBaseForMatch = stripManualSalePrefix(
                ProductSpecUtils.stripSpecSuffix(resolvedName).ifBlank { resolvedName }
            ).trim()
            if (cleanBaseForMatch.isBlank() || isGenericProductName(cleanBaseForMatch)) return@run null
            val byName = productById.values.filter { prod ->
                !isManualSaleCarrierSku(prod.sku) &&
                    ProductSpecUtils.stripSpecSuffix(prod.name).trim().equals(cleanBaseForMatch, ignoreCase = true)
            }
            if (byName.size == 1) byName.first() else null
        }
        val prodSpec = matchedCatalogProd?.let { ProductSpecUtils.parseProductSpec(it) }
        val prodColors = prodSpec?.color.orEmpty()
            .split(",", "/", "|", ";")
            .map { it.trim() }
            .filter { it.isNotBlank() && !ProductSpecUtils.isSpecNoiseColorLabel(it) }
            .distinctBy { ProductSpecUtils.canonicalColorAliasKey(it) }
        val singleProdColor = if (prodColors.size == 1) prodColors.first() else ""

        val rawColor = listOfNotNull(
            line.color?.takeIf { it.isNotBlank() },
            line.selectedColor?.takeIf { it.isNotBlank() },
            line.variantColor?.takeIf { it.isNotBlank() },
            line.productColor?.takeIf { it.isNotBlank() },
            line.colorName?.takeIf { it.isNotBlank() },
            lineSpec.color.takeIf { it.isNotBlank() },
            lineSpec.colorStock.takeIf { it.size == 1 }?.keys?.firstOrNull(),
            lineVariantSpec.color.takeIf { it.isNotBlank() },
            lineNotesSpec.color.takeIf { it.isNotBlank() },
            lineDetailsSpec.color.takeIf { it.isNotBlank() },
            matchedSaleItem?.color?.takeIf { it.isNotBlank() },
            matchedSaleItem?.selectedColor?.takeIf { it.isNotBlank() },
            matchedSaleItem?.variantColor?.takeIf { it.isNotBlank() },
            matchedSaleItem?.productColor?.takeIf { it.isNotBlank() },
            matchedSaleItem?.colorName?.takeIf { it.isNotBlank() },
            siSpec.color.takeIf { it.isNotBlank() },
            siSpec.colorStock.takeIf { it.size == 1 }?.keys?.firstOrNull(),
            siVariantSpec.color.takeIf { it.isNotBlank() },
            siNotesSpec.color.takeIf { it.isNotBlank() },
            siDetailsSpec.color.takeIf { it.isNotBlank() },
            relatedNoteSpecs.firstOrNull { it.color.isNotBlank() }?.color,
            relatedNoteSpecs.firstOrNull { it.colorStock.size == 1 }?.colorStock?.keys?.firstOrNull(),
            singleProdColor.takeIf { it.isNotBlank() }
        ).firstOrNull().orEmpty()

        val mergedColor = rawColor
            .split(",", "/", "|", ";")
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !ProductSpecUtils.isSpecNoiseColorLabel(it) }
            .orEmpty()

        val mergedRam = ProductSpecUtils.formatMemoryGb(
            listOfNotNull(
                line.ram?.takeIf { it.isNotBlank() },
                lineSpec.ram.takeIf { it.isNotBlank() },
                lineVariantSpec.ram.takeIf { it.isNotBlank() },
                lineNotesSpec.ram.takeIf { it.isNotBlank() },
                matchedSaleItem?.ram?.takeIf { it.isNotBlank() },
                siSpec.ram.takeIf { it.isNotBlank() },
                siVariantSpec.ram.takeIf { it.isNotBlank() },
                siNotesSpec.ram.takeIf { it.isNotBlank() },
                relatedNoteSpecs.firstOrNull { it.ram.isNotBlank() }?.ram,
                prodSpec?.ram?.takeIf { it.isNotBlank() }
            ).firstOrNull().orEmpty()
        )

        val mergedRom = ProductSpecUtils.formatMemoryGb(
            listOfNotNull(
                line.rom?.takeIf { it.isNotBlank() },
                line.storage?.takeIf { it.isNotBlank() },
                lineSpec.rom.takeIf { it.isNotBlank() },
                lineVariantSpec.rom.takeIf { it.isNotBlank() },
                lineNotesSpec.rom.takeIf { it.isNotBlank() },
                matchedSaleItem?.rom?.takeIf { it.isNotBlank() },
                matchedSaleItem?.storage?.takeIf { it.isNotBlank() },
                siSpec.rom.takeIf { it.isNotBlank() },
                siVariantSpec.rom.takeIf { it.isNotBlank() },
                siNotesSpec.rom.takeIf { it.isNotBlank() },
                relatedNoteSpecs.firstOrNull { it.rom.isNotBlank() }?.rom,
                prodSpec?.rom?.takeIf { it.isNotBlank() }
            ).firstOrNull().orEmpty()
        )

        val rawImei = listOfNotNull(
            line.imei?.takeIf { it.isNotBlank() },
            line.imeiNumber?.takeIf { it.isNotBlank() },
            line.imeiNo?.takeIf { it.isNotBlank() },
            line.serialNumber?.takeIf { it.isNotBlank() },
            lineSpec.imei.takeIf { it.isNotBlank() },
            lineVariantSpec.imei.takeIf { it.isNotBlank() },
            lineNotesSpec.imei.takeIf { it.isNotBlank() },
            lineDetailsSpec.imei.takeIf { it.isNotBlank() },
            matchedSaleItem?.imei?.takeIf { it.isNotBlank() },
            matchedSaleItem?.imeiNumber?.takeIf { it.isNotBlank() },
            matchedSaleItem?.imeiNo?.takeIf { it.isNotBlank() },
            matchedSaleItem?.serialNumber?.takeIf { it.isNotBlank() },
            siSpec.imei.takeIf { it.isNotBlank() },
            siVariantSpec.imei.takeIf { it.isNotBlank() },
            siNotesSpec.imei.takeIf { it.isNotBlank() },
            siDetailsSpec.imei.takeIf { it.isNotBlank() },
            relatedNoteSpecs.firstOrNull { it.imei.isNotBlank() }?.imei
        ).firstOrNull().orEmpty()

        val mergedImei = filterImeiForSoldColor(rawImei, mergedColor, soldQtyInt).ifBlank {
            if (mergedColor.isNotBlank() && prodSpec != null && prodSpec.imei.isNotBlank()) {
                val prodImeiMap = ProductSpecUtils.parseColorImeis(prodSpec.imei)
                val colorMatched = ProductSpecUtils.findColorImeis(mergedColor, prodImeiMap)
                when {
                    colorMatched.isNotEmpty() -> colorMatched.take(soldQtyInt).joinToString(", ")
                    prodColors.size == 1 && prodImeiMap.keys.all { it.isBlank() } -> {
                        ProductSpecUtils.findUnassignedImeis(prodImeiMap).take(soldQtyInt).joinToString(", ")
                    }
                    else -> ""
                }
            } else ""
        }

        val mergedLicense = listOfNotNull(
            line.licenseNumber?.takeIf { it.isNotBlank() },
            line.licenseNo?.takeIf { it.isNotBlank() },
            line.license?.takeIf { it.isNotBlank() },
            line.licenceNumber?.takeIf { it.isNotBlank() },
            line.licenceNo?.takeIf { it.isNotBlank() },
            line.licenseKey?.takeIf { it.isNotBlank() },
            lineSpec.licenseNumber.takeIf { it.isNotBlank() },
            lineVariantSpec.licenseNumber.takeIf { it.isNotBlank() },
            lineNotesSpec.licenseNumber.takeIf { it.isNotBlank() },
            lineDetailsSpec.licenseNumber.takeIf { it.isNotBlank() },
            matchedSaleItem?.licenseNumber?.takeIf { it.isNotBlank() },
            matchedSaleItem?.licenseNo?.takeIf { it.isNotBlank() },
            matchedSaleItem?.license?.takeIf { it.isNotBlank() },
            matchedSaleItem?.licenceNumber?.takeIf { it.isNotBlank() },
            matchedSaleItem?.licenceNo?.takeIf { it.isNotBlank() },
            matchedSaleItem?.licenseKey?.takeIf { it.isNotBlank() },
            siSpec.licenseNumber.takeIf { it.isNotBlank() },
            siVariantSpec.licenseNumber.takeIf { it.isNotBlank() },
            siNotesSpec.licenseNumber.takeIf { it.isNotBlank() },
            siDetailsSpec.licenseNumber.takeIf { it.isNotBlank() },
            relatedNoteSpecs.firstOrNull { it.licenseNumber.isNotBlank() }?.licenseNumber,
            prodSpec?.licenseNumber?.takeIf { it.isNotBlank() }
        ).firstOrNull().orEmpty().trim()

        val mergedColorStock = when {
            mergedColor.isNotBlank() -> linkedMapOf(mergedColor to soldQtyInt)
            lineSpec.colorStock.size == 1 -> lineSpec.colorStock
            siSpec.colorStock.size == 1 -> siSpec.colorStock
            else -> emptyMap()
        }

        val cleanBase = stripManualSalePrefix(
            ProductSpecUtils.stripSpecSuffix(resolvedName).ifBlank { resolvedName }
        ).ifBlank {
            if (isManualLine) defaultManualLabel else defaultItemLabel
        }

        var enrichedName = ProductSpecUtils.formatLineNameWithSpecs(
            baseName = cleanBase,
            color = mergedColor,
            ram = mergedRam,
            rom = mergedRom,
            includeRamRom = mergedRam.isNotBlank() || mergedRom.isNotBlank(),
            imei = mergedImei,
            licenseNumber = mergedLicense
        )
        if (mergedColorStock.isNotEmpty() && !enrichedName.contains("ColorStock:", ignoreCase = true)) {
            val encoded = ProductSpecUtils.encodeColorStock(mergedColorStock)
            if (encoded.isNotBlank()) enrichedName = "$enrichedName | ColorStock: $encoded"
        }

        val resolvedSku = line.sku?.takeIf { it.isNotBlank() } ?: matchedSaleItem?.sku?.takeIf { it.isNotBlank() }
        return line.copy(
            productName = enrichedName,
            customName = line.customName ?: matchedSaleItem?.customName,
            color = mergedColor.ifBlank { line.color },
            ram = mergedRam.ifBlank { line.ram },
            rom = mergedRom.ifBlank { line.rom },
            imei = mergedImei.ifBlank { line.imei },
            licenseNumber = mergedLicense.ifBlank { line.licenseNumber },
            sku = resolvedSku,
            isManual = if (isManualLine) true else line.isManual
        )
    }

    /**
     * Returns true when an invoice or sale needs its `sale_items` fetched from Supabase
     * to resolve missing, generic, or manual-sale product names and specs.
     */
    fun needsProductNameFetch(invoice: InvoiceDto?, sale: SaleDto? = null): Boolean {
        val saleId = invoice?.saleId?.takeIf { it.isNotBlank() } ?: sale?.id.orEmpty()
        if (saleId.isBlank() || saleId.startsWith("local-")) return false
        if (invoice == null || invoice.itemsSnapshot.isEmpty()) return true
        return invoice.itemsSnapshot.any { line ->
            val spec = parseSpecWithBareImei(line.productName)
            val missingColor = line.color.isNullOrBlank() && line.selectedColor.isNullOrBlank() &&
                line.variantColor.isNullOrBlank() && line.productColor.isNullOrBlank() &&
                line.colorName.isNullOrBlank() && spec.color.isBlank() && spec.colorStock.isEmpty()
            val missingImei = line.imei.isNullOrBlank() && line.imeiNumber.isNullOrBlank() &&
                line.imeiNo.isNullOrBlank() && line.serialNumber.isNullOrBlank() && spec.imei.isBlank()
            val missingLicense = line.licenseNumber.isNullOrBlank() && line.licenseNo.isNullOrBlank() &&
                line.license.isNullOrBlank() && line.licenceNumber.isNullOrBlank() &&
                line.licenceNo.isNullOrBlank() && line.licenseKey.isNullOrBlank() && spec.licenseNumber.isBlank()
            isGenericProductName(line.productName) ||
                isManualSaleText(line.productName) ||
                line.isManual == true ||
                missingColor ||
                missingImei ||
                missingLicense
        } || isManualSaleText(sale?.notes)
    }

    /**
     * Builds a deduplicated list of sales invoices combining server `invoices` rows with
     * synthesized invoices for any `sales` rows missing an invoice record (e.g., Web sales).
     * When `saleItemsBySaleId`, `stockMovements`, or `purchases` are provided, populates real
     * sold product names, color, RAM/ROM, and IMEI instead of blank/generic labels.
     */
    fun buildUnifiedSalesInvoices(
        invoices: List<InvoiceDto>,
        sales: List<SaleDto>,
        business: BusinessDto?,
        isBn: Boolean,
        fallbackBrandName: String,
        saleItemsBySaleId: Map<String, List<SaleItemDto>> = emptyMap(),
        products: List<ProductDto> = emptyList(),
        stockMovements: List<StockMovementDto> = emptyList(),
        purchases: List<PurchaseDto> = emptyList()
    ): List<InvoiceDto> {
        val productById = products.associateBy { it.id }
        val productUnitById = products.associate { it.id to it.unit.ifBlank { "Pcs" } }
        val saleById = sales.filter { it.id.isNotBlank() }.associateBy { it.id }
        val saleByNo = sales.filter { it.invoiceNumber.isNotBlank() }.associateBy { normalizedKey(it.invoiceNumber) }

        fun mapSaleItemToLine(si: SaleItemDto, linkedSale: SaleDto?, invNo: String): InvoiceLineItemDto {
            val resolvedUnit = productUnitById[si.productId] ?: "Pcs"
            val baseLine = InvoiceLineItemDto(
                productName = si.customName?.takeIf { it.isNotBlank() } ?: si.productName,
                quantity = si.quantity,
                unit = resolvedUnit,
                unitPrice = si.unitPrice,
                discount = si.discountAmount,
                lineTotal = if (si.lineTotal > 0.0) si.lineTotal else (si.quantity * si.unitPrice - si.discountAmount).coerceAtLeast(0.0),
                customName = si.customName,
                color = si.color,
                ram = si.ram,
                rom = si.rom,
                storage = si.storage,
                imei = si.imei,
                serialNumber = si.serialNumber,
                variant = si.variant,
                sku = si.sku.takeIf { it.isNotBlank() },
                notes = si.notes,
                details = si.details,
                licenseNumber = si.licenseNumber,
                licenseNo = si.licenseNo,
                license = si.license,
                licenceNumber = si.licenceNumber,
                licenceNo = si.licenceNo,
                licenseKey = si.licenseKey,
                imeiNumber = si.imeiNumber,
                imeiNo = si.imeiNo,
                colorName = si.colorName,
                selectedColor = si.selectedColor,
                productColor = si.productColor,
                variantColor = si.variantColor
            )
            return enrichInvoiceLine(
                line = baseLine,
                matchedSaleItem = si,
                linkedSale = linkedSale,
                productById = productById,
                invoiceNumber = invNo,
                saleDateKey = DateUtils.localDateKey(linkedSale?.createdAt),
                stockMovements = stockMovements,
                purchases = purchases,
                isBn = isBn
            )
        }

        val existing = invoices
            .distinctBy { inv ->
                when {
                    inv.id.isNotBlank() -> "id:${inv.id}"
                    inv.saleId.isNotBlank() -> "sale:${normalizedKey(inv.saleId)}"
                    inv.invoiceNumber.isNotBlank() -> "no:${normalizedKey(inv.invoiceNumber)}"
                    else -> "obj:${inv.hashCode()}"
                }
            }
            .map { inv ->
                val resolvedSaleId = inv.saleId.ifBlank {
                    saleByNo[normalizedKey(inv.invoiceNumber)]?.id.orEmpty()
                }
                val linkedSale = (if (resolvedSaleId.isNotBlank()) saleById[resolvedSaleId] else null)
                    ?: saleByNo[normalizedKey(inv.invoiceNumber)]
                val effectiveInvNo = inv.invoiceNumber.ifBlank { linkedSale?.invoiceNumber.orEmpty() }
                val effectiveDateKey = DateUtils.localDateKey(inv.issuedAt?.takeIf { it.isNotBlank() } ?: linkedSale?.createdAt)
                val fetchedItems = if (resolvedSaleId.isNotBlank()) {
                    saleItemsBySaleId[resolvedSaleId].orEmpty()
                } else emptyList()

                val enrichedSnapshot = when {
                    inv.itemsSnapshot.isEmpty() && fetchedItems.isNotEmpty() -> {
                        fetchedItems.map { mapSaleItemToLine(it, linkedSale, effectiveInvNo) }
                    }
                    inv.itemsSnapshot.size == 1 &&
                        (isGenericProductName(inv.itemsSnapshot.first().productName) ||
                            isManualSaleText(inv.itemsSnapshot.first().productName)) &&
                        fetchedItems.isNotEmpty() -> {
                        fetchedItems.map { mapSaleItemToLine(it, linkedSale, effectiveInvNo) }
                    }
                    inv.itemsSnapshot.isNotEmpty() -> {
                        inv.itemsSnapshot.mapIndexed { idx, line ->
                            val cleanLine = ProductSpecUtils.stripSpecSuffix(line.productName)
                            val lineIsGeneric = isGenericProductName(line.productName)
                            val matchedSi = fetchedItems.firstOrNull { si ->
                                !lineIsGeneric && ProductSpecUtils.stripSpecSuffix(si.productName).equals(cleanLine, ignoreCase = true)
                            } ?: fetchedItems.getOrNull(idx)
                            enrichInvoiceLine(
                                line = line,
                                matchedSaleItem = matchedSi,
                                linkedSale = linkedSale,
                                productById = productById,
                                invoiceNumber = effectiveInvNo,
                                saleDateKey = effectiveDateKey,
                                stockMovements = stockMovements,
                                purchases = purchases,
                                isBn = isBn
                            )
                        }
                    }
                    else -> {
                        val manualFallback = isManualSaleText(linkedSale?.notes)
                        val fallbackLine = InvoiceLineItemDto(
                            productName = "",
                            quantity = 1.0,
                            unit = "Pcs",
                            unitPrice = inv.grandTotal,
                            discount = inv.discountTotal,
                            lineTotal = inv.grandTotal,
                            isManual = if (manualFallback) true else null
                        )
                        val enrichedFallback = enrichInvoiceLine(
                            line = fallbackLine,
                            linkedSale = linkedSale,
                            productById = productById,
                            invoiceNumber = effectiveInvNo,
                            saleDateKey = effectiveDateKey,
                            stockMovements = stockMovements,
                            purchases = purchases,
                            isBn = isBn
                        )
                        if (enrichedFallback.productName.isNotBlank() && !isGenericProductName(enrichedFallback.productName) || manualFallback) {
                            listOf(enrichedFallback)
                        } else inv.itemsSnapshot
                    }
                }
                inv.copy(
                    saleId = resolvedSaleId,
                    itemsSnapshot = enrichedSnapshot,
                    issuedAt = inv.issuedAt?.takeIf { it.isNotBlank() } ?: linkedSale?.createdAt
                )
            }

        val existingSaleIds = existing.map { normalizedKey(it.saleId) }.filter { it.isNotBlank() }.toSet()
        val existingInvNos = existing.map { normalizedKey(it.invoiceNumber) }.filter { it.isNotBlank() }.toSet()

        val synthetic = sales
            .distinctBy { it.id.ifBlank { it.invoiceNumber } }
            .filter { s ->
                val sid = normalizedKey(s.id)
                val ino = normalizedKey(s.invoiceNumber)
                (sid.isBlank() || sid !in existingSaleIds) && (ino.isBlank() || ino !in existingInvNos)
            }
            .map { s ->
                val fetchedItems = saleItemsBySaleId[s.id].orEmpty()
                val snapshot = if (fetchedItems.isNotEmpty()) {
                    fetchedItems.map { mapSaleItemToLine(it, s, s.invoiceNumber) }
                } else {
                    val isManual = isManualSaleText(s.notes)
                    val baseLine = InvoiceLineItemDto(
                        productName = "",
                        quantity = 1.0,
                        unit = "Pcs",
                        unitPrice = s.grandTotal,
                        discount = s.overallDiscount,
                        lineTotal = s.grandTotal,
                        isManual = if (isManual) true else null
                    )
                    val enriched = enrichInvoiceLine(
                        line = baseLine,
                        linkedSale = s,
                        productById = productById,
                        invoiceNumber = s.invoiceNumber,
                        saleDateKey = DateUtils.localDateKey(s.createdAt),
                        stockMovements = stockMovements,
                        purchases = purchases,
                        isBn = isBn
                    )
                    val finalName = if (isGenericProductName(enriched.productName) && !isManual) {
                        if (isBn) "বিক্রি (${s.invoiceNumber})" else "Sale (${s.invoiceNumber})"
                    } else enriched.productName
                    listOf(enriched.copy(productName = finalName))
                }
                InvoiceDto(
                    id = "synth-${s.id.ifBlank { s.invoiceNumber }}",
                    businessId = s.businessId,
                    saleId = s.id,
                    invoiceNumber = s.invoiceNumber,
                    businessName = business?.name ?: fallbackBrandName,
                    businessAddress = business?.address.orEmpty(),
                    businessPhone = business?.phone.orEmpty(),
                    businessLogoUrl = business?.logoUrl,
                    customerName = s.customerName,
                    customerPhone = s.customerPhone,
                    itemsSnapshot = snapshot,
                    subtotal = s.subtotal,
                    discountTotal = s.overallDiscount,
                    vatAmount = s.vatAmount,
                    grandTotal = s.grandTotal,
                    paidAmount = s.paidAmount,
                    dueAmount = s.dueAmount,
                    paymentMethod = s.paymentMethod,
                    issuedAt = s.createdAt
                )
            }

        return (existing + synthetic).sortedByDescending { it.issuedAt.orEmpty() }
    }

    /**
     * Exact total count of unique sales invoices (server invoices + sales missing an invoice row).
     */
    fun countUnifiedSalesInvoices(
        invoices: List<InvoiceDto>,
        sales: List<SaleDto>
    ): Int {
        val uniqueInvoices = invoices.distinctBy { it.id.ifBlank { "${it.saleId}|${it.invoiceNumber}" } }
        val existingSaleIds = uniqueInvoices.map { normalizedKey(it.saleId) }.filter { it.isNotBlank() }.toSet()
        val existingInvNos = uniqueInvoices.map { normalizedKey(it.invoiceNumber) }.filter { it.isNotBlank() }.toSet()
        val extraSalesCount = sales
            .distinctBy { it.id.ifBlank { it.invoiceNumber } }
            .count { s ->
                val sid = normalizedKey(s.id)
                val ino = normalizedKey(s.invoiceNumber)
                (sid.isBlank() || sid !in existingSaleIds) && (ino.isBlank() || ino !in existingInvNos)
            }
        return uniqueInvoices.size + extraSalesCount
    }

    /**
     * Exact count of unique sales invoices matching a date predicate (e.g., today or current month).
     */
    fun countUnifiedSalesInvoicesMatching(
        invoices: List<InvoiceDto>,
        sales: List<SaleDto>,
        dateMatches: (String?) -> Boolean
    ): Int {
        val uniqueInvoices = invoices
            .distinctBy { it.id.ifBlank { "${it.saleId}|${it.invoiceNumber}" } }
            .filter { dateMatches(it.issuedAt) }
        val existingSaleIds = uniqueInvoices.map { normalizedKey(it.saleId) }.filter { it.isNotBlank() }.toSet()
        val existingInvNos = uniqueInvoices.map { normalizedKey(it.invoiceNumber) }.filter { it.isNotBlank() }.toSet()
        val extraSalesCount = sales
            .distinctBy { it.id.ifBlank { it.invoiceNumber } }
            .count { s ->
                if (!dateMatches(s.createdAt)) return@count false
                val sid = normalizedKey(s.id)
                val ino = normalizedKey(s.invoiceNumber)
                (sid.isBlank() || sid !in existingSaleIds) && (ino.isBlank() || ino !in existingInvNos)
            }
        return uniqueInvoices.size + extraSalesCount
    }
}
