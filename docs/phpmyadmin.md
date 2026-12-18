# phpMyAdmin di PocketSamp

Fitur opsional untuk mengelola database MariaDB lokal lewat browser,
diaktifkan dari kartu **phpMyAdmin** di layar Database.

## Bahan di APK

| Bahan | Lokasi | Keterangan |
| --- | --- | --- |
| PHP 8.3.32 statis arm64 (paket "bulk" static-php-cli, ekstensi termasuk `mysqli`, `mbstring`, `zip`, `openssl`, `session`, `sodium`) | `app/src/main/jniLibs/arm64-v8a/libphp.so` | Diekstrak Android ke `nativeLibraryDir` seperti QEMU/MariaDB, jadi bisa dieksekusi |
| phpMyAdmin 5.2.3 resmi (english) | `app/src/main/assets/phpmyadmin.tar.xz` | Arsip resmi apa adanya; folder atas `phpMyAdmin-5.2.3-english/` di-strip saat ekstraksi |

Ukuran dan SHA-256 aset dicatat di `AppConstants`
(`PHPMYADMIN_ARCHIVE_SIZE_BYTES`, `PHPMYADMIN_ARCHIVE_SHA256`) dan
diverifikasi sebelum ekstraksi.

## phpMyAdmin pengguna vs bawaan

Pocket **mendeteksi phpMyAdmin yang sudah ada di HP pengguna** dan
menjalankannya; bundel internal di APK hanya cadangan bila tidak
ditemukan. Lokasi yang dicari di penyimpanan eksternal
(`Environment.getExternalStorageDirectory()`), sesuai urutan prioritas:

- `htdocs/phpmyadmin`, `htdocs/phpMyAdmin`, `htdocs/phpmyadmin5`
- `phpmyadmin`, `phpMyAdmin`
- `www/phpmyadmin`, `public_html/phpmyadmin`

Kandidat divalidasi sebagai phpMyAdmin asli (`index.php` tidak kosong,
folder `libraries/` atau `vendor/`, dan `config.sample.inc.php` atau
`config.inc.php`); folder kosong/bukan phpMyAdmin dilewati. Versi dibaca
dari `ChangeLog` (cadangan: kunci `version` semver di `composer.json`).
Kartu UI menampilkan sumber yang dipakai beserta path dan versinya;
RuntimeChecker punya item "phpMyAdmin pengguna" (ditemukan = PASS,
tidak ditemukan/tanpa izin = WARN, tidak mengunci runtime inti).

- **`config.inc.php` pengguna tidak pernah ditimpa/diubah.** Bila belum
  ada, config standar Pocket (MariaDB `127.0.0.1:3306`, root tanpa
  password) ditulis ke folder itu hanya bila bisa ditulis; bila tidak,
  aktivasi gagal dengan pesan jelas.
- Session/upload/tmp selalu di internal Pocket
  (`filesDir/runtime/phpmyadmin-tmp`), bukan di folder pengguna.
- Config pengguna umumnya `host = 'localhost'`, yang bagi mysqli berarti
  koneksi Unix socket bawaan PHP — bukan socket MariaDB Pocket. Karena
  itu PHP dijalankan dengan
  `-d mysqli.default_socket=<filesDir>/mariadb/mariadb.sock` dan
  `-d pdo_mysql.default_socket=...` yang sama, agar `localhost` di
  config pengguna tetap nyambung ke MariaDB Pocket tanpa config itu
  diubah. Config bundel (`host = 127.0.0.1`, TCP) tidak terpengaruh.
  Bila config pengguna menetapkan `['socket']` atau host/port lain
  secara eksplisit, nilai itu yang menang.
- Membaca folder pengguna butuh **akses semua file**
  (`MANAGE_EXTERNAL_STORAGE`). Tanpa izin itu, scoped storage Android
  menyembunyikan foldernya: kartu menampilkan peringatan + tombol
  **Izinkan akses file** (pengaturan akses semua file untuk PocketSamp)
  dan deteksi diulang saat kembali ke aplikasi. Bila folder kandidat
  terlihat tapi tidak terbaca, aktivasi ditolak dengan pesan izin —
  tidak diam-diam jatuh ke bundel.

