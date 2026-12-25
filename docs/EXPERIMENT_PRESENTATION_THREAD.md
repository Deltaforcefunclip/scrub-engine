# Eksperimen pemisahan thread presentasi

Status: tahap audit keselamatan, belum mengubah jalur runtime.

Baseline: Build #313, commit `ad697650fd1c16f4eb09adfb8119509fe772cac6`.

## Temuan dari source

1. Seluruh operasi native saat ini diserialkan oleh `CupcakeNativeScrubWorker`. Pembukaan klip, scrub, step, playback, attach/detach surface, dan penghancuran handle memakai worker yang sama.
2. EGL context, EGL window surface, shader, FBO, OES texture, cache texture, dan playback-ready texture dibuat serta dipakai melalui jalur native yang sama.
3. `SurfaceTexture.updateTexImage()` dan `getTransformMatrix()` dipanggil dari `decodeNextFrame()`. Ini bukan operasi yang boleh dipindah ke thread sembarang tanpa memindahkan kepemilikan GL context.
4. Saat playback, decoder melepas output ke SurfaceTexture, kemudian GL owner melakukan updateTexImage, menyalin OES ke texture 2D, menyimpan texture pada ready queue terbatas (maksimum 3), lalu menggambar dan swap ke window.
5. Ready queue saat ini adalah antrean texture GL, bukan antrean data CPU. Memindahkan konsumen ke thread lain tanpa EGL shared context dan sinkronisasi fence berisiko menghasilkan texture tidak valid, race, frame lama, atau crash.
6. Callback frame tersedia berjalan pada `CupcakeFrameCb`; callback tersebut hanya memberi notifikasi native dan bukan pemilik EGL.

## Kesimpulan keselamatan

Tidak aman memindahkan `presentPlaybackReadyFrame()` atau `updateTexImage()` begitu saja ke HandlerThread baru. Context EGL hanya boleh current pada satu thread pada satu waktu. Pemindahan kepemilikan context harus eksplisit dan seluruh akses GL harus diserialkan.

## Tahapan implementasi yang disetujui untuk eksperimen

### Tahap A — fondasi tanpa perubahan perilaku
- Pertahankan decoder/extractor pada worker yang sama.
- Tambahkan kontrak kepemilikan thread dan pemeriksaan runtime untuk operasi EGL/GL.
- Tambahkan metrik waktu antrean presentasi, waktu tunggu sinkronisasi, dan umur frame sejak selesai decode.
- Pastikan build serta pengujian baseline tetap lolos.

### Tahap B — konteks presentasi terpisah
- Buat EGL context kedua yang berbagi resource dengan context decoder.
- Jadikan satu thread khusus sebagai satu-satunya pemilik context presentasi.
- Decoder hanya menerbitkan frame/texture melalui mailbox terbatas dan memberi sinyal fence; tidak mengakses texture presentasi setelah publikasi.
- Thread presentasi melakukan operasi yang memang menjadi tanggung jawabnya, termasuk konsumsi mailbox dan swap ke window.
- SurfaceTexture wajib memiliki aturan kepemilikan tunggal untuk `updateTexImage()`; jangan memanggilnya dari kedua thread.
- Handle surface lifecycle, clip switch, pause/resume, cancellation serial, dan shutdown harus menguras mailbox sebelum resource dihancurkan.

### Tahap C — uji dan keputusan
Pertahankan eksperimen hanya jika:
- FPS minimal 29,5.
- Kecepatan playback mendekati 1,00x.
- Presentation interval p95 di bawah 40 ms.
- Tidak ada crash, GL error, frame beku, atau regresi pause/resume.
- Scrub, reverse/forward step, dan clip switch tetap aman.

Jika syarat gagal, kembalikan branch eksperimen ke baseline #313. Branch baseline tidak boleh diubah.

## Tahap A — instrumentasi kepemilikan EGL/GL

Commit `38b0214e4bde7fd9940a23af92fc07070aaf9d0e` menambahkan instrumentasi observasional tanpa memindahkan thread atau mengubah scheduler:

- Thread yang pertama kali berhasil membuat EGL context current dicatat sebagai pemilik GL.
- Titik-titik utama pengelolaan cache, antrean playback, render, presentasi, dan destroy memeriksa apakah dipanggil dari thread pemilik.
- Pelanggaran dicatat sebagai `GL_THREAD_VIOLATION`; pemeriksaan ini tidak mengubah alur atau menghentikan playback.
- Setiap 30 frame yang dipresentasikan, log `PRESENT_THREAD_DIAG` mencatat kedalaman antrean, umur frame sejak siap hingga mulai dipresentasikan, durasi render/swap, serta jumlah pelanggaran thread.
- Decoder, extractor, SurfaceTexture, EGL context, dan ready queue tetap memakai arsitektur baseline yang sama.

