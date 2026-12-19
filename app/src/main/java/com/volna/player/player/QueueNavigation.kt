package com.volna.player.player

/** Preserve the regular queue's manual wraparound, without treating an unknown item as index zero. */
internal fun adjacentQueueIndex(current: Int, size: Int, delta: Int): Int? {
    if (size < 2 || current !in 0 until size) return null
    require(delta == -1 || delta == 1)
    return when (val next = current + delta) {
        -1 -> size - 1
        size -> 0
        else -> next
    }
}
