package io.github.bluntvoice.androidgamepad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServiceSelectionTest {
    private val pkg = BuildConfig.APPLICATION_ID
    private val full = "$pkg/$pkg.ControllerService"
    private val short = "$pkg/.ControllerService"
    private val others = "other.pkg/.Reader:other.pkg/other.pkg.Reader\$Second:$pkg/.ControllerServiceExtra"

    @Test fun enablePreservesOtherServicesLiterallyAndNeverRestartsAnEnabledService() {
        var raw = others
        val writes = mutableListOf<String>()
        val selection = ServiceSelection({ raw }) { raw = it; writes.add(it) }
        repeat(2) { selection.recover(false) { error("should not rebind") } }
        assertEquals(listOf("$others:$full"), writes)
    }

    @Test fun rebindOnlyRemovesOwnComponentAndRestoresItsPosition() {
        for (name in listOf(short, full)) {
            val initial = "$name:$others"
            var raw = initial
            val writes = mutableListOf<String>()
            ServiceSelection({ raw }) { raw = it; writes.add(it) }.recover(true) {
                assertEquals(others, raw)
            }
            assertEquals(listOf(others, initial), writes)
        }
    }

    @Test fun emptyListAndOnlyOurService() {
        var raw = ""
        val selection = ServiceSelection({ raw }) { raw = it }
        selection.recover(false) { error("unexpected toggle") }
        assertEquals(full, raw)
        selection.recover(true) { assertEquals("", raw) }
        assertEquals(full, raw)
    }

    @Test fun malformedInputOrConcurrentEditAbortsWithoutWriting() {
        for (value in listOf("null", "Error: no permission", "one/.Reader::two/.Reader", ":bad", "name")) {
            assertThrows(IllegalStateException::class.java) {
                ServiceSelection({ value }) { error("unexpected write") }.recover(false) {}
            }
        }
        var reads = 0
        var writes = 0
        assertThrows(IllegalStateException::class.java) {
            ServiceSelection({ if (reads++ == 0) others else "new/.Reader" }) { writes++ }.recover(false) {}
        }
        assertEquals(0, writes)
    }

    @Test fun concurrentChangeDuringRebindIsNeverReplacedWithAnOldSnapshot() {
        var raw = "$others:$short"
        val writes = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            ServiceSelection({ raw }) { raw = it; writes.add(it) }.recover(true) {
                raw = "$others:another/.Reader"
            }
        }
        assertEquals(listOf(others), writes)
        assertEquals("$others:another/.Reader", raw)
    }

    @Test fun rejectedWriteDoesNotCauseAnotherMutation() {
        var writes = 0
        assertThrows(IllegalStateException::class.java) {
            ServiceSelection({ "$others:$full" }) { writes++ }.recover(true) { error("unexpected retry") }
        }
        assertEquals(1, writes)
    }
}
