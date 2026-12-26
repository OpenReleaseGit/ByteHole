# Greedy Torrent

![Greedy Torrent with sample downloads](docs/preview.png)

A portable Windows torrent downloader built for speed, with a live 3D black hole. Java 25, libtorrent 2.1 and OpenGL.

**[Download GreedyTorrent.exe](https://github.com/zodyking/ByteHole/raw/main/GreedyTorrent.exe)** (Windows 10 or 11, 64-bit) and run it. Nothing to install. Settings and the download list live in `GreedyTorrentData` next to the exe; the
bundled Java runtime unpacks once to `%LOCALAPPDATA%\GreedyTorrent`. To remove the app, undo Overdrive in Settings, then
delete the exe and those two folders.

## Speed you can believe

Most apps show bytes on the wire over the last few seconds. The large number here is data actually gained on disk over the
last five minutes, less anything that failed its hash check, and time left is worked out from it. Open a torrent to see what
is holding it back: the swarm, your port, your drive or your line.

## What makes it fast

- **Finds peers:** DHT, peer exchange, local discovery, all trackers at once, plus public trackers on public torrents.
- **Connects hard:** up to 1,500 peers, 150 new attempts a second, dead ones dropped sooner, slowest ones rotated out.
- **Never idles a peer:** request queues of up to 2,000 blocks, large disk queue, parallel disk writes and hashing.
- **TCP first:** adds uTP only when peers are scarce.
- **Guards the uplink:** trims uploads when they delay incoming data. It times a connection to 1.1.1.1 every 4 seconds while downloading.
- **Claims the PC:** high process priority, no background throttling, no sleeping mid-download.

**Overdrive** (administrator prompt, one-click undo) changes Windows itself: firewall rule for incoming peers, TCP receive
window auto-tuning, receive side scaling, media network throttle, Wi-Fi power saving. See `src/main/resources/overdrive.ps1`.

Left out on purpose, because they slow you down or put you at risk: "realtime" priority, fixed socket buffers, ignoring tracker
intervals (gets you banned), fake upload stats, and antivirus exclusions.

## Keys

Ctrl+V paste magnet, Ctrl+O add file, Up/Down select, Space pause or resume, Delete remove, Esc close.

## Build

On Linux, macOS or WSL with JDK 25, Maven, Go, Python 3 with pip, zip and unzip: `./build.sh` writes `dist/GreedyTorrent.exe`.
The transfer test needs Linux on x64; elsewhere use `SKIP_TESTS=1 ./build.sh`.

| Folder | Holds |
| --- | --- |
| `engine` | libtorrent session, speed profile, true speed, bottleneck verdict, upload guard |
| `ui` | window, black hole renderer, interface |
| `win` | Win32 calls and Overdrive |
| `launcher` | small Go program that carries everything in one exe |
