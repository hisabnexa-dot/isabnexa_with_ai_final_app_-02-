package com.example.core.data

import android.content.Context
import android.net.Uri
import com.example.core.model.CashEntryDto
import com.example.core.model.ExpenseDto
import com.example.core.model.PaymentDto
import com.example.core.model.SaleDto
import com.example.core.util.CurrencyFormatter
import com.example.core.util.DateUtils
import com.example.core.util.FinanceMetricsHelper
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

enum class CashDepositChannel(
    val key: String,
    val labelBn: String,
    val labelEn: String
) {
    BANK("bank", "ব্যাংক", "Bank"),
    BKASH("bkash", "বিকাশ", "bKash"),
    NAGAD("nagad", "নগদ", "Nagad"),
    ROCKET("rocket", "রকেট", "Rocket"),
    HAND("hand", "হাতে হাতে", "In Hand"),
    OTHER("other", "অন্যান্য", "Other");

    fun label(isBn: Boolean): String = if (isBn) labelBn else labelEn

    companion object {
        fun fromKey(key: String?): CashDepositChannel =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) } ?: OTHER
    }
}

enum class CashLedgerPeriod(val key: String) {
    TODAY("today"),
    MONTH("month"),
    ALL("all")
}

@Serializable
data class CashManualEntry(
    val id: String = UUID.randomUUID().toString(),
    val businessId: String = "",
    /** "cash_in" or "cash_deposit" */
    val kind: String = KIND_CASH_IN,
    val amount: Double = 0.0,
    /** Local yyyy-MM-dd */
    val entryDate: String = DateUtils.todayKey(),
    val createdAtMs: Long = System.currentTimeMillis(),
    /** Channel key for deposits: bank, bkash, nagad, rocket, hand, other */
    val channel: String = "",
    /** Bank name OR bKash/Nagad/Rocket number OR recipient */
    val accountNameOrNumber: String = "",
    val transactionId: String = "",
    val invoiceNumber: String = "",
    val note: String = "",
    val receiptLocalPath: String? = null,
    val receiptRemoteUrl: String? = null,
    val isSynced: Boolean = false
) {
    companion object {
        const val KIND_CASH_IN = "cash_in"
        const val KIND_CASH_DEPOSIT = "cash_deposit"

        fun generateInvoiceNumber(kind: String, channel: String, dateKey: String): String {
            val prefix = when {
                kind == KIND_CASH_IN -> "CIN"
                channel.equals("bank", ignoreCase = true) -> "BNK"
                else -> "DEP"
            }
            val dateDigits = dateKey.filter { it.isDigit() }.take(8)
                .ifBlank { DateUtils.todayKey().filter { it.isDigit() } }
            val rand = (1000..9999).random()
            return "$prefix-$dateDigits-$rand"
        }

        fun fromDto(dto: CashEntryDto, existingLocal: CashManualEntry? = null): CashManualEntry {
            val parsedMs = DateUtils.parseIsoDate(dto.createdAt)?.time
                ?: if (dto.entryDate.isNotBlank()) DateUtils.dateKeyToMillis(dto.entryDate) else System.currentTimeMillis()
            return CashManualEntry(
                id = dto.id,
                businessId = dto.businessId,
                kind = dto.kind.ifBlank { KIND_CASH_IN },
                amount = CurrencyFormatter.round2(dto.amount),
                entryDate = dto.entryDate.ifBlank { DateUtils.localDateKey(dto.createdAt).ifBlank { DateUtils.todayKey() } },
                createdAtMs = parsedMs,
                channel = dto.channel,
                accountNameOrNumber = dto.accountNameOrNumber,
                transactionId = dto.transactionId,
                invoiceNumber = dto.invoiceNumber.ifBlank {
                    existingLocal?.invoiceNumber.orEmpty()
                },
                note = dto.note,
                receiptLocalPath = existingLocal?.receiptLocalPath,
                receiptRemoteUrl = dto.receiptUrl?.takeIf { it.isNotBlank() } ?: existingLocal?.receiptRemoteUrl,
                isSynced = true
            )
        }
    }
}

