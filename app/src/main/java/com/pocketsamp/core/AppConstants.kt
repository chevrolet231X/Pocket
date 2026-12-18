package com.pocketsamp.core

object AppConstants {
    const val DATASTORE_NAME = "pocketsamp_preferences"
    const val KEY_PROFILES_JSON = "profiles_json"
    const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"
    const val KEY_MARIADB_BUFFER_POOL_MB = "mariadb_buffer_pool_mb"
    const val KEY_NORMALIZE_MYSQL8_IMPORT = "normalize_mysql8_import"

    // v2: instalasi lama yang setengah terekstrak (marker v1) wajib diekstrak ulang
    // dan diverifikasi RuntimeChecker sebelum dinyatakan siap.
    const val RUNTIME_VERSION = 2
    const val RUNTIME_DIR = "runtime"
    const val EXEC_CACHE_DIR = "exec_cache"
    const val SYSROOT_ARCHIVE_ASSET = "sysroot-i386.tar.xz"
    const val SYSROOT_DIR_NAME = "sysroot-i386"
    const val SYSROOT_MARKER = ".sysroot_ready_v$RUNTIME_VERSION"

    const val MARIADB_ASSETS_ARCHIVE = "mariadb-assets.tar.xz"

    // Integritas aset runtime. RuntimeChecker membandingkan ukuran + SHA-256
    // aset di dalam APK dengan nilai ini, jadi aset hilang/terpotong/tertukar
    // (mis. build lama yang mencari *.tar.gz) ketahuan sebelum ekstraksi.
    // Kalau aset diganti, perbarui kedua nilai ini DAN naikkan RUNTIME_VERSION.
    const val SYSROOT_ARCHIVE_SIZE_BYTES = 5792740L
    const val SYSROOT_ARCHIVE_SHA256 =
        "f165fa1635eb83c1d32c8318cec7c589e6a6f6e65ca0f04a3dbb8170698880ac"
    const val MARIADB_ASSETS_SIZE_BYTES = 28752L
    const val MARIADB_ASSETS_SHA256 =
        "12ba99875416d1cae84bbe49f91726744c341f6234e0f3e1395a8818c92d0d67"

    // Sysroot terurai ~23,7 MB + aset MariaDB ~0,1 MB; staging atomik butuh
    // ruang untuk salinan lama dan baru sekaligus, jadi minta margin aman.
    const val RUNTIME_MIN_FREE_BYTES = 96L * 1024L * 1024L
    const val MARIADB_ASSETS_DIR_NAME = "mariadb-assets"
    const val MARIADB_ASSETS_MARKER = ".mariadb_assets_ready_v$RUNTIME_VERSION"

    const val LIB_QEMU_I386 = "libqemu_i386.so"
    const val LIB_MARIADBD = "libmariadbd.so"
    const val LIB_MARIADB_CLI = "libmariadb_cli.so"
    const val LIB_MARIADB_DUMP = "libmariadb_dump.so"
    const val LIB_ANDROID_SHIM = "libandroid_shim.so"
    const val LIB_PHP = "libphp.so"

    /** Supervisor ptrace PHP (app/src/main/cpp/php_supervisor.c). */
    const val LIB_PHP_SUPERVISOR = "libphpsupervisor.so"

    // phpMyAdmin (fitur opsional, hanya arm64): binary PHP statis di jniLibs
    // arm64-v8a + arsip phpMyAdmin resmi sebagai aset. Deteksi keberadaannya
    // ada di PhpMyAdminManager.detect() dan grup phpmyadmin RuntimeChecker.
    // Kalau versi diganti: perbarui ukuran + SHA-256 aset di bawah DAN
    // naikkan PHPMYADMIN_INSTALL_VERSION agar instalasi lama diekstrak ulang.
    const val PHPMYADMIN_VERSION = "5.2.3"
    const val PHP_VERSION = "8.3.32"
    const val PHPMYADMIN_ARCHIVE_ASSET = "phpmyadmin.tar.xz"
    const val PHPMYADMIN_ARCHIVE_SIZE_BYTES = 5518652L
    const val PHPMYADMIN_ARCHIVE_SHA256 =
        "6bc0a920df4397b6b25a088428697ccb7514b8f19eb02def5f193dd8f8256f57"
    const val PHPMYADMIN_ARCHIVE_TOP_DIR = "phpMyAdmin-5.2.3-english"
    const val PHPMYADMIN_DIR_NAME = "phpmyadmin"
    const val PHPMYADMIN_INSTALL_VERSION = 1
    const val PHPMYADMIN_MARKER = ".phpmyadmin_ready_v$PHPMYADMIN_INSTALL_VERSION"
    const val PHPMYADMIN_HOST = "127.0.0.1"
    const val PHPMYADMIN_PORT = 8080
    const val PHPMYADMIN_URL = "http://$PHPMYADMIN_HOST:$PHPMYADMIN_PORT"
    const val PHPMYADMIN_LOG_FILE = "phpmyadmin-server.log"
    const val PHPMYADMIN_SECRET_FILE = "phpmyadmin-blowfish.secret"
    const val PHPMYADMIN_READY_TIMEOUT_MS = 10000L

