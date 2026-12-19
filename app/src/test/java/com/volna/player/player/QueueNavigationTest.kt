package com.volna.player.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueNavigationTest {
    @Test
    fun repeatedNavigationKeepsTargetsInSameQueue() {
        val queue = listOf("first", "second", "third")
        var current = 0
        val visited = List(3) {
            current = adjacentQueueIndex(current, queue.size, 1)!!
            queue[current]
        }
        assertEquals(listOf("second", "third", "first"), visited)
        assertEquals(2, adjacentQueueIndex(current, queue.size, -1))
    }

    @Test
    fun absentAndSingleItemHaveNoQueueDestination() {
        assertNull(adjacentQueueIndex(-1, 3, 1))
        assertNull(adjacentQueueIndex(0, 1, 1))
        assertNull(adjacentQueueIndex(0, 0, -1))
    }
}
