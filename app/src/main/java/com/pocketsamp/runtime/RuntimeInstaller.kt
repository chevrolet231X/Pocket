package com.pocketsamp.runtime

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import com.pocketsamp.core.AppConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream

sealed interface RuntimeInstallState {
    data object Checking : RuntimeInstallState
    data class Installing(val stageName: String, val extractedCount: Int) : RuntimeInstallState
    data class Ready(val report: RuntimeCheckReport? = null) : RuntimeInstallState
    data class Error(
        val detail: String,
        val report: RuntimeCheckReport? = null
    ) : RuntimeInstallState
}

data class RuntimePaths(
    val qemuBinary: File,
    val mariadbdBinary: File,
    val mariadbCliBinary: File,
    val mariadbDumpBinary: File,
    val sysrootDir: File,
    val shimLibrary: File,
    val mariadbAssetsDir: File
)

/**
 * Menyiapkan runtime (sysroot i386 + aset MariaDB) dari aset APK.
 *
 * Perbaikan dari versi sebelumnya, mengikuti kelas kegagalan di log
 * "Gagal mengekstrak sysroot_i386.tar.gz / web_stack.tar.gz / ... /
 * Ekstraksi aset selesai.":
 *
 * 1. Nama aset tunggal sumber kebenaran di [AppConstants] dan diverifikasi
 *    [RuntimeChecker] (ada di APK, magic XZ, ukuran, SHA-256) SEBELUM
 *    ekstraksi. Aset hilang/salah nama gagal di depan dengan daftar aset
 *    yang sebenarnya ada, bukan empat kegagalan lalu klaim selesai.
 * 2. Ekstraksi atomik ke folder staging, diverifikasi, baru ditukar dengan
 *    instalasi lama. Kegagalan di tengah tidak lagi menghapus instalasi
 *    yang sebelumnya sehat dan tidak meninggalkan setengah hasil.
 * 3. Setiap berkas diverifikasi ukurannya terhadap entri tar, symlink dan
 *    hardlink divalidasi targetnya di dalam folder tujuan, entri tak
 *    dikenal menggagalkan ekstraksi (bukan dilewati diam-diam).
 * 4. Keputusan ekstrak ulang per komponen berdasarkan checker, bukan hanya
 *    marker/shim: libc hilang atau symlink putus dengan marker utuh tetap
 *    terdeteksi dan diperbaiki, tidak macet gagal selamanya.
 * 5. Penghapusan pohon tidak mengikuti symlink, jadi symlink di dalam
 *    sysroot tidak bisa menghapus berkas di luar folder runtime.
 * 6. Status Ready hanya setelah grup native+sysroot+MariaDB lolos
 *    checker; kegagalan perangkat/aset tidak mengunci instalasi sehat.
 */
class RuntimeInstaller(private val context: Context) {

    // Mutex WAJIB bersama antar-instance: AppContainer, MariaDbClient,
    // MariaDbService, dan SampServerService masing-masing membuat
    // RuntimeInstaller sendiri. Mutex per-instance tidak mencegah dua
    // ensureInstalled() berjalan bersamaan dan saling menghapus folder
    // staging yang sama saat ekstraksi pertama masih berlangsung.
    private val mutex get() = sharedMutex
    private val checker = RuntimeChecker(context)
    private val _state = MutableStateFlow<RuntimeInstallState>(RuntimeInstallState.Checking)
    val state: StateFlow<RuntimeInstallState> = _state.asStateFlow()

    private val _checkReport = MutableStateFlow<RuntimeCheckReport?>(null)
    val checkReport: StateFlow<RuntimeCheckReport?> = _checkReport.asStateFlow()

