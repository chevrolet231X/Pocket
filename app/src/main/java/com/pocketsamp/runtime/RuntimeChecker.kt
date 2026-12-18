package com.pocketsamp.runtime

import android.content.Context
import android.os.Build
import android.os.Environment
import com.pocketsamp.core.AppConstants
import com.pocketsamp.db.UserPhpMyAdmin
import com.pocketsamp.db.UserPhpMyAdminState
import com.pocketsamp.storage.StoragePermissionHelper
import java.io.File
import android.system.ErrnoException
import android.system.Os
import java.security.MessageDigest

enum class RuntimeCheckStatus { PASS, WARN, FAIL }

data class RuntimeCheckItem(
    val id: String,
    val group: String,
    val label: String,
    val status: RuntimeCheckStatus,
    val detail: String
)

/**
 * Hasil satu putaran checker. [isReady] hanya true kalau tidak ada FAIL,
 * jadi UI/log tidak pernah lagi bilang "ekstraksi selesai" padahal gagal.
 */
data class RuntimeCheckReport(
    val items: List<RuntimeCheckItem>,
    val checkedAtMs: Long = System.currentTimeMillis()
) {
    val passCount: Int get() = items.count { it.status == RuntimeCheckStatus.PASS }
    val warnCount: Int get() = items.count { it.status == RuntimeCheckStatus.WARN }
    val failCount: Int get() = items.count { it.status == RuntimeCheckStatus.FAIL }
    val isReady: Boolean get() = failCount == 0

    fun groupReady(group: String): Boolean =
        items.none { it.group == group && it.status == RuntimeCheckStatus.FAIL }

    fun failuresIn(groups: Set<String>): List<RuntimeCheckItem> =
        items.filter { it.group in groups && it.status == RuntimeCheckStatus.FAIL }

    fun summary(): String =
        "$passCount lolos, $warnCount peringatan, $failCount gagal"

    fun failureSummary(): String =
        items.filter { it.status == RuntimeCheckStatus.FAIL }
            .joinToString("\n") { "- ${it.label}: ${it.detail}" }

    fun toLogLines(): List<String> = items.map { item ->
        val tag = when (item.status) {
            RuntimeCheckStatus.PASS -> "OK  "
            RuntimeCheckStatus.WARN -> "WARN"
            RuntimeCheckStatus.FAIL -> "GAGAL"
        }
        "[checker:$tag] ${item.label} - ${item.detail}"
    }

    companion object {
        const val GROUP_DEVICE = "device"
        const val GROUP_ASSET = "asset"
        const val GROUP_NATIVE = "native"
        const val GROUP_SYSROOT = "sysroot"
        const val GROUP_MARIADB = "mariadb"
        const val GROUP_PHPMYADMIN = "phpmyadmin"

        /** Grup yang kegagalannya tidak bisa diperbaiki dengan ekstraksi ulang. */
        val BLOCKING_GROUPS = setOf(GROUP_DEVICE, GROUP_ASSET, GROUP_NATIVE)
    }
}

/**
 * Checker runtime: memverifikasi setiap lapisan yang dibutuhkan server
 * sebelum aplikasi berani menyatakan runtime siap.
 *
 * Lapisan yang dicek:
 * 1. Perangkat  - ABI yang didukung + ruang kosong untuk ekstraksi atomik.
 * 2. Aset APK   - kedua arsip .tar.xz benar-benar ada di APK, magic XZ,
 *                 ukuran dan SHA-256 cocok. Ini yang menangkap kelas bug
 *                 "Gagal mengekstrak sysroot_i386.tar.gz" dari build lama:
 *                 nama aset yang dicari tidak ada di APK, dan checker
 *                 menampilkan daftar aset yang sebenarnya tersedia.
 * 3. Native     - binary QEMU/MariaDB ada, ELF, arsitektur cocok ABI.
 * 4. Sysroot    - marker versi, ld-linux + libc/libm/libstdc++ ter-resolve
 *                 (symlink tidak putus), shim i386 valid, etc/ lengkap.
 * 5. MariaDB    - marker versi, errmsg.sys dan SQL sistem ada dan berisi.
 * 6. phpMyAdmin - fitur opsional (hanya arm64): binary PHP, aset arsip,
 *                 instalasi terekstrak, config. Belum terekstrak atau ABI
 *                 32-bit hanya WARN; aset hilang/rusak FAIL karena berarti
 *                 APK rusak. Grup ini sengaja TIDAK masuk BLOCKING_GROUPS
 *                 dan tidak menentukan kesiapan runtime inti.
 */
