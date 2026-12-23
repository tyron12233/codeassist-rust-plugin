package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ProcessTreeTest {
    @Test fun findsEverythingBelowAProcess() {
        val parents = mapOf(10 to 1, 11 to 10, 12 to 10, 13 to 12, 20 to 1, 21 to 20)
        assertEquals(listOf(10, 11, 12, 13), ProcessTree.under(10, parents))
        assertEquals(listOf(21), ProcessTree.under(21, parents))
        assertEquals(listOf(7), ProcessTree.under(7, mapOf(7 to 7)))
    }

    @Test fun readsTheParentWhateverTheNameIs() {
        assertEquals(442, ProcessTree.parentIn("24335 (com.tyron.code) S 442 442 0"))
        assertEquals(9, ProcessTree.parentIn("12 (a) S 1 (b)) R 9 12"))
        assertEquals(null, ProcessTree.parentIn(""))
    }
}
