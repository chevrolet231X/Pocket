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

## Cara kerja

1. **Deteksi** (`PhpMyAdminManager.detect()`): memeriksa ABI arm64, binary
   PHP ada + ELF AArch64 valid, aset ada di APK + ukuran/SHA-256 cocok,
   sudah terekstrak (marker + `index.php`), `config.inc.php` ada, dan
   apakah port 8080 mendengarkan / proses PHP milik aplikasi berjalan.
   Hasilnya ditampilkan di kartu UI dan grup `phpmyadmin` RuntimeChecker.
2. **Aktifkan**: bila belum terpasang, arsip diekstrak atomik ke folder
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
4. **Watchdog**: selama aktif, `PhpMyAdminService` memeriksa proses PHP +
   probe HTTP tiap 3 detik. Proses mati/tidak menjawab -> restart
   otomatis maks 5 kali berturut-turut dengan backoff 1-16 detik (reset
   setelah sehat >60 detik); restart habis -> status error di kartu
   beserta ekor log server PHP, service berhenti.
5. **Buka phpMyAdmin**: membuka `http://127.0.0.1:8080` di browser.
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
- Proses PHP berjalan selama aplikasi hidup; menghentikan aplikasi dari
  recents dapat ikut menghentikan phpMyAdmin (tidak ada foreground
  service khusus).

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
