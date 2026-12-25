# Halah VXP Emulator

Emulator ringan **MediaTek MRE (.vxp / .axf)** untuk Android, dengan UI Material yang simpel (Kotlin + Android Views, tanpa Compose).

Download APK-nya di tab **Releases** GitHub repository ini.

## Cara pakai

1. Install APK dari halaman Releases.
2. Di layar utama, ketuk **Tambah Game .vxp** lalu pilih file `.vxp`/`.axf` dari penyimpanan HP (Download, kartu SD, dll). File disalin ke library internal aplikasi.
   - Atau buka file `.vxp` langsung dari file manager — aplikasi akan menambahkannya ke library.
3. Ketuk game di library untuk memainkannya:
   - Layar virtual 240×320 (mengikuti petunjuk nama file, misalnya `game_176x220.vxp`)
   - Keypad HP: D-Pad, OK, LSK/RSK, `✱`, `#`, 0–9, telepon & power
   - Tombol **Jeda**, **Ulang** (restart), **Keluar**
   - Panel **Log Emulator** — catat panggilan `vm_*` yang belum didukung & alasan guest berhenti (berguna untuk laporan bug)
4. Belum punya file game? Ketuk **Coba Demo Keypad** untuk mencoba keypad/layar tanpa file.

File game **tidak** disertakan di repo/APK ini — bawa file `.vxp` punya kamu sendiri.

## Yang diimplementasikan (v1.0.0)

- Loader paket MRE:
  - ELF 32-bit little-endian ARM (`.vxp` reguler & `.axf`)
  - **Layout terkompresi** (yang dipakai kebanyakan game Gameloft/dsb.): stream RO & RW terpisah — masing-masing **zlib** atau **raw LZMA1** (prefix 5-byte props+dict) — dideskripsikan descriptor 40-byte `compress_ads_elf_info` tepat sebelum tag block, direkonstruksi jadi flat image RO+RW+BSS (entry di offset 0)
  - Stream utuh: zlib, gzip, `.lzma` (alone), raw LZMA1, XZ, raw deflate
  - Pemetaan segmen `PT_LOAD`, relokasi dinamis ARM (ABS32/RELATIVE/GLOB_DAT/JUMP_SLOT), simbol `vm_main`, section `.init_array`
  - Boot protocol firmware: R9=data base, boot block 5-word (`SP`, resolver, heap base/limit, stack size), publikasi resolver slot `vm_get_sym_entry` untuk image flat
  - Deteksi resolusi layar dari nama file (`240x320`, `176x220`) **atau tag VDE10 0x10**, plus nama aplikasi & RAM minimum dari tag block
  - Dekompresi LZMA/XZ memakai XZ for Java (`org.tukaani:xz`, lisensi publik)
- Interpreter CPU ARMv5TE user-mode (implementasi sendiri, tanpa library/native code):
  - ARM state: data-processing, multiply/long-multiply, load/store word/byte/halfword/signed, block transfer, branch/BL/BX/BLX, SWP
  - Thumb-1 lengkap + subset Thumb-2 yang umum (BL/B.W wide, MOVW/MOVT, data-processing modified-immediate)
- Runtime MRE (`vm_*` via `vm_get_sym_entry`, persis protokol aslinya: R0 pada entry point ELF):
  - Event loop: `CREATE` saat boot, `PAINT` berkala, keypad down/up, timer callbacks
  - Layar/layer: canvas RGB565 yang di-lock game lalu di-flush, `fill_rect`, `draw_pixel`, `draw_line`, `draw_text` (UCS-2/ANSI)
  - File system guest: open/read/write/seek/size/delete/mkdir dll. disimpan di `files/guestfs` aplikasi — jadi save game persisten antar sesi
  - Heap guest (`malloc/calloc/free/realloc`), `memcpy/memset` dkk., `sprintf/vsprintf`, waktu & random
  - `vm_get_vm_tag` best-effort (tag 5 = versi SDK)

## Keterbatasan (jujur, v1.2.1)

- **Perbaikan v1.2.1 (layar hitam):** callback guest (PAINT/keypad/timer) kini dijalankan sampai selesai dalam satu pengiriman event (anggaran 32 juta instruksi, di-slice berulang sampai guest kembali ke IDLE). Sebelumnya callback hanya diberi satu slice 300 ribu instruksi lalu registernya dikembalikan sehingga progresnya terbuang — game dengan frame pertama yang berat (mis. Parkour) mengulang inisialisasi terus-menerus dan tidak pernah mencapai flush ke layar.
- Masih **experimental**, tapi per v1.1.0 format terkompresi **LZMA/zlib sudah didukung**. Belum semua game `.vxp` pasti bisa jalan — terutama yang memakai API grafis/audio/network tingkat lanjut atau boot protocol selain GCC-style `gcc_entry`/flat ADS.
- **Audio belum ada** (MIDI/PCM di-stub return 0). **Network** (HTTP/socket) belum tersedia.
- Mapping kode tombol keypad & konstanta pesan event mengikuti tebakan urutan enum SDK yang umum; kalau game tertentu tidak merespons tombol, log emulator akan menunjukkan kode apa yang terkirim — kirim info itu saat lapor bug.
- CPU interpreter bersifat "safe subset": instruksi yang belum didukung dilewati & dicatat di log, bukan crash.

## Build dari source

Butuh JDK 17, Android SDK platform 35 + build-tools 35, dan Gradle 8.9.

```bash
gradle wrapper --gradle-version 8.9 --distribution-type bin   # sekali saja, jika belum ada gradlew
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Build & publikasi APK release dilakukan otomatis oleh GitHub Actions
(`.github/workflows/build-apk.yml`) setiap push tag `v*` atau via
*workflow_dispatch* dengan opsi publish release.

## Laporan bug

Sertakan: nama & ukuran file `.vxp`, resolusi layar game, versi Android/HP,
screenshot layar emulator, dan teks di panel **Log Emulator**.
