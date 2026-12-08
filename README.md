# Just a Music Bot

A self-hosted Discord music bot written in Java. Ask for a song by name or link and it plays the most accurate match it can find, even if you misspell it: "Bohemian Rapsody" resolves to Queen's *Bohemian Rhapsody*.

It is designed to run in Docker on a small home server, and is intended for personal use on your own Discord servers.

## Features

- **Smart text search.** Looks up the real song (title, artist, length) with the iTunes Search API, then scores YouTube candidates against it. Length is the strongest signal, and live versions, covers, remixes, karaoke and similar are penalized unless you asked for them.
- **Pick the right song.** `/search` shows the top 5 iTunes matches in a dropdown, and plays the one you choose. Use it when the bot guessed the wrong song.
- **Fix a bad match.** `/wrongsong` rejects the video that is playing (a cover, a live version, a lyrics upload) and plays the next best match instead. The corrected match is remembered.
- **Links.**
  - YouTube video links play exactly what was linked.
  - YouTube playlist links (`youtube.com/playlist?list=...`) add the first 25 songs.
  - Apple Music links to a single song are matched like a text search.
  - Other links that yt-dlp understands are passed straight to it (untested apart from YouTube).
  - Spotify links are not supported yet.
- **Queue controls.** Per-server queue with skip, pause, resume, shuffle, remove, and loop (one song or the whole queue).
- **Limits.** 10 queued songs per person, 100 per server (adjustable in `Main.java`).
- **Auto-leave.** Leaves 5 minutes after nothing is playing (or paused), and 2 minutes after the last human leaves the voice channel.
- **Preloading and saved caching.** The next song is prepared while the current one plays. Matches are saved to disk, so repeat requests skip the lookup step, even after a restart.
- **Clear problem reports.** If a song can't be played (YouTube's bot check, a rate limit, a private or age-restricted video, and so on), the bot says why in the channel instead of going quiet. Before joining a voice channel it checks its permissions and tells you exactly what is missing.

## Commands

| Command | What it does |
| --- | --- |
| `/play <song>` | Play or queue a song name, link, or playlist |
| `/search <query>` | Pick the right song from the top 5 iTunes matches |
| `/wrongsong` | The right song but the wrong video: replace it with the next best match (not for direct links) |
| `/skip` | Skip the current song (always moves on, even in loop mode) |
| `/pause` and `/resume` | Pause or resume playback |
| `/nowplaying` | Show the current song, how far in it is, and its link |
| `/queue` | Show what's playing and the next 10 songs |
| `/shuffle` | Shuffle the waiting songs |
| `/loop off\|song\|queue` | Repeat the current song or the whole queue. Song loop repeats when a song ends by itself |
| `/remove <position>` | Remove a song, using the numbers shown in `/queue` |
| `/stop` | Stop, clear the queue, and leave the voice channel |

## How it works

1. **Resolve.** Text and Apple Music links are looked up in iTunes to get the real title, artist and duration.
2. **Match.** yt-dlp fetches the top 10 YouTube results, and `TrackMatcher` scores them (duration, title words, artist name, "Artist - Topic" auto-generated channels, penalty words). Rejected videos (`/wrongsong`) are skipped.
3. **Stream.** yt-dlp pipes the audio into ffmpeg, which outputs raw 48 kHz stereo PCM. JDA sends it to Discord. If the download fails, yt-dlp's error is translated into a short reason and posted in the channel.