data class CashSummary(
    val openingCash: Double = 0.0,
    val salesPaidIn: Double = 0.0,
    val salesGrossTotal: Double = 0.0,
    val dueCollectedIn: Double = 0.0,
    val manualCashIn: Double = 0.0,
    val expenseOut: Double = 0.0,
    val depositOut: Double = 0.0,
    /** Opening + SalesPaid + DueCollected + ManualCashIn - Expense - Deposit */
    val closingCash: Double = 0.0,
    /** All-time live cash balance currently available in hand */
    val allTimeCurrentCash: Double = 0.0,
    val todaySalesPaidIn: Double = 0.0,
    val todaySalesGrossTotal: Double = 0.0,
    val todayExpenseOut: Double = 0.0,
    val todayCashIn: Double = 0.0,
    val todayDepositOut: Double = 0.0,
    val handDepositOut: Double = 0.0,
    val bankDepositOut: Double = 0.0
)

sealed class CashLedgerRow(
    val id: String,
    val dateKey: String,
    val sortTimeMs: Long,
    val filterKey: String, // "sale", "expense", "cash_in", "deposit"
    val signedAmount: Double
) {
    data class SaleRow(
        val sale: SaleDto,
        val rowDateKey: String,
        val rowSortMs: Long,
        val cashReceived: Double
    ) : CashLedgerRow(
        id = "sale_${sale.id}",
        dateKey = rowDateKey,
        sortTimeMs = rowSortMs,
        filterKey = "sale",
        signedAmount = cashReceived
    )

    data class DuePaymentRow(
        val payment: PaymentDto,
        val rowDateKey: String,
        val rowSortMs: Long
    ) : CashLedgerRow(
        id = "due_${payment.id}",
        dateKey = rowDateKey,
        sortTimeMs = rowSortMs,
        filterKey = "sale",
        signedAmount = payment.amount
    )

    data class ExpenseRow(
        val expense: ExpenseDto,
        val rowSortMs: Long,
        val isTransferDeposit: Boolean = false
    ) : CashLedgerRow(
        id = "exp_${expense.id}",
        dateKey = expense.expenseDate,
        sortTimeMs = rowSortMs,
        filterKey = if (isTransferDeposit) "deposit" else "expense",
        signedAmount = -expense.amount
    )

    data class ManualRow(
        val entry: CashManualEntry
    ) : CashLedgerRow(
        id = "cash_${entry.id}",
        dateKey = entry.entryDate,
        sortTimeMs = entry.createdAtMs,
        filterKey = if (entry.kind == CashManualEntry.KIND_CASH_IN) "cash_in" else "deposit",
        signedAmount = if (entry.kind == CashManualEntry.KIND_CASH_IN) entry.amount else -entry.amount
    )
}

object CashCalculator {

    private fun isStandaloneCustomerPayment(p: PaymentDto): Boolean =
        p.partyType == "customer" &&
            p.direction == "in" &&
            !p.receiptNumber.startsWith("RCP-", ignoreCase = true) &&
            !p.referenceNote.trim().equals("Sale payment", ignoreCase = true)

