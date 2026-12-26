package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryCommitTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun interruptedStagingLeavesOriginalFilesAlone() {
        val profiles = folder.newFile("profiles.json").apply { writeText("original") }
        folder.newFile("profiles.json.pending").writeText("incomplete")
        NullSpaceStorage.completeCommit(folder.root)
        assertEquals("original", profiles.readText())
    }

    @Test
    fun interruptedCommitFinishesOnlyRemainingFilesAndCanBeReadAgain() {
        val subscriptions = folder.newFile("subscriptions.json").apply { writeText("new groups") }
        val profiles = folder.newFile("profiles.json").apply { writeText("old profiles") }
        folder.newFile("profiles.json.pending").writeText("new profiles")
        folder.newFile("settings.json.pending").writeText("new selection")
        val marker = folder.newFile(".library.commit").apply { writeText("ready") }
        repeat(2) { NullSpaceStorage.completeCommit(folder.root) }
        assertFalse(marker.exists())
        assertEquals("new groups", subscriptions.readText())
        assertEquals("new profiles", profiles.readText())
        assertEquals("new selection", folder.root.resolve("settings.json").readText())
    }

    @Test
    fun interruptedCommitRotatesAdaptiveLibraryStamp() {
        val stampDir = folder.newFolder("no_backup")
        val initial = AdaptiveLibraryStamp.readOrInit(stampDir)
        assertNotNull(initial)
        folder.newFile("profiles.json.pending").writeText("new profiles")
        folder.newFile(".library.commit").apply { writeText("ready") }
        NullSpaceStorage.completeCommit(folder.root, stampDir)
        val after = AdaptiveLibraryStamp.read(stampDir)
        assertNotNull(after)
        assertNotEquals(initial, after)
        assertFalse(AdaptiveLibraryStamp.matches(initial, after))
    }

    @Test
    fun stampWriteFailureReturnsUnknownRevisionWithoutBreakingCommit() {
        val brokenStampDir = folder.newFile("not_a_directory")
        folder.newFile("profiles.json.pending").writeText("updated")
        folder.newFile(".library.commit").apply { writeText("ready") }
        NullSpaceStorage.completeCommit(folder.root, brokenStampDir)
        assertEquals("updated", folder.root.resolve("profiles.json").readText())
        assertNull(AdaptiveLibraryStamp.rotate(brokenStampDir))
        assertNull(AdaptiveLibraryStamp.read(brokenStampDir))
        assertFalse(AdaptiveLibraryStamp.matches(null, null))
        assertFalse(AdaptiveLibraryStamp.matches("abc", null))
        assertTrue(AdaptiveLibraryStamp.matches("abc", "abc"))
    }

    @Test
    fun clearHistoryBestEffortRemovesHistoryFileWithoutTouchingStamp() {
        val noBackupDir = folder.newFolder("no_backup_history")
        val stamp = AdaptiveLibraryStamp.readOrInit(noBackupDir)
        assertNotNull(stamp)
        val historyFile = noBackupDir.resolve(AdaptiveLibraryStamp.HISTORY_FILE_NAME)
        historyFile.writeText("""{"v":1,"reset":0,"entries":[]}""")
        assertTrue(historyFile.exists())
        AdaptiveLibraryStamp.clearHistoryBestEffort(noBackupDir)
        assertFalse(historyFile.exists())
        assertEquals(stamp, AdaptiveLibraryStamp.read(noBackupDir))
    }
}
