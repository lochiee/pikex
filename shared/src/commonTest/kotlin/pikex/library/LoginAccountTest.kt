package pikex.library

import kotlin.test.*

class LoginAccountTest {
    @Test fun normalizesEmailAndInternationalPhoneInput() {
        assertEquals("fixture@example.com", normalizeLoginAccount(" \u200Bfixture@example.com "))
        assertEquals("fixture-user", normalizeLoginAccount("fixture-user"))
        assertEquals("+12025550123", normalizeLoginAccount("202 555-0123", "+1"))
        assertEquals("+12025550123", normalizeLoginAccount("＋１（２０２）５５５０１２３", "86"))
        assertEquals("+442079460123", normalizeLoginAccount("0044 20 7946 0123"))
        assertEquals("+819012345678", normalizeLoginAccount("090-1234-5678", "81"))
    }
    @Test fun rejectsInvalidInputWithoutSilentlyRemovingLetters() {
        for (input in listOf("", "two accounts", "test\nuser")) assertFailsWith<CatalogFailure> { normalizeLoginAccount(input) }
        for (input in listOf("abc2025550123", "123", "+0123456789", "+1234567890123456")) {
            assertFailsWith<CatalogFailure> { normalizeLoginAccount(input, "1") }
        }
        assertFailsWith<CatalogFailure> { normalizeLoginAccount("2025550123", "0") }
    }
}
