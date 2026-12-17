package loop.core.channel

import loop.api.LoopMarker

/** [this], a comment Loop posts, without the marker that ends it (op-12), so a test checks how its text ends. */
internal fun String.withoutMarker(): String {
    check(LoopMarker.carries(this)) { "no marker ends $this" }
    return lines()
        .dropLastWhile { it.isBlank() }
        .dropLast(1)
        .joinToString("\n")
        .trimEnd()
}