Tahap A baru dianggap lolos setelah GitHub Actions berhasil dan pengujian perangkat menunjukkan tidak ada pelanggaran owner-thread atau regresi. Instrumentasi ini belum memisahkan thread presentasi.

## Validasi perangkat — Build #323

Hasil perangkat INFINIX X6873 (Android 16, arm64-v8a):

- GL owner initialized: true.
- `GL_THREAD_VIOLATION=0`: seluruh jalur GL yang terinstrumentasi tetap berjalan pada owner thread yang sama.
- FPS aktif 29,60; interval presentasi rata-rata 33,8 ms; playback speed 1,04x.
- Ready queue stabil pada depth 3/3, underflow 0.
- Present duration terakhir 3,475 ms dan maksimum 9,781 ms.
- Ready age terakhir 81,559 ms dan maksimum 119,910 ms.

Interpretasi: durasi render + swap relatif singkat. Ready age mengukur waktu sejak texture siap dimasukkan ke antrean sampai dipresentasikan, sehingga nilainya juga mencakup waktu tunggu frame di ready queue (depth maksimum 3); angka ini bukan durasi render. Nilai maksimum mendekati 120 ms perlu dibandingkan lagi setelah perubahan arsitektur, tetapi tidak menunjukkan pelanggaran owner thread.

Resume pada dua sesi menghasilkan first frame 70,0 ms dan 97,6 ms. Ini masih berfungsi, tetapi lebih lambat daripada hasil #319 (49,9 ms), jadi resume harus menjadi salah satu gerbang regresi pada eksperimen berikutnya.

## Audit batas Stage B

Ready queue saat ini berisi texture 2D yang dibuat setelah OES SurfaceTexture disalin oleh decoder/EGL owner. Ini adalah batas pemisahan yang paling aman untuk diuji: decoder thread tetap memiliki SurfaceTexture, OES texture, updateTexImage, dan proses copy; calon presentation thread hanya boleh memakai texture 2D yang sudah siap melalui EGL context kedua yang berbagi resource.

Sebelum mengaktifkan pemisahan thread, implementasi harus menyediakan:
- EGL context kedua dengan share context yang eksplisit.
- EGL window surface yang dibuat, dipakai, dan dihancurkan hanya oleh presentation thread.
- Sinkronisasi producer/consumer dan fence agar texture tidak dibaca sebelum copy selesai.
- Queue/mailbox terbatas, urutan PTS tetap, serta kebijakan pembatalan berdasarkan serial.
- Pemilikan dan pelepasan texture yang jelas; decoder thread tidak boleh menghapus texture saat sedang dipakai presentation thread.
- Stop/join presentation thread sebelum detach, clip switch yang mengubah resource, dan destroy EGL.
- Fallback/rollback ke jalur tunggal jika context sharing, fence, atau lifecycle gagal.

Jangan memindahkan `updateTexImage()` ke presentation thread. Jangan menjalankan dua thread pada EGL context yang sama. Jangan menghapus ready queue lama sampai jalur baru lulus tes perangkat.

## Tahap A — snapshot diagnostik ke laporan aplikasi

Snapshot native kini diambil melalui `CupcakeNativeScrubWorker`, bukan dengan membaca field native langsung dari UI thread. Laporan diagnostik menampilkan:

- Status owner EGL/GL sudah terinisialisasi dan hash thread pemilik.
- `GL_THREAD_VIOLATION`.
- Umur frame sejak masuk ready queue (terakhir dan maksimum).
- Durasi render + swap (terakhir dan maksimum).
- Jumlah frame yang dipresentasikan native.

Pengambilan snapshot bersifat asynchronous agar UI tidak menunggu worker. Laporan awal akan diperbarui otomatis setelah snapshot tersedia. Array statistik PLAY_FRAME yang sudah ada tidak diubah.

Instrumentasi ini tetap observasional: tidak memindahkan EGL context, SurfaceTexture, decoder, atau scheduler ke thread lain. Tahap B belum dimulai.

## Audit kode native lanjutan — sebelum Stage B

Audit lanjutan dilakukan pada scrub_engine.cpp dan NativeScrubEngine.kt. Belum ada perubahan runtime.

### Jalur frame yang sudah dipastikan