    // Watchdog PhpMyAdminService: proses PHP bisa mati setelah start
    // (terbukti di perangkat 2026-12-18: status Aktif tapi browser
    // ERR_CONNECTION_REFUSED), jadi kesehatan diperiksa berkala dan
    // proses di-restart otomatis dengan backoff. Sehat terus-menerus
    // melewati ambang reset mengembalikan hitungan restart ke nol.
    const val PHPMYADMIN_WATCHDOG_INTERVAL_MS = 3000L
    // Watchdog TIDAK menyerah selama service aktif (web terbukti bisa
    // mati sendiri di perangkat): restart terus dengan backoff naik
    // sampai cap ini, bukan berhenti setelah sekian kali.
    const val PHPMYADMIN_WATCHDOG_BASE_DELAY_MS = 1000L
    const val PHPMYADMIN_WATCHDOG_MAX_DELAY_MS = 30000L
    // Timeout pengaman partial wake lock service (phpMyAdmin/MariaDB/
    // server SA-MP); dilepas eksplisit saat stop, timeout hanya jaring
    // pengaman bila release terlewat.
    const val SERVICE_WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L
    const val PHPMYADMIN_WATCHDOG_RESET_HEALTHY_MS = 60000L
    // Probe HTTP yang gagal padahal proses hidup (mis. worker tunggal
    // sedang sibuk melayani browser) baru dianggap mati setelah
    // gagal berturut-turut sebanyak ini.
    const val PHPMYADMIN_WATCHDOG_MAX_PROBE_FAILURES = 2
    // Log server PHP dirotasi sederhana agar tidak membengkak.
    const val PHPMYADMIN_LOG_MAX_BYTES = 512L * 1024L

    const val DEFAULT_SAMP_EXECUTABLE = "samp03svr"
    const val SAMP_SERVER_LOG_FILE = "server_log.txt"
    const val SAMP_CFG_FILE = "server.cfg"
    const val DEFAULT_SAMP_PORT = 7777
    const val QEMU_RESERVED_VA = "768M"
    const val QEMU_RESERVE_512M = "512M"
    const val QEMU_RESERVE_256M = "256M"
    const val QEMU_FALLBACK_RESERVED_VA = "0"
    const val QEMU_GUEST_BASE_4G = "0x100000000"
    const val QEMU_GUEST_BASE_8G = "0x200000000"
    const val QEMU_GUEST_BASE_64G = "0x1000000000"
    const val QEMU_GUEST_BASE_512M = "0x20000000"

    const val MARIADB_HOME_DIR = "mariadb"
    const val MARIADB_DATA_DIR = "data"
    const val MARIADB_TMP_DIR = "tmp"
    const val MARIADB_CONF_FILE = "my.cnf"
    const val MARIADB_SOCKET_FILE = "mariadb.sock"
    const val MARIADB_ERR_LOG_FILE = "mariadb.err"
    const val MARIADB_HOST = "127.0.0.1"
    const val MARIADB_PORT = 3306
    const val MARIADB_USER = "root"
    const val DEFAULT_MARIADB_BUFFER_POOL_MB = 16
    const val MARIADB_MAX_CONNECTIONS = 20

    const val CONSOLE_MAX_LINES = 500
    const val DB_PAGE_SIZE = 50
    const val PROCESS_POLL_INTERVAL_MS = 1500L
    const val LOG_TAIL_INTERVAL_MS = 300L
    const val RCON_TIMEOUT_MS = 2000
    const val STOP_GRACE_TIMEOUT_MS = 3500L
    const val DB_READY_TIMEOUT_MS = 15000L

    const val ROUTE_SERVER = "server"
    const val ROUTE_CONFIG = "config"
    const val ROUTE_DATABASE = "database"

    const val CHANNEL_SERVER_ID = "pocketsamp_server_channel"
    const val CHANNEL_DB_ID = "pocketsamp_db_channel"
    const val CHANNEL_PHPMYADMIN_ID = "pocketsamp_phpmyadmin_channel"
    const val NOTIF_SERVER_ID = 1001
    const val NOTIF_DB_ID = 1002
    const val NOTIF_PHPMYADMIN_ID = 1003

    const val ACTION_START_SERVER = "com.pocketsamp.action.START_SERVER"
    const val ACTION_STOP_SERVER = "com.pocketsamp.action.STOP_SERVER"
    const val ACTION_SEND_RCON = "com.pocketsamp.action.SEND_RCON"
    const val ACTION_CLEAR_LOGS = "com.pocketsamp.action.CLEAR_LOGS"
    const val ACTION_START_DB = "com.pocketsamp.action.START_DB"
    const val ACTION_STOP_DB = "com.pocketsamp.action.STOP_DB"
    const val ACTION_START_PHPMYADMIN = "com.pocketsamp.action.START_PHPMYADMIN"
    const val ACTION_STOP_PHPMYADMIN = "com.pocketsamp.action.STOP_PHPMYADMIN"

    const val EXTRA_PROFILE_ID = "extra_profile_id"
    const val EXTRA_PROFILE_NAME = "extra_profile_name"
    const val EXTRA_FOLDER_PATH = "extra_folder_path"
    const val EXTRA_EXECUTABLE = "extra_executable"
    const val EXTRA_LOW_PRIORITY = "extra_low_priority"
    const val EXTRA_RCON_COMMAND = "extra_rcon_command"
    const val EXTRA_BUFFER_POOL_MB = "extra_buffer_pool_mb"

    const val MSG_REGISTER_CLIENT = 1
    const val MSG_UNREGISTER_CLIENT = 2
    const val MSG_SERVER_STATE = 3
    const val MSG_SERVER_LOG_BATCH = 4
    const val MSG_SERVER_LOG_RESET = 5
    const val MSG_DB_STATE = 6

    const val BUNDLE_STATUS = "status"
    const val BUNDLE_PID = "pid"
    const val BUNDLE_RSS_KB = "rss_kb"
    const val BUNDLE_UPTIME_SEC = "uptime_sec"
    const val BUNDLE_PORT = "port"
    const val BUNDLE_PROFILE_NAME = "profile_name"
    const val BUNDLE_ERROR = "error"
    const val BUNDLE_LOG_LINES = "log_lines"
}
