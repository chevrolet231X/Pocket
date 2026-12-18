# Perbaikan Ekstraksi Runtime + Checker

## Akar masalah di screenshot

Log lama menampilkan:

```text
Gagal mengekstrak sysroot: sysroot_i386.tar.gz
Gagal mengekstrak web stack: web_stack.tar.gz
Gagal mengekstrak database sistem: mariadb_data.tar.gz
Gagal mengekstrak native binary (arm64): native_arm64.tar.gz
Ekstraksi aset selesai.
```

Keempat nama `*.tar.gz` itu **tidak ada** di repo/APK ini, dan tidak ada
web stack phpMyAdmin di kode saat ini. Aset runtime yang sebenarnya hanya
dua, di `app/src/main/assets/`:

| Aset | Isi |
| --- | --- |
| `sysroot-i386.tar.xz` | sysroot i386: `ld-linux.so.2`, libc/libm/libstdc++, `libandroid_shim.so`, `etc/` |
| `mariadb-assets.tar.xz` | `share/english/errmsg.sys`, SQL tabel sistem MariaDB |

Binary native (QEMU i386, `mariadbd`, client, dump) bukan arsip: mereka
`jniLibs` (`libqemu_i386.so` dkk.) yang diekstrak Android sendiri ke
`nativeLibraryDir`. Jadi build yang menghasilkan screenshot itu mencari
nama aset dari skema lama, semuanya gagal, lalu tetap mengklaim selesai.

## Yang diperbaiki

1. **Satu sumber kebenaran nama aset** di `AppConstants`, diverifikasi
   checker sebelum ekstraksi. Aset hilang/salah nama gagal di depan dengan
   daftar aset yang sebenarnya ada di APK.
2. **Ekstraksi atomik**: ekstrak ke folder `*.staging`, verifikasi
   kelengkapan, tulis marker, baru tukar dengan instalasi lama. Gagal di
   tengah tidak menghapus instalasi sehat dan tidak menyisakan setengah
   hasil yang dianggap siap.
3. **Validasi per berkas**: ukuran hasil vs entri tar, symlink/hardlink
   harus menunjuk ke dalam folder tujuan, entri tar tak dikenal
   menggagalkan ekstraksi (bukan dilewati diam-diam), arsip kosong gagal.
4. **Ekstrak ulang per komponen berdasarkan checker**, bukan hanya
   marker/shim. Contoh: marker utuh tapi `libc.so.6` hilang atau symlink
   `ld-linux.so.2` putus sekarang terdeteksi dan diperbaiki sendiri.
5. **Hapus pohon tanpa mengikuti symlink**, jadi symlink di dalam sysroot
   tidak bisa menghapus berkas di luar folder runtime.
6. **Status siap hanya setelah checker pasca-ekstraksi lolos penuh.**
   Tidak ada lagi "ekstraksi selesai" saat ada yang gagal; pesan error
   menyebut aset dan penyebabnya.
7. `RUNTIME_VERSION` naik ke 2, jadi instalasi lama yang setengah
   terekstrak wajib diekstrak ulang dan diverifikasi.
8. Aset `.xz` ditandai `noCompress` supaya tidak dikompresi ulang AAPT.

## Checker Runtime

`RuntimeChecker` memeriksa, dan hasilnya tampil di kartu **Checker
Runtime** di layar Server (tombol *Cek Ulang* + *Lihat Detail*):

- **Perangkat**: ABI didukung (`arm64-v8a`/`armeabi-v7a`), ruang kosong
  minimal 96 MB untuk ekstraksi atomik.
- **Aset APK**: kedua arsip ada, magic XZ valid, ukuran dan SHA-256 cocok
  dengan `AppConstants`.
- **Native**: QEMU/MariaDB ada, ELF valid, arsitektur cocok ABI perangkat,
  bit executable terbaca (peringatan kalau tidak).
- **Sysroot**: marker versi, `ld-linux.so.2`/`libc.so.6`/`libm.so.6`/
  `libstdc++.so.6` ter-resolve (symlink tidak putus), shim i386 valid,
  `etc/resolv.conf` ada.
- **MariaDB**: marker versi, `errmsg.sys`, kedua SQL sistem ada dan berisi.

Kegagalan grup perangkat/aset/native menghentikan proses sebelum
ekstraksi (tidak bisa diperbaiki dengan ekstrak ulang). Kegagalan grup
sysroot/MariaDB memicu ekstraksi ulang komponen itu saja.

## Kalau aset diganti

Perbarui `SYSROOT_ARCHIVE_SIZE_BYTES`/`SYSROOT_ARCHIVE_SHA256` dan/atau
`MARIADB_ASSETS_SIZE_BYTES`/`MARIADB_ASSETS_SHA256` di `AppConstants`,
lalu naikkan `RUNTIME_VERSION`. Tanpa itu checker akan (dengan benar)
menolak aset baru sebagai tidak cocok.