    fun getPaths(): RuntimePaths {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val runtimeBase = File(context.filesDir, AppConstants.RUNTIME_DIR)
        val sysrootDir = File(runtimeBase, AppConstants.SYSROOT_DIR_NAME)
        val mariadbAssetsDir = File(runtimeBase, AppConstants.MARIADB_ASSETS_DIR_NAME)
        return RuntimePaths(
            qemuBinary = File(nativeDir, AppConstants.LIB_QEMU_I386),
            mariadbdBinary = File(nativeDir, AppConstants.LIB_MARIADBD),
            mariadbCliBinary = File(nativeDir, AppConstants.LIB_MARIADB_CLI),
            mariadbDumpBinary = File(nativeDir, AppConstants.LIB_MARIADB_DUMP),
            sysrootDir = sysrootDir,
            shimLibrary = File(sysrootDir, "lib/${AppConstants.LIB_ANDROID_SHIM}"),
            mariadbAssetsDir = mariadbAssetsDir
        )
    }

    fun isRuntimeVerified(): Boolean = installedReady(checker.check(getPaths()))

    /**
     * Yang menentukan runtime siap dipakai adalah binary native + sysroot
     * + aset MariaDB yang sudah terpasang. Kegagalan grup perangkat/aset
     * (ruang kosong di bawah ambang, aset APK bermasalah) hanya menghalangi
     * ekstraksi ulang, bukan pemakaian instalasi yang sehat.
     */
    private fun installedReady(report: RuntimeCheckReport): Boolean =
        report.groupReady(RuntimeCheckReport.GROUP_NATIVE) &&
            report.groupReady(RuntimeCheckReport.GROUP_SYSROOT) &&
            report.groupReady(RuntimeCheckReport.GROUP_MARIADB)

    /** Jalankan checker saja, tanpa mengubah apa pun. Untuk tombol di UI. */
    suspend fun runChecker(): RuntimeCheckReport = withContext(Dispatchers.IO) {
        mutex.withLock {
            val report = checker.check(getPaths())
            _checkReport.value = report
            report.toLogLines().forEach { Log.i(TAG, it) }
            report
        }
    }

    suspend fun ensureInstalled(forceReinstall: Boolean = false): Result<RuntimePaths> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    val paths = getPaths()
                    var report = checker.check(paths)
                    _checkReport.value = report

                    if (!forceReinstall && report.isReady) {
                        _state.value = RuntimeInstallState.Ready(report)
                        return@withLock Result.success(paths)
                    }

                    // Runtime yang sudah terpasang lengkap tetap boleh
                    // dipakai walau checker perangkat/aset gagal (mis.
                    // ruang kosong turun di bawah ambang setelah instalasi,
                    // atau aset APK rusak): kegagalan itu hanya menghalangi
                    // ekstraksi ulang, bukan pemakaian instalasi yang sehat.
                    if (!forceReinstall && installedReady(report)) {
                        Log.w(
                            TAG,
                            "Runtime terpasang sehat, checker lain gagal: " +
                                report.failureSummary()
                        )
                        _state.value = RuntimeInstallState.Ready(report)
                        return@withLock Result.success(paths)
                    }

                    // Kegagalan aset/native/perangkat tidak bisa diperbaiki
                    // dengan ekstraksi: berhenti di sini, instalasi lama
                    // tidak disentuh, dan alasannya disebut satu per satu.
                    val blocking = report.failuresIn(RuntimeCheckReport.BLOCKING_GROUPS)
                    if (blocking.isNotEmpty()) {
                        throw IllegalStateException(
                            "Checker runtime gagal sebelum ekstraksi " +
                                "(${report.summary()}):\n" +
                                blocking.joinToString("\n") {
                                    "- ${it.label}: ${it.detail}"
                                }
                        )
                    }