    private fun extractDateKey(isoOrDate: String?): String {
        if (isoOrDate.isNullOrBlank()) return ""
        val trimmed = isoOrDate.trim()
        if (trimmed.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$"))) return trimmed
        val parsed = DateUtils.parseIsoDate(trimmed) ?: return trimmed.take(10)
        return DateUtils.formatMillisToDateKey(parsed.time)
    }

    private fun extractMillis(isoOrDate: String?, fallbackDateKey: String): Long {
        if (!isoOrDate.isNullOrBlank()) {
            DateUtils.parseIsoDate(isoOrDate)?.let { return it.time }
        }
        return if (fallbackDateKey.isNotBlank()) DateUtils.dateKeyToMillis(fallbackDateKey) else 0L
    }

    private fun matchesPeriod(dateKey: String, anchorDateKey: String, period: CashLedgerPeriod): Boolean {
        if (dateKey.isBlank()) return period == CashLedgerPeriod.ALL
        return when (period) {
            CashLedgerPeriod.TODAY -> dateKey == anchorDateKey
            CashLedgerPeriod.MONTH -> dateKey.take(7) == anchorDateKey.take(7)
            CashLedgerPeriod.ALL -> true
        }
    }

    private fun isBeforePeriod(dateKey: String, anchorDateKey: String, period: CashLedgerPeriod): Boolean {
        if (dateKey.isBlank()) return false
        return when (period) {
            CashLedgerPeriod.TODAY -> dateKey < anchorDateKey
            CashLedgerPeriod.MONTH -> dateKey.take(7) < anchorDateKey.take(7)
            CashLedgerPeriod.ALL -> false
        }
    }

    fun computeSummary(
        sales: List<SaleDto>,
        payments: List<PaymentDto>,
        expenses: List<ExpenseDto>,
        manualEntries: List<CashManualEntry>,
        period: CashLedgerPeriod,
        anchorDateKey: String = DateUtils.todayKey()
    ): CashSummary {
        val uniqueSales = sales.distinctBy { it.id }
        val uniquePayments = payments.distinctBy { it.id }.filter(::isStandaloneCustomerPayment)
        val uniqueExpenses = expenses.distinctBy { it.id }
            .filterNot { FinanceMetricsHelper.isLossExpenseCategory(it.category) }
        val uniqueManual = manualEntries.distinctBy { it.id }
        val mirroredExpenseIds = CashDepositSyncHelper.findMirroredExpenseIds(uniqueExpenses, uniqueManual)

        var openingCash = 0.0
        var salesPaidIn = 0.0
        var salesGrossTotal = 0.0
        var dueCollectedIn = 0.0
        var manualCashIn = 0.0
        var expenseOut = 0.0
        var depositOut = 0.0
        var handDepositOut = 0.0
        var bankDepositOut = 0.0

        var allTimeIn = 0.0
        var allTimeOut = 0.0

        var todaySalesPaid = 0.0
        var todaySalesGross = 0.0
        var todayExpense = 0.0
        var todayCashIn = 0.0
        var todayDeposit = 0.0

        val todayKey = DateUtils.todayKey()

        uniqueSales.forEach { sale ->
            val dk = extractDateKey(sale.createdAt)
            val paid = sale.paidAmount.coerceAtLeast(0.0)
            allTimeIn += paid
            if (dk == todayKey) {
                todaySalesPaid += paid
                todaySalesGross += sale.grandTotal.coerceAtLeast(0.0)
            }
            if (isBeforePeriod(dk, anchorDateKey, period)) {
                openingCash += paid
            } else if (matchesPeriod(dk, anchorDateKey, period)) {
                salesPaidIn += paid
                salesGrossTotal += sale.grandTotal.coerceAtLeast(0.0)
            }
        }

        uniquePayments.forEach { p ->
            val dk = extractDateKey(p.createdAt)
            val amt = p.amount.coerceAtLeast(0.0)
            allTimeIn += amt
            if (isBeforePeriod(dk, anchorDateKey, period)) {
                openingCash += amt
            } else if (matchesPeriod(dk, anchorDateKey, period)) {
                dueCollectedIn += amt
            }
        }

        uniqueExpenses.forEach { exp ->
            if (exp.id in mirroredExpenseIds) return@forEach
            val dk = extractDateKey(exp.expenseDate.ifBlank { exp.createdAt })
            val amt = exp.amount.coerceAtLeast(0.0)
            val isTransfer = FinanceMetricsHelper.isCashTransferOrDepositExpense(exp.category, exp.description)
            allTimeOut += amt
            if (dk == todayKey) {
                if (isTransfer) todayDeposit += amt else todayExpense += amt
            }
            if (isBeforePeriod(dk, anchorDateKey, period)) {
                openingCash -= amt
            } else if (matchesPeriod(dk, anchorDateKey, period)) {
                if (isTransfer) {
                    depositOut += amt
                    if (FinanceMetricsHelper.isHandCashDeposit(exp.category, exp.description, exp.paymentMethod)) {
                        handDepositOut += amt
                    } else {
                        bankDepositOut += amt
                    }
                } else {
                    expenseOut += amt
                }
            }
        }

        uniqueManual.forEach { entry ->
            val dk = extractDateKey(entry.entryDate)
            val amt = entry.amount.coerceAtLeast(0.0)
            if (entry.kind == CashManualEntry.KIND_CASH_IN) {
                allTimeIn += amt
                if (dk == todayKey) todayCashIn += amt
                if (isBeforePeriod(dk, anchorDateKey, period)) {
                    openingCash += amt
                } else if (matchesPeriod(dk, anchorDateKey, period)) {
                    manualCashIn += amt
                }
            } else {
                allTimeOut += amt
                if (dk == todayKey) todayDeposit += amt
                if (isBeforePeriod(dk, anchorDateKey, period)) {
                    openingCash -= amt
                } else if (matchesPeriod(dk, anchorDateKey, period)) {
                    depositOut += amt
                    if (CashDepositChannel.fromKey(entry.channel) == CashDepositChannel.HAND) {
                        handDepositOut += amt
                    } else {
                        bankDepositOut += amt
                    }
                }
            }
        }

        val closing = openingCash + salesPaidIn + dueCollectedIn + manualCashIn - expenseOut - depositOut
        return CashSummary(
            openingCash = CurrencyFormatter.round2(openingCash),
            salesPaidIn = CurrencyFormatter.round2(salesPaidIn),
            salesGrossTotal = CurrencyFormatter.round2(salesGrossTotal),
            dueCollectedIn = CurrencyFormatter.round2(dueCollectedIn),
            manualCashIn = CurrencyFormatter.round2(manualCashIn),
            expenseOut = CurrencyFormatter.round2(expenseOut),
            depositOut = CurrencyFormatter.round2(depositOut),
            closingCash = CurrencyFormatter.round2(closing),
            allTimeCurrentCash = CurrencyFormatter.round2(allTimeIn - allTimeOut),
            todaySalesPaidIn = CurrencyFormatter.round2(todaySalesPaid),
            todaySalesGrossTotal = CurrencyFormatter.round2(todaySalesGross),
            todayExpenseOut = CurrencyFormatter.round2(todayExpense),
            todayCashIn = CurrencyFormatter.round2(todayCashIn),
            todayDepositOut = CurrencyFormatter.round2(todayDeposit),
            handDepositOut = CurrencyFormatter.round2(handDepositOut),
            bankDepositOut = CurrencyFormatter.round2(bankDepositOut)
        )
    }

    fun buildRows(
        sales: List<SaleDto>,
        payments: List<PaymentDto>,
        expenses: List<ExpenseDto>,
        manualEntries: List<CashManualEntry>,
        period: CashLedgerPeriod,
        anchorDateKey: String = DateUtils.todayKey()
    ): List<CashLedgerRow> {
        val rows = ArrayList<CashLedgerRow>()

        sales.distinctBy { it.id }.forEach { sale ->
            val dk = extractDateKey(sale.createdAt)
            if (!matchesPeriod(dk, anchorDateKey, period)) return@forEach
            val paid = sale.paidAmount.coerceAtLeast(0.0)
            if (paid <= 0.009) return@forEach
            rows += CashLedgerRow.SaleRow(
                sale = sale,
                rowDateKey = dk,
                rowSortMs = extractMillis(sale.createdAt, dk),
                cashReceived = paid
            )
        }

        payments.distinctBy { it.id }.filter(::isStandaloneCustomerPayment).forEach { p ->
            val dk = extractDateKey(p.createdAt)
            if (!matchesPeriod(dk, anchorDateKey, period)) return@forEach
            if (p.amount <= 0.009) return@forEach
            rows += CashLedgerRow.DuePaymentRow(
                payment = p,
                rowDateKey = dk,
                rowSortMs = extractMillis(p.createdAt, dk)
            )
        }

        val nonLossExpenses = expenses.distinctBy { it.id }
            .filterNot { FinanceMetricsHelper.isLossExpenseCategory(it.category) }
        val mirroredExpenseIds = CashDepositSyncHelper.findMirroredExpenseIds(nonLossExpenses, manualEntries)
        nonLossExpenses
            .filterNot { it.id in mirroredExpenseIds }
            .forEach { exp ->
                val dk = extractDateKey(exp.expenseDate.ifBlank { exp.createdAt })
                if (!matchesPeriod(dk, anchorDateKey, period)) return@forEach
                if (exp.amount <= 0.009) return@forEach
                rows += CashLedgerRow.ExpenseRow(
                    expense = exp,
                    rowSortMs = extractMillis(exp.createdAt, dk),
                    isTransferDeposit = FinanceMetricsHelper.isCashTransferOrDepositExpense(exp.category, exp.description)
                )
            }

        manualEntries.distinctBy { it.id }.forEach { entry ->
            val dk = extractDateKey(entry.entryDate)
            if (!matchesPeriod(dk, anchorDateKey, period)) return@forEach
            rows += CashLedgerRow.ManualRow(entry)
        }

        return rows.sortedWith(
            compareByDescending<CashLedgerRow> { it.dateKey }
                .thenByDescending { it.sortTimeMs }
        )
    }
}

/**
 * Keeps cash deposits/withdrawals made in the Android app synchronized with Web
 * by mirroring them into `public.expenses` (payment_method = "cash") tagged with
 * `[cash-ref:<invoiceNumber>]` so neither platform double-counts or loses deductions.
 */
object CashDepositSyncHelper {
    private val CASH_REF_REGEX = Regex("\\[cash-ref:([^\\]]+)]", RegexOption.IGNORE_CASE)
    private val URL_REGEX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val INVOICE_CODE_REGEX = Regex("\\b(?:BNK|DEP|CIN)-\\d{6,8}-\\d{3,6}\\b", RegexOption.IGNORE_CASE)
    private val TRX_PREFIX_REGEX = Regex("^(?:trx\\s*id|tx\\s*id|txn\\s*id)\\s*[:\\-]?\\s*", RegexOption.IGNORE_CASE)
    private val NOTE_PREFIX_REGEX = Regex("^(?:নোট|মন্তব্য|note|comment)\\s*[:\\-]\\s*", RegexOption.IGNORE_CASE)
    private val HEADER_LABELS = setOf(
        "ব্যাংক জমা", "ব্যাংকে জমা", "bank deposit",
        "বিকাশ জমা", "bkash deposit",
        "নগদ জমা", "nagad deposit",
        "রকেট জমা", "rocket deposit",
        "হাতে হাতে জমা", "হাতে জমা", "hand cash deposit", "hand deposit",
        "ক্যাশ জমা", "cash deposit", "অন্যান্য জমা", "other deposit"
    )

