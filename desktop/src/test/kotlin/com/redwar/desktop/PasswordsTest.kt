package com.redwar.desktop

import com.redwar.core.Login
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PasswordsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun eachLoginHasItsOwn() {
        val file = folder.root.resolve("passwords.json")
        val (first, second) = listOf(Login("a", "first"), Login("b", "second"))
        assertEquals("", Passwords(file)[first])
        Passwords(file).run {
            set(first, "01")
            set(second, "02")
            set(second, "03")
            set(first, null)
        }
        Passwords(file).run {
            assertEquals("", get(first))
            assertEquals("03", get(second))
        }
    }
}
