<div align="center">

<a href="https://github.com/zodyking/bytehole/raw/main/ByteHole.exe"><img src="docs/hero.webp" alt="ByteHole: a black hole in the middle of the window with your downloads orbiting it as stars and planets." width="100%"></a>

# ByteHole

### Drop a torrent in. Watch the hole eat it.

The torrent app for Windows that downloads as fast as your connection allows, and is actually fun to look at.

<a href="https://github.com/zodyking/bytehole/raw/main/ByteHole.exe"><img src="docs/download.webp" width="450" alt="Download ByteHole for Windows"></a>

Free · Windows 10 and 11 · One file, nothing to install

</div>

<br>

## Your downloads, in orbit

Every download is a star or a planet circling a black hole. Big ones are stars, small ones are planets. As a download runs it spirals inward, and the faster it goes the more of it streams into the hole. The number in the middle is your speed. That's the whole screen.

- **Add a download** by dropping a torrent file on the window, or by copying a magnet link and pressing **Ctrl+V**.
- **Click a star or planet** to pause it, pick which files you want, or open its folder.
- **Finished downloads** settle into the outer ring.

## Built to be fast

- **Speed you can trust.** ByteHole shows what really arrived on your drive, and works out the time left from that.
- **It tells you what's slowing you down.** Open any download and one plain sentence says whether it's the people sharing it, your Wi-Fi, your drive or your internet plan.
- **It checks your connection.** On Wi-Fi, ByteHole tells you when a cable would be faster, warns about a weak signal, and can measure your real internet speed with one click.
- **Overdrive.** One switch tunes Windows for faster downloads. Windows asks for your permission first, and one click puts everything back the way it was.

## It fits into your PC

- **Set up in under a minute.** A short welcome guide asks where to save downloads and how you want ByteHole to behave.
- **Opens torrents for you.** Make ByteHole your torrent app, and double-clicking a torrent file or clicking a magnet link on any website sends it straight in.
- **Keeps going when you close it.** ByteHole waits in the hidden icons next to the clock and carries on downloading. Click the icon to bring it back, or right-click it to quit.
- **Starts with Windows** if you want it to, and picks up where it left off.
- **Simple by default.** A handful of switches cover what most people need. An Advanced tab is there if you like to fine-tune.

## Questions

<details>
<summary><b>Windows says it protected my PC. What now?</b></summary>
<br>
Windows shows this for new apps it hasn't seen much yet. If you downloaded ByteHole from this page, choose <b>More info</b>, then <b>Run anyway</b>.
</details>

<details>
<summary><b>Do I need to install anything?</b></summary>
<br>
No. ByteHole is a single file. Put it anywhere you like and double-click it.
</details>

<details>
<summary><b>How do I close it completely?</b></summary>
<br>
Closing the window keeps ByteHole downloading in the background. To quit, click the small arrow next to the clock, right-click the ByteHole icon and choose <b>Quit ByteHole and stop downloads</b>. You can turn this behaviour off in Settings.
</details>

<details>
<summary><b>How do I remove it?</b></summary>
<br>
In Settings, turn off <b>Overdrive</b> and <b>Start with Windows</b>, then quit ByteHole. Delete <code>ByteHole.exe</code>, the <code>ByteHoleData</code> folder next to it, and the <code>ByteHole</code> folder in <code>%LOCALAPPDATA%</code>.
</details>

<details>
<summary><b>I used Greedy Torrent. Do I lose my downloads?</b></summary>
<br>
No. ByteHole is the same app under its new name. Put <code>ByteHole.exe</code> where <code>GreedyTorrent.exe</code> was and your downloads carry over. Turn Overdrive off and on once afterwards.
</details>

<details>
<summary><b>ByteHole opened in my web browser instead of its own window.</b></summary>
<br>
ByteHole uses a part of Windows called WebView2, which Windows 11 and nearly every Windows 10 PC already have. If yours doesn't, ByteHole still works in your browser. Install the free WebView2 Runtime from Microsoft to get the regular window.
</details>

<details>
<summary><b>Is there a Mac or Linux version?</b></summary>
<br>
Not yet. ByteHole is for Windows.
</details>

<details>
<summary><b>For developers</b></summary>
<br>

```sh
./build.sh          # writes dist/ByteHole.exe; needs JDK 25, Maven, Go, Python 3 with pip, zip and unzip
```

Builds on Linux, macOS or WSL. The transfer test needs Linux on x64; elsewhere use `SKIP_TESTS=1 ./build.sh`. Copy `dist/ByteHole.exe` to the repo root to publish it, because the download links point there.

To work on the interface without downloading anything, serve `src/main/resources/web` with any static server and open `index.html?demo`. Add `&wifi=1`, `&wizard=1`, `&empty=1` or `&count=3` for other states.

ByteHole includes libtorrent, libtorrent4j, go-webview2, Eclipse Temurin and the Barlow and Michroma fonts. Their licenses are in `licenses/`.

</details>

## How it compares

<img src="docs/race.webp" width="100%" alt="Time to download 10 GB in our lab test. ByteHole 2:14, Deluge about 2:44, qBittorrent about 5:06, Transmission about 8:46.">

ByteHole pulls ahead when plenty of people share a file, because it connects to more of them at once. When only a few people share it, they set the pace, so expect every app to land closer together.

<sub>Tested on Linux in a simulated network with ByteHole 2.0, Deluge 2.1.2, qBittorrent 4.6.3 and Transmission 4.0.5. Not affiliated with those projects.</sub>