    data class ParsedDepositExpense(
        val channel: CashDepositChannel,
        val accountNameOrNumber: String,
        val transactionId: String,
        val userNote: String
    )

    fun cashRefTag(invoiceNumber: String): String = "[cash-ref:${invoiceNumber.trim()}]"

    fun localExpenseId(invoiceNumber: String): String = "local-exp-cash-${invoiceNumber.trim()}"

    fun extractCashRef(description: String?): String? =
        description?.let { CASH_REF_REGEX.find(it)?.groupValues?.getOrNull(1)?.trim() }
            ?.takeIf { it.isNotBlank() }

    fun hasLegacyNoise(description: String?): Boolean {
        if (description.isNullOrBlank()) return false
        return CASH_REF_REGEX.containsMatchIn(description) ||
            URL_REGEX.containsMatchIn(description) ||
            INVOICE_CODE_REGEX.containsMatchIn(description) ||
            description.contains("TrxID:", ignoreCase = true)
    }

    fun stripCashRef(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text
            .replace(CASH_REF_REGEX, "")
            .replace(URL_REGEX, "")
            .replace(INVOICE_CODE_REGEX, "")
            .split("•")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString(" • ")
    }

    fun mirroredDepositRefs(manualEntries: List<CashManualEntry>): Set<String> =
        manualEntries
            .asSequence()
            .filter { it.kind != CashManualEntry.KIND_CASH_IN && it.invoiceNumber.isNotBlank() }
            .map { it.invoiceNumber.trim().lowercase() }
            .toSet()

