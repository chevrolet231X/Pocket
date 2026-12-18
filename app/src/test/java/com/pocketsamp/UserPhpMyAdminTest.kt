package com.pocketsamp

import com.pocketsamp.db.UserPhpMyAdmin
import com.pocketsamp.db.UserPhpMyAdminState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UserPhpMyAdminTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun makeInstall(root: File, relative: String): File {
        val dir = File(root, relative)
        File(dir, "libraries").mkdirs()
        File(dir, "index.php").writeText("<?php // phpMyAdmin")
        File(dir, "config.sample.inc.php").writeText("<?php // contoh")
        File(dir, "ChangeLog").writeText(
            "phpMyAdmin - ChangeLog\n======================\n\n" +
                "5.2.1 (2023-02-07)\n- perbaikan\n"
        )
        return dir
    }

    @Test
    fun validStructureAcceptedAndInvalidRejected() {
        val root = temp.newFolder("external")
        val valid = makeInstall(root, "htdocs/phpmyadmin")
        assertTrue(UserPhpMyAdmin.isValidInstall(valid))

        // Folder kosong bukan phpMyAdmin.
        val empty = File(root, "htdocs/kosong").apply { mkdirs() }
        assertFalse(UserPhpMyAdmin.isValidInstall(empty))

        // Ada index.php tapi tanpa libraries/vendor dan config.
        val partial = File(root, "htdocs/sebagian").apply { mkdirs() }
        File(partial, "index.php").writeText("<?php")
        assertFalse(UserPhpMyAdmin.isValidInstall(partial))

        // vendor/ + config.inc.php saja juga valid (instalasi composer).
        val composer = File(root, "www/phpmyadmin")
        File(composer, "vendor").mkdirs()
        File(composer, "index.php").writeText("<?php")
        File(composer, "config.inc.php").writeText("<?php")
        assertTrue(UserPhpMyAdmin.isValidInstall(composer))
    }

    @Test
    fun candidatePriorityHtdocsFirst() {
        val root = temp.newFolder("external")
        makeInstall(root, "phpmyadmin")
        val htdocs = makeInstall(root, "htdocs/phpmyadmin")
        val detection = UserPhpMyAdmin.detect(root, hasFileAccess = true)
        assertEquals(UserPhpMyAdminState.FOUND, detection.state)
        assertEquals(htdocs.absolutePath, detection.install?.path)
        assertEquals("5.2.1", detection.install?.version)
        assertEquals(false, detection.install?.configPresent)
    }

    @Test
    fun invalidCandidateSkippedForNextValid() {
        val root = temp.newFolder("external")
        // htdocs/phpmyadmin ada tapi bukan phpMyAdmin: lewati.
        File(root, "htdocs/phpmyadmin").mkdirs()
        val valid = makeInstall(root, "phpMyAdmin")
        val detection = UserPhpMyAdmin.detect(root, hasFileAccess = true)
        assertEquals(UserPhpMyAdminState.FOUND, detection.state)
        assertEquals(valid.absolutePath, detection.install?.path)
    }

    @Test
    fun notFoundVersusUnknownWithoutPermission() {
        val root = temp.newFolder("external")
        assertEquals(
            UserPhpMyAdminState.NOT_FOUND,
            UserPhpMyAdmin.detect(root, hasFileAccess = true).state
        )
        // Tanpa akses file, ketiadaan yang terlihat bukan bukti tidak ada.
        assertEquals(
            UserPhpMyAdminState.UNKNOWN_NO_PERMISSION,
            UserPhpMyAdmin.detect(root, hasFileAccess = false).state
        )
    }

    @Test
    fun versionParsing() {
        assertEquals(
            "5.2.3",
            UserPhpMyAdmin.parseVersion(
                composerJsonText = null,
                changeLogText = "phpMyAdmin - ChangeLog\n" +
                    "======================\n\n5.2.3 (2025-10-07)\n"
            )
        )
        assertEquals(
            "5.2.0",
            UserPhpMyAdmin.parseVersion(
                composerJsonText = """{"name":"phpmyadmin/phpmyadmin","version":"5.2.0"}""",
                changeLogText = null
            )
        )
        // "version" non-semver (mis. constraint dependensi) diabaikan.
        assertNull(
            UserPhpMyAdmin.parseVersion(
                composerJsonText = """{"version":"^8.1"}""",
                changeLogText = "tanpa versi"
            )
        )
        assertNull(UserPhpMyAdmin.parseVersion(null, null))
    }
}