## Cara kerja

1. **Deteksi** (`PhpMyAdminManager.detect()`): memeriksa ABI arm64, binary
   PHP ada + ELF AArch64 valid, aset ada di APK + ukuran/SHA-256 cocok,
   sudah terekstrak (marker + `index.php`), `config.inc.php` ada,
   phpMyAdmin pengguna di penyimpanan eksternal (lihat di atas), dan
   apakah port 8080 mendengarkan / proses PHP milik aplikasi berjalan.
   Hasilnya ditampilkan di kartu UI dan grup `phpmyadmin` RuntimeChecker.
2. **Aktifkan**: docroot = instalasi pengguna yang valid bila ada; bila
   tidak, bundel dipakai dan bila belum terpasang arsip diekstrak atomik
   ke folder
   staging `filesDir/runtime/phpmyadmin.staging` (path traversal dan
   symlink/hardlink ditolak, ukuran tiap berkas diverifikasi), lalu
   `config.inc.php` + marker ditulis dan staging ditukar dengan instalasi
   lama memakai folder cadangan — kegagalan tidak merusak instalasi sehat.
3. **Jalankan**: `libphp.so -S 127.0.0.1:8080 -t <folder instalasi>` satu
   worker (multi-worker dan OPcache wajib mati di Android: lock
   shared-memory/memfd-nya ditolak sistem, "Cannot create lock"),
   `session.save_path`/`upload_tmp_dir`/`sys_temp_dir` di `tmp/`
   instalasi, log di `filesDir/runtime/phpmyadmin-server.log` (dirotasi
   pada 512 KB). Kesiapan dibuktikan health-check HTTP `GET /` (kode
   berapa pun = server menjawab), bukan sekadar port terbuka.
   Health-check/probe memakai Socket mentah, bukan HttpURLConnection:
   targetSdk >= 28 memblokir cleartext HTTP termasuk ke 127.0.0.1
   ("Cleartext HTTP traffic to 127.0.0.1 not permitted", terbukti di
   perangkat 2026-12-18), yang membuat watchdog me-restart server
   sehat berulang-ulang. Manifest juga memasang
   `network_security_config` yang hanya mengizinkan cleartext ke
   loopback (127.0.0.1/localhost); tujuan lain tetap wajib HTTPS.
   PHP dijalankan di bawah supervisor ptrace
   (`app/src/main/cpp/php_supervisor.c`, dikompilasi Gradle dengan
   clang NDK sebagai executable PIE dan dipaketkan sebagai
   `libphpsupervisor.so` — target SHARED CMake tidak bisa dipakai
   karena tanpa entry `_start`, binary-nya mati SIGILL/exit 132
   saat dieksekusi): seccomp aplikasi Android menjawab
   syscall terlarang (mis. faccessat2/io_uring di binary PHP statis
   musl) dengan SIGSYS/exit 159, bukan ENOSYS — terbukti membunuh
   proses pada request pertama ke phpMyAdmin pengguna (2026-12-18).
   Handler SIGSYS dari PHP tidak bisa dipakai (pcntl hanya aktif di
   SAPI CLI, bukan cli-server), jadi supervisor menangkap SIGSYS
   lewat ptrace, menjawab syscall itu `-ENOSYS`, dan melanjutkan
   PHP; fallback musl/liburing bekerja normal. Pengecualian:
   `accept` (musl memanggilnya langsung, allowlist Android hanya
   memuat `accept4`) ditulis ulang supervisor jadi `accept4`
   flags 0 — menjawab ENOSYS membuat server berputar di "Failed
   to accept a client" tanpa menerima koneksi. Syscall yang
   ditolak dicatat ke log server. Exit code supervisor sama dengan
   exit code PHP.
4. **Watchdog**: selama aktif, `PhpMyAdminService` (foreground service)
   memeriksa proses PHP + probe HTTP tiap 3 detik. Proses mati/tidak
   menjawab -> restart otomatis dengan backoff 1/2/4/8/16 detik mentok
   30 detik, **tanpa menyerah** selama service aktif (reset hitungan
   setelah sehat >60 detik); tiap kematian memperbarui status error +
   ekor log di kartu dan jumlah restart di notifikasi. Pengguna tetap
   bisa menonaktifkan kapan pun dari kartu/notifikasi.