    fun isMirroredByManualEntry(exp: ExpenseDto, mirroredRefs: Set<String>): Boolean {
        if (mirroredRefs.isEmpty()) return false
        val ref = extractCashRef(exp.description)?.lowercase() ?: return false
        return ref in mirroredRefs
    }

    /**
     * 1-to-1 matching between mirrored `public.expenses` deposit rows and local `cash_entries`.
     * Matches legacy `[cash-ref:...]` tags first, then clean tag-free rows by (date, amount, channel)
     * so neither platform double-counts even without embedding ugly tokens in `description`.
     */
    fun findMirroredExpenseIds(
        expenses: List<ExpenseDto>,
        manualEntries: List<CashManualEntry>
    ): Set<String> {
        val deposits = manualEntries
            .distinctBy { it.id }
            .filter { it.kind != CashManualEntry.KIND_CASH_IN }
        if (deposits.isEmpty() || expenses.isEmpty()) return emptySet()

        val matchedIds = mutableSetOf<String>()
        val remaining = deposits.toMutableList()

        // Pass 1: exact legacy [cash-ref:...] match
        for (exp in expenses) {
            val ref = extractCashRef(exp.description)?.lowercase() ?: continue
            val idx = remaining.indexOfFirst {
                it.invoiceNumber.isNotBlank() && it.invoiceNumber.trim().lowercase() == ref
            }
            if (idx >= 0) {
                matchedIds += exp.id
                remaining.removeAt(idx)
            }
        }

        // Pass 2: clean tag-free 1-to-1 match by date + amount + channel
        for (exp in expenses) {
            if (exp.id in matchedIds) continue
            if (!FinanceMetricsHelper.isCashTransferOrDepositExpense(exp.category, exp.description)) continue
            val expDate = exp.expenseDate.ifBlank { exp.createdAt.orEmpty() }.trim().take(10)
            val expAmt = CurrencyFormatter.round2(exp.amount)
            val expChannel = detectDepositChannel(exp.category, exp.description, exp.paymentMethod)
            val idx = remaining.indexOfFirst { entry ->
                val entryDate = entry.entryDate.trim().take(10)
                val entryAmt = CurrencyFormatter.round2(entry.amount)
                val entryChannel = CashDepositChannel.fromKey(entry.channel)
                entryDate == expDate &&
                    kotlin.math.abs(entryAmt - expAmt) < 0.01 &&
                    entryChannel == expChannel
            }
            if (idx >= 0) {
                matchedIds += exp.id
                remaining.removeAt(idx)
            }
        }

        return matchedIds
    }