1. CupcakeNativeScrubWorker adalah executor serial tunggal untuk operasi engine JNI utama: open/close clip, attach/detach surface, scrub, step, playback, snapshot diagnostik, dan destroy.
2. nativeOnFrameAvailable hanya menaikkan counter atomik dari callback CupcakeFrameCb. Callback ini tidak menjalankan operasi GL.
3. Pada jalur playback, nativeStepFrame(direction=3) menjalankan decode/preparation dan present secara berurutan pada worker yang sama.
4. decodeNextFrame(..., present=false) melakukan SurfaceTexture.updateTexImage() dan membaca transform matrix pada context GL milik worker. Setelah itu OES disalin ke texture 2D oleh storeCurrentOesInPlaybackQueue().
5. presentPlaybackReadyFrame() mengambil texture 2D dari FIFO, menggambar ke EGL window surface, swap buffer, lalu langsung menghapus texture. Kepemilikan texture saat ini sederhana karena producer dan consumer masih satu thread.
6. Refill normal dibatasi maksimal satu frame per tick dengan budget decode sekitar 20 ms; startup mengisi sampai tiga frame dengan budget per decode sekitar 25 ms. Ini harus tetap terukur terpisah dari pekerjaan presentation.

### Temuan lifecycle yang menjadi blocker Stage B

**A. detach -> close/destroy belum menjamin context current saat cleanup texture.**

nativeDetachSurface() melakukan eglMakeCurrent(...NO_CONTEXT) dan menghancurkan EGL window surface. Namun nativeCloseClip() / nativeDestroy() memanggil closeClipOnly() yang menghapus texture cache dan playback queue melalui glDeleteTextures(). Jika cleanup terjadi setelah detach, tidak ada jaminan context masih current. Sebelum Stage B, cleanup resource GL harus dijadwalkan ketika context valid/current atau dilakukan melalui context cleanup yang eksplisit (misalnya pbuffer/worker shutdown yang terkontrol). Jangan mengandalkan GL delete tanpa context.

**B. Attach surface mengganti native window sebelum EGL surface lama dibersihkan.**

nativeAttachSurface() melepas ANativeWindow lama lalu membuat window baru, sedangkan initEglIfNeeded() baru melepas EGL surface lama. Stage B harus memakai urutan teardown yang eksplisit: hentikan consumer, lepaskan EGL window surface lama pada pemiliknya, baru lepaskan native window dan buat surface baru. Jangan membawa urutan lama ke dua-thread lifecycle.

**C. Pembatalan serial masih memiliki akses lintas-thread ke state non-atomic.**

nativeUpdateLatestSerial() dipanggil langsung dari jalur Kotlin pembatalan, bukan selalu dari executor worker. Fungsi ini menulis lastPlayWallUs selain latestSerial yang atomic. Worker playback juga membaca/menulis lastPlayWallUs. Ini berpotensi menjadi data race. Stage B perlu membatasi fungsi pembatalan lintas-thread pada atomic cancellation token saja; perubahan state playback harus dilakukan worker/pemilik state.

**D. Objek queue saat ini tidak thread-safe dan tidak boleh langsung dipakai lintas-thread.**

playbackReadyFrames adalah std::deque biasa, dan counter diagnostik/PTS terkait juga bukan atomic. Setelah pemisahan thread, producer tidak boleh menulis/menghapus deque yang sedang dibaca consumer. Gunakan mailbox dengan mutex/condition atau pola single-producer/single-consumer yang benar, termasuk ownership token untuk texture dan serial.

**E. Texture dihapus segera setelah swap pada jalur lama.**

presentPlaybackReadyFrame() menghapus texture sesudah eglSwapBuffers(). Pada shared context, return dari eglSwapBuffers() bukan izin bagi producer untuk mendaur ulang texture yang masih mungkin dipakai GPU. Setiap slot harus punya status producer-ready, consumer-in-flight, dan released; reclamation harus menunggu fence/retirement yang valid. Jangan sekadar memindahkan glDeleteTextures() ke decoder thread.

**F. Destroy saat ini mengasumsikan GL resource dapat langsung dihapus.**

destroy() memanggil closeClipOnly() sebelum melepas program, FBO, texture, context, dan display. Pada desain baru, shutdown harus berurutan: blokir request baru, invalidasi serial, hentikan dan join presentation thread, pastikan mailbox kosong dan seluruh texture dikembalikan, cleanup resource pada context yang benar, lalu hancurkan shared context/display. Tidak boleh ada callback frame yang masih dapat menyentuh handle setelah destroy.

### Urutan implementasi yang dipilih

Tahap B tidak akan memindahkan seluruh EGL owner sekaligus. Urutan aman yang dipilih:

