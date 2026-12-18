package com.pocketsamp.db

import android.content.Context
import android.os.Build
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import com.pocketsamp.core.AppConstants
import com.pocketsamp.runtime.RuntimeChecker
import com.pocketsamp.storage.StoragePermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import java.io.BufferedWriter
import java.io.FileOutputStream
import java.io.FileWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale

enum class PhpMyAdminStatus {
    /** ABI perangkat tidak didukung / binary PHP tidak ada. */
    UNAVAILABLE,

    /** Aset phpMyAdmin di APK hilang atau rusak dan belum terpasang. */
    ASSET_BROKEN,

    /** Bahan lengkap di APK, tapi belum diekstrak. */
    NOT_INSTALLED,

    /** Sudah terekstrak + config ada, proses tidak berjalan. */
    INSTALLED,

    /** Proses PHP milik aplikasi ini berjalan dan port mendengarkan. */
    RUNNING,

    /** Port dipakai proses lain; bukan milik aplikasi ini. */
    PORT_IN_USE
}

/** Hasil deteksi keberadaan phpMyAdmin, dipakai UI dan RuntimeChecker. */
data class PhpMyAdminDetection(
    val supportedAbi: Boolean,
    val phpBinaryPresent: Boolean,
    val phpBinaryValid: Boolean,
    val assetPresent: Boolean,
    val assetValid: Boolean,
    val installed: Boolean,
    val configPresent: Boolean,
    val portListening: Boolean,
    val ownedProcessRunning: Boolean,
    /** phpMyAdmin milik pengguna di penyimpanan eksternal, bila ada. */
    val userPhpMyAdmin: UserPhpMyAdminDetection = UserPhpMyAdminDetection(
        UserPhpMyAdminState.NOT_FOUND
    ),
    val details: List<String>
) {
    /** Instalasi pengguna valid = sumber utama, bundel hanya cadangan. */
    val usingUserInstall: Boolean
        get() = userPhpMyAdmin.state == UserPhpMyAdminState.FOUND

    val status: PhpMyAdminStatus
        get() = PhpMyAdminManager.statusOf(
            supportedAbi = supportedAbi,
            phpBinaryOk = phpBinaryPresent && phpBinaryValid,
            // Instalasi pengguna tidak butuh aset bundel di APK.
            assetOk = (assetPresent && assetValid) || usingUserInstall,
            installed = (installed && configPresent) || usingUserInstall,
            ownedRunning = ownedProcessRunning,
            portListening = portListening
        )
}

sealed interface PhpMyAdminState {
    data object Stopped : PhpMyAdminState
    data object Starting : PhpMyAdminState

    /**
     * [lastHttpCode] = kode HTTP health-check GET / terakhir yang
     * dijawab server (null bila health-check belum pernah berhasil);
     * ditampilkan UI agar status Aktif tidak sekadar klaim port terbuka.
     */
    data class Running(val url: String, val lastHttpCode: Int? = null) :
        PhpMyAdminState

    /** [logTail] = ekor log server PHP untuk diagnosis di UI. */
    data class Error(val detail: String, val logTail: String? = null) :
        PhpMyAdminState
}

/**
 * Mengelola phpMyAdmin opsional: deteksi, ekstraksi, dan proses PHP.
 *
 * Bahan di APK: binary PHP statis arm64 (`libphp.so` di jniLibs, diekstrak
 * Android ke nativeLibraryDir) + arsip phpMyAdmin resmi
 * (`phpmyadmin.tar.xz`). Saat diaktifkan, arsip diekstrak atomik ke
 * `filesDir/runtime/phpmyadmin`, `config.inc.php` ditulis menunjuk MariaDB
 * lokal, lalu PHP dijalankan sebagai web server bawaan yang HANYA
 * mendengarkan 127.0.0.1:8080. MariaDB tidak dinyalakan dari sini; UI yang
 * memberi tahu pengguna bila MariaDB belum jalan.
 */
class PhpMyAdminManager(context: Context) {

    private val appContext = context.applicationContext

    // Mutex, proses, dan state bersama antar-instance (pola yang sama
    // dengan RuntimeInstaller) agar start/stop/ekstrak tidak balapan dan
    // status yang dilihat UI selalu status proses yang sebenarnya.
    private val mutex get() = sharedMutex
    val state: StateFlow<PhpMyAdminState> = sharedState.asStateFlow()

    val phpBinary: File
        get() = File(appContext.applicationInfo.nativeLibraryDir, AppConstants.LIB_PHP)

    val installDir: File
        get() = File(
            File(appContext.filesDir, AppConstants.RUNTIME_DIR),
            AppConstants.PHPMYADMIN_DIR_NAME
        )

    private val runtimeBase: File
        get() = File(appContext.filesDir, AppConstants.RUNTIME_DIR)

    /** Deteksi lengkap tanpa mengubah apa pun. */
    suspend fun detect(): PhpMyAdminDetection = withContext(Dispatchers.IO) {
        detectBlocking()
    }

