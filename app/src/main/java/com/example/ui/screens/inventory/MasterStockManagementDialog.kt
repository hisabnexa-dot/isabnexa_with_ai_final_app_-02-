package com.example.ui.screens.inventory

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.SyncAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.core.model.ProductDto
import com.example.core.model.StockEntryVoucherDto
import com.example.core.model.StockMovementDto
import com.example.core.util.CurrencyFormatter
import com.example.core.util.DateUtils
import com.example.core.util.ElectronicsCatalog
import com.example.core.util.InventoryValidationUtils
import com.example.core.util.L10n
import com.example.core.util.ProductSpecUtils
import com.example.core.util.StockAdjustmentPlan
import com.example.core.util.StockValidationResult
import com.example.ui.components.BusinessDatePickerDialog
import com.example.ui.components.HisabNexaCard
import com.example.ui.components.hisabBlueChipColors
import com.example.ui.theme.BorderLight
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.PrimaryBlue
import com.example.ui.theme.SecondaryTextSlate
import com.example.ui.theme.SuccessGreen
import kotlin.math.roundToInt

/**
 * Centralized Master Stock Management Form supporting product switching,
 * color-wise stock quantities, IMEI add/scan/remove/select, Stock In/Out/Damaged/Adjustment,
 * live preview, and full duplicate/over-deduction validation.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MasterStockManagementDialog(
    initialProduct: ProductDto,
    allProducts: List<ProductDto>,
    stockMovements: List<StockMovementDto>,
    stockVouchers: List<StockEntryVoucherDto>,
    languageCode: String,
    canViewPurchasePrice: Boolean,
    defaultDateKey: String,
    onConfirm: (plan: StockAdjustmentPlan, entryDateKey: String, overridePurchasePrice: Double?) -> Unit,
    onDismiss: () -> Unit
) {
    val t = L10n.of(languageCode)
    val isBn = languageCode == "bn"
    val selectableProducts = remember(allProducts, initialProduct) {
        (listOf(initialProduct) + allProducts.filter { !it.status.equals("inactive", ignoreCase = true) })
            .distinctBy { it.id }
    }

    var selectedProductId by remember(initialProduct.id) { mutableStateOf(initialProduct.id) }
    var productPickerExpanded by remember { mutableStateOf(false) }
    val activeProduct = remember(selectedProductId, selectableProducts) {
        selectableProducts.firstOrNull { it.id == selectedProductId } ?: initialProduct
    }

    val existingSpec = remember(activeProduct.id, activeProduct.name, activeProduct.description) {
        ProductSpecUtils.parseProductSpec(activeProduct)
    }
    val effectiveColorStock = remember(
        activeProduct.id,
        activeProduct.stockQuantity,
        activeProduct.description,
        stockMovements,
        stockVouchers
    ) {
        ProductSpecUtils.resolveColorStockForProduct(activeProduct, existingSpec, stockMovements, stockVouchers)
    }
    val existingColorImeis = remember(activeProduct.id, existingSpec.imei) {
        ProductSpecUtils.parseColorImeis(existingSpec.imei)
    }
    val existingColors = remember(activeProduct.id, existingSpec.color, effectiveColorStock) {
        (parseProductColors(existingSpec.color) + effectiveColorStock.keys.toList())
            .filter { it.isNotBlank() }
            .distinctBy { ProductSpecUtils.canonicalColorAliasKey(it) }
    }

    var movementType by remember(activeProduct.id) { mutableStateOf("stock_in") }
    var selectedColor by remember(activeProduct.id) { mutableStateOf(existingColors.firstOrNull().orEmpty()) }
    var customColorInput by remember(activeProduct.id) { mutableStateOf("") }
    var qtyText by remember(activeProduct.id) { mutableStateOf("1") }
    var adjustDateKey by remember(activeProduct.id) { mutableStateOf(defaultDateKey.ifBlank { DateUtils.todayKey() }) }
    var showDatePicker by remember { mutableStateOf(false) }

    val needsRamRom = remember(activeProduct.categoryName, activeProduct.name) {
        ProductSpecUtils.isRamRomCategory(activeProduct.categoryName, activeProduct.name)
    }
    var modelInput by remember(activeProduct.id) {
        mutableStateOf(existingSpec.model.ifBlank { ProductSpecUtils.stripSpecSuffix(activeProduct.name) })
    }
    var ramInput by remember(activeProduct.id) { mutableStateOf(existingSpec.ram) }
    var romInput by remember(activeProduct.id) { mutableStateOf(existingSpec.rom) }
    var purchasePriceInput by remember(activeProduct.id) {
        mutableStateOf(
            if (canViewPurchasePrice) {
                activeProduct.purchasePrice?.takeIf { it > 0.0 }?.let {
                    if (it % 1.0 == 0.0) it.toInt().toString() else it.toString()
                }.orEmpty()
            } else ""
        )
    }
    var noteInput by remember(activeProduct.id) { mutableStateOf("") }

    var imeiDraft by remember(activeProduct.id) { mutableStateOf("") }
    val queuedImeisToAdd = remember(activeProduct.id) { mutableStateListOf<String>() }
    val selectedImeisToRemove = remember(activeProduct.id, selectedColor) { mutableStateListOf<String>() }
    var showImeiScanner by remember { mutableStateOf(false) }
    var formError by remember(activeProduct.id) { mutableStateOf<String?>(null) }

    val availableColorOptions = remember(existingColors, selectedColor) {
        val list = existingColors.toMutableList()
        if (selectedColor.isNotBlank() &&
            list.none { ProductSpecUtils.canonicalColorAliasKey(it) == ProductSpecUtils.canonicalColorAliasKey(selectedColor) }
        ) {
            list.add(selectedColor)
        }
        list
    }
    val selectedColorCurrentQty = remember(selectedColor, effectiveColorStock) {
        if (selectedColor.isBlank()) null
        else ProductSpecUtils.findColorStockQty(selectedColor, effectiveColorStock)
    }
    val colorExistingImeis = remember(selectedColor, existingColorImeis) {
        if (selectedColor.isBlank()) {
            existingColorImeis.values.flatten().distinct()
        } else {
            (ProductSpecUtils.findColorImeis(selectedColor, existingColorImeis) +
                ProductSpecUtils.findUnassignedImeis(existingColorImeis)).distinct()
        }
    }

    val isAddingMode = movementType == "stock_in" || movementType == "adjustment"
    val isRemovingMode = movementType == "stock_out" || movementType == "damaged" || movementType == "adjustment"

    fun enqueueImeiTokens(raw: String) {
        val tokens = InventoryValidationUtils.parseImeiInputList(raw)
        if (tokens.isEmpty()) return
        val existingCheckMap = InventoryValidationUtils.parseDisplayColorImeis(existingSpec.imei)
        tokens.forEach { tok ->
            if (queuedImeisToAdd.any { it.equals(tok, ignoreCase = true) }) {
                formError = if (isBn) "IMEI \"$tok\" ইতিমধ্যে তালিকায় আছে।" else "IMEI \"$tok\" is already in the list."
                return@forEach
            }
            val dupes = InventoryValidationUtils.findDuplicateImeis(
                candidateImeis = listOf(tok),
                existingSameProductImeis = existingCheckMap,
                allProducts = allProducts,
                excludeProductId = activeProduct.id
            )
            val hit = dupes.firstOrNull()
            if (hit != null) {
                formError = InventoryValidationUtils.formatDuplicateImeiError(hit, isBn)
            } else {
                queuedImeisToAdd.add(tok)
                formError = null
            }
        }
        imeiDraft = ""
    }

    val parsedQty = CurrencyFormatter.parseAmount(qtyText) ?: 0.0
    val previewColorBefore = selectedColorCurrentQty ?: 0
    val previewTotalBefore = activeProduct.stockQuantity.coerceAtLeast(0.0).roundToInt()
    val previewDelta = when (movementType) {
        "stock_in" -> parsedQty.roundToInt().coerceAtLeast(0)
        "stock_out", "damaged" -> -parsedQty.roundToInt().coerceAtLeast(0)
        "adjustment" -> {
            if (selectedColor.isNotBlank()) parsedQty.roundToInt() - previewColorBefore
            else parsedQty.roundToInt() - previewTotalBefore
        }
        else -> 0
    }
    val previewTotalAfter = (previewTotalBefore + previewDelta).coerceAtLeast(0)
    val previewColorAfter = when (movementType) {
        "adjustment" -> parsedQty.roundToInt().coerceAtLeast(0)
        else -> (previewColorBefore + previewDelta).coerceAtLeast(0)
    }

    val brandDisplay = remember(existingSpec.brand, activeProduct.name, activeProduct.description) {
        existingSpec.brand.ifBlank { ElectronicsCatalog.inferBrandFromProductName(activeProduct.name, activeProduct.description) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .widthIn(max = 620.dp)
                .fillMaxHeight(0.90f),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .padding(horizontal = 18.dp, vertical = 14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(PrimaryBlue.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.SyncAlt, contentDescription = null, tint = PrimaryBlue)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isBn) "মাস্টার স্টক ম্যানেজমেন্ট" else "Master Stock Management",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = PrimaryBlue,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = listOf(brandDisplay, activeProduct.sku.ifBlank { "" })
                                    .filter { it.isNotBlank() }
                                    .joinToString(" • ")
                                    .ifBlank { ProductSpecUtils.stripSpecSuffix(activeProduct.name) },
                                style = MaterialTheme.typography.labelMedium,
                                color = SecondaryTextSlate,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = t.close)
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Product selector dropdown
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { if (selectableProducts.size > 1) productPickerExpanded = true },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, BorderLight),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier.fillMaxWidth().testTag("master_stock_product_picker")
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = ProductSpecUtils.stripSpecSuffix(activeProduct.name),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (isBn) "মোট স্টক: ${DateUtils.localizeDigits(previewTotalBefore.toString(), "bn")} ${activeProduct.unit}"
                                    else "Total Stock: $previewTotalBefore ${activeProduct.unit}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SecondaryTextSlate
                                )
                            }
                            if (selectableProducts.size > 1) {
                                Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, tint = PrimaryBlue)
                            }
                        }
                        DropdownMenu(
                            expanded = productPickerExpanded,
                            onDismissRequest = { productPickerExpanded = false },
                            modifier = Modifier.fillMaxWidth(0.84f)
                        ) {
                            selectableProducts.forEach { prod ->
                                val q = prod.stockQuantity.roundToInt()
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = ProductSpecUtils.stripSpecSuffix(prod.name),
                                                fontWeight = if (prod.id == activeProduct.id) FontWeight.ExtraBold else FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = "$q ${prod.unit}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = PrimaryBlue,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    },
                                    onClick = {
                                        selectedProductId = prod.id
                                        productPickerExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    // Operation Type chips
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            "stock_in" to (if (isBn) "স্টক ইন" else "Stock In"),
                            "stock_out" to (if (isBn) "স্টক আউট" else "Stock Out"),
                            "damaged" to (if (isBn) "নষ্ট/ক্ষতি" else "Damaged"),
                            "adjustment" to (if (isBn) "সমন্বয়" else "Adjustment")
                        ).forEach { (key, label) ->
                            FilterChip(
                                selected = movementType == key,
                                onClick = {
                                    movementType = key
                                    formError = null
                                    if (key == "stock_out" || key == "damaged") {
                                        queuedImeisToAdd.clear()
                                        if (selectedColor.isNotBlank() && existingColors.none {
                                                ProductSpecUtils.canonicalColorAliasKey(it) == ProductSpecUtils.canonicalColorAliasKey(selectedColor)
                                            }
                                        ) {
                                            selectedColor = existingColors.firstOrNull().orEmpty()
                                        }
                                    } else if (key == "adjustment") {
                                        val target = selectedColorCurrentQty ?: previewTotalBefore
                                        qtyText = target.toString()
                                    } else if (key == "stock_in" && (CurrencyFormatter.parseAmount(qtyText) ?: 0.0) <= 0.0) {
                                        qtyText = "1"
                                    }
                                },
                                label = { Text(label, fontWeight = FontWeight.Bold) },
                                colors = hisabBlueChipColors(),
                                modifier = Modifier.testTag("master_stock_type_$key")
                            )
                        }
                    }

                    // Date selector
                    OutlinedButton(
                        onClick = { showDatePicker = true },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.CalendarMonth, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isBn) "তারিখ *: ${DateUtils.displayDate(adjustDateKey, languageCode)}"
                            else "Date *: ${DateUtils.displayDate(adjustDateKey, languageCode)}",
                            fontWeight = FontWeight.Bold
                        )
                    }

                    // Color-wise selector section
                    HisabNexaCard(
                        modifier = Modifier.fillMaxWidth(),
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        borderColor = BorderLight,
                        contentPadding = PaddingValues(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isBn) "কালারভিত্তিক স্টক নির্বাচন" else "Color-Wise Stock Selection",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.ExtraBold,
                                color = PrimaryBlue
                            )
                            if (availableColorOptions.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    availableColorOptions.forEach { cLabel ->
                                        val isSel = ProductSpecUtils.canonicalColorAliasKey(cLabel) ==
                                            ProductSpecUtils.canonicalColorAliasKey(selectedColor)
                                        val cQty = ProductSpecUtils.findColorStockQty(cLabel, effectiveColorStock)
                                        val swatch = resolveColorSwatch(cLabel)
                                        val isLight = swatch.luminance() > 0.68f
                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = if (isSel) PrimaryBlue.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surface,
                                            border = BorderStroke(
                                                width = if (isSel) 1.5.dp else 1.dp,
                                                color = if (isSel) PrimaryBlue else BorderLight
                                            ),
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clip(RoundedCornerShape(50))
                                                .clickable {
                                                    selectedColor = cLabel
                                                    formError = null
                                                    if (movementType == "adjustment") {
                                                        qtyText = (cQty ?: 0).toString()
                                                    }
                                                }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(11.dp)
                                                        .clip(CircleShape)
                                                        .background(swatch)
                                                        .border(
                                                            width = if (isLight) 1.dp else 0.5.dp,
                                                            color = if (isLight) Color(0xFF64748B) else Color.Black.copy(alpha = 0.25f),
                                                            shape = CircleShape
                                                        )
                                                )
                                                Text(
                                                    text = if (cQty != null) {
                                                        if (isBn) "$cLabel • ${DateUtils.localizeDigits(cQty.toString(), "bn")} পিস"
                                                        else "$cLabel • $cQty pcs"
                                                    } else cLabel,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = if (isSel) FontWeight.ExtraBold else FontWeight.SemiBold,
                                                    color = if (isSel) PrimaryBlue else MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                        }
                                    }
                                }
                            } else {
                                Text(
                                    text = if (isBn) "কোনো কালার যুক্ত নেই। চাইলে নিচ থেকে নতুন কালার যোগ করুন।"
                                    else "No colors mapped yet. You can add a color below during Stock In/Adjustment.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SecondaryTextSlate
                                )
                            }

                            if (isAddingMode) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = customColorInput,
                                        onValueChange = { customColorInput = it },
                                        label = { Text(if (isBn) "নতুন কালার যোগ করুন" else "Add New Color") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f).testTag("master_stock_new_color_input")
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            val clean = customColorInput.trim()
                                            if (clean.isNotBlank()) {
                                                selectedColor = clean
                                                customColorInput = ""
                                                formError = null
                                            }
                                        },
                                        modifier = Modifier.height(52.dp)
                                    ) {
                                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }

                    // Quantity & optional purchase cost
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = qtyText,
                            onValueChange = {
                                qtyText = it
                                formError = null
                            },
                            label = {
                                Text(
                                    when (movementType) {
                                        "adjustment" -> if (isBn) "নতুন মোট স্টক *" else "Target Stock *"
                                        else -> t.stockQtyLabel
                                    }
                                )
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f).testTag("master_stock_qty_input")
                        )
                        if (movementType == "stock_in" && canViewPurchasePrice) {
                            OutlinedTextField(
                                value = purchasePriceInput,
                                onValueChange = { purchasePriceInput = it },
                                label = { Text(t.purchasePriceLabel) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("master_stock_cost_input")
                            )
                        }
                    }

                    // Live Inventory Preview Banner
                    val deltaColor = when {
                        previewDelta > 0 -> SuccessGreen
                        previewDelta < 0 -> ErrorRed
                        else -> PrimaryBlue
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = deltaColor.copy(alpha = 0.08f),
                        border = BorderStroke(1.dp, deltaColor.copy(alpha = 0.25f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = if (isBn) "মোট স্টক পরিবর্তন" else "Total Stock Preview",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SecondaryTextSlate
                                )
                                Text(
                                    text = "$previewTotalBefore → $previewTotalAfter ${activeProduct.unit}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = deltaColor
                                )
                            }
                            if (selectedColor.isNotBlank()) {
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = selectedColor,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = SecondaryTextSlate
                                    )
                                    Text(
                                        text = "$previewColorBefore → $previewColorAfter pcs",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = deltaColor
                                    )
                                }
                            }
                        }
                    }

                    // IMEI Management Section
                    HisabNexaCard(
                        modifier = Modifier.fillMaxWidth(),
                        containerColor = MaterialTheme.colorScheme.surface,
                        borderColor = BorderLight,
                        contentPadding = PaddingValues(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isBn) "IMEI নাম্বার ব্যবস্থাপনা" else "IMEI Number Management",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.ExtraBold,
                                color = PrimaryBlue
                            )

                            if (isAddingMode) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = imeiDraft,
                                        onValueChange = { imeiDraft = it },
                                        label = {
                                            Text(if (isBn) "নতুন IMEI (কমা দিয়ে একাধিক)" else "Add IMEI(s), comma separated")
                                        },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f).testTag("master_stock_imei_input")
                                    )
                                    IconButton(
                                        onClick = { showImeiScanner = true },
                                        modifier = Modifier.testTag("master_stock_imei_scan_btn")
                                    ) {
                                        Icon(Icons.Rounded.QrCodeScanner, contentDescription = "Scan IMEI", tint = PrimaryBlue)
                                    }
                                    OutlinedButton(
                                        onClick = { enqueueImeiTokens(imeiDraft) },
                                        modifier = Modifier.height(48.dp)
                                    ) {
                                        Text(if (isBn) "যোগ" else "Add", fontWeight = FontWeight.Bold)
                                    }
                                }
                                if (queuedImeisToAdd.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        queuedImeisToAdd.forEach { im ->
                                            InputChip(
                                                selected = true,
                                                onClick = { queuedImeisToAdd.remove(im) },
                                                label = { Text(im, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold) },
                                                trailingIcon = {
                                                    Icon(
                                                        Icons.Rounded.Close,
                                                        contentDescription = "Remove IMEI",
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                },
                                                colors = InputChipDefaults.inputChipColors(
                                                    selectedContainerColor = SuccessGreen.copy(alpha = 0.14f),
                                                    selectedLabelColor = SuccessGreen
                                                )
                                            )
                                        }
                                    }
                                }
                            }

                            if (isRemovingMode && colorExistingImeis.isNotEmpty()) {
                                Text(
                                    text = if (isBn)
                                        "বাদ দিতে ট্যাপ করুন (নির্বাচিত: ${selectedImeisToRemove.size})"
                                    else
                                        "Tap existing IMEIs to remove (Selected: ${selectedImeisToRemove.size})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SecondaryTextSlate,
                                    fontWeight = FontWeight.SemiBold
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    colorExistingImeis.forEach { im ->
                                        val isMarked = selectedImeisToRemove.contains(im)
                                        InputChip(
                                            selected = isMarked,
                                            onClick = {
                                                if (isMarked) selectedImeisToRemove.remove(im)
                                                else selectedImeisToRemove.add(im)
                                                formError = null
                                            },
                                            label = { Text(im, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold) },
                                            trailingIcon = if (isMarked) {
                                                { Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                            } else null,
                                            colors = InputChipDefaults.inputChipColors(
                                                selectedContainerColor = ErrorRed.copy(alpha = 0.14f),
                                                selectedLabelColor = ErrorRed,
                                                selectedTrailingIconColor = ErrorRed
                                            )
                                        )
                                    }
                                }
                            } else if (isRemovingMode && movementType != "adjustment") {
                                Text(
                                    text = if (isBn) "এই কালারে কোনো সংরক্ষিত IMEI পাওয়া যায়নি।"
                                    else "No registered IMEIs found for this color.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SecondaryTextSlate
                                )
                            }
                        }
                    }

                    // Model / RAM / ROM overrides on stock_in
                    if (movementType == "stock_in" && needsRamRom) {
                        OutlinedTextField(
                            value = modelInput,
                            onValueChange = { modelInput = it },
                            label = { Text(if (isBn) "মডেল" else "Model") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = ramInput,
                                onValueChange = { ramInput = it },
                                label = { Text("RAM") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = romInput,
                                onValueChange = { romInput = it },
                                label = { Text("ROM") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    OutlinedTextField(
                        value = noteInput,
                        onValueChange = { noteInput = it },
                        label = { Text(if (isBn) "কারণ / নোট" else "Reason / Note") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("master_stock_note_input")
                    )

                    formError?.let { err ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = ErrorRed.copy(alpha = 0.10f),
                            border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.35f))
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = ErrorRed, modifier = Modifier.size(18.dp))
                                Text(
                                    text = err,
                                    color = ErrorRed,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Text(t.cancel, fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = {
                            if (imeiDraft.isNotBlank()) enqueueImeiTokens(imeiDraft)
                            if (formError != null) return@Button
                            val qtyVal = CurrencyFormatter.parseAmount(qtyText) ?: -1.0
                            val result = InventoryValidationUtils.planColorWiseStockAdjustment(
                                product = activeProduct,
                                existingColorStock = effectiveColorStock,
                                movementType = movementType,
                                selectedColor = selectedColor,
                                quantityInput = qtyVal,
                                targetAdjustmentQty = if (movementType == "adjustment") qtyVal.roundToInt() else null,
                                imeisToAdd = queuedImeisToAdd.toList(),
                                imeisToRemove = selectedImeisToRemove.toList(),
                                userNote = noteInput,
                                entryDateKey = adjustDateKey,
                                modelOverride = modelInput,
                                ramOverride = ramInput,
                                romOverride = romInput,
                                includeRamRom = needsRamRom,
                                allProducts = allProducts,
                                isBn = isBn
                            )
                            when (result) {
                                is StockValidationResult.Invalid -> formError = result.message
                                is StockValidationResult.Valid -> {
                                    val overrideCost = if (movementType == "stock_in" && canViewPurchasePrice) {
                                        CurrencyFormatter.parseAmount(purchasePriceInput)?.takeIf { it > 0.0 }
                                    } else null
                                    onConfirm(result.plan, adjustDateKey, overrideCost)
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                        modifier = Modifier.weight(1.4f).height(48.dp).testTag("master_stock_save_btn")
                    ) {
                        Text(t.save, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        BusinessDatePickerDialog(
            initialDateKey = adjustDateKey,
            confirmLabel = t.done,
            cancelLabel = t.cancel,
            onDateSelected = { adjustDateKey = it },
            onDismiss = { showDatePicker = false }
        )
    }

    if (showImeiScanner) {
        BarcodeScannerDialog(
            languageCode = languageCode,
            scanMode = "all",
            onCodeScanned = { code ->
                showImeiScanner = false
                enqueueImeiTokens(code)
            },
            onDismiss = { showImeiScanner = false }
        )
    }
}
