package com.letrahoo.monee.data

import kotlin.uuid.Uuid

internal data class QuickScope(val userId: String, val ledgerId: String)
internal data class QuickSubmission(val input: TransactionInput, val key: String)

// Keep the exact request until the server returns a receipt or definitively rejects it.
// Unmounting the form or losing the network must not mint another idempotency key.
internal class QuickRequests {
    private val pending = mutableMapOf<QuickScope, QuickSubmission>()
    operator fun get(scope: QuickScope) = pending[scope]
    fun prepare(scope: QuickScope, input: TransactionInput): QuickSubmission {
        require(scope.userId.isNotBlank() && scope.ledgerId.isNotBlank())
        val submission = pending.getOrPut(scope) { QuickSubmission(input, Uuid.random().toString()) }
        require(submission.input == input) { "请先核对上一笔的保存结果" }
        return submission
    }

    fun finish(scope: QuickScope, request: QuickSubmission) {
        if (pending[scope] == request) pending.remove(scope)
    }
}

// Only format a preview. Go validates and accounts for the final amount.
internal fun quickMinor(value: String): Long? {
    if (!Regex("[0-9]{1,11}([.][0-9]{1,2})?").matches(value)) return null
    val digits = value.substringBefore('.') + value.substringAfter('.', "").padEnd(2, '0')
    return digits.toLongOrNull()?.takeIf { it in 1..1_000_000_000_000L }
}

internal val LedgerInfo.writable get() = role == "owner" || role == "editor"

internal fun initialBook(books: List<LedgerInfo>, invites: List<LedgerInvitation>): String? =
    if (invites.isEmpty()) books.singleOrNull()?.id else null

internal fun acceptedBook(target: LedgerInvitation, books: List<LedgerInfo>): LedgerInfo? =
    books.singleOrNull { it.id == target.ledgerId }
