package com.thepp.tinymacro.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException

class ScriptStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun recordingRoundTripKeepsAllSamplesAndLongIdle() {
        val store = ScriptStore(folder.newFolder())
        val info = store.create("Curved path")
        store.recording(info.id).use { journal ->
            val frames = listOf(TouchFixtures.frame(), TouchFixtures.frame(time = 6_000_000_000, action = TouchActions.MOVE,
                pointers = listOf(TouchFixtures.pointer(x = 240.75f, y = 160.5f))), TouchFixtures.frame(time = 7_000_000_000, action = TouchActions.UP))
            frames.forEach { journal.append(it) }
            val saved = store.saveRecording(info, TouchFixtures.config, journal, 400_000_000_000, false)
            assertEquals(400_000_000_000, saved.durationNanos); assertEquals(3, saved.eventCount); assertFalse(saved.partial)
            store.file(info.id).inputStream().use { input ->
                assertEquals(saved, MacroBinaryCodec.readHeader(info.id, input).info)
                frames.forEach { assertEquals(it, MacroBinaryCodec.readFrame(input)) }
                assertEquals(-1, input.read())
            }
        }
    }
    @Test fun delayedOverlayTouchExcludesEntireGestureNotJustItsUp() {
        val store = ScriptStore(folder.newFolder()); val info = store.create("Exclude UI")
        store.recording(info.id).use { journal ->
            journal.append(TouchFixtures.frame()); journal.append(TouchFixtures.frame(time = 7_000_000_000, action = TouchActions.UP))
            val secondDown = 9_000_000_000L
            val second = listOf(TouchFixtures.frame(secondDown, secondDown), TouchFixtures.frame(10_000_000_000, secondDown, TouchActions.UP))
            second.forEach { journal.append(it) }
            // UI notification arrives only after this contact has already ended.
            journal.excludeControl((1_000_000_000_000L + 5_000_000_123) / 1_000_000)
            val saved = store.saveRecording(info, TouchFixtures.config, journal, 12_000_000_000, false)
            assertEquals(2, saved.eventCount)
            store.file(info.id).inputStream().use { input ->
                MacroBinaryCodec.readHeader(info.id, input); second.forEach { assertEquals(it, MacroBinaryCodec.readFrame(input)) }
            }
        }
    }
    @Test fun pausingDiscardsWholeUnfinishedGestureAndDoesNotCreateOrphanMoves() {
        val journal = RecordingBuffer(folder.newFile())
        journal.use {
            it.append(TouchFixtures.frame()); it.discardOpenGesture()
            it.append(TouchFixtures.frame(6_000_000_000, action = TouchActions.MOVE)) // ignored along with its DOWN
            it.append(TouchFixtures.frame(7_000_000_000, action = TouchActions.UP))
            val next = 10_000_000_000L
            it.append(TouchFixtures.frame(next, next)); it.append(TouchFixtures.frame(next + 1_000_000, next, TouchActions.UP))
            assertEquals(2, it.prepare(15_000_000_000, false).eventCount)
            val out = ByteArrayOutputStream(); it.copyIncludedTo(out)
            val sequence = PointerSequence(); val input = out.toByteArray().inputStream()
            repeat(2) { sequence.accept(MacroBinaryCodec.readFrame(input)) }; sequence.requireFinished()
        }
    }
    @Test fun deathRetainsPartialPathAndSynthesizesMarkedCancelWithRemainingPointers() {
        RecordingBuffer(folder.newFile()).use { journal ->
            journal.append(TouchFixtures.frame())
            journal.append(TouchFixtures.frame(6_000_000_000, action = TouchActions.POINTER_DOWN or (1 shl 8), pointers = listOf(TouchFixtures.pointer(), TouchFixtures.pointer(1))))
            journal.append(TouchFixtures.frame(7_000_000_000, action = TouchActions.POINTER_UP, pointers = listOf(TouchFixtures.pointer(), TouchFixtures.pointer(1))))
            val result = journal.prepare(70_000_000_000, true)
            assertTrue(result.partial); assertEquals(4, result.eventCount)
            val out = ByteArrayOutputStream(); journal.copyIncludedTo(out)
            val input = out.toByteArray().inputStream(); repeat(3) { MacroBinaryCodec.readFrame(input) }
            val cancel = MacroBinaryCodec.readFrame(input)
            assertEquals(TouchActions.CANCEL, cancel.action); assertTrue(cancel.synthetic)
            assertEquals(listOf(1), cancel.pointers.map { it.id }); assertEquals(70_000_000_000, cancel.timeNanos)
        }
    }
    @Test fun duplicateNamesRequireTheExactReplacementId() {
        val store = ScriptStore(folder.newFolder()); val first = store.create("Alpha")
        try { store.create("alpha"); fail("duplicate name accepted") } catch (_: IOException) { }
        try { store.create("Different", first.id); fail("unrelated replacement accepted") } catch (_: IOException) { }
        assertEquals(first.id, store.create("ALPHA", first.id).id)
        val second = store.create("Beta")
        assertEquals(first.id, store.rename(first.id, "Beta", second.id).id)
        assertEquals(1, store.list().size)
        assertNull(store.get("../escape"))
        assertEquals("Beta", store.get(first.id)!!.name)
    }
    @Test fun incompatibleLegacyFilesRemainIntactAndProduceAWarnedListing() {
        val store = ScriptStore(folder.newFolder())
        val legacy = java.io.File(store.directory, "legacy.tinymacro")
        legacy.writeBytes(byteArrayOf(0x54, 0x4d, 0x43, 0x31))
        assertTrue(store.list().isEmpty()); assertTrue(store.warnings().single().contains("Legacy"))
        assertTrue(legacy.isFile)
    }
    @Test(expected = IOException::class) fun namesAreNotSilentlyTruncated() { ScriptStore.cleanName("x".repeat(81)) }
}