                    if (forceReinstall ||
                        !report.groupReady(RuntimeCheckReport.GROUP_SYSROOT)
                    ) {
                        installComponent(
                            assetName = AppConstants.SYSROOT_ARCHIVE_ASSET,
                            destDir = paths.sysrootDir,
                            stageLabel = AppConstants.SYSROOT_DIR_NAME,
                            markerName = AppConstants.SYSROOT_MARKER,
                            requiredRelativePaths = listOf(
                                "lib/ld-linux.so.2",
                                "lib/i386-linux-gnu/ld-linux.so.2",
                                "lib/i386-linux-gnu/libc.so.6",
                                "lib/i386-linux-gnu/libm.so.6",
                                "usr/lib/i386-linux-gnu/libstdc++.so.6",
                                "lib/${AppConstants.LIB_ANDROID_SHIM}"
                            ),
                            afterExtract = { staging -> ensureSysrootEtcFiles(staging) }
                        )
                    }

                    if (forceReinstall ||
                        !report.groupReady(RuntimeCheckReport.GROUP_MARIADB)
                    ) {
                        installComponent(
                            assetName = AppConstants.MARIADB_ASSETS_ARCHIVE,
                            destDir = paths.mariadbAssetsDir,
                            stageLabel = AppConstants.MARIADB_ASSETS_DIR_NAME,
                            markerName = AppConstants.MARIADB_ASSETS_MARKER,
                            requiredRelativePaths = listOf(
                                "share/english/errmsg.sys",
                                "init/mysql_system_tables.sql",
                                "init/mysql_system_tables_data.sql"
                            ),
                            afterExtract = { }
                        )
                    }

                    report = checker.check(paths)
                    _checkReport.value = report
                    report.toLogLines().forEach { Log.i(TAG, it) }
                    // Sama seperti di atas: yang menentukan siap adalah
                    // native+sysroot+MariaDB. Ruang kosong yang turun di
                    // bawah ambang selama ekstraksi tidak membatalkan
                    // instalasi yang baru saja terbukti lengkap.
                    if (!installedReady(report)) {
                        throw IllegalStateException(
                            "Ekstraksi selesai tapi checker masih gagal " +
                                "(${report.summary()}):\n${report.failureSummary()}"
                        )
                    }