    fun depositExpenseCategory(channelKey: String): String =
        when (CashDepositChannel.fromKey(channelKey)) {
            CashDepositChannel.BANK -> "Bank Deposit"
            CashDepositChannel.BKASH -> "bKash Deposit"
            CashDepositChannel.NAGAD -> "Nagad Deposit"
            CashDepositChannel.ROCKET -> "Rocket Deposit"
            CashDepositChannel.HAND -> "Hand Cash Deposit"
            CashDepositChannel.OTHER -> "Cash Deposit"
        }

    fun detectDepositChannel(category: String?, description: String?, paymentMethod: String?): CashDepositChannel {
        val cat = category?.trim().orEmpty().lowercase()
        val cleanDesc = stripCashRef(description).lowercase()
        val combined = "$cat $cleanDesc"
        return when {
            combined.contains("bkash") || combined.contains("বিকাশ") -> CashDepositChannel.BKASH
            combined.contains("nagad") || combined.contains("নগদ অ্যাপ") || combined.contains("নগদ জমা") -> CashDepositChannel.NAGAD
            combined.contains("rocket") || combined.contains("রকেট") -> CashDepositChannel.ROCKET
            combined.contains("bank") || combined.contains("ব্যাংক") -> CashDepositChannel.BANK
            combined.contains("hand") || combined.contains("হাতে") || combined.contains("হাত জমা") ||
                combined.contains("মালিক") || combined.contains("বস") -> CashDepositChannel.HAND
            FinanceMetricsHelper.isHandCashDeposit(category, description, paymentMethod) -> CashDepositChannel.HAND
            else -> CashDepositChannel.OTHER
        }
    }

