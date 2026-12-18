package com.pocketsamp

import com.pocketsamp.core.AppConstants
import com.pocketsamp.db.PhpMyAdminManager
import com.pocketsamp.db.PhpMyAdminStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhpMyAdminManagerTest {

    @Test
    fun statusMappingCoversDetectionStates() {
        // ABI 32-bit / binary PHP tidak ada: tidak tersedia.
        assertEquals(
            PhpMyAdminStatus.UNAVAILABLE,
            status(supportedAbi = false)
        )
        assertEquals(
            PhpMyAdminStatus.UNAVAILABLE,
            status(phpBinaryOk = false)
        )
        // Bahan lengkap tapi belum diekstrak.
        assertEquals(PhpMyAdminStatus.NOT_INSTALLED, status())
        // Aset rusak dan belum terpasang.
        assertEquals(
            PhpMyAdminStatus.ASSET_BROKEN,
            status(assetOk = false)
        )
        // Sudah terpasang tetap INSTALLED walau aset APK rusak:
        // instalasi yang ada masih bisa dijalankan.
        assertEquals(
            PhpMyAdminStatus.INSTALLED,
            status(assetOk = false, installed = true)
        )
        assertEquals(
            PhpMyAdminStatus.INSTALLED,
            status(installed = true)
        )
        // Port dipakai proses lain bukan milik sendiri.
        assertEquals(
            PhpMyAdminStatus.PORT_IN_USE,
            status(installed = true, portListening = true)
        )
        // Proses milik sendiri menang atas port mendengarkan.
        assertEquals(
            PhpMyAdminStatus.RUNNING,
            status(installed = true, ownedRunning = true, portListening = true)
        )
    }

    @Test
    fun configPointsToLocalMariaDbWithoutPassword() {
        val config = PhpMyAdminManager.buildConfig(
            blowfishSecret = "rahasia-uji-1234567890-abcdefghij",
            tmpDirPath = "/data/phpmyadmin/tmp"
        )
        assertTrue(config.contains("'blowfish_secret'] = 'rahasia-uji"))
        assertTrue(config.contains("'auth_type'] = 'config'"))
        assertTrue(config.contains("'host'] = '${AppConstants.MARIADB_HOST}'"))
        assertTrue(config.contains("'port'] = '${AppConstants.MARIADB_PORT}'"))
        assertTrue(config.contains("'user'] = '${AppConstants.MARIADB_USER}'"))
        assertTrue(config.contains("'AllowNoPassword'] = true"))
        assertTrue(config.contains("'extension'] = 'mysqli'"))
        assertTrue(config.contains("'TempDir'] = '/data/phpmyadmin/tmp'"))
    }

    private fun status(
        supportedAbi: Boolean = true,
        phpBinaryOk: Boolean = true,
        assetOk: Boolean = true,
        installed: Boolean = false,
        ownedRunning: Boolean = false,
        portListening: Boolean = false
    ): PhpMyAdminStatus = PhpMyAdminManager.statusOf(
        supportedAbi = supportedAbi,
        phpBinaryOk = phpBinaryOk,
        assetOk = assetOk,
        installed = installed,
        ownedRunning = ownedRunning,
        portListening = portListening
    )
}