                    _state.value = RuntimeInstallState.Ready(report)
                    Result.success(paths)
                } catch (e: Exception) {
                    Log.e(TAG, "Runtime setup failed", e)
                    val msg = e.message ?: e.javaClass.simpleName
                    _state.value = RuntimeInstallState.Error(msg, _checkReport.value)
                    Result.failure(e)
                }
            }
        }

    /**
     * Ekstrak satu komponen ke staging, verifikasi, lalu tukar atomik.
     * Instalasi lama hanya dihapus setelah staging terbukti lengkap.
     */
    private fun installComponent(
        assetName: String,
        destDir: File,
        stageLabel: String,
        markerName: String,
        requiredRelativePaths: List<String>,
        afterExtract: (File) -> Unit
    ) {
        val parent = destDir.parentFile
            ?: throw IllegalStateException("Folder tujuan tidak valid: ${destDir.absolutePath}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IllegalStateException("Gagal membuat direktori ${parent.absolutePath}")
        }
        val stagingDir = File(parent, destDir.name + ".staging")

        try {
            deleteTreeNoFollow(stagingDir)
            if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
                throw IllegalStateException(
                    "Gagal membuat direktori staging ${stagingDir.absolutePath}"
                )
            }
            val extracted = extractTarXzAsset(assetName, stagingDir, stageLabel)
            if (extracted <= 0) {
                throw IllegalStateException(
                    "Arsip $assetName kosong: tidak ada berkas yang terekstrak"
                )
            }
            afterExtract(stagingDir)

            val missing = requiredRelativePaths.filter { relative ->
                val target = File(stagingDir, relative).canonicalFile
                !target.isFile || target.length() == 0L
            }
            if (missing.isNotEmpty()) {
                throw IllegalStateException(
                    "Hasil ekstraksi $assetName tidak lengkap, hilang/kosong: " +
                        missing.joinToString(", ")
                )
            }

            File(stagingDir, markerName)
                .writeText(AppConstants.RUNTIME_VERSION.toString())

            deleteTreeNoFollow(destDir)
            if (!stagingDir.renameTo(destDir)) {
                throw IllegalStateException(
                    "Gagal memindahkan hasil ekstraksi $assetName dari " +
                        "${stagingDir.absolutePath} ke ${destDir.absolutePath}"
                )
            }
            Log.i(TAG, "Ekstraksi $assetName selesai: $extracted entri, terverifikasi")
        } catch (e: Exception) {
            // Staging dibersihkan; instalasi lama (kalau ada) tidak disentuh
            // kecuali kegagalan terjadi tepat saat penukaran di atas.
            runCatching { deleteTreeNoFollow(stagingDir) }
            if (e is IllegalStateException && e.message?.contains(assetName) == true) {
                throw e
            }
            throw IllegalStateException(
                "Gagal mengekstrak $assetName: " +
                    "${e.javaClass.simpleName}: ${e.message}",
                e
            )
        }
    }

    /** Mengembalikan jumlah entri tar yang diproses. */
    private fun extractTarXzAsset(assetName: String, destDir: File, stageLabel: String): Int {
        val destCanonical = destDir.canonicalFile
        val destPrefix = destCanonical.path + File.separator
        val pendingHardLinks = mutableListOf<Pair<File, File>>()
        var count = 0
        _state.value = RuntimeInstallState.Installing(stageLabel, count)

        context.assets.open(assetName).use { rawStream ->
            BufferedInputStream(rawStream, 64 * 1024).use { buffered ->
                XZInputStream(buffered).use { xzStream ->
                    TarArchiveInputStream(xzStream).use { tarStream ->
                        var entry: TarArchiveEntry? = tarStream.nextEntry
                        val buffer = ByteArray(32 * 1024)
                        while (entry != null) {
                            val cleanName = entry.name.removePrefix("./").trimStart('/')
                            if (cleanName.isNotEmpty() && cleanName != ".") {
                                val target = File(destCanonical, cleanName)
                                val targetCanonical = target.canonicalFile
                                if (targetCanonical.path != destCanonical.path &&
                                    !targetCanonical.path.startsWith(destPrefix)
                                ) {
                                    throw SecurityException(
                                        "Path traversal terdeteksi: ${entry.name}"
                                    )
                                }

                                target.parentFile?.let { parent ->
                                    if (!parent.exists() && !parent.mkdirs() &&
                                        !parent.exists()
                                    ) {
                                        throw IllegalStateException(
                                            "Gagal membuat direktori ${parent.absolutePath}"
                                        )
                                    }
                                }

                                when {
                                    entry.isDirectory -> {
                                        if (!target.exists() && !target.mkdirs() &&
                                            !target.isDirectory
                                        ) {
                                            throw IllegalStateException(
                                                "Gagal membuat direktori ${target.absolutePath}"
                                            )
                                        }
                                    }
                                    entry.isSymbolicLink -> {
                                        val linkName = entry.linkName.orEmpty()
                                        if (linkName.isBlank() ||
                                            linkName.startsWith("/")
                                        ) {
                                            throw SecurityException(
                                                "Symlink tidak aman: ${entry.name} -> $linkName"
                                            )
                                        }
                                        val resolved = File(target.parentFile, linkName)
                                            .canonicalFile
                                        if (resolved.path != destCanonical.path &&
                                            !resolved.path.startsWith(destPrefix)
                                        ) {
                                            throw SecurityException(
                                                "Symlink keluar folder tujuan: " +
                                                    "${entry.name} -> $linkName"
                                            )
                                        }
                                        unlinkQuietly(target)
                                        Os.symlink(linkName, target.absolutePath)
                                    }
                                    entry.isLink -> {
                                        val linkOrigin = File(
                                            destCanonical,
                                            entry.linkName.removePrefix("./").trimStart('/')
                                        ).canonicalFile
                                        if (!linkOrigin.path.startsWith(destPrefix)) {
                                            throw SecurityException(
                                                "Hardlink keluar folder tujuan: " +
                                                    "${entry.name} -> ${entry.linkName}"
                                            )
                                        }
                                        pendingHardLinks.add(linkOrigin to target)
                                    }
                                    entry.isFile -> {
                                        unlinkQuietly(target)
                                        var written = 0L
                                        FileOutputStream(target).use { out ->
                                            while (true) {
                                                val read = tarStream.read(buffer)
                                                if (read < 0) break
                                                if (read == 0) continue
                                                out.write(buffer, 0, read)
                                                written += read
                                            }
                                        }
                                        if (entry.size >= 0 && written != entry.size) {
                                            throw IllegalStateException(
                                                "Berkas ${entry.name} terpotong: " +
                                                    "$written dari ${entry.size} byte"
                                            )
                                        }
                                        val mode = (entry.mode and 0x1FF) or 0b110_000_000
                                        runCatching { Os.chmod(target.absolutePath, mode) }
                                    }
                                    else -> throw IllegalStateException(
                                        "Entri tar tidak didukung: ${entry.name}"
                                    )
                                }

                                count++
                                if (count % 25 == 0) {
                                    _state.value =
                                        RuntimeInstallState.Installing(stageLabel, count)
                                }
                            }
                            entry = tarStream.nextEntry
                        }
                    }
                }
            }
        }

        for ((origin, linkFile) in pendingHardLinks) {
            if (!origin.isFile) {
                throw IllegalStateException(
                    "Hardlink ${linkFile.name} menunjuk berkas yang tidak ada: " +
                        origin.absolutePath
                )
            }
            unlinkQuietly(linkFile)
            try {
                Os.link(origin.absolutePath, linkFile.absolutePath)
            } catch (_: ErrnoException) {
                origin.copyTo(linkFile, overwrite = true)
            }
        }
        _state.value = RuntimeInstallState.Installing(stageLabel, count)
        return count
    }

    private fun ensureSysrootEtcFiles(sysrootDir: File) {
        val etcDir = File(sysrootDir, "etc").apply { mkdirs() }
        val resolv = File(etcDir, "resolv.conf")
        if (!resolv.isFile || resolv.length() == 0L) {
            resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        }
        val hosts = File(etcDir, "hosts")
        if (!hosts.isFile || hosts.length() == 0L) {
            hosts.writeText("127.0.0.1 localhost\n")
        }
        val nsswitch = File(etcDir, "nsswitch.conf")
        if (!nsswitch.isFile || nsswitch.length() == 0L) {
            nsswitch.writeText("hosts: files dns\n")
        }
    }

    // lstat tidak mengikuti symlink dan tersedia sejak API 21
    // (java.nio.file baru API 26, sedangkan minSdk aplikasi 24).
    private fun lstatMode(file: File): Int? = try {
        Os.lstat(file.absolutePath).st_mode
    } catch (_: ErrnoException) {
        null
    }

    private fun existsNoFollow(file: File): Boolean = lstatMode(file) != null

    private fun isSymlink(file: File): Boolean =
        (lstatMode(file)?.and(0xF000)) == 0xA000

    /** Hapus pohon berkas tanpa mengikuti symlink di dalamnya. */
    private fun deleteTreeNoFollow(file: File) {
        if (!existsNoFollow(file)) return
        if (!isSymlink(file) && file.isDirectory) {
            file.listFiles()?.forEach { child -> deleteTreeNoFollow(child) }
        }
        if (!file.delete() && existsNoFollow(file)) {
            throw IllegalStateException("Gagal menghapus ${file.absolutePath}")
        }
    }

    private fun unlinkQuietly(file: File) {
        try {
            Os.remove(file.absolutePath)
        } catch (_: ErrnoException) {
            if (existsNoFollow(file)) {
                file.delete()
            }
        }
    }

    companion object {
        private const val TAG = "RuntimeInstaller"
        private val sharedMutex = Mutex()
    }
}
