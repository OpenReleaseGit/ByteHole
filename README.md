<div align="center">

<a href="https://github.com/zodyking/bytehole/raw/main/ByteHole.exe"><img src="docs/promo/hero.webp" alt="ByteHole: feed the hole" width="100%"></a>

### Drop a torrent in. Watch the hole eat it.

A torrent downloader for Windows built for one thing: the fastest download your line and the swarm can give.

<a href="https://github.com/zodyking/bytehole/raw/main/ByteHole.exe"><img src="docs/promo/download.webp" width="450" alt="Download for Windows"></a>

<sub>Windows 10 and 11, 64-bit · Nothing to install · One file</sub>

</div>

<br>

## No lists. No toolbars. A black hole.

<img src="docs/promo/live.webp" alt="The ByteHole window: a black hole with a glowing disc, stars and planets orbiting it and streams of matter spiralling in." width="100%">

**Every download is a star or a planet.** Big torrents are stars, small ones are planets. As a download runs, the hole tears it apart: it sinks inward, a stream of matter spirals off it, and the faster it downloads the thicker the stream. Finished downloads settle into a calm outer ring and keep seeding.

The hole itself is not a picture. Every frame bends light around it the way gravity does, so the far side of the disc rises over the top and its underside shows beneath.

- **Drag** to orbit, **scroll** to zoom, **double-click** to reset the view.
- **Drop** a torrent file anywhere, or press **Ctrl+V** with a magnet link copied.
- **Click** a star or planet to open it.

<br>

## The peers are right there

<img src="docs/promo/main.webp" alt="Six downloads in orbit, each with a small constellation of peers linked to it and pulses of data running down the links." width="100%">

**Each download trails a constellation of the peers feeding it.** Pulses run down the links as data arrives, and brighter links are faster peers. One number at the bottom tells you how fast everything is going.

<br>

## Speed you can believe

<img src="docs/promo/detail.webp" alt="A download opened in a side panel with its true speed, time left, peers, and a plain sentence saying what is holding it back." width="100%">

Most torrent apps show bytes on the wire over the last few seconds. **True speed** is data that actually landed on your disk and passed its check over the last five minutes, and the time left is worked out from that.

Open any download and ByteHole says in one sentence what is holding it back: the swarm, your port, your drive or your line.

<br>

## It checks your connection

<img src="docs/promo/link.webp" alt="The connection card warning that the PC is on weak 2.4 GHz Wi-Fi and that a cable would be faster." width="100%">

- **Wi-Fi or cable, and how fast the link is.** On Wi-Fi it tells you to plug in, and warns about a weak signal or the crowded 2.4 GHz band.
- **A slow cable link** (100 Mbps) gets called out, with the fix.
- **A VPN** is noticed, because it caps your speed and blocks incoming peers.
- **Test my line** measures your real internet speed, so you can see how much of it a download is using.
- **Port status** says whether peers can reach you.

<br>

## What makes it fast

- **Finds peers everywhere:** DHT with five bootstrap routers, peer exchange, local discovery, every tracker at once, plus public trackers on public torrents.
- **Connects hard:** up to 1,500 peers, 150 new attempts a second, several peers per address.
- **Drops the dead:** silent peers and trackers are cut loose in seconds, and the slowest peers are rotated out.
- **Never idles a peer:** request queues of 2,000 blocks, a large disk queue, parallel writes and checks.
- **TCP first:** adds uTP only when peers are scarce.
- **Guards the uplink:** trims uploads the moment they start to delay incoming data.
- **Claims the PC:** high process priority, no background throttling, no sleeping mid-download.

**Overdrive** tunes Windows itself, after an administrator prompt: a firewall rule for incoming peers, TCP receive window auto-tuning, receive side scaling, the media network throttle, the High performance power plan and Wi-Fi power saving. It records every value first, and one click puts them all back. The script is `src/main/resources/overdrive.ps1`.

Left out on purpose, because they make you slower or get you banned: "realtime" priority, fixed socket buffers, ignoring tracker intervals and faking upload stats.

<br>

## Set up in five clicks

<img src="docs/promo/wizard.webp" alt="The setup wizard asking whether to start with Windows and keep running when the window is closed." width="100%">

