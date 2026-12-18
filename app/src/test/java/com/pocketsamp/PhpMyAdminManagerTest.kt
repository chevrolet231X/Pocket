package com.pocketsamp

import com.pocketsamp.core.AppConstants
import com.pocketsamp.db.PhpMyAdminManager
import com.pocketsamp.db.PhpMyAdminStatus
import com.pocketsamp.db.PhpMyAdminWatchdog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun watchdogRestartsWithBackoffAndNeverGivesUp() {
        val first = PhpMyAdminWatchdog.decide(
            consecutiveRestarts = 0, healthyDurationMs = 5_000L
        )
        assertEquals(
            PhpMyAdminWatchdog.Decision.Restart(delayMs = 1_000L, attempt = 1),
            first
        )
        val third = PhpMyAdminWatchdog.decide(
            consecutiveRestarts = 2, healthyDurationMs = 5_000L
        )
        assertEquals(
            PhpMyAdminWatchdog.Decision.Restart(delayMs = 4_000L, attempt = 3),
            third
        )
        // Backoff mentok di cap, bukan menyerah.
        val capped = PhpMyAdminWatchdog.decide(
            consecutiveRestarts = 10, healthyDurationMs = 5_000L
        )
        assertEquals(
            PhpMyAdminWatchdog.Decision.Restart(
                delayMs = AppConstants.PHPMYADMIN_WATCHDOG_MAX_DELAY_MS,
                attempt = 11
            ),
            capped
        )
        // Restart sangat banyak pun tetap restart dengan delay cap
        // (shift tidak overflow).
        val many = PhpMyAdminWatchdog.decide(
            consecutiveRestarts = 1_000, healthyDurationMs = 5_000L
        )
        assertEquals(
            PhpMyAdminWatchdog.Decision.Restart(
                delayMs = AppConstants.PHPMYADMIN_WATCHDOG_MAX_DELAY_MS,
                attempt = 1_001
            ),
            many
        )
    }

    @Test
    fun watchdogResetsAfterLongHealthyPeriod() {
        // Mati setelah lama sehat bukan crash-loop: hitungan reset.
        val decision = PhpMyAdminWatchdog.decide(
            consecutiveRestarts = 10,
            healthyDurationMs =
                AppConstants.PHPMYADMIN_WATCHDOG_RESET_HEALTHY_MS
        )
        assertEquals(
            PhpMyAdminWatchdog.Decision.Restart(delayMs = 1_000L, attempt = 1),
            decision
        )
    }

    @Test
    fun exitCodeDescriptionDistinguishesKillFromCrash() {
        assertTrue(
            PhpMyAdminManager.describeExitCode(137).contains("SIGKILL")
        )
        assertTrue(
            PhpMyAdminManager.describeExitCode(143).contains("SIGTERM")
        )
        assertTrue(
            PhpMyAdminManager.describeExitCode(139).contains("SIGSEGV")
        )
        assertTrue(
            PhpMyAdminManager.describeExitCode(0).contains("normal")
        )
    }

    @Test
    fun logTailKeepsLastNonBlankLines() {
        val lines = (1..15).map { "baris $it" } + listOf("", "  ")
        assertEquals(
            (6..15).joinToString("\n") { "baris $it" },
            PhpMyAdminWatchdog.formatLogTail(lines, maxLines = 10)
        )
        assertNull(PhpMyAdminWatchdog.formatLogTail(emptyList()))
        assertNull(PhpMyAdminWatchdog.formatLogTail(listOf("", "   ")))
        // Baris raksasa dipotong agar tidak memenuhi UI.
        val long = PhpMyAdminWatchdog.formatLogTail(listOf("x".repeat(500)))
        assertTrue(long != null && long.length <= 301)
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
