package com.redwar.core

import com.redwar.core.Resource.METAL
import com.redwar.core.Resource.OIL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SuppliesTest {
    private val cost = 10_000_000L
    private val few = mapOf("20012" to 258, "20019" to 284)
    private fun storages(metal: Long, oil: Long) = mapOf(METAL to Storage(metal, 39_281_550), OIL to Storage(oil, 32_351_551))
    private fun total(resource: Resource, items: Map<String, Int>) = items.entries.sumOf { (id, count) -> (resource.cards[id] ?: 0) * count }

    @Test fun asManyRoundsAsFit() {
        val plan = Supplies.withCards(storages(28_514_196, 31_816_314), cost, Int.MAX_VALUE, few)!!
        assertEquals("There's no room for more oil", 3, plan.rounds)
        assertEquals("Only as much as that takes", mapOf("20012" to 5), plan.items)

        val next = Supplies.withCards(storages(14_196, 1_816_314), cost, Int.MAX_VALUE, few)!!
        assertEquals(3 to mapOf("20012" to 100, "20019" to 94), next.rounds to next.items)
        val once = Supplies.withCards(storages(14_196, 1_816_314), cost, 1, few)!!
        assertEquals(1 to mapOf("20012" to 34, "20019" to 28), once.rounds to once.items)

        val rest = Supplies.withCards(storages(14_196, 1_816_314), cost, Int.MAX_VALUE, mapOf("20012" to 70, "20019" to 284))!!
        assertEquals("Both have to be enough for it", 2 to mapOf("20012" to 67, "20019" to 61), rest.rounds to rest.items)
    }

    @Test fun nothingIsUsedInVain() {
        assertNull("There's no metal", Supplies.withCards(storages(14_196, 1_816_314), cost, Int.MAX_VALUE, mapOf("20019" to 284)))
        val enough = Supplies.withCards(storages(39_000_000, 32_000_000), cost, Int.MAX_VALUE, few)!!
        assertEquals(3 to emptyMap<String, Int>(), enough.rounds to enough.items)
        assertNull("It never fits", Supplies.withCards(storages(39_000_000, 32_000_000), 35_000_000, 1, few))
    }

    @Test fun packsAreForWhatIsMissing() {
        val packs = mapOf("20822" to 24, "20810" to 54, "20377" to 97)
        val plan = Supplies.withPacks(storages(14_196, 1_816_314), cost, Int.MAX_VALUE, packs)!!
        assertEquals("One kind is quicker than two", 3 to mapOf("20822" to 3), plan.rounds to plan.items)
        val opened = mapOf("20817" to 3, "20818" to 3)
        assertEquals("What was in them is enough", 3, Supplies.withCards(storages(14_196, 1_816_314), cost, Int.MAX_VALUE, opened)!!.rounds)

        val some = Supplies.withPacks(storages(14_196, 1_816_314), cost, 1, packs + mapOf("20012" to 30, "20019" to 284))!!
        assertEquals("Own cards come first", mapOf("20810" to 1), some.items)
        assertNull(Supplies.withPacks(storages(14_196, 1_816_314), cost, 1, few))
    }

    @Test fun choices() {
        val metal = METAL.cards
        assertEquals("A large one makes the small ones superfluous", mapOf("20817" to 1), Supplies.choose(1_490_000, 20_000_000, metal, mapOf("20817" to 2, "20006" to 9)))
        assertNull("There's no room for it", Supplies.choose(1_490_000, 5_000_000, metal, mapOf("20817" to 1, "20006" to 9)))
        assertEquals(emptyMap<String, Int>(), Supplies.choose(0, 0, metal, mapOf("20817" to 1)))
        val several = mapOf("20817" to 5, "20012" to 258)
        assertEquals("That would be far too much", mapOf("20012" to 5), Supplies.choose(1_490_000, 20_000_000, metal, several))
        assertEquals(mapOf("20817" to 3), Supplies.choose(29_985_804, 39_000_000, metal, several))

        val random = Random(5)
        repeat(3_000) {
            val bag = metal.keys.filter { random.nextInt(3) == 0 }.associateWith { random.nextInt(1, 200) }
            val wanted = random.nextLong(1, 60_000_000)
            val room = wanted + random.nextLong(0, 12_000_000)
            val chosen = Supplies.choose(wanted, room, metal, bag) ?: return@repeat
            val sum = total(METAL, chosen)
            assertTrue("$wanted..$room: $chosen of $bag", sum in wanted..room && chosen.all { (id, count) -> count in 1..bag.getValue(id) })
            assertTrue("None of them could be left out: $wanted $chosen", chosen.keys.all { sum - metal.getValue(it) < wanted })
        }
    }

    /** Each card is worth what its name says in the game, and no number is there twice. */
    @Test fun numbers() {
        assertEquals(24, (METAL.cards.keys + OIL.cards.keys).size)
        assertEquals(METAL.cards.values.sorted(), OIL.cards.values.sorted())
        assertEquals(300_000L to 10_000_000L, METAL.cards["20012"] to OIL.cards["20818"])
        assertTrue(Resource.PACKS.keys.none { it in METAL.cards || it in OIL.cards })
    }
}