1. **B0 — rapikan lifecycle satu-thread terlebih dahulu:** perbaiki urutan attach/detach/close/destroy dan pastikan cleanup GL selalu memiliki context valid. Ini harus diuji terhadap pause/resume, detach/reattach, clip switch, dan release.
2. **B1 — siapkan struktur ownership tanpa thread baru:** definisikan slot texture 2D, serial, PTS, state slot, dan aturan reclaim; jalur lama tetap menjadi consumer.
3. **B2 — buat shared context dan presentation thread dalam mode feature-gated:** presentation thread memiliki EGL window surface/context sendiri; decoder context tetap menjadi satu-satunya pemilik SurfaceTexture/OES/updateTexImage/copy.
4. **B3 — aktifkan mailbox terbatas + fence:** maksimal tiga slot, urutan PTS, cancellation serial, dan no-reuse sebelum consumer release.
5. **B4 — lifecycle barriers dan fallback:** stop/join sebelum surface replacement/destroy; bila EGL sharing/fence tidak tersedia atau gagal, gunakan jalur satu-thread yang sudah tervalidasi.
6. **B5 — pengujian komparatif:** bandingkan FPS, playback speed, interval request/presentation, underflow, resume first frame, GL errors, dan semua skenario lifecycle terhadap #313/#323.

### Keputusan audit

Belum aman memulai pemindahan presentPlaybackReadyFrame() langsung. Dua blocker terpenting adalah cleanup GL setelah detach dan data race pada pembatalan serial. Karena itu langkah berikutnya adalah B0: mengamankan lifecycle satu-thread tanpa mengubah pacing, decoder, queue depth, atau perilaku playback. Stage B tetap feature-gated sampai fallback lama terbukti utuh.

### B1 — model ownership slot (implemented, single-thread only)

Commit `5a95b8b2d93b2943631f6905dd933bc786c171f6` introduces `PlaybackTextureSlot` metadata around the existing playback-ready texture. Each slot now carries a stable slot ID, playback serial, frame metadata, and an explicit state:

- `ProducerOwned` while being assembled.
- `ReadyForConsumer` after the OES-to-2D copy completes.
- `ConsumerInFlight` while the current synchronous presenter draws/swaps it.
- `Released` after swap returns and the texture is deleted.
- `Retired` when a stale/queued slot is discarded.

The queue remains single-threaded, bounded at three, and uses the same decode/present order. The current synchronous release point is intentionally not a substitute for a GPU fence; B3 must add a real fence/retirement protocol before a second context can consume slots. No presentation thread, EGL sharing, decoder, scheduler, or pacing behavior was changed in B1.

## Playback/A-V acceptance — Build #450 (2026-12-25)

Status: **accepted as final for the current playback synchronization issue** by the project owner.

Build #450 commit `9535def31f67ea7453360273b1c2714c810b0908` passed GitHub Actions and device validation on INFINIX X6873 / Android 16 / arm64-v8a.

Accepted results:
- Audio/video clock drift stayed approximately 5–22 ms in sampled playback; no raw lag hits were recorded.
- No GL owner-thread violations.
- Active playback measured 33.36 FPS; average image interval was approximately 30 ms.
- Resume after scrub/step generally presented the first eligible frame within roughly 109–245 ms. Rare first-frame delays around 425–491 ms remain accepted.
- The owner explicitly considers the occasional loss/delay of one initial frame non-critical and accepts Build #450 as the final result for this issue.

Preserved audio behavior:
- Keep the MediaPlayer clock and pause/resume coordination established in #414 and #417.
- Keep `SEEK_CLOSEST` repositioning from #450.
- Keep native playback-origin anchoring from #447 and paused-position reuse from #449.
- Do not modify audio clock, audio seek mode, or resume synchronization without a reproducible regression and supporting diagnostics.

The first-frame outliers are no longer an active optimization target. Future work must preserve this accepted baseline and focus on independent engine architecture, lifecycle safety, and integration readiness.

## Lifecycle and ownership follow-up status

A source re-audit after #450 confirms that several earlier Stage B0 / thread-ownership blockers have already been addressed in the current branch:

- A 1x1 EGL pbuffer is used to keep the GL context current after window-surface detach, allowing later texture cleanup.
- Window EGL surface teardown is performed before replacing/releasing the native window.
- Cross-thread `nativeUpdateLatestSerial()` now publishes only the atomic cancellation token; playback timing state is left to the serial worker.
- Native JNI open/close/detach/destroy operations are routed through `CupcakeNativeScrubWorker`.

These are source-level confirmations, not a substitute for device lifecycle tests. Before enabling any second EGL context or presentation thread, validate repeated attach/detach, clip switch after detach, close after detach, and full destroy/recreate. Keep the current single-thread GL presentation path as the fallback and accepted runtime baseline.

