# Big File Mover 2
- Copy/move big files to SD card (streaming 4 MB chunks, temp name -> verified -> rename, foreground service).
- FAT32 detected -> big files are split into 2 GB parts (name.ext.001 ...) + manifest with SHA-256; resumable (finished parts are skipped).
- Merge parts back (internal storage / exFAT) with checksum check. PC: `copy /b a.001+a.002 a` or `cat a.0* > a` or 7-Zip.
Build: GitHub Actions -> artifact BigFileMover (app-debug.apk).

## Files that must exist in the repo (3 Kotlin files)
app/src/main/java/com/bigfile/mover/Engine.kt
app/src/main/java/com/bigfile/mover/MainActivity.kt
app/src/main/java/com/bigfile/mover/TransferService.kt
Delete any other .kt files left from older versions (e.g. Fs.kt, App.kt, Copier.kt, CopyService.kt).
