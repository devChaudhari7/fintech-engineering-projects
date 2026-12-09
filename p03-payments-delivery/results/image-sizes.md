# Image size: single-stage vs multi-stage (2026-12-09 22:41)

Both images are built from the same files (same allowlist, same pinned Maven image, same Maven command).
MB = 1,000,000 bytes. "On disk" is the unpacked size (docker image inspect); "compressed" is the image
saved and gzip-compressed, roughly what a registry stores and a node downloads.

| Image | On disk | Compressed | Build tools inside | Largest parts (MB) | Runs as uid |
|---|---|---|---|---|---|
| Single-stage (before) | 865.5 MB | 521.8 MB | javac jshell mvn | /opt/java/openjdk=295 /usr/share/maven=11 /root/.m2=192 /src=111 | 0 |
| Multi-stage (after) | 407.5 MB | 191.2 MB | none | /opt/java/openjdk=159 /app=84 | 10001 |

Multi-stage saves **53% on disk** (457.9 MB less) and **63% compressed** (330.7 MB less).

Build times in this run (cache warm, so mostly cache hits): before 1.5 s, after 6.7 s.