    fun parseDepositExpenseDescription(
        category: String?,
        description: String?,
        paymentMethod: String?
    ): ParsedDepositExpense {
        val channel = detectDepositChannel(category, description, paymentMethod)
        val rawParts = description.orEmpty()
            .replace(CASH_REF_REGEX, "")
            .replace(URL_REGEX, "")
            .replace(INVOICE_CODE_REGEX, "")
            .split("•")
            .map { it.trim() }
            .filter { it.isNotBlank() }

        var account = ""
        var txId = ""
        val noteParts = mutableListOf<String>()

        rawParts.forEach { part ->
            val lower = part.lowercase()
            when {
                lower in HEADER_LABELS -> Unit
                TRX_PREFIX_REGEX.containsMatchIn(part) -> {
                    val cleaned = part.replaceFirst(TRX_PREFIX_REGEX, "").trim()
                    if (cleaned.isNotBlank()) txId = cleaned
                }
                NOTE_PREFIX_REGEX.containsMatchIn(part) -> {
                    val cleaned = part.replaceFirst(NOTE_PREFIX_REGEX, "").trim()
                    if (cleaned.isNotBlank()) noteParts += cleaned
                }
                account.isBlank() -> account = part
                else -> noteParts += part
            }
        }

        val hasStructuredNote = rawParts.any { NOTE_PREFIX_REGEX.containsMatchIn(it) || TRX_PREFIX_REGEX.containsMatchIn(it) }
        val userNote = noteParts.joinToString(" • ")
        if (!hasStructuredNote && rawParts.size == 1 && account.length > 40) {
            return ParsedDepositExpense(
                channel = channel,
                accountNameOrNumber = "",
                transactionId = txId,
                userNote = account
            )
        }
        return ParsedDepositExpense(
            channel = channel,
            accountNameOrNumber = account,
            transactionId = txId,
            userNote = userNote
        )
    }

    /**
     * Clean human-readable label synced to `public.expenses.description` for Web:
     * only the bank/account name, or "হাতে হাতে" for hand cash — no codes, tokens, or links.
     */
    fun buildDepositExpenseDescription(entry: CashManualEntry): String {
        val channel = CashDepositChannel.fromKey(entry.channel)
        val cleanAccount = entry.accountNameOrNumber.trim()
        if (cleanAccount.isNotBlank()) return cleanAccount
        return when (channel) {
            CashDepositChannel.BANK -> "ব্যাংক"
            CashDepositChannel.BKASH -> "বিকাশ"
            CashDepositChannel.NAGAD -> "নগদ"
            CashDepositChannel.ROCKET -> "রকেট"
            CashDepositChannel.HAND -> "হাতে হাতে"
            CashDepositChannel.OTHER -> "ক্যাশ"
        }
    }

