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

## Playback performance investigation — Build #103 (2026-12-21)

### Device and workload
- Device: INFINIX X6873, Android 16 / SDK 36, arm64-v8a.
- Source: 1080x1080, 60 fps, duration 1,427,283 ms.
- PLAY_FRAME: 229 samples; average 32.5 ms, p95 55.5 ms, maximum 664.7 ms; 180 late samples.
- Kotlin worker queue: average 0.5 ms, p95 1.8 ms, maximum 5.7 ms.
- Native call wall time: average 32.6 ms, p95 55.5 ms, maximum 664.8 ms.
- Decoder stages (aggregate): input wait 4.0 ms; output wait 4.1 ms; output release 3.9 ms; OES render 4.1 ms; input-buffer lookup 2.3 ms; sample read 0.2 ms; queue input 10.1 ms; extractor advance 3.8 ms.
- Output timeout count: 60. Pause-to-first-frame-after-resume: 687.1 ms; native portion 664.8 ms.

### Findings
1. The Kotlin worker queue is not the dominant bottleneck.
2. The native decoder path dominates the per-frame wall time. Its average is almost twice the 16.7 ms frame budget.
3. The current measurements are accumulated stage totals per native request, not individual-call timings. Therefore the 10.1 ms queue-input figure must not be interpreted as one queueInputBuffer call taking 10.1 ms.
4. Resume recovery is a separate latency problem and must not be mixed into steady-state playback performance.
5. No playback behavior is changed by this audit entry.

### Next implementation sequence
1. Add low-risk, per-call counters/timing around MediaCodec input submission, output dequeue/release, SurfaceTexture update, EGL swap, and decoder restart. Keep this instrumentation observational and validate its C++/JNI/Kotlin signatures together before enabling it.
2. Separate decoder feeding/draining from UI-frame requests. The current synchronous request path serially feeds input, waits for output, releases it, and renders before returning; this structure limits throughput when a single request exceeds 16.7 ms.
3. Introduce a bounded decoder pump with explicit ownership: MediaCodec and extractor remain on one decoder worker; EGL/GL operations remain on the GL-owning thread; communication uses a bounded latest-frame mailbox rather than unbounded queued frames.
4. Add pause/resume warm-up separately, with a bounded first-frame recovery path and no forced full decoder recreation unless required.
5. Preserve the existing reverse cache and canonical orientation path while validating playback changes. Do not integrate this engine into the CAPCAKE application until explicitly approved.

### Acceptance targets for the 1080x1080 60 fps test
- Steady-state PLAY_FRAME average <= 16.7 ms where device decode throughput permits.
- p95 trending toward <= 20 ms and late-frame ratio materially below the current 78.6%.
- No unbounded frame queue; stale frames may be dropped to preserve real-time playback.
- Pause/resume latency reported separately from steady-state playback.
- Reverse cache hit behavior, GOP refill duration, and image orientation remain regression-tested.

## Playback retest — Build #104 (2026-12-21)

### Device and workload
- INFINIX X6873, Android 16 / SDK 36, arm64-v8a; 1080x1080 at 60 fps.
- PLAY_FRAME: 400 samples; average 16.8 ms, p95 24.1 ms, maximum 696.7 ms; 182 late samples (45.5%).
- Native call wall: average 16.9 ms, p95 24.1 ms; Kotlin worker queue: average 0.4 ms.
- Decoder stage averages: input wait 3.1 ms; output wait 2.2 ms; output release 1.9 ms; OES render 3.0 ms; input-buffer lookup 0.7 ms; sample read 0.1 ms; queue input 4.2 ms; extractor advance 1.6 ms.
- Output dequeue timeout count: 149.
- Main callback wait: average 8.1 ms, p95 16.0 ms.
- Two pause/resume sessions: first frame after resume 707.3 ms and 612.4 ms; native portions 696.7 ms and 599.7 ms.

### Interpretation
1. Steady-state native average improved from 32.6 ms in Build #103 to 16.9 ms in Build #104's reported run, approaching the 16.7 ms frame budget. Build #104 was a documentation-only rebuild relative to the playback code, so this difference is treated as run-to-run/device-state variation, not a code improvement.
2. The late ratio is still high at 45.5%, and p95 remains 24.1 ms. The average alone does not demonstrate stable 60 fps.
3. Kotlin worker queue remains negligible. Main callback wait (8.1 ms average, 16.0 ms p95) is now a meaningful contributor. The callback performs preview layout checks, HUD string formatting, timeline/timecode/overlay updates, diagnostics, and view invalidation.
4. Decoder output timeouts increased to 149. This is a count of poll results, not 149 lost frames; it should be correlated with individual-call timing before changing codec wait policy.
5. Resume first-frame stalls remain a separate issue (roughly 0.6–0.7 seconds).

### Build #108 change
- Keep per-frame playhead state and diagnostic sample recording intact.
- Move preview aspect/layout work into the existing 30 Hz UI update gate. Timeline, timecode, and overlay updates already use that gate; live HUD and diagnostic-dot updates remain per-frame for now. This reduces repeated preview layout work without changing native decode, frame selection, reverse cache, or SurfaceTexture orientation.
- This is intentionally a small, reversible optimization. Validate callback wait, p95, late ratio, clip switching, and preview aspect on the next device run before attempting a decoder-pump redesign.