5. **Anti mati sendiri**: service phpMyAdmin, MariaDB, dan server SA-MP
   memegang partial wake lock selama aktif (timeout pengaman 12 jam,
   dilepas saat stop) agar CPU tidak tidur saat layar mati. Kartu
   phpMyAdmin juga memperingatkan bila aplikasi belum dikecualikan dari
   optimasi baterai, dengan tombol **Izinkan**
   (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, fallback daftar
   pengaturan baterai). Di Xiaomi/HyperOS pengecualian itu kadang belum
   cukup: setel juga Pengaturan > Aplikasi > PocketSamp > Baterai ke
   **"Tidak dibatasi"** bila web masih mati sendiri.
6. **Exit code**: kematian proses PHP tak terduga dicatat ke log server
   (exit code, lama hidup, waktu). Arti umum: `137` = SIGKILL
   (kemungkinan dibunuh sistem/penghemat baterai OEM), `143` = SIGTERM
   (dihentikan sistem), `139` = SIGSEGV / `134` = SIGABRT (crash PHP
   sendiri), `0` = berhenti normal. Stop dari pengguna tidak dicatat
   sebagai crash.
7. **Buka phpMyAdmin**: membuka `http://127.0.0.1:8080` di browser.
   **Nonaktifkan** menghentikan proses PHP.

MariaDB tidak dinyalakan otomatis oleh fitur ini; UI memperingatkan bila
MariaDB belum jalan karena login database akan gagal.

## Keamanan

- Web server PHP **hanya mendengarkan 127.0.0.1:8080**, tidak terbuka ke
  jaringan lokal/internet.
- `config.inc.php` memakai `auth_type = config` dengan user `root` tanpa
  password dan `AllowNoPassword = true`, mengikuti MariaDB lokal Pocket.
  Ini aman hanya karena bind-nya localhost; jangan ubah host PHP ke
  `0.0.0.0` tanpa mengganti autentikasi.
- Blowfish secret acak dibuat sekali dan disimpan di
  `filesDir/runtime/phpmyadmin-blowfish.secret` (mode 600), dipakai ulang
  antar-instalasi ulang.
- `VersionCheck` dimatikan agar tidak ada permintaan jaringan keluar.

## Batasan

- **Hanya arm64-v8a.** Binary PHP statis yang tersedia hanya AArch64; di
  perangkat 32-bit kartu menampilkan "Tidak tersedia di perangkat ini" dan
  checker memberi WARN (bukan FAIL).
- Belum terekstrak juga hanya WARN di checker. Aset hilang/rusak adalah
  FAIL karena berarti APK rusak, tetapi grup phpmyadmin tidak masuk
  `BLOCKING_GROUPS` dan tidak mengunci runtime inti (server/MariaDB).
- Bila port 8080 dipakai proses lain, aktivasi ditolak dengan pesan jelas;
  aplikasi tidak mengklaim proses itu sebagai miliknya.
- Proses PHP dijaga foreground service + wake lock + watchdog, tetapi
  menghentikan aplikasi paksa dari Pengaturan/recents (force stop) tetap
  menghentikan phpMyAdmin; aktifkan ulang dari kartu Database.

## Update versi

1. Ganti `app/src/main/assets/phpmyadmin.tar.xz` dengan arsip resmi versi
   baru dan `libphp.so` bila PHP ikut diganti.
2. Perbarui di `AppConstants`: `PHPMYADMIN_VERSION`, `PHP_VERSION`,
   `PHPMYADMIN_ARCHIVE_TOP_DIR` (nama folder atas arsip),
   `PHPMYADMIN_ARCHIVE_SIZE_BYTES`, `PHPMYADMIN_ARCHIVE_SHA256`.
3. Naikkan `PHPMYADMIN_INSTALL_VERSION` agar instalasi lama diekstrak
   ulang saat aktivasi berikutnya.
4. Naikkan `versionCode`/`versionName` aplikasi, lalu build lewat
   GitHub Actions dan uji di perangkat.
