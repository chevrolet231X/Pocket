package com.pocketsamp.db

import java.io.File

/** Keadaan deteksi phpMyAdmin milik pengguna di penyimpanan eksternal. */
enum class UserPhpMyAdminState {
    /** Instalasi pengguna valid ditemukan dan terbaca. */
    FOUND,

    /** Folder kandidat ada tapi tidak terbaca (izin akses file belum ada). */
    FOUND_NO_PERMISSION,

    /** Sudah dicari di semua lokasi umum, tidak ditemukan. */
    NOT_FOUND,

    /**
     * Belum bisa dipastikan: aplikasi belum punya akses semua file,
     * jadi folder pengguna (mis. htdocs/phpmyadmin) tidak terlihat
     * sama sekali oleh scoped storage Android.
     */
    UNKNOWN_NO_PERMISSION
}

data class UserPhpMyAdminInstall(
    val path: String,
    val version: String?,
    val configPresent: Boolean
)

data class UserPhpMyAdminDetection(
    val state: UserPhpMyAdminState,
    val install: UserPhpMyAdminInstall? = null,
    /** Folder kandidat yang ada tapi tidak terbaca, bila ada. */
    val unreadableCandidatePath: String? = null
)

/**
 * Deteksi phpMyAdmin yang SUDAH ADA di HP pengguna (mis. dari aplikasi
 * web server lokal lain di `htdocs/phpmyadmin`). Instalasi pengguna
 * yang valid diprioritaskan sebagai docroot; bundel internal Pocket
 * hanya cadangan. Logika murni berbasis [File] agar bisa diuji unit
 * dengan temp dir.
 */
object UserPhpMyAdmin {

    /**
     * Lokasi umum relatif terhadap root penyimpanan eksternal,
     * urutan = prioritas. `htdocs/phpmyadmin` paling dulu karena itu
     * pola aplikasi web server lokal di Android.
     */
    val CANDIDATE_RELATIVE_PATHS: List<String> = listOf(
        "htdocs/phpmyadmin",
        "htdocs/phpMyAdmin",
        "htdocs/phpmyadmin5",
        "phpmyadmin",
        "phpMyAdmin",
        "www/phpmyadmin",
        "public_html/phpmyadmin"
    )

    fun candidates(externalRoot: File): List<File> =
        CANDIDATE_RELATIVE_PATHS.map { File(externalRoot, it) }

    /**
     * Struktur phpMyAdmin asli: `index.php` tidak kosong, folder
     * `libraries/` atau `vendor/`, dan `config.sample.inc.php` atau
     * `config.inc.php`. Folder kosong / bukan phpMyAdmin ditolak.
     */
    fun isValidInstall(dir: File): Boolean {
        if (!dir.isDirectory || !dir.canRead()) return false
        val index = File(dir, "index.php")
        if (!index.isFile || index.length() <= 0L) return false
        val hasLibraries = File(dir, "libraries").isDirectory ||
            File(dir, "vendor").isDirectory
        if (!hasLibraries) return false
        val hasConfig = File(dir, "config.sample.inc.php")
            .let { it.isFile && it.length() > 0L } ||
            File(dir, "config.inc.php")
                .let { it.isFile && it.length() > 0L }
        return hasConfig
    }

    /**
     * Cari instalasi pengguna. Kandidat valid pertama (sesuai urutan
     * prioritas) menang. Kandidat yang ada tapi tidak terbaca dicatat
     * sebagai [UserPhpMyAdminState.FOUND_NO_PERMISSION] bila tidak ada
     * yang valid; bila aplikasi belum punya akses file sama sekali dan
     * tidak ada yang terlihat, hasilnya
     * [UserPhpMyAdminState.UNKNOWN_NO_PERMISSION] agar UI bisa meminta
     * izin, bukan diam-diam memakai bundel.
     */
    fun detect(externalRoot: File, hasFileAccess: Boolean): UserPhpMyAdminDetection {
        var unreadable: File? = null
        for (candidate in candidates(externalRoot)) {
            val exists = runCatching { candidate.exists() }.getOrDefault(false)
            if (!exists) continue
            if (!candidate.canRead()) {
                if (unreadable == null) unreadable = candidate
                continue
            }
            if (isValidInstall(candidate)) {
                return UserPhpMyAdminDetection(
                    state = UserPhpMyAdminState.FOUND,
                    install = UserPhpMyAdminInstall(
                        path = candidate.absolutePath,
                        version = readVersion(candidate),
                        configPresent = File(candidate, "config.inc.php")
                            .let { it.isFile && it.length() > 0L }
                    )
                )
            }
            // Terbaca tapi bukan phpMyAdmin: lanjut ke kandidat berikut.
        }
        return when {
            unreadable != null -> UserPhpMyAdminDetection(
                state = UserPhpMyAdminState.FOUND_NO_PERMISSION,
                unreadableCandidatePath = unreadable.absolutePath
            )
            !hasFileAccess -> UserPhpMyAdminDetection(
                state = UserPhpMyAdminState.UNKNOWN_NO_PERMISSION
            )
            else -> UserPhpMyAdminDetection(
                state = UserPhpMyAdminState.NOT_FOUND
            )
        }
    }

    /** Versi dari ChangeLog/composer.json instalasi, null bila gagal. */
    fun readVersion(dir: File): String? {
        val changeLog = runCatching {
            File(dir, "ChangeLog").bufferedReader().useLines { lines ->
                lines.take(12).joinToString("\n")
            }
        }.getOrNull()
        val composer = runCatching {
            val file = File(dir, "composer.json")
            if (file.isFile && file.length() in 1..262_144L) {
                file.readText()
            } else {
                null
            }
        }.getOrNull()
        return parseVersion(composerJsonText = composer, changeLogText = changeLog)
    }

    /**
     * Parsing versi murni. ChangeLog phpMyAdmin berbentuk:
     * ```
     * phpMyAdmin - ChangeLog
     * ======================
     *
     * 5.2.3 (2025-10-07)
     * ```
     * composer.json resmi biasanya tidak punya kunci "version" di
     * level atas, jadi ChangeLog diprioritaskan; "version" composer
     * hanya cadangan dan harus berbentuk versi semver.
     */
    fun parseVersion(composerJsonText: String?, changeLogText: String?): String? {
        if (!changeLogText.isNullOrBlank()) {
            val versionLine = Regex(
                """(?m)^(\d+\.\d+\.\d+(?:[-.][0-9A-Za-z.]+)?)\s*\("""
            )
            versionLine.find(changeLogText)?.let { return it.groupValues[1] }
        }
        if (!composerJsonText.isNullOrBlank()) {
            val versionKey = Regex(
                """"version"\s*:\s*"(\d+\.\d+\.\d+(?:[-.][0-9A-Za-z.]+)?)""""
            )
            versionKey.find(composerJsonText)?.let { return it.groupValues[1] }
        }
        return null
    }
}
