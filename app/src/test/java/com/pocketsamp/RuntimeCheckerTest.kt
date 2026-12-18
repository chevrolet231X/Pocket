package com.pocketsamp

import com.pocketsamp.runtime.RuntimeCheckItem
import com.pocketsamp.runtime.RuntimeCheckReport
import com.pocketsamp.runtime.RuntimeCheckStatus
import com.pocketsamp.runtime.RuntimeChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeCheckerTest {

    @Test
    fun xzMagicIsRecognizedAndGzipIsRejected() {
        val xz = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00, 0x00)
        val gzip = byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00, 0x00, 0x00)
        assertTrue(RuntimeChecker.isXzMagic(xz))
        assertFalse(RuntimeChecker.isXzMagic(gzip))
        assertFalse(RuntimeChecker.isXzMagic(byteArrayOf(0xFD.toByte(), 0x37)))
    }

    @Test
    fun elfMachineReadsLittleEndianHeader() {
        val header = ByteArray(64)
        header[0] = 0x7F
        header[1] = 'E'.code.toByte()
        header[2] = 'L'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[5] = 1 // little endian
        header[18] = 183.toByte() // AArch64
        header[19] = 0
        assertEquals(
            RuntimeChecker.ELF_MACHINE_AARCH64,
            RuntimeChecker.elfMachine(header)
        )

        header[18] = 3 // i386
        assertEquals(RuntimeChecker.ELF_MACHINE_I386, RuntimeChecker.elfMachine(header))
        assertNull(RuntimeChecker.elfMachine(ByteArray(64)))
        assertNull(RuntimeChecker.elfMachine(byteArrayOf(0x7F, 0x45)))
    }

    @Test
    fun expectedMachineFollowsAbi() {
        assertEquals(
            RuntimeChecker.ELF_MACHINE_AARCH64,
            RuntimeChecker.expectedElfMachineForAbi("arm64-v8a")
        )
        assertEquals(
            RuntimeChecker.ELF_MACHINE_ARM,
            RuntimeChecker.expectedElfMachineForAbi("armeabi-v7a")
        )
        assertNull(RuntimeChecker.expectedElfMachineForAbi("x86_64"))
    }

    @Test
    fun reportIsReadyOnlyWithoutFailures() {
        val ok = RuntimeCheckReport(
            listOf(
                item(RuntimeCheckReport.GROUP_ASSET, RuntimeCheckStatus.PASS),
                item(RuntimeCheckReport.GROUP_NATIVE, RuntimeCheckStatus.WARN)
            )
        )
        assertTrue(ok.isReady)
        assertEquals(1, ok.passCount)
        assertEquals(1, ok.warnCount)
        assertEquals(0, ok.failCount)

        val broken = RuntimeCheckReport(
            listOf(
                item(RuntimeCheckReport.GROUP_ASSET, RuntimeCheckStatus.FAIL),
                item(RuntimeCheckReport.GROUP_SYSROOT, RuntimeCheckStatus.FAIL)
            )
        )
        assertFalse(broken.isReady)
        assertFalse(broken.groupReady(RuntimeCheckReport.GROUP_SYSROOT))
        assertEquals(
            1,
            broken.failuresIn(RuntimeCheckReport.BLOCKING_GROUPS).size
        )
        assertTrue(broken.failureSummary().contains("contoh"))
        assertTrue(broken.toLogLines().all { it.contains("GAGAL") })
    }

    @Test
    fun phpMyAdminGroupIsOptionalAndNotBlocking() {
        // Belum terpasang (WARN) tidak menggagalkan kesiapan runtime inti.
        val notInstalled = RuntimeCheckReport(
            listOf(
                item(RuntimeCheckReport.GROUP_NATIVE, RuntimeCheckStatus.PASS),
                item(RuntimeCheckReport.GROUP_SYSROOT, RuntimeCheckStatus.PASS),
                item(RuntimeCheckReport.GROUP_MARIADB, RuntimeCheckStatus.PASS),
                item(RuntimeCheckReport.GROUP_PHPMYADMIN, RuntimeCheckStatus.WARN)
            )
        )
        assertTrue(notInstalled.isReady)
        assertTrue(notInstalled.groupReady(RuntimeCheckReport.GROUP_PHPMYADMIN))

        // Aset phpMyAdmin rusak (FAIL) menandai laporan tidak siap, tapi
        // grupnya tidak memblokir ekstraksi runtime inti.
        val brokenAsset = RuntimeCheckReport(
            listOf(
                item(RuntimeCheckReport.GROUP_PHPMYADMIN, RuntimeCheckStatus.FAIL)
            )
        )
        assertFalse(brokenAsset.isReady)
        assertFalse(brokenAsset.groupReady(RuntimeCheckReport.GROUP_PHPMYADMIN))
        assertEquals(
            0,
            brokenAsset.failuresIn(RuntimeCheckReport.BLOCKING_GROUPS).size
        )
        assertFalse(
            RuntimeCheckReport.GROUP_PHPMYADMIN in RuntimeCheckReport.BLOCKING_GROUPS
        )
    }

    private fun item(group: String, status: RuntimeCheckStatus) = RuntimeCheckItem(
        id = "contoh_$group",
        group = group,
        label = "contoh $group",
        status = status,
        detail = "detail"
    )
}