    fun detectBlocking(): PhpMyAdminDetection {
        val details = mutableListOf<String>()

        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val supportedAbi = "arm64-v8a" in abis
        if (!supportedAbi) {
            details += "ABI perangkat (${abis.joinToString(", ")}) bukan arm64-v8a; " +
                "binary PHP hanya tersedia untuk arm64"
        }

        val binary = phpBinary
        val binaryPresent = binary.isFile && binary.length() > 0L
        var binaryValid = false
        if (!binaryPresent) {
            details += "Binary PHP ${AppConstants.LIB_PHP} tidak ada di " +
                binary.absolutePath
        } else {
            val header = ByteArray(64)
            val read = runCatching {
                binary.inputStream().use { it.read(header) }
            }.getOrDefault(-1)
            val machine = if (read > 0) RuntimeChecker.elfMachine(header, read) else null
            binaryValid = machine == RuntimeChecker.ELF_MACHINE_AARCH64
            details += if (binaryValid) {
                "PHP ${AppConstants.PHP_VERSION} (${AppConstants.LIB_PHP}, " +
                    "${RuntimeChecker.formatBytes(binary.length())}, ELF AArch64)"
            } else {
                "Binary PHP bukan ELF AArch64 yang valid (e_machine=$machine)"
            }
        }

        val availableAssets = runCatching {
            appContext.assets.list("")?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val assetPresent = AppConstants.PHPMYADMIN_ARCHIVE_ASSET in availableAssets
        var assetValid = false
        if (!assetPresent) {
            details += "Aset ${AppConstants.PHPMYADMIN_ARCHIVE_ASSET} tidak ada di APK. " +
                "Aset tersedia: " +
                availableAssets.ifEmpty { listOf("(kosong)") }.joinToString(", ")
        } else {
            assetValid = verifyAsset(details)
        }

        val dir = installDir
        val marker = File(dir, AppConstants.PHPMYADMIN_MARKER)
        val markerOk = runCatching { marker.readText().trim() }.getOrNull() ==
            AppConstants.PHPMYADMIN_INSTALL_VERSION.toString()
        val indexOk = File(dir, "index.php").let { it.isFile && it.length() > 0L }
        val installed = markerOk && indexOk
        val configPresent = File(dir, "config.inc.php")
            .let { it.isFile && it.length() > 0L }
        details += when {
            installed && configPresent ->
                "phpMyAdmin ${AppConstants.PHPMYADMIN_VERSION} sudah terpasang di " +
                    dir.absolutePath
            installed -> "phpMyAdmin terekstrak tapi config.inc.php hilang"
            else -> "phpMyAdmin belum terpasang (belum diekstrak)"
        }

        val userDetection = UserPhpMyAdmin.detect(
            externalRoot = Environment.getExternalStorageDirectory(),
            hasFileAccess = StoragePermissionHelper.hasAllFilesAccess(appContext)
        )
        details += when (userDetection.state) {
            UserPhpMyAdminState.FOUND -> {
                val install = userDetection.install
                "phpMyAdmin pengguna ditemukan di ${install?.path}" +
                    (install?.version?.let { " (versi $it)" } ?: "") +
                    if (install?.configPresent == true) {
                        ", config.inc.php pengguna dipakai apa adanya"
                    } else {
                        ", config.inc.php belum ada (dibuatkan saat aktivasi)"
                    }
            }
            UserPhpMyAdminState.FOUND_NO_PERMISSION ->
                "Folder ${userDetection.unreadableCandidatePath} ada tapi " +
                    "tidak terbaca; izinkan akses semua file agar " +
                    "phpMyAdmin pengguna bisa dipakai"
            UserPhpMyAdminState.UNKNOWN_NO_PERMISSION ->
                "Belum bisa memeriksa phpMyAdmin pengguna di penyimpanan " +
                    "eksternal (izin akses semua file belum diberikan)"
            UserPhpMyAdminState.NOT_FOUND ->
                "phpMyAdmin pengguna tidak ditemukan di lokasi umum " +
                    "penyimpanan eksternal; memakai bawaan Pocket"
        }

        val ownedRunning = sharedProcess?.isAlive == true
        val listening = isPortListening()
        details += when {
            ownedRunning && listening ->
                "Proses PHP berjalan, ${AppConstants.PHPMYADMIN_URL} mendengarkan"
            ownedRunning -> "Proses PHP berjalan tapi port belum mendengarkan"
            listening ->
                "Port ${AppConstants.PHPMYADMIN_PORT} dipakai proses lain, " +
                    "bukan phpMyAdmin aplikasi ini"
            else -> "Proses PHP tidak berjalan"
        }

        return PhpMyAdminDetection(
            supportedAbi = supportedAbi,
            phpBinaryPresent = binaryPresent,
            phpBinaryValid = binaryValid,
            assetPresent = assetPresent,
            assetValid = assetValid,
            installed = installed,
            configPresent = configPresent,
            portListening = listening,
            ownedProcessRunning = ownedRunning,
            userPhpMyAdmin = userDetection,
            details = details
        )
    }

    private fun verifyAsset(details: MutableList<String>): Boolean {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var magicOk = false
            appContext.assets.open(AppConstants.PHPMYADMIN_ARCHIVE_ASSET).use { input ->
                val buffer = ByteArray(64 * 1024)
                var first = true
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    if (first) {
                        magicOk = RuntimeChecker.isXzMagic(buffer, read)
                        first = false
                    }
                    digest.update(buffer, 0, read)
                    total += read
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            val problems = mutableListOf<String>()
            if (!magicOk) problems += "bukan arsip XZ"
            if (total != AppConstants.PHPMYADMIN_ARCHIVE_SIZE_BYTES) {
                problems += "ukuran ${RuntimeChecker.formatBytes(total)}, seharusnya " +
                    RuntimeChecker.formatBytes(AppConstants.PHPMYADMIN_ARCHIVE_SIZE_BYTES)
            }
            if (sha != AppConstants.PHPMYADMIN_ARCHIVE_SHA256) {
                problems += "SHA-256 tidak cocok"
            }
            if (problems.isEmpty()) {
                details += "Aset ${AppConstants.PHPMYADMIN_ARCHIVE_ASSET} " +
                    "(${RuntimeChecker.formatBytes(total)}, SHA-256 cocok)"
                true
            } else {
                details += "Aset ${AppConstants.PHPMYADMIN_ARCHIVE_ASSET} rusak: " +
                    problems.joinToString("; ")
                false
            }
        } catch (e: Exception) {
            details += "Aset ${AppConstants.PHPMYADMIN_ARCHIVE_ASSET} gagal dibaca: " +
                "${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    /** Ekstrak phpMyAdmin bila belum terpasang. Aman dipanggil berulang. */
    suspend fun ensureInstalled(): Result<File> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching { ensureInstalledLocked() }
        }
    }

    private fun ensureInstalledLocked(): File {
        val detection = detectBlocking()
        if (detection.installed && detection.configPresent) {
            return installDir
        }
        if (!detection.supportedAbi || !detection.phpBinaryValid) {
            throw IllegalStateException(
                "phpMyAdmin tidak tersedia di perangkat ini: " +
                    detection.details.joinToString("; ")
            )
        }
        if (!detection.assetValid) {
            throw IllegalStateException(
                "Aset phpMyAdmin di APK hilang/rusak, ekstraksi dibatalkan: " +
                    detection.details.joinToString("; ")
            )
        }

        val parent = runtimeBase
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IllegalStateException("Gagal membuat direktori ${parent.absolutePath}")
        }
        val stagingDir = File(parent, AppConstants.PHPMYADMIN_DIR_NAME + ".staging")
        val backupDir = File(parent, AppConstants.PHPMYADMIN_DIR_NAME + ".old")
        try {
            deleteTreeNoFollow(stagingDir)
            if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
                throw IllegalStateException(
                    "Gagal membuat direktori staging ${stagingDir.absolutePath}"
                )
            }
            val extracted = extractArchive(stagingDir)
            if (extracted <= 0) {
                throw IllegalStateException(
                    "Arsip ${AppConstants.PHPMYADMIN_ARCHIVE_ASSET} kosong"
                )
            }
            val missing = listOf(
                "index.php",
                "config.sample.inc.php",
                "libraries/config.default.php",
                "vendor/autoload.php",
                "themes/pmahomme/theme.json"
            ).filter { relative ->
                val target = File(stagingDir, relative)
                !target.isFile || target.length() == 0L
            }
            if (missing.isNotEmpty()) {
                throw IllegalStateException(
                    "Hasil ekstraksi phpMyAdmin tidak lengkap, hilang/kosong: " +
                        missing.joinToString(", ")
                )
            }

            val tmpDir = File(stagingDir, "tmp")
            if (!tmpDir.mkdirs() && !tmpDir.isDirectory) {
                throw IllegalStateException("Gagal membuat ${tmpDir.absolutePath}")
            }
            // config.inc.php menunjuk folder instalasi final, bukan staging,
            // karena staging akan di-rename ke sana.
            File(stagingDir, "config.inc.php").writeText(
                buildConfig(
                    blowfishSecret = loadOrCreateSecret(),
                    tmpDirPath = File(installDir, "tmp").absolutePath
                )
            )
            File(stagingDir, AppConstants.PHPMYADMIN_MARKER)
                .writeText(AppConstants.PHPMYADMIN_INSTALL_VERSION.toString())

            // Tukar atomik dengan cadangan: instalasi lama hanya hilang
            // setelah staging terbukti lengkap, dan bisa dikembalikan
            // bila rename gagal.
            deleteTreeNoFollow(backupDir)
            val hadOld = existsNoFollow(installDir)
            if (hadOld && !installDir.renameTo(backupDir)) {
                throw IllegalStateException(
                    "Gagal memindahkan instalasi phpMyAdmin lama ke cadangan"
                )
            }
            if (!stagingDir.renameTo(installDir)) {
                if (hadOld) backupDir.renameTo(installDir)
                throw IllegalStateException(
                    "Gagal memindahkan hasil ekstraksi phpMyAdmin ke " +
                        installDir.absolutePath
                )
            }
            deleteTreeNoFollow(backupDir)
            Log.i(TAG, "phpMyAdmin terpasang: $extracted entri, terverifikasi")
            return installDir
        } catch (e: Exception) {
            runCatching { deleteTreeNoFollow(stagingDir) }
            if (e is IllegalStateException) throw e
            throw IllegalStateException(
                "Gagal memasang phpMyAdmin: ${e.javaClass.simpleName}: ${e.message}",
                e
            )
        }
    }

    /** Mengembalikan jumlah entri tar yang diproses. */
    private fun extractArchive(destDir: File): Int {
        val destCanonical = destDir.canonicalFile
        val destPrefix = destCanonical.path + File.separator
        val topPrefix = AppConstants.PHPMYADMIN_ARCHIVE_TOP_DIR + "/"
        var count = 0

        appContext.assets.open(AppConstants.PHPMYADMIN_ARCHIVE_ASSET).use { raw ->
            BufferedInputStream(raw, 64 * 1024).use { buffered ->
                XZInputStream(buffered).use { xz ->
                    TarArchiveInputStream(xz).use { tar ->
                        var entry: TarArchiveEntry? = tar.nextEntry
                        val buffer = ByteArray(32 * 1024)
                        while (entry != null) {
                            val rawName = entry.name.removePrefix("./").trimStart('/')
                            val cleanName = when {
                                rawName == AppConstants.PHPMYADMIN_ARCHIVE_TOP_DIR -> ""
                                rawName.startsWith(topPrefix) ->
                                    rawName.removePrefix(topPrefix)
                                else -> throw IllegalStateException(
                                    "Entri arsip di luar folder " +
                                        "${AppConstants.PHPMYADMIN_ARCHIVE_TOP_DIR}: " +
                                        entry.name
                                )
                            }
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
                                            "Gagal membuat direktori " +
                                                parent.absolutePath
                                        )
                                    }
                                }
                                when {
                                    entry.isDirectory -> {
                                        if (!target.exists() && !target.mkdirs() &&
                                            !target.isDirectory
                                        ) {
                                            throw IllegalStateException(
                                                "Gagal membuat direktori " +
                                                    target.absolutePath
                                            )
                                        }
                                    }
                                    entry.isFile -> {
                                        unlinkQuietly(target)
                                        var written = 0L
                                        FileOutputStream(target).use { out ->
                                            while (true) {
                                                val read = tar.read(buffer)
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
                                        runCatching {
                                            Os.chmod(target.absolutePath, mode)
                                        }
                                    }
                                    // Arsip resmi hanya berisi file + direktori;
                                    // symlink/hardlink/entri lain ditolak, bukan
                                    // dilewati diam-diam.
                                    else -> throw IllegalStateException(
                                        "Entri tar tidak didukung: ${entry.name}"
                                    )
                                }
                                count++
                            }
                            entry = tar.nextEntry
                        }
                    }
                }
            }
        }
        return count
    }

    private fun loadOrCreateSecret(): String {
        val secretFile = File(runtimeBase, AppConstants.PHPMYADMIN_SECRET_FILE)
        val existing = runCatching { secretFile.readText().trim() }.getOrNull()
        if (!existing.isNullOrEmpty() && existing.length >= 32) return existing
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val random = SecureRandom()
        val secret = buildString {
            repeat(32) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
        runtimeBase.mkdirs()
        secretFile.writeText(secret)
        runCatching { Os.chmod(secretFile.absolutePath, 0b110_000_000) }
        return secret
    }

    /**
     * Tentukan docroot + folder tmp. Instalasi pengguna yang valid
     * diprioritaskan; bundel internal hanya cadangan bila tidak ada.
     * config.inc.php pengguna TIDAK PERNAH ditimpa/diubah; bila belum
     * ada, config standar Pocket ditulis ke folder itu hanya bila
     * bisa ditulis, kalau tidak error jelas. Session/upload/tmp
     * selalu di internal Pocket.
     */
    private fun resolveDocRootLocked(): Pair<File, File> {
        val userDetection = UserPhpMyAdmin.detect(
            externalRoot = Environment.getExternalStorageDirectory(),
            hasFileAccess = StoragePermissionHelper.hasAllFilesAccess(appContext)
        )
        if (userDetection.state == UserPhpMyAdminState.FOUND) {
            val install = userDetection.install
                ?: throw IllegalStateException(
                    "Deteksi phpMyAdmin pengguna tidak konsisten"
                )
            val dir = File(install.path)
            val tmpDir = File(runtimeBase, "phpmyadmin-tmp")
            if (!tmpDir.mkdirs() && !tmpDir.isDirectory) {
                throw IllegalStateException(
                    "Gagal membuat folder tmp internal ${tmpDir.absolutePath}"
                )
            }
            val config = File(dir, "config.inc.php")
            if (!config.isFile || config.length() <= 0L) {
                try {
                    config.writeText(
                        buildConfig(
                            blowfishSecret = loadOrCreateSecret(),
                            tmpDirPath = tmpDir.absolutePath
                        )
                    )
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "phpMyAdmin pengguna di ${dir.absolutePath} belum " +
                            "punya config.inc.php dan foldernya tidak bisa " +
                            "ditulis (${e.javaClass.simpleName}: ${e.message}). " +
                            "Izinkan akses semua file, atau buat " +
                            "config.inc.php sendiri di folder itu.",
                        e
                    )
                }
                appendDiagnostic(
                    "config.inc.php standar Pocket dibuat di ${dir.absolutePath}"
                )
            }
            appendDiagnostic(
                "Docroot phpMyAdmin pengguna: ${dir.absolutePath}" +
                    (install.version?.let { " (versi $it)" } ?: "")
            )
            return dir to tmpDir
        }
        if (userDetection.state ==
            UserPhpMyAdminState.FOUND_NO_PERMISSION
        ) {
            // Jangan diam-diam jatuh ke bundel: pengguna punya folder
            // kandidat, yang kurang hanya izin.
            throw IllegalStateException(
                "phpMyAdmin ditemukan di " +
                    "${userDetection.unreadableCandidatePath} tapi belum " +
                    "ada izin akses file. Izinkan akses semua file dari " +
                    "kartu phpMyAdmin, lalu aktifkan lagi."
            )
        }
        val dir = ensureInstalledLocked()
        val tmpDir = File(dir, "tmp").apply { mkdirs() }
        appendDiagnostic("Docroot phpMyAdmin bawaan Pocket: ${dir.absolutePath}")
        return dir to tmpDir
    }

    /**
     * Aktifkan phpMyAdmin: pasang bila belum, lalu jalankan PHP.
     * Mengembalikan URL lokal bila berhasil.
     */
    suspend fun start(): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (sharedProcess?.isAlive == true) {
                    val current = sharedState.value
                    if (current !is PhpMyAdminState.Running) {
                        sharedState.value =
                            PhpMyAdminState.Running(AppConstants.PHPMYADMIN_URL)
                    }
                    return@withLock Result.success(AppConstants.PHPMYADMIN_URL)
                }
                // Proses lama sudah mati (mis. crash setelah start):
                // bersihkan referensinya agar start ulang bersih.
                sharedProcess = null

                val detection = detectBlocking()
                if (detection.portListening) {
                    throw IllegalStateException(
                        "Port ${AppConstants.PHPMYADMIN_PORT} sudah dipakai proses " +
                            "lain, phpMyAdmin tidak bisa diaktifkan di port itu"
                    )
                }

                sharedState.value = PhpMyAdminState.Starting
                val (dir, tmpDir) = resolveDocRootLocked()
                val logFile = File(runtimeBase, AppConstants.PHPMYADMIN_LOG_FILE)
                // Socket MariaDB Pocket (dibuat MariaDbService di
                // filesDir/mariadb/mariadb.sock).
                val mariaDbSocket = File(
                    File(appContext.filesDir, AppConstants.MARIADB_HOME_DIR),
                    AppConstants.MARIADB_SOCKET_FILE
                ).absolutePath

                // Handler SIGSYS: Android seccomp menjawab syscall
                // terlarang dengan SIGSYS (exit code 159), bukan
                // ENOSYS. Terbukti di perangkat 2026-12-18: proses
                // PHP mati seketika pada request pertama ke
                // phpMyAdmin pengguna. Binary PHP statis (musl)
                // memuat syscall yang diblokir filter aplikasi
                // Android, mis. faccessat2 (439, jalur eaccess) dan
                // io_uring (425-427, Swoole). Filter Android memakai
                // SECCOMP_RET_TRAP, jadi SIGSYS bisa ditangkap:
                // handler pcntl mencatat backtrace PHP pemicunya ke
                // log dan membiarkan proses lanjut (syscall yang
                // ditolak tidak dijalankan; pemanggil menerima
                // kegagalan, bukan kematian proses). Tanpa handler
                // ini satu syscall terlarang membunuh server.
                val prependFile = File(runtimeBase, "pocketsamp-prepend.php")
                runtimeBase.mkdirs()
                prependFile.writeText(SIGSYS_HANDLER_PHP)

                val command = listOf(
                    phpBinary.absolutePath,
                    // config.inc.php pengguna umumnya host='localhost',
                    // yang bagi mysqli berarti koneksi Unix socket
                    // bawaan PHP (bukan TCP 127.0.0.1 dan bukan socket
                    // MariaDB Pocket) sehingga gagal konek. Arahkan
                    // socket bawaan mysqli/PDO ke socket MariaDB
                    // Pocket tanpa mengubah config pengguna; config
                    // bundel yang host-nya 127.0.0.1 tidak terpengaruh.
                    "-d", "mysqli.default_socket=$mariaDbSocket",
                    "-d", "pdo_mysql.default_socket=$mariaDbSocket",
                    "-d", "session.save_path=${tmpDir.absolutePath}",
                    "-d", "upload_tmp_dir=${tmpDir.absolutePath}",
                    "-d", "sys_temp_dir=${tmpDir.absolutePath}",
                    "-d", "memory_limit=256M",
                    "-d", "upload_max_filesize=64M",
                    "-d", "post_max_size=64M",
                    // OPcache wajib mati di Android: lock shared-memory
                    // (memfd) miliknya ditolak sistem, PHP gagal start
                    // dengan "Cannot create lock - Permission denied"
                    // (terbukti di perangkat 2026-12-18, juga dilaporkan
                    // di Termux/FrankenPHP). Tanpa OPcache phpMyAdmin
                    // lokal tetap cukup cepat.
                    "-d", "opcache.enable=0",
                    "-d", "opcache.enable_cli=0",
                    "-d", "display_errors=Off",
                    "-d", "log_errors=On",
                    "-d", "auto_prepend_file=${prependFile.absolutePath}",
                    "-S", "${AppConstants.PHPMYADMIN_HOST}:${AppConstants.PHPMYADMIN_PORT}",
                    "-t", dir.absolutePath
                )
                val builder = ProcessBuilder(command)
                    .directory(dir)
                    .redirectErrorStream(true)
                // JANGAN set PHP_CLI_SERVER_WORKERS: mode multi-worker
                // server bawaan PHP membuat berkas lock dan gagal di
                // Android ("Cannot create lock - Permission denied",
                // terbukti di perangkat 2026-12-18). Satu worker cukup
                // untuk phpMyAdmin lokal satu pengguna.
                builder.environment().remove("PHP_CLI_SERVER_WORKERS")
                builder.environment()["TMPDIR"] = tmpDir.absolutePath
                builder.environment()["HOME"] = tmpDir.absolutePath
                val process = builder.start()
                sharedProcess = process
                // Tutup stdin: PHP tidak membaca stdin, dan pipe yang
                // terbuka bisa membuat proses menggantung.
                runCatching { process.outputStream.close() }
                startLogDrain(process, logFile)
                startExitWatcher(process)

                // Kesiapan dibuktikan health-check HTTP nyata (GET /),
                // bukan probe Socket connect-lalu-tutup: probe kosong
                // terhadap server PHP satu worker tidak membuktikan
                // apa-apa selain accept(), dan koneksi yang langsung
                // ditutup hanya mengotori log. Kode HTTP apa pun
                // (200/redirect/500 phpMyAdmin) berarti server menjawab.
                val deadline =
                    System.currentTimeMillis() + AppConstants.PHPMYADMIN_READY_TIMEOUT_MS
                var httpCode: Int? = null
                var healthError: String? = null
                while (System.currentTimeMillis() < deadline) {
                    if (!process.isAlive) break
                    val probe = httpGet("/")
                    if (probe.code != null) {
                        httpCode = probe.code
                        break
                    }
                    healthError = probe.error
                    delay(300L)
                }
                if (!process.isAlive) {
                    val tail = logTail()
                    sharedProcess = null
                    throw IllegalStateException(
                        "Proses PHP mati saat start ${AppConstants.PHPMYADMIN_URL}" +
                            (healthError?.let { " (health-check: $it)" } ?: "") +
                            if (tail != null) ":\n$tail" else ""
                    )
                }
                if (httpCode == null) {
                    // Port mungkin terbuka tapi HTTP tidak menjawab:
                    // catat ke log diagnostik dan biarkan watchdog yang
                    // memutuskan restart, jangan langsung gagalkan start
                    // (phpMyAdmin tanpa OPcache bisa lambat di hit pertama).
                    appendDiagnostic(
                        "Health-check GET / belum dijawab setelah " +
                            "${AppConstants.PHPMYADMIN_READY_TIMEOUT_MS} ms" +
                            (healthError?.let { ": $it" } ?: "") +
                            "; proses hidup, watchdog memantau"
                    )
                } else {
                    appendDiagnostic("Health-check GET / -> HTTP $httpCode")
                }

                sharedState.value = PhpMyAdminState.Running(
                    AppConstants.PHPMYADMIN_URL,
                    lastHttpCode = httpCode
                )
                Log.i(
                    TAG,
                    "phpMyAdmin aktif di ${AppConstants.PHPMYADMIN_URL} " +
                        "(health-check HTTP $httpCode)"
                )
                Result.success(AppConstants.PHPMYADMIN_URL)
            } catch (e: Exception) {
                Log.e(TAG, "Gagal mengaktifkan phpMyAdmin", e)
                val msg = e.message ?: e.javaClass.simpleName
                sharedState.value =
                    PhpMyAdminState.Error(msg, logTail = logTail())
                Result.failure(e)
            }
        }
    }

    /** Nonaktifkan phpMyAdmin: hentikan proses PHP milik aplikasi ini. */
    suspend fun stop(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val process = sharedProcess
            sharedProcess = null
            if (process != null && process.isAlive) {
                // Kematian karena stop pengguna bukan crash: tandai
                // agar exit watcher tidak mencatatnya sebagai mati
                // sendiri dan watchdog tidak menghidupkan ulang.
                expectedStopProcesses.add(process)
                process.destroy()
                val deadline =
                    System.currentTimeMillis() + AppConstants.STOP_GRACE_TIMEOUT_MS
                while (process.isAlive && System.currentTimeMillis() < deadline) {
                    delay(100L)
                }
                if (process.isAlive) process.destroyForcibly()
            }
            sharedState.value = PhpMyAdminState.Stopped
            appendDiagnostic("phpMyAdmin dinonaktifkan")
            Log.i(TAG, "phpMyAdmin nonaktif")
        }
    }

    /** Proses PHP milik aplikasi ini masih hidup? (untuk watchdog) */
    fun isProcessAlive(): Boolean = sharedProcess?.isAlive == true

    /**
     * Ekor log server PHP ([lines] baris terakhir) untuk UI/diagnosis.
     * Membaca hanya ujung berkas agar tetap murah walau log besar.
     */
    fun logTail(lines: Int = 10): String? {
        val logFile = File(runtimeBase, AppConstants.PHPMYADMIN_LOG_FILE)
        if (!logFile.isFile || logFile.length() == 0L) return null
        val text = runCatching {
            val maxBytes = 64 * 1024
            val length = logFile.length()
            logFile.inputStream().use { input ->
                if (length > maxBytes) input.skip(length - maxBytes)
                input.readBytes().toString(Charsets.UTF_8)
            }
        }.getOrNull() ?: return null
        return PhpMyAdminWatchdog.formatLogTail(text.lines(), lines)
    }

    /**
     * Probe HTTP ringan untuk watchdog: GET berkas statis (404 pun
     * membuktikan server menjawab) tanpa menjalankan phpMyAdmin,
     * agar tidak membebani worker tunggal. True bila server menjawab
     * HTTP apa pun.
     */
    fun probeHttp(): Boolean = httpGet("/favicon.ico", readTimeoutMs = 5_000)
        .code != null

    /**
     * Tandai proses mati terdeteksi watchdog: state tidak boleh basi
     * menampilkan Running. State selalu Error berisi [detail] + ekor
     * log terbaru agar penyebab kematian kelihatan di kartu, walau
     * watchdog akan restart ([restarting] true) — watchdog tidak
     * menyerah selama service aktif, jadi Error di sini berarti
     * "mati, sedang dihidupkan lagi", bukan berhenti permanen.
     */
    fun markProcessDied(detail: String, restarting: Boolean) {
        val process = sharedProcess
        sharedProcess = null
        // Proses hidup tapi tidak menjawab HTTP harus dibunuh, kalau
        // tidak port tetap terpegang dan restart selalu gagal
        // "port dipakai proses lain". Jeda backoff watchdog memberi
        // waktu SIGTERM bekerja sebelum start ulang. Pembunuhan ini
        // disengaja watchdog, bukan crash baru.
        if (process != null && process.isAlive) {
            expectedStopProcesses.add(process)
            process.destroy()
        }
        appendDiagnostic(detail)
        sharedState.value = PhpMyAdminState.Error(
            if (restarting) "$detail — watchdog memulai ulang" else detail,
            logTail = logTail()
        )
    }

    /**
     * Pantau exit code proses PHP. Kematian tak terduga dicatat ke log
     * server (exit code + arti sinyal + lama hidup + waktu) agar bisa
     * dibedakan: dibunuh sistem/OEM (137 SIGKILL, 143 SIGTERM) vs
     * crash PHP sendiri. Kematian karena stop pengguna/watchdog
     * (terdaftar di [expectedStopProcesses]) tidak dicatat sebagai
     * crash.
     */
    private fun startExitWatcher(process: Process) {
        val startedAtMs = System.currentTimeMillis()
        Thread {
            val exitCode = runCatching { process.waitFor() }.getOrNull()
            val expected = expectedStopProcesses.remove(process)
            if (exitCode != null && !expected) {
                val livedSec =
                    (System.currentTimeMillis() - startedAtMs) / 1_000L
                val time = SimpleDateFormat("HH:mm:ss", Locale.US)
                    .format(Date())
                appendDiagnostic(
                    "Proses PHP berakhir sendiri pukul $time: " +
                        "exit code $exitCode (${describeExitCode(exitCode)}), " +
                        "hidup $livedSec detik"
                )
            }
        }.apply { isDaemon = true; name = "phpmyadmin-exit" }.start()
    }

    /** Catat baris diagnostik Pocket ke log server PHP. */
    fun appendDiagnostic(message: String) {
        val logFile = File(runtimeBase, AppConstants.PHPMYADMIN_LOG_FILE)
        synchronized(logLock) {
            runCatching {
                runtimeBase.mkdirs()
                logFile.appendText("[PocketSamp] $message\n")
            }
        }
        Log.i(TAG, message)
    }

    private data class HttpProbe(val code: Int?, val error: String?)

    /**
     * GET ke server lokal lewat Socket mentah; kode HTTP apa pun =
     * server menjawab.
     *
     * Sengaja BUKAN HttpURLConnection: targetSdk >= 28 memblokir
     * cleartext HTTP secara bawaan, termasuk ke 127.0.0.1
     * ("Cleartext HTTP traffic to 127.0.0.1 not permitted", terbukti
     * di perangkat 2026-12-18). Health-check yang selalu gagal
     * membuat watchdog membunuh dan me-restart server PHP yang
     * sebenarnya sehat berulang-ulang, sehingga browser kena
     * ERR_CONNECTION_REFUSED. Socket mentah tidak tunduk kebijakan
     * cleartext dan probe ini hanya butuh baris status HTTP.
     * (Manifest juga memasang network_security_config yang hanya
     * mengizinkan cleartext ke loopback, untuk klien HTTP lain.)
     */
    private fun httpGet(path: String, readTimeoutMs: Int = 5_000): HttpProbe {
        return try {
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress(
                        AppConstants.PHPMYADMIN_HOST,
                        AppConstants.PHPMYADMIN_PORT
                    ),
                    1_500
                )
                socket.soTimeout = readTimeoutMs
                val request = "GET $path HTTP/1.0\r\n" +
                    "Host: ${AppConstants.PHPMYADMIN_HOST}:" +
                    "${AppConstants.PHPMYADMIN_PORT}\r\n" +
                    "User-Agent: PocketSamp-healthcheck\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(request.toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val statusLine = socket.getInputStream()
                    .bufferedReader(Charsets.US_ASCII)
                    .readLine()
                    ?: return HttpProbe(null, "server menutup koneksi tanpa respons")
                // Baris status: "HTTP/1.1 200 OK"
                val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                    ?: return HttpProbe(null, "respons bukan HTTP: $statusLine")
                HttpProbe(code, null)
            }
        } catch (e: Exception) {
            HttpProbe(null, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Drain output PHP ke berkas log dengan writer ter-buffer dan
     * rotasi sederhana (ProcessBuilder.Redirect baru API 26, minSdk
     * aplikasi 24). appendText per baris membuka berkas tiap baris.
     */
    private fun startLogDrain(process: Process, logFile: File) {
        Thread {
            runCatching {
                var writer = openLogWriter(logFile)
                var written = logFile.length()
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            synchronized(logLock) {
                                if (written >= AppConstants.PHPMYADMIN_LOG_MAX_BYTES) {
                                    writer.close()
                                    rotateLog(logFile)
                                    writer = openLogWriter(logFile)
                                    written = 0L
                                }
                                writer.write(line)
                                writer.newLine()
                                writer.flush()
                                written += line.length + 1L
                            }
                        }
                    }
                } finally {
                    synchronized(logLock) { runCatching { writer.close() } }
                }
            }
        }.apply { isDaemon = true; name = "phpmyadmin-log" }.start()
    }

    private fun openLogWriter(logFile: File): BufferedWriter {
        runtimeBase.mkdirs()
        return BufferedWriter(FileWriter(logFile, true))
    }

    private fun rotateLog(logFile: File) {
        val old = File(logFile.parentFile, logFile.name + ".old")
        runCatching { old.delete() }
        runCatching { logFile.renameTo(old) }
    }

    private fun isPortListening(): Boolean = try {
        Socket().use { socket ->
            socket.connect(
                InetSocketAddress(
                    AppConstants.PHPMYADMIN_HOST,
                    AppConstants.PHPMYADMIN_PORT
                ),
                300
            )
            true
        }
    } catch (_: Exception) {
        false
    }

    // lstat tidak mengikuti symlink dan tersedia sejak API 21
    // (java.nio.file baru API 26, sedangkan minSdk aplikasi 24).
    private fun existsNoFollow(file: File): Boolean = try {
        Os.lstat(file.absolutePath)
        true
    } catch (_: ErrnoException) {
        false
    }

    private fun isSymlink(file: File): Boolean = try {
        (Os.lstat(file.absolutePath).st_mode and 0xF000) == 0xA000
    } catch (_: ErrnoException) {
        false
    }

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
            if (existsNoFollow(file)) file.delete()
        }
    }

    companion object {
        private const val TAG = "PhpMyAdminManager"

        /**
         * Isi auto_prepend_file: pasang handler SIGSYS (31) agar
         * syscall yang diblokir seccomp Android tidak membunuh
         * proses PHP. Handler mencatat backtrace pemicu (maksimal
         * 5 kali per request) ke log server lewat error_log, lalu
         * eksekusi lanjut; pemanggil syscall menerima kegagalan.
         * Tidak mengeluarkan output apa pun ke respons.
         */
        private const val SIGSYS_HANDLER_PHP = """<?php
if (function_exists('pcntl_signal') && function_exists('pcntl_async_signals')) {
    pcntl_async_signals(true);
    ${'$'}GLOBALS['__pocketsamp_sigsys_count'] = 0;
    pcntl_signal(31, function (${'$'}signo, ${'$'}siginfo = null) {
        ${'$'}n = ++${'$'}GLOBALS['__pocketsamp_sigsys_count'];
        if (${'$'}n <= 5) {
            ${'$'}frames = [];
            foreach (debug_backtrace(DEBUG_BACKTRACE_IGNORE_ARGS, 12) as ${'$'}f) {
                ${'$'}frames[] = (${'$'}f['file'] ?? '?') . ':' . (${'$'}f['line'] ?? '?')
                    . ' ' . (${'$'}f['function'] ?? '');
            }
            error_log('[PocketSamp] SIGSYS syscall diblokir seccomp Android ke-'
                . ${'$'}n . ' saat: ' . implode(' <- ', ${'$'}frames));
        }
    });
}
"""
        private val sharedMutex = Mutex()
        private val sharedState =
            MutableStateFlow<PhpMyAdminState>(PhpMyAdminState.Stopped)

        @Volatile
        private var sharedProcess: Process? = null

        // Mengunci penulisan berkas log antara thread drain dan
        // baris diagnostik agar tidak saling menimpa.
        private val logLock = Any()

        // Proses yang memang sengaja dihentikan (stop pengguna atau
        // watchdog membunuh proses menggantung). Exit watcher
        // mengabaikan kematian proses di set ini. Identity set:
        // Process tidak menjamin equals/hashCode per instance.
        private val expectedStopProcesses: MutableSet<Process> =
            Collections.synchronizedSet(
                Collections.newSetFromMap(IdentityHashMap())
            )

        /** Arti exit code proses PHP; murni agar bisa diuji unit. */
        fun describeExitCode(exitCode: Int): String = when (exitCode) {
            0 -> "berhenti normal"
            137 -> "SIGKILL, kemungkinan dibunuh sistem/penghemat baterai"
            143 -> "SIGTERM, dihentikan sistem"
            139 -> "SIGSEGV, crash native PHP"
            134 -> "SIGABRT, crash/abort PHP"
            159 -> "SIGSYS, syscall diblokir seccomp Android"
            else -> "exit tidak normal"
        }

        /** Pemetaan status deteksi; murni agar bisa diuji unit. */
        fun statusOf(
            supportedAbi: Boolean,
            phpBinaryOk: Boolean,
            assetOk: Boolean,
            installed: Boolean,
            ownedRunning: Boolean,
            portListening: Boolean
        ): PhpMyAdminStatus = when {
            !supportedAbi || !phpBinaryOk -> PhpMyAdminStatus.UNAVAILABLE
            ownedRunning -> PhpMyAdminStatus.RUNNING
            portListening -> PhpMyAdminStatus.PORT_IN_USE
            installed -> PhpMyAdminStatus.INSTALLED
            !assetOk -> PhpMyAdminStatus.ASSET_BROKEN
            else -> PhpMyAdminStatus.NOT_INSTALLED
        }

        /** Isi config.inc.php; murni agar bisa diuji unit. */
        fun buildConfig(blowfishSecret: String, tmpDirPath: String): String =
            """
            <?php
            /* Dibuat otomatis oleh PocketSamp. Server PHP hanya mendengarkan
               127.0.0.1, jadi config auth tanpa password ini tidak terbuka
               ke jaringan. */
            ${'$'}cfg['blowfish_secret'] = '$blowfishSecret';
            ${'$'}i = 0;
            ${'$'}i++;
            ${'$'}cfg['Servers'][${'$'}i]['auth_type'] = 'config';
            ${'$'}cfg['Servers'][${'$'}i]['host'] = '${AppConstants.MARIADB_HOST}';
            ${'$'}cfg['Servers'][${'$'}i]['port'] = '${AppConstants.MARIADB_PORT}';
            ${'$'}cfg['Servers'][${'$'}i]['user'] = '${AppConstants.MARIADB_USER}';
            ${'$'}cfg['Servers'][${'$'}i]['password'] = '';
            ${'$'}cfg['Servers'][${'$'}i]['AllowNoPassword'] = true;
            ${'$'}cfg['Servers'][${'$'}i]['extension'] = 'mysqli';
            ${'$'}cfg['Servers'][${'$'}i]['AllowRoot'] = true;
            ${'$'}cfg['TempDir'] = '$tmpDirPath';
            ${'$'}cfg['UploadDir'] = '';
            ${'$'}cfg['SaveDir'] = '';
            ${'$'}cfg['CheckConfigurationPermissions'] = false;
            ${'$'}cfg['VersionCheck'] = false;
            ${'$'}cfg['ShowServerInfo'] = false;
            ${'$'}cfg['Lang'] = 'en';
            """.trimIndent() + "\n"
    }
}