class RuntimeChecker(private val context: Context) {

    fun check(paths: RuntimePaths): RuntimeCheckReport {
        val items = mutableListOf<RuntimeCheckItem>()
        checkDevice(items)
        checkAssets(items)
        checkNativeBinaries(paths, items)
        checkSysroot(paths, items)
        checkMariaDbAssets(paths, items)
        checkPhpMyAdmin(items)
        return RuntimeCheckReport(items)
    }

    private fun checkDevice(items: MutableList<RuntimeCheckItem>) {
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val supported = abis.any { it == "arm64-v8a" || it == "armeabi-v7a" }
        items += RuntimeCheckItem(
            id = "device_abi",
            group = RuntimeCheckReport.GROUP_DEVICE,
            label = "ABI perangkat",
            status = if (supported) RuntimeCheckStatus.PASS else RuntimeCheckStatus.FAIL,
            detail = if (abis.isEmpty()) "tidak terbaca" else abis.joinToString(", ")
        )

        val free = runCatching { context.filesDir.usableSpace }.getOrDefault(-1L)
        items += RuntimeCheckItem(
            id = "device_free_space",
            group = RuntimeCheckReport.GROUP_DEVICE,
            label = "Ruang kosong internal",
            status = when {
                free < 0L -> RuntimeCheckStatus.WARN
                free >= AppConstants.RUNTIME_MIN_FREE_BYTES -> RuntimeCheckStatus.PASS
                else -> RuntimeCheckStatus.FAIL
            },
            detail = if (free < 0L) {
                "tidak terbaca"
            } else {
                "${formatBytes(free)} bebas, butuh minimal " +
                    formatBytes(AppConstants.RUNTIME_MIN_FREE_BYTES)
            }
        )
    }

    private fun checkAssets(items: MutableList<RuntimeCheckItem>) {
        val available = runCatching {
            context.assets.list("")?.toList().orEmpty()
        }.getOrDefault(emptyList())

        checkOneAsset(
            items = items,
            group = RuntimeCheckReport.GROUP_ASSET,
            id = "asset_sysroot",
            assetName = AppConstants.SYSROOT_ARCHIVE_ASSET,
            expectedSize = AppConstants.SYSROOT_ARCHIVE_SIZE_BYTES,
            expectedSha256 = AppConstants.SYSROOT_ARCHIVE_SHA256,
            available = available
        )
        checkOneAsset(
            items = items,
            group = RuntimeCheckReport.GROUP_ASSET,
            id = "asset_mariadb",
            assetName = AppConstants.MARIADB_ASSETS_ARCHIVE,
            expectedSize = AppConstants.MARIADB_ASSETS_SIZE_BYTES,
            expectedSha256 = AppConstants.MARIADB_ASSETS_SHA256,
            available = available
        )
    }