- **Pick the download folder.**
- **Make ByteHole your torrent app.** Double-click a torrent file or click a magnet link anywhere and it lands in the hole. Torrent files get their own icon.
- **Start with Windows,** quietly.
- **Close the window and it keeps downloading.** ByteHole waits in the hidden icons by the clock. Click it to open, right-click to quit.

<br>

## As simple or as technical as you like

<img src="docs/promo/settings.webp" alt="The Advanced settings page with connection limits, speed limits, port, encryption and more." width="100%">

**Easy** has a handful of switches. **Advanced** has the rest: connection and speed limits, port, router mapping, encryption, uTP, DHT, local discovery, share ratio, download in order, reserving disk space, and skipping the antivirus scan while writing.

## Questions

<details>
<summary><b>Windows says it protected my PC. What now?</b></summary>
<br>
Windows shows this for new apps that aren't signed yet. If you downloaded the file from this page, choose <b>More info</b>, then <b>Run anyway</b>.
</details>

<details>
<summary><b>Where does it keep its things?</b></summary>
<br>
Settings and the download list live in <code>ByteHoleData</code> next to the exe. The bundled Java runtime unpacks once to <code>%LOCALAPPDATA%\ByteHole</code>. To remove the app: turn off Overdrive and Start with Windows in settings, quit it from the tray, then delete the exe and those two folders.
</details>

<details>
<summary><b>I used Greedy Torrent. Do I lose my downloads?</b></summary>
<br>
No. ByteHole is the same app under its new name. Put <code>ByteHole.exe</code> where <code>GreedyTorrent.exe</code> was and it takes over the old data folder, downloads included. Turn Overdrive off and on once so the firewall rule points at the new app.
</details>

<details>
<summary><b>The window opened in my browser instead.</b></summary>
<br>
ByteHole draws its window with Microsoft Edge WebView2, which Windows 11 has built in and nearly every Windows 10 PC has too. Without it, the interface opens in your browser and works the same. Install the free WebView2 Runtime from Microsoft to get the real window and the tray icon.
</details>

<details>
<summary><b>It stutters on my PC.</b></summary>
<br>
The black hole adjusts its detail to your graphics chip on its own. If it still stutters, choose <b>Light</b> under Settings, Graphics. Drawing stops completely while the window is closed to the tray.
</details>

<details>
<summary><b>Is there a Mac or Linux version?</b></summary>
<br>
The download is for Windows.
</details>

<br>

<div align="center">

<a href="https://github.com/zodyking/bytehole/raw/main/ByteHole.exe"><img src="docs/promo/download.webp" width="450" alt="Download for Windows"></a>

</div>

<br>

<details>
<summary><b>For developers</b></summary>

<br>

```sh
./build.sh          # writes dist/ByteHole.exe; needs JDK 25, Maven, Go, Python 3 with pip, zip and unzip
```

Builds on Linux, macOS or WSL. The transfer test needs Linux on x64; elsewhere use `SKIP_TESTS=1 ./build.sh`. Copy `dist/ByteHole.exe` to the repo root to publish it: the download buttons point there.

To work on the interface without downloading anything, serve `src/main/resources/web` with any static server and open `index.html?demo`. Add `&wifi=1`, `&wizard=1`, `&empty=1` or `&count=3` for other states.

| Folder | Holds |
| --- | --- |
| `src/main/java/app/bytehole/engine` | libtorrent session, speed profile, true speed, bottleneck verdict, upload guard |
| `src/main/java/app/bytehole/net` | connection detection, advice, line speed test |
| `src/main/java/app/bytehole/web` | the local service the window talks to (loopback only, random key per launch) |
| `src/main/java/app/bytehole/win` | Win32 calls and Overdrive |
| `src/main/resources/web` | the interface: three.js scene, shaders, panels, setup wizard |
| `launcher` | Go program that carries everything in one exe: WebView2 window, tray icon, file associations |
| `tools/icons.js` | turns `launcher/icons/*.svg` into the `.ico` files |

Keys: Ctrl+V paste magnet, Ctrl+O add file, Up/Down select, Space pause or resume, Delete remove, Esc close.

</details>

<details>
<summary><b>Notices</b></summary>

<br>

ByteHole includes libtorrent, libtorrent4j, three.js, go-webview2, Eclipse Temurin and the Barlow and Michroma fonts. Their licenses are in `licenses/`.

</details>
