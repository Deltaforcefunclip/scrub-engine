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

## Tahap A — snapshot diagnostik ke laporan aplikasi

Snapshot native kini diambil melalui `CupcakeNativeScrubWorker`, bukan dengan membaca field native langsung dari UI thread. Laporan diagnostik menampilkan:

- Status owner EGL/GL sudah terinisialisasi dan hash thread pemilik.
- `GL_THREAD_VIOLATION`.
- Umur frame sejak masuk ready queue (terakhir dan maksimum).
- Durasi render + swap (terakhir dan maksimum).
- Jumlah frame yang dipresentasikan native.

Pengambilan snapshot bersifat asynchronous agar UI tidak menunggu worker. Laporan awal akan diperbarui otomatis setelah snapshot tersedia. Array statistik PLAY_FRAME yang sudah ada tidak diubah.

Instrumentasi ini tetap observasional: tidak memindahkan EGL context, SurfaceTexture, decoder, atau scheduler ke thread lain. Tahap B belum dimulai.
