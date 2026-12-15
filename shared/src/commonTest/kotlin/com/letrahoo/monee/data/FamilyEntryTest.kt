package com.letrahoo.monee.data

import kotlin.test.*

class FamilyEntryTest {
    private val own = LedgerInfo("own", "日常", "owner", 1, 1)
    private val shared = LedgerInfo("shared", "日常", "editor", 2, 2)
    private val invite = LedgerInvitation("invite", shared.id, shared.name, "editor", "小禾")

    @Test
    fun invitationsTakePriorityAndNeverRedirectToAnotherBook() {
        assertNull(initialBook(listOf(own), listOf(invite)))
        assertEquals("own", initialBook(listOf(own), emptyList()))
        assertNull(initialBook(listOf(own, shared), emptyList()))
        assertEquals(shared, acceptedBook(invite, listOf(own, shared)))
        assertNull(acceptedBook(invite, listOf(own)))
        assertFalse(shared.copy(role = "viewer").writable)
        assertFalse(shared.copy(role = "unknown").writable)
        assertTrue(shared.writable)
    }

    @Test
    fun decimalPreviewNeverRoundsOrGuesses() {
        assertEquals(1L, quickMinor("0.01"))
        assertEquals(1320L, quickMinor("13.2"))
        assertEquals(1_000_000_000_000L, quickMinor("10000000000"))
        for (bad in listOf("", "0", "1.", ".01", "0.000", "-1", "1.299", "1e2", "10000000000.01")) {
            assertNull(quickMinor(bad))
        }
    }

    @Test
    fun lostResponsesKeepOriginalInputIsolatedUntilAcknowledged() {
        val state = QuickRequests()
        val scope = QuickScope("a", "shared")
        val input = TransactionInput(amount = "12.30", account = "现金")
        val sent = state.prepare(scope, input)
        assertSame(sent, state.prepare(scope, input))
        assertFailsWith<IllegalArgumentException> { state.prepare(scope, input.copy(amount = "20")) }
        assertNull(state[scope.copy(userId = "b")])
        assertNull(state[scope.copy(ledgerId = "own")])
        state.finish(scope, sent)
        val next = state.prepare(scope, input)
        assertNotEquals(sent.key, next.key)
        state.finish(scope, sent)
        assertSame(next, state[scope])
        assertNull(QuickRequests()[scope])
    }
}
