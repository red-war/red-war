package com.redwar.core

/** Flows to do one after another, with a single tap. */
class Preset(val items: MutableList<Item> = mutableListOf(), val intervalMillis: Long = 0L) {
    val enabled get() = items.filter { it.isOn }

    /** Both platforms run exactly the checked rows in display order, with the choices made at the time of starting. */
    inline fun tasks(compile: (String) -> FlowProgram) = enabled.map { item ->
        FlowRunner.Task(compile(item.flow), item.args.toMap(), intervalMillis)
    }

    class Item(
        /** Its path in the [FlowLibrary]. */
        var flow: String,
        /** Whether it's done at all. */
        var isOn: Boolean = true,
        /** What was chosen for its parameters, by their [Flow.paths]. */
        val args: MutableMap<String, String> = mutableMapOf(),
    )
}