    private fun checkOneAsset(
        items: MutableList<RuntimeCheckItem>,
        group: String,
        id: String,
        assetName: String,
        expectedSize: Long,
        expectedSha256: String,
        available: List<String>
    ) {
        val label = "Aset $assetName"
        if (assetName !in available) {
            items += RuntimeCheckItem(
                id = id,
                group = group,
                label = label,
                status = RuntimeCheckStatus.FAIL,
                detail = "tidak ada di APK. Aset tersedia: " +
                    available.ifEmpty { listOf("(kosong)") }.joinToString(", ")
            )
            return
        }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var magicOk = false
            context.assets.open(assetName).use { input ->
                val buffer = ByteArray(64 * 1024)
                var first = true
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    if (first) {
                        magicOk = isXzMagic(buffer, read)
                        first = false
                    }
                    digest.update(buffer, 0, read)
                    total += read
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            val problems = mutableListOf<String>()
            if (!magicOk) problems += "bukan arsip XZ (magic tidak cocok)"
            if (total != expectedSize) {
                problems += "ukuran ${formatBytes(total)}, " +
                    "seharusnya ${formatBytes(expectedSize)}"
            }
            if (sha != expectedSha256) problems += "SHA-256 tidak cocok ($sha)"
            items += RuntimeCheckItem(
                id = id,
                group = group,
                label = label,
                status = if (problems.isEmpty()) {
                    RuntimeCheckStatus.PASS
                } else {
                    RuntimeCheckStatus.FAIL
                },
                detail = if (problems.isEmpty()) {
                    "${formatBytes(total)}, SHA-256 cocok"
                } else {
                    problems.joinToString("; ")
                }
            )
        } catch (e: Exception) {
            items += RuntimeCheckItem(
                id = id,
                group = group,
                label = label,
                status = RuntimeCheckStatus.FAIL,
                detail = "gagal dibaca: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    private fun checkNativeBinaries(
        paths: RuntimePaths,
        items: MutableList<RuntimeCheckItem>
    ) {
        val expectedMachine = expectedElfMachineForAbi(
            Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
        )
        val binaries = listOf(
            "Binary QEMU i386" to paths.qemuBinary,
            "Binary MariaDB server" to paths.mariadbdBinary,
            "Binary MariaDB client" to paths.mariadbCliBinary,
            "Binary MariaDB dump" to paths.mariadbDumpBinary
        )
        for ((label, file) in binaries) {
            items += checkElfFile(
                id = "native_${file.name}",
                group = RuntimeCheckReport.GROUP_NATIVE,
                label = "$label (${file.name})",
                file = file,
                expectedMachine = expectedMachine,
                warnIfNotExecutable = true
            )
        }
    }

    private fun checkSysroot(paths: RuntimePaths, items: MutableList<RuntimeCheckItem>) {
        items += checkMarker(
            id = "sysroot_marker",
            group = RuntimeCheckReport.GROUP_SYSROOT,
            label = "Marker sysroot v${AppConstants.RUNTIME_VERSION}",
            marker = File(paths.sysrootDir, AppConstants.SYSROOT_MARKER)
        )
        items += checkResolvedFile(
            id = "sysroot_ld_linux",
            group = RuntimeCheckReport.GROUP_SYSROOT,
            label = "Interpreter ld-linux.so.2",
            file = File(paths.sysrootDir, "lib/ld-linux.so.2")
        )
        items += checkResolvedFile(
            id = "sysroot_libc",
            group = RuntimeCheckReport.GROUP_SYSROOT,
            label = "libc.so.6",
            file = File(paths.sysrootDir, "lib/i386-linux-gnu/libc.so.6")
        )
        items += checkResolvedFile(
            id = "sysroot_libm",
            group = RuntimeCheckReport.GROUP_SYSROOT,
            label = "libm.so.6",
            file = File(paths.sysrootDir, "lib/i386-linux-gnu/libm.so.6")
        )
        items += checkResolvedFile(
            id = "sysroot_libstdcxx",
            group = RuntimeCheckReport.GROUP_SYSROOT,
            label = "libstdc++.so.6",
            file = File(paths.sysrootDir, "usr/lib/i386-linux-gnu/libstdc++.so.6")
        )
        items += checkElfFile(
            id = "sysroot_shim",
            group = RuntimeCheckReport.GROUP_SYSROOT,
            label = "Shim Android i386 (${AppConstants.LIB_ANDROID_SHIM})",
            file = paths.shimLibrary,
            expectedMachine = ELF_MACHINE_I386,
            warnIfNotExecutable = false
        )
        items += checkResolvedFile(
            id = "sysroot_resolv",
            group = RuntimeCheckReport.GROUP_SYSROOT,
            label = "etc/resolv.conf",
            file = File(paths.sysrootDir, "etc/resolv.conf")
        )
    }

    private fun checkMariaDbAssets(
        paths: RuntimePaths,
        items: MutableList<RuntimeCheckItem>
    ) {
        items += checkMarker(
            id = "mariadb_marker",
            group = RuntimeCheckReport.GROUP_MARIADB,
            label = "Marker aset MariaDB v${AppConstants.RUNTIME_VERSION}",
            marker = File(paths.mariadbAssetsDir, AppConstants.MARIADB_ASSETS_MARKER)
        )
        items += checkResolvedFile(
            id = "mariadb_errmsg",
            group = RuntimeCheckReport.GROUP_MARIADB,
            label = "errmsg.sys",
            file = File(paths.mariadbAssetsDir, "share/english/errmsg.sys")
        )
        items += checkResolvedFile(
            id = "mariadb_system_tables",
            group = RuntimeCheckReport.GROUP_MARIADB,
            label = "mysql_system_tables.sql",
            file = File(paths.mariadbAssetsDir, "init/mysql_system_tables.sql")
        )
        items += checkResolvedFile(
            id = "mariadb_system_tables_data",
            group = RuntimeCheckReport.GROUP_MARIADB,
            label = "mysql_system_tables_data.sql",
            file = File(paths.mariadbAssetsDir, "init/mysql_system_tables_data.sql")
        )
    }

    private fun checkPhpMyAdmin(items: MutableList<RuntimeCheckItem>) {
        val group = RuntimeCheckReport.GROUP_PHPMYADMIN
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val arm64 = "arm64-v8a" in abis
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val phpBinary = File(nativeDir, AppConstants.LIB_PHP)

        if (!arm64) {
            items += RuntimeCheckItem(
                id = "phpmyadmin_binary",
                group = group,
                label = "Binary PHP (${AppConstants.LIB_PHP})",
                status = RuntimeCheckStatus.WARN,
                detail = "phpMyAdmin hanya tersedia di arm64-v8a, " +
                    "ABI perangkat: ${abis.joinToString(", ")}"
            )
        } else {
            items += checkElfFile(
                id = "phpmyadmin_binary",
                group = group,
                label = "Binary PHP ${AppConstants.PHP_VERSION} " +
                    "(${AppConstants.LIB_PHP})",
                file = phpBinary,
                expectedMachine = ELF_MACHINE_AARCH64,
                warnIfNotExecutable = true
            )
        }

        val available = runCatching {
            context.assets.list("")?.toList().orEmpty()
        }.getOrDefault(emptyList())
        checkOneAsset(
            items = items,
            group = group,
            id = "phpmyadmin_asset",
            assetName = AppConstants.PHPMYADMIN_ARCHIVE_ASSET,
            expectedSize = AppConstants.PHPMYADMIN_ARCHIVE_SIZE_BYTES,
            expectedSha256 = AppConstants.PHPMYADMIN_ARCHIVE_SHA256,
            available = available
        )

        // phpMyAdmin milik pengguna di penyimpanan eksternal adalah
        // sumber utama; bundel internal hanya cadangan. Item ini
        // tidak pernah FAIL: ketiadaan instalasi pengguna bukan
        // kerusakan runtime.
        val userDetection = UserPhpMyAdmin.detect(
            externalRoot = Environment.getExternalStorageDirectory(),
            hasFileAccess = StoragePermissionHelper.hasAllFilesAccess(context)
        )
        items += when (userDetection.state) {
            UserPhpMyAdminState.FOUND -> RuntimeCheckItem(
                id = "phpmyadmin_user_install",
                group = group,
                label = "phpMyAdmin pengguna",
                status = RuntimeCheckStatus.PASS,
                detail = "ditemukan di ${userDetection.install?.path}" +
                    (userDetection.install?.version?.let { " (versi $it)" }
                        ?: "") +
                    ", dipakai sebagai docroot"
            )
            UserPhpMyAdminState.FOUND_NO_PERMISSION -> RuntimeCheckItem(
                id = "phpmyadmin_user_install",
                group = group,
                label = "phpMyAdmin pengguna",
                status = RuntimeCheckStatus.WARN,
                detail = "ditemukan di " +
                    "${userDetection.unreadableCandidatePath} tapi belum " +
                    "ada izin akses file"
            )
            UserPhpMyAdminState.UNKNOWN_NO_PERMISSION -> RuntimeCheckItem(
                id = "phpmyadmin_user_install",
                group = group,
                label = "phpMyAdmin pengguna",
                status = RuntimeCheckStatus.WARN,
                detail = "belum bisa diperiksa, izin akses semua file " +
                    "belum diberikan"
            )
            UserPhpMyAdminState.NOT_FOUND -> RuntimeCheckItem(
                id = "phpmyadmin_user_install",
                group = group,
                label = "phpMyAdmin pengguna",
                status = RuntimeCheckStatus.WARN,
                detail = "tidak ditemukan di lokasi umum penyimpanan " +
                    "eksternal, memakai phpMyAdmin bawaan Pocket"
            )
        }

        val installDir = File(
            File(context.filesDir, AppConstants.RUNTIME_DIR),
            AppConstants.PHPMYADMIN_DIR_NAME
        )
        val markerContent = runCatching {
            File(installDir, AppConstants.PHPMYADMIN_MARKER).readText().trim()
        }.getOrNull()
        val indexOk = File(installDir, "index.php")
            .let { it.isFile && it.length() > 0L }
        val installed = markerContent ==
            AppConstants.PHPMYADMIN_INSTALL_VERSION.toString() && indexOk
        items += RuntimeCheckItem(
            id = "phpmyadmin_installed",
            group = group,
            label = "phpMyAdmin ${AppConstants.PHPMYADMIN_VERSION} terpasang",
            status = if (installed) {
                RuntimeCheckStatus.PASS
            } else {
                RuntimeCheckStatus.WARN
            },
            detail = if (installed) {
                "terekstrak di ${installDir.absolutePath}"
            } else {
                "belum terpasang, diekstrak saat pertama diaktifkan"
            }
        )

        val configOk = File(installDir, "config.inc.php")
            .let { it.isFile && it.length() > 0L }
        items += RuntimeCheckItem(
            id = "phpmyadmin_config",
            group = group,
            label = "config.inc.php phpMyAdmin",
            status = if (configOk) {
                RuntimeCheckStatus.PASS
            } else {
                RuntimeCheckStatus.WARN
            },
            detail = if (configOk) {
                "menunjuk MariaDB ${AppConstants.MARIADB_HOST}:" +
                    "${AppConstants.MARIADB_PORT}"
            } else {
                "belum ada, dibuat otomatis saat aktivasi"
            }
        )
    }

    private fun checkMarker(
        id: String,
        group: String,
        label: String,
        marker: File
    ): RuntimeCheckItem {
        val content = runCatching { marker.readText().trim() }.getOrNull()
        val ok = content == AppConstants.RUNTIME_VERSION.toString()
        return RuntimeCheckItem(
            id = id,
            group = group,
            label = label,
            status = if (ok) RuntimeCheckStatus.PASS else RuntimeCheckStatus.FAIL,
            detail = when {
                content == null -> "marker tidak ada, perlu ekstraksi"
                ok -> "versi $content"
                else -> "isi marker '$content', seharusnya " +
                    AppConstants.RUNTIME_VERSION.toString()
            }
        )
    }

    /** File harus ada, berisi, dan symlink-nya (kalau ada) tidak putus. */
    private fun checkResolvedFile(
        id: String,
        group: String,
        label: String,
        file: File
    ): RuntimeCheckItem {
        // Os.lstat (API 21+), bukan java.nio.file (API 26+) karena minSdk 24.
        val isSymlink = try {
            (Os.lstat(file.absolutePath).st_mode and 0xF000) == 0xA000
        } catch (_: ErrnoException) {
            false
        }
        val resolved = file.canonicalFile
        val ok = resolved.isFile && resolved.length() > 0L
        return RuntimeCheckItem(
            id = id,
            group = group,
            label = label,
            status = if (ok) RuntimeCheckStatus.PASS else RuntimeCheckStatus.FAIL,
            detail = when {
                ok && isSymlink -> "symlink -> ${resolved.name}, ${formatBytes(resolved.length())}"
                ok -> formatBytes(resolved.length())
                isSymlink -> "symlink putus ke ${resolved.absolutePath}"
                else -> "tidak ada di ${file.absolutePath}"
            }
        )
    }

    private fun checkElfFile(
        id: String,
        group: String,
        label: String,
        file: File,
        expectedMachine: Int?,
        warnIfNotExecutable: Boolean
    ): RuntimeCheckItem {
        if (!file.isFile || file.length() == 0L) {
            return RuntimeCheckItem(
                id = id,
                group = group,
                label = label,
                status = RuntimeCheckStatus.FAIL,
                detail = "tidak ditemukan di ${file.absolutePath}"
            )
        }
        val header = ByteArray(64)
        val read = runCatching {
            file.inputStream().use { it.read(header) }
        }.getOrDefault(-1)
        val machine = if (read > 0) elfMachine(header, read) else null
        if (machine == null) {
            return RuntimeCheckItem(
                id = id,
                group = group,
                label = label,
                status = RuntimeCheckStatus.FAIL,
                detail = "bukan berkas ELF yang valid"
            )
        }
        if (expectedMachine != null && machine != expectedMachine) {
            return RuntimeCheckItem(
                id = id,
                group = group,
                label = label,
                status = RuntimeCheckStatus.FAIL,
                detail = "arsitektur ELF $machine, seharusnya $expectedMachine " +
                    "untuk ABI perangkat ini"
            )
        }
        if (warnIfNotExecutable && !file.canExecute()) {
            return RuntimeCheckItem(
                id = id,
                group = group,
                label = label,
                status = RuntimeCheckStatus.WARN,
                detail = "${formatBytes(file.length())}, ELF cocok, " +
                    "tapi bit executable tidak terbaca"
            )
        }
        return RuntimeCheckItem(
            id = id,
            group = group,
            label = label,
            status = RuntimeCheckStatus.PASS,
            detail = "${formatBytes(file.length())}, ELF arsitektur cocok"
        )
    }

    companion object {
        const val ELF_MACHINE_I386 = 3
        const val ELF_MACHINE_ARM = 40
        const val ELF_MACHINE_AARCH64 = 183

        fun expectedElfMachineForAbi(abi: String): Int? = when (abi) {
            "arm64-v8a" -> ELF_MACHINE_AARCH64
            "armeabi-v7a", "armeabi" -> ELF_MACHINE_ARM
            else -> null
        }

        /** Magic XZ: FD 37 7A 58 5A 00 ("ÿ7zXZ\0"). */
        fun isXzMagic(bytes: ByteArray, length: Int = bytes.size): Boolean {
            val magic = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
            if (length < magic.size) return false
            return magic.indices.all { bytes[it] == magic[it] }
        }

        /** e_machine dari header ELF, atau null kalau bukan ELF. */
        fun elfMachine(header: ByteArray, length: Int = header.size): Int? {
            if (length < 20) return null
            if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() ||
                header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()
            ) {
                return null
            }
            val littleEndian = header[5].toInt() != 2
            val lo = header[18].toInt() and 0xFF
            val hi = header[19].toInt() and 0xFF
            return if (littleEndian) lo or (hi shl 8) else (lo shl 8) or hi
        }

        fun formatBytes(bytes: Long): String = when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