    fun cleanLegacyDepositDescription(category: String?, description: String?, paymentMethod: String?): String {
        val parsed = parseDepositExpenseDescription(category, description, paymentMethod)
        if (parsed.accountNameOrNumber.isNotBlank()) return parsed.accountNameOrNumber
        return when (parsed.channel) {
            CashDepositChannel.BANK -> "ব্যাংক"
            CashDepositChannel.BKASH -> "বিকাশ"
            CashDepositChannel.NAGAD -> "নগদ"
            CashDepositChannel.ROCKET -> "রকেট"
            CashDepositChannel.HAND -> "হাতে হাতে"
            CashDepositChannel.OTHER -> "ক্যাশ"
        }
    }
}

class CashLedgerStore(private val context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun safeBizKey(businessId: String): String =
        businessId.trim().ifBlank { "default" }
            .replace(Regex("[^a-zA-Z0-9_-]"), "_")

    private fun ledgerFile(businessId: String): File =
        File(context.filesDir, "cash_ledger_${safeBizKey(businessId)}.json")

    private fun receiptsDir(): File =
        File(context.filesDir, "cash_receipts").apply { if (!exists()) mkdirs() }

    fun load(businessId: String): List<CashManualEntry> {
        if (businessId.isBlank()) return emptyList()
        val file = ledgerFile(businessId)
        if (!file.exists()) return emptyList()
        return runCatching {
            val raw = file.readText()
            if (raw.isBlank()) emptyList()
            else json.decodeFromString<List<CashManualEntry>>(raw)
                .distinctBy { it.id }
                .sortedByDescending { it.createdAtMs }
        }.getOrDefault(emptyList())
    }

    private fun save(businessId: String, entries: List<CashManualEntry>) {
        if (businessId.isBlank()) return
        val file = ledgerFile(businessId)
        val tmp = File(context.filesDir, "${file.name}.tmp")
        runCatching {
            tmp.writeText(json.encodeToString(entries))
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }.onFailure {
            runCatching { file.writeText(json.encodeToString(entries)) }
        }
    }

    fun copyReceiptToDurableStorage(sourceUri: Uri?): String? {
        if (sourceUri == null) return null
        return runCatching {
            val target = File(receiptsDir(), "receipt_${UUID.randomUUID()}.jpg")
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (target.exists() && target.length() > 0L) target.absolutePath else null
        }.getOrNull()
    }

    fun addEntry(businessId: String, entry: CashManualEntry): List<CashManualEntry> {
        val current = load(businessId)
        val updated = (listOf(entry.copy(businessId = businessId)) + current)
            .distinctBy { it.id }
            .sortedByDescending { it.createdAtMs }
        save(businessId, updated)
        return updated
    }

    fun deleteEntry(businessId: String, entryId: String): List<CashManualEntry> {
        val current = load(businessId)
        val removed = current.firstOrNull { it.id == entryId }
        val updated = current.filterNot { it.id == entryId }
        save(businessId, updated)
        removed?.receiptLocalPath?.let { path ->
            runCatching {
                val f = File(path)
                if (f.exists()) f.delete()
            }
        }
        return updated
    }

    fun replaceAll(businessId: String, entries: List<CashManualEntry>): List<CashManualEntry> {
        val cleaned = entries
            .distinctBy { it.id }
            .sortedByDescending { it.createdAtMs }
        save(businessId, cleaned)
        return cleaned
    }

    fun remapEntryAfterSync(businessId: String, localId: String, serverEntry: CashManualEntry): List<CashManualEntry> {
        val current = load(businessId)
        val existing = current.firstOrNull { it.id == localId }
        val merged = serverEntry.copy(
            receiptLocalPath = existing?.receiptLocalPath ?: serverEntry.receiptLocalPath,
            receiptRemoteUrl = serverEntry.receiptRemoteUrl ?: existing?.receiptRemoteUrl,
            invoiceNumber = serverEntry.invoiceNumber.ifBlank { existing?.invoiceNumber.orEmpty() },
            isSynced = true
        )
        val updated = (listOf(merged) + current.filterNot { it.id == localId || it.id == merged.id })
            .distinctBy { it.id }
            .sortedByDescending { it.createdAtMs }
        save(businessId, updated)
        return updated
    }
}