Discord requires end-to-end voice encryption (DAVE), which this bot handles with [JDAVE](https://github.com/MinnDevelopment/jdave).

## Requirements

- Java 25 (required by JDAVE)
- JDA 6.3.0 or newer
- ffmpeg, yt-dlp and [Deno](https://deno.com) available on the `PATH` (yt-dlp needs a JavaScript runtime for YouTube)
- A Discord bot token

## Discord setup

1. In the [Discord Developer Portal](https://discord.com/developers/applications), create an application and add a bot.
2. On the **Bot** tab: turn **Public Bot** off if the bot is only for your own servers, leave **Requires OAuth2 Code Grant** off, and leave the privileged intents off (none are needed).
3. Reset and copy the bot token. Treat it like a password and never commit it.
4. Under **OAuth2 → URL Generator**, choose the scopes `bot` and `applications.commands`, and the permissions **View Channels**, **Send Messages**, **Connect** and **Speak**. Open the generated link to add the bot to your server.
5. For private voice channels, give the bot's role **View Channel**, **Connect** and **Speak** on that channel (or its category) explicitly. If a permission is missing, the bot replies with exactly which one.

The bot needs **Send Messages** in the channel where commands are used, so it can post problem reports.

## Running locally

The token is read from the `DISCORD_TOKEN` environment variable.

**Windows PowerShell**

```powershell
$env:DISCORD_TOKEN = "your-token"
.\gradlew run
```

**Linux / macOS**

```bash
DISCORD_TOKEN=your-token ./gradlew run
```

In IntelliJ you can instead add `DISCORD_TOKEN=...` under Run → Edit Configurations → Environment variables. Optionally add `--enable-native-access=ALL-UNNAMED` as a VM option to silence native-library warnings.

Running locally creates a `data/` folder for the saved match cache. It is listed in `.gitignore`.

## Deploying with Docker

The `deploy/Dockerfile` builds an image with Java 25, ffmpeg, yt-dlp and Deno. The bot's compiled libraries are copied in, and yt-dlp updates itself every time the container starts.

1. Build the bot: `./gradlew installDist` (on Windows: `.\gradlew installDist`). This creates `build/install/MusicBot/lib`.
2. Copy `deploy/Dockerfile` and the `lib` folder into one folder on your server.
3. In that folder, create a `.env` file containing `DISCORD_TOKEN=your-token`, and keep it private (`chmod 600 .env`).
4. Build and run from that folder:

```bash
docker build -t musicbot .
mkdir -p data
docker run -d --name musicbot --restart unless-stopped --env-file .env -v "$(pwd)/data:/app/data" musicbot
docker logs -f musicbot
```

The `data` mount keeps the saved match cache when the container is rebuilt. On startup you should see `Loaded N saved matches.` (or a note that none exist yet), followed by `... is online!`.

**To update:** rebuild with `installDist`, delete the old `lib` folder on the server and copy the new one in, then rebuild the image and recreate the container:

```bash
docker build -t musicbot .
docker rm -f musicbot
docker run -d --name musicbot --restart unless-stopped --env-file .env -v "$(pwd)/data:/app/data" musicbot
```

Replacing `lib` alone changes nothing: the files are copied into the image when it is built, so the image must be rebuilt.

**Note:** on some NAS-style systems, `docker build` fails with `mkdir /root/.docker: read-only file system`. Run it as `sudo env DOCKER_CONFIG=/tmp/dockercfg docker build -t musicbot .` instead.

## Configuration

Settings live as constants at the top of `Main.java`:

| Constant | Default | Meaning |
| --- | --- | --- |
| `MAX_QUEUED_PER_USER` | 10 | Songs one person can have queued |
| `MAX_QUEUE_SIZE` | 100 | Songs queued per server |
| `PLAYLIST_LIMIT` | 25 | Songs taken from a playlist link |
| `IDLE_LEAVE_MINUTES` | 5 | Leave after this long with nothing playing (or paused) |
| `ALONE_LEAVE_MINUTES` | 2 | Leave after this long alone in the channel |
| `SEARCH_EXPIRY_MS` | 5 minutes | How long a `/search` dropdown stays valid |

The saved cache location comes from the `DATA_DIR` environment variable (default `data`, which is `/app/data` in the container).

The scoring weights for picking the best YouTube result are in `TrackMatcher.java`.

## Troubleshooting

- **Songs stop playing:** YouTube changes things regularly. Restart the container (`docker restart musicbot`) to pull the newest yt-dlp, and check `docker logs`.
- **"YouTube is blocking the bot right now (bot check)":** YouTube has flagged the connection. Wait a while and try again. If it persists, see the [yt-dlp wiki](https://github.com/yt-dlp/yt-dlp/wiki) for options such as cookies from a throwaway account (never your main one) or a PO-token provider.
- **"Couldn't play ...":** the reason after the colon says what failed (rate limit, HTTP 403, private or age-restricted video, blocked country, network). Full details are in the logs.
- **"Unknown interaction" errors:** usually a second copy of the bot is running somewhere (for example in your IDE). Both copies receive every command. Stop the extra one.
- **Broken pipe messages after `/skip`:** harmless. It is the download process being cut off mid-song.
- **A song takes several seconds to start:** the first song after `/play` needs a fresh lookup and stream setup (around 8 seconds in testing). Songs later in the queue start quickly because they are preloaded.
- **Bot joins but is silent:** check the channel permissions (Connect and Speak), and the logs for yt-dlp or ffmpeg errors.
- **Wrong song picked:** use `/search` if the wrong song was found, or `/wrongsong` if it is the right song but the wrong video.
- **A bad match keeps coming back:** matches are cached on disk. `/wrongsong` replaces the cached match. To clear the whole cache, delete `data/cache.tsv` and restart the bot.

## Known limitations

- Spotify links aren't supported yet.
- Apple Music albums and playlists aren't supported, only single-song links.
- The list of videos rejected with `/wrongsong` is forgotten when the bot restarts. The corrected match itself is kept in the saved cache.
- YouTube may block downloads from time to time. The bot reports this in the channel but cannot work around it by itself.
- iTunes limits how many searches one address can make per minute.

## Versions

Each release is tagged in Git (`v1.0`, `v1.1`, and so on), so any version can be checked out with `git checkout v1.0`.

| Version | Highlights |
| --- | --- |
| v1.0 | iTunes lookup and YouTube scoring, queue, pause/resume, auto-leave, playlist links, caching, preloading |
| v1.1 | `/search`, `/nowplaying`, `/shuffle`, `/loop`, `/remove`, `/wrongsong` |
| v1.2 | Match cache saved to disk, problem reports posted in the channel, permission and full-channel check before joining voice |

## Legal

This project is for personal use. Downloading audio from YouTube may conflict with YouTube's terms of service, so use it at your own risk. It is not affiliated with or endorsed by Discord, YouTube, Apple, or any other service it talks to.

## License

MIT. See the [LICENSE](LICENSE) file.
