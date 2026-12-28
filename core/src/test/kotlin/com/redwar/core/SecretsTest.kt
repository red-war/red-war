package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SecretsTest {
    private val link = "https://tankstorm-qqgame.sincetimes.com/?openid=ABCDEF1234567890&openkey=0123%2F456789AB&pf=qqgame"

    @Test
    fun linksLoseTheirParameters() {
        assertEquals("opened https://tankstorm-qqgame.sincetimes.com/?*** at once", Secrets.redact("opened $link at once", emptyList()))
    }

    @Test
    fun valuesOfTheLinkGoEverywhere() {
        val text = "player ABCDEF1234567890 with 0123/456789AB, 0123%2F456789AB on qqgame"
        assertEquals("player *** with ***, *** on qqgame", Secrets.redact(text, listOf(link)))
    }

    @Test
    fun aLargeLogIsRedactedAcrossReadsAndBetweenLines() {
        val prefix = "12:00:00.000 " + "测".repeat(65_510)
        val entry = "$prefix $link\nopenkey=\n  private-value\n"
        val text = entry + "12:00:01.000 0123/456789AB\n" + entry
        val output = java.io.StringWriter()
        Secrets.redactLog(text.reader().buffered(17), output, listOf(link))
        assertEquals(Secrets.redact(text, listOf(link)), output.toString())
    }

    @Test
    fun knownNamesLoseTheirValues() {
        assertEquals("p_skey=***; uin: *** \"token\":\"***\"", Secrets.redact("p_skey=abc*def; uin: o12345 \"token\":\"xyz\"", emptyList()))
    }
}
