# PocketSamp

Aplikasi Android untuk menjalankan server SA-MP langsung di HP:
QEMU i386 menjalankan binary server, MariaDB native berjalan sebagai
database lokal, dan runtime (sysroot i386 + aset MariaDB) diekstrak
otomatis dari aset APK saat pertama kali dibuka.

## Build APK

Setiap commit/push ke branch `main` otomatis menjalankan GitHub Actions
**Build PocketSamp Debug APK** (`.github/workflows/build-debug-apk.yml`):

1. Unit test (`:app:testDebugUnitTest`)
2. Build APK debug (`:app:assembleDebug`)
3. APK di-upload sebagai artifact `pocketsamp-debug-apk` dan ke Gofile
   (link-nya ada di ringkasan run)

Workflow yang sama juga bisa dijalankan manual dari tab **Actions**
→ **Build PocketSamp Debug APK** → **Run workflow** (branch `main`).

Kalau push tidak memicu run sama sekali, periksa
**Settings → Actions → General** dan pastikan Actions diizinkan untuk
repo ini.

## Runtime & Checker

Penjelasan perbaikan ekstraksi aset dan Checker Runtime ada di
[`docs/runtime-checker.md`](docs/runtime-checker.md).
