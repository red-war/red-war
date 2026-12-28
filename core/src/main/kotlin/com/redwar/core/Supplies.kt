package com.redwar.core

/**
 * What the player's storages can be filled up with. There are cards for each resource in many sizes, and packs with a card for each of them.
 * The numbers of these items stay the same, unlike their names. The game doesn't let anybody use a card that there isn't enough room for.
 */
enum class Resource(
    val word: String,
    /** Says how much there is while the mouse is on it. */
    val tip: String,
    /** How much the cards are worth, by their numbers. */
    val cards: Map<String, Long>,
) {
    METAL("金属", "#tipMetal", worth(
        20006 to 1, 20007 to 5, 20008 to 10, 20009 to 15, 20010 to 20, 20011 to 25, 20012 to 30, 20051 to 50, 20029 to 100, 20030 to 200,
        20116 to 500, 20817 to 1_000,
    )),
    OIL("石油", "#tipOil", worth(
        20013 to 1, 20014 to 5, 20015 to 10, 20016 to 15, 20017 to 20, 20018 to 25, 20019 to 30, 20050 to 50, 20024 to 100, 20025 to 200,
        20117 to 500, 20818 to 1_000,
    ));

    companion object {
        /** How much of each resource there is in a pack. */
        val PACKS = worth(
            20903 to 1, 20808 to 5, 20821 to 10, 20809 to 20, 20377 to 50, 20810 to 100, 20904 to 150, 20811 to 200, 20835 to 500,
            20848 to 600, 20822 to 1_000, 20849 to 1_500, 20823 to 2_000,
        )
    }
}

/** The sizes are given in units of 10,000, like in the names. */
private fun worth(vararg sizes: Pair<Int, Int>) = sizes.associate { (number, size) -> "$number" to size * 10_000L }

/** One of the player's storages. */
class Storage(val current: Long, val capacity: Long)

/** How to get enough of every resource for something that can be done several times. */
object Supplies {
    /** How many times it's enough for, and how many to use of each kind of card, or of pack. */
    class Plan(val rounds: Int, val items: Map<String, Int>)

    /** Nothing takes more than this many times in a row. */
    private const val MOST = 1_000

    /** Uses cards. As many rounds as possible are best, because it takes the player a while to get to the cards and back. */
    fun withCards(storages: Map<Resource, Storage>, cost: Long, most: Int, bag: Map<String, Int>): Plan? = plan(storages, cost, most) { wanted ->
        val items = mutableMapOf<String, Int>()
        for ((resource, storage) in storages) {
            items += choose(wanted.getValue(resource), storage.capacity - storage.current, resource.cards, bag) ?: return@plan null
        }
        items
    }

    /** Opens packs for what the cards aren't enough for. What's in them has to be used afterwards. */
    fun withPacks(storages: Map<Resource, Storage>, cost: Long, most: Int, bag: Map<String, Int>): Plan? = plan(storages, cost, most) { wanted ->
        var missing = 0L
        var room = Long.MAX_VALUE
        for ((resource, storage) in storages) {
            val own = fill(wanted.getValue(resource), resource.cards, bag).entries.sumOf { (id, count) -> resource.cards.getValue(id) * count }
            missing = maxOf(missing, wanted.getValue(resource) - own)
            room = minOf(room, storage.capacity - storage.current - own)
        }
        choose(missing, room, Resource.PACKS, bag)
    }

    private fun plan(storages: Map<Resource, Storage>, cost: Long, most: Int, choose: (Map<Resource, Long>) -> Map<String, Int>?): Plan? {
        val possible = minOf(storages.values.minOf { it.capacity } / cost, most.toLong(), MOST.toLong()).toInt()
        return (possible downTo 1).firstNotNullOfOrNull { rounds ->
            choose(storages.mapValues { (_, storage) -> maxOf(0, rounds * cost - storage.current) })?.let { Plan(rounds, it) }
        }
    }

    /** Takes as many of the largest ones as possible without going beyond what's wanted. */
    private fun fill(wanted: Long, worth: Map<String, Long>, bag: Map<String, Int>): Map<String, Int> {
        var rest = wanted
        return worth.entries.sortedByDescending { it.value }.associate { (id, size) ->
            val count = minOf(rest / size, (bag[id] ?: 0).toLong()).toInt()
            rest -= count * size
            id to count
        }.filterValues { it > 0 }
    }

    /** Chooses what's worth at least that much together, but not more than there is room for. Returns null if that isn't possible. */
    fun choose(wanted: Long, room: Long, worth: Map<String, Long>, bag: Map<String, Int>): Map<String, Int>? {
        if (wanted <= 0) return emptyMap()
        val sizes = worth.entries.filter { (bag[it.key] ?: 0) > 0 }.sortedByDescending { it.value }
        // Each kind takes a while to use, so a little more than necessary is better than another one
        val ways = sizes.indices.mapNotNull { i -> chooseFrom(sizes.take(i + 1).associate { it.toPair() }, wanted, room, bag) }
        fun total(way: Map<String, Int>) = way.entries.sumOf { (id, count) -> worth.getValue(id) * count }
        return ways.firstOrNull { total(it) <= wanted + wanted / 20 } ?: ways.minByOrNull(::total)
    }

    private fun chooseFrom(worth: Map<String, Long>, wanted: Long, room: Long, bag: Map<String, Int>): Map<String, Int>? {
        val chosen = fill(wanted, worth, bag).toMutableMap()
        var total = chosen.entries.sumOf { (id, count) -> worth.getValue(id) * count }
        if (total < wanted) {
            // All of those that are left are larger than what's missing, so it takes one more
            val left = worth.filterKeys { (bag[it] ?: 0) > (chosen[it] ?: 0) }
            val last = left.minByOrNull { it.value }?.takeIf { total + it.value <= room } ?: return null
            chosen.merge(last.key, 1, Int::plus)
            total += last.value
        }
        // With that one, some of the small ones may not be needed any more
        for ((id, size) in worth.entries.sortedBy { it.value }) {
            val count = chosen[id] ?: continue
            val spare = minOf((total - wanted) / size, count.toLong()).toInt()
            total -= spare * size
            if (spare == count) chosen -= id else chosen[id] = count - spare
        }
        return chosen.takeIf { total <= room }
    }
}
