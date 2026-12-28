package com.redwar.desktop

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DetailLogTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun samplesAreFlushedAndRedactedBeforeClosing() {
        val link = "https://game.invalid/?openid=player-example&openkey=sample%2Flogin"
        DetailLog(folder.root, listOf(link)) { error(it) }.use { log ->
            log.note("$link player-example sample/login token=other-value")
            val sample = JSONObject().put("cpu", 100L).put("gameCpu", 60L).put("handles", 20)
                .put("memory", 123L shl 20).put("rss", 47L shl 20).put("peakRss", 50L shl 20)
                .put("text", "40 frames/s\ngraphics memory: textures have 8.1")
            log.sample(sample)
            log.sample(sample.put("cpu", 200L).put("gameCpu", 90L))
            val text = log.file.readText()
            for (secret in listOf("player-example", "sample/login", "sample%2Flogin", "other-value")) assertFalse(secret in text)
            for (part in listOf("40 frames/s", "graphics memory", "private 123", "working set 47", "handles 20", "game thread")) assertTrue(part in text)
        }
    }

    @Test fun windowsHaveTheirOwnFilesAndLateSamplesAreIgnored() {
        val first = DetailLog(folder.root, emptyList()) { error(it) }
        val second = DetailLog(folder.root, emptyList()) { error(it) }
        assertNotEquals(first.file, second.file)
        first.note("first window")
        first.close()
        val before = first.file.readText()
        first.note("late")
        second.use { it.note("second window") }
        assertEquals(before, first.file.readText())
        assertTrue("second window" in second.file.readText())
        assertFalse("first window" in second.file.readText())
    }
}
