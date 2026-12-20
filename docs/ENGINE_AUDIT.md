# Audit Awal Cupcake Scrub Engine

Tanggal audit: 2026-12-20  
Sumber audit: paket proyek `scrub engine lengkap.zip` yang diekstrak untuk pemeriksaan lokal.  
Target perangkat: INFINIX X6873, Android 16 / SDK 36 / arm64-v8a.

## Status repository

Repository ini sedang disusun ulang agar menjadi proyek mandiri yang dapat dibangun melalui GitHub Actions. Konfigurasi Gradle dan CMake sudah tersedia, tetapi source runtime utama belum seluruhnya berada di repository. Karena itu, APK dari repository ini belum boleh dianggap sebagai engine yang dapat diuji.

## Temuan source C++ yang diaudit

### 1. Orientasi tekstur belum memiliki satu sumber kebenaran

- Shader OES saat ini mengambil koordinat langsung dari `vTex`.
- Jalur `SurfaceTexture` belum mengambil dan menerapkan matriks transformasi melalui `getTransformMatrix()`.
- Fungsi `drawQuad` sudah mempunyai opsi `flipY`, tetapi pemanggilannya memakai nilai default.
- Jalur OES ke layar dan OES ke FBO harus memakai transformasi SurfaceTexture yang sama.
- Tekstur hasil FBO sudah berada dalam orientasi hasil render; jalur cache 2D tidak boleh menerapkan transformasi SurfaceTexture untuk kedua kalinya.

Rencana koreksi: simpan matriks SurfaceTexture sebagai state engine, perbarui setelah setiap `updateTexImage()`, teruskan ke shader OES, dan tetapkan aturan bahwa cache FBO selalu disimpan dalam orientasi kanonis. Render cache 2D hanya memakai koordinat kanonis.

### 2. Reverse step masih melakukan flush pada cache miss

- Jalur `nativeStepFrame(direction < 0)` lebih dahulu mencoba cache.
- Ketika cache miss, jalur tersebut melakukan seek ke sync frame, flush codec, lalu hanya meminta satu frame decode.
- Ini belum merupakan refill GOP bertahap yang mempertahankan decoder untuk rangkaian frame berikutnya.
- Dengan demikian, cache miss berulang dapat menghasilkan flush berulang dan jeda panjang.

Rencana koreksi: pisahkan state refill GOP dari permintaan step individual. Satu cache miss memulai refill terukur dari sync frame; permintaan reverse berikutnya menggunakan frame hasil refill. Batasi jumlah frame/waktu refill per siklus, hentikan refill saat target terbaru berubah, dan jangan flush ulang jika decoder masih berada dalam GOP refill yang valid.

### 3. Jalur playback cepat dan cache

- `direction == 2` digunakan sebagai mode playback cepat dan melewati penyalinan frame ke cache.
- Ini mengurangi biaya copy FBO, tetapi pacing tetap harus diatur oleh jadwal frame di sisi Kotlin.
- Durasi decode/render harus dipisahkan dari waktu tunggu jadwal presentasi agar statistik `late` bisa ditafsirkan dengan benar.

Rencana koreksi: ukur waktu decode, render, dan presentasi secara terpisah; gunakan deadline berbasis timestamp/frame interval; hindari menumpuk permintaan decode saat frame sebelumnya terlambat.

## Catatan build

- Build sebelumnya gagal karena source `scrub_engine.cpp` belum ada di repository saat CMake dijalankan.
- Workflow kini menggunakan Gradle yang dipasang oleh GitHub Actions, sehingga tidak bergantung pada file wrapper yang belum tersedia.
- Build belum dinyatakan berhasil dan APK belum layak dipasang sampai source native serta seluruh file aplikasi yang cocok sudah masuk dan workflow selesai sukses.

## Urutan implementasi

1. Masukkan source Kotlin, C++, resource, dan konfigurasi asli yang sudah diaudit tanpa membawa file rahasia atau artefak build.
2. Pastikan signature JNI Kotlin dan C++ cocok.
3. Terapkan matriks SurfaceTexture pada jalur OES dan aturan orientasi cache kanonis.
4. Implementasikan refill GOP reverse yang persisten dan berbatas waktu.
5. Ukur serta benahi pacing playback 60 fps.
6. Jalankan GitHub Actions; perbaiki seluruh error build sebelum meminta pengujian perangkat.
7. Integrasi ke repository CUPCAKE asli hanya setelah persetujuan pemilik proyek.
