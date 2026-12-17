package loop.core.waiting

import loop.core.verify.DiffEntry

/**
 * The scale of a verified result (op-17), for the anchor of its approval wait: the [files] its commit changes against
 * its base, the lines [added] and [removed] in them, and the files among them whose lines could not be counted. Loop
 * counts it host side with git, so it is a fact of the verification, never a number an agent wrote.
 */
data class DiffScale(
    val files: Int,
    val added: Int,
    val removed: Int,
    val uncounted: Int = 0,
) {
    /** The value a wait record keeps under [WaitKeys.DIFF], read back by [parse]. */
    fun wire(): String = "$files,$added,$removed,$uncounted"

    /** The scale as a sentence, as `3 files changed, 42 lines added, 7 lines removed.` */
    fun sentence(): String {
        val parts =
            listOfNotNull(
                "${plural(files, "file")} changed",
                "${plural(added, "line")} added",
                "${plural(removed, "line")} removed",
                uncounted.takeIf { it > 0 }?.let { "${plural(it, "file")} not counted" },
            )
        return parts.joinToString(", ") + "."
    }

    companion object {
        private const val PARTS = 4

        /** The scale of the files git listed, null when it listed none. */
        fun of(entries: List<DiffEntry>): DiffScale? {
            if (entries.isEmpty()) return null
            val counted = entries.filter { it.counted }
            return DiffScale(entries.size, counted.sumOf { it.added }, counted.sumOf { it.deleted }, entries.size - counted.size)
        }

        /** The scale [wire] wrote, null for none or a value that does not read as four counts. */
        fun parse(wire: String?): DiffScale? {
            val counts = wire?.split(',')?.map { it.toIntOrNull()?.takeIf { n -> n >= 0 } } ?: return null
            if (counts.size != PARTS || counts.any { it == null }) return null
            val (files, added, removed, uncounted) = counts.map { it!! }
            return DiffScale(files, added, removed, uncounted)
        }

        private fun plural(
            count: Int,
            noun: String,
        ): String = if (count == 1) "1 $noun" else "$count ${noun}s"
    }
}
