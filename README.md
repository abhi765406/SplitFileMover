# Big File Mover 2
- Copy/move big files to SD card (streaming 4 MB chunks, temp name -> verified -> rename, foreground service).
- FAT32 detected -> big files are split into 2 GB parts (name.ext.001 ...) + manifest with SHA-256; resumable (finished parts are skipped).
- Merge parts back (internal storage / exFAT) with checksum check. PC: `copy /b a.001+a.002 a` or `cat a.0* > a` or 7-Zip.
Build: GitHub Actions -> artifact BigFileMover (app-debug.apk).
