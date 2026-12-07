# Just a Music Bot

A self-hosted Discord music bot written in Java. Ask for a song by name or link and it plays the most accurate match it can find, even if you misspell it: "Bohemian Rapsody" resolves to Queen's Bohemian Rhapsody.

It is designed to run on a small home server (it runs in Docker on ZimaOS), and is intended for personal use on your own Discord servers.

# Features
### Smart Text Search
Looks up the real song (title, artist, length) with the iTunes Search API, then scores YouTube candidates against it. Length is the strongest signal, and live versions, covers, remixes, karaoke and similar are penalized unless you asked for them.
### Links
YouTube video links play exactly what was linked.
YouTube playlist links (youtube.com/playlist?list=...) add the first 25 songs.
Apple Music links to a single song are matched like a text search.
Other links that yt-dlp understands are passed straight to it (untested apart from YouTube).
Spotify links are not supported yet.
### Queue
Per-server queue with `/skip`, `/pause`, `/resume`, `/queue` and `/stop`.
### Limits
10 queued songs per person, 100 per server (adjustable in Main.java).
### Auto-leave
Leaves 5 minutes after nothing is playing (or paused), and 2 minutes after the last human leaves the voice channel.
### Preloading and caching
The next song is prepared while the current one plays, and repeat requests skip the lookup step.

# Commands
### Command	 ---- What it does

`/play <song>` ----	Play or queue a song name, link, or playlist

`/skip` ----	Skip the current song

`/pause` & `/resume` ----	Pause or resume playback

`/queue` ----	Show what's playing and the next 10 songs

`/stop`	---- Stop, clear the queue, and leave the voice channel

# How it Works
### Resolve
Text and Apple Music links are looked up in iTunes to get the real title, artist and duration.
### Match
yt-dlp fetches the top 10 YouTube results, and TrackMatcher scores them (duration, title words, artist name, "Artist - Topic" auto-generated channels, penalty words).
### Stream
yt-dlp pipes the audio into ffmpeg, which outputs raw 48 kHz stereo PCM. JDA sends it to Discord.

Discord requires end-to-end voice encryption (DAVE), which this bot handles with JDAVE.

# Requirements
Java 25 (required by JDAVE)
JDA 6.3.0 or newer
ffmpeg, yt-dlp and Deno available on the PATH (yt-dlp needs a JavaScript runtime for YouTube)
A Discord bot token
# Discord Setup
1. In the Discord Developer Portal, create an application and add a bot.
2. On the Bot tab: turn Public bot off if the bot is only for your own servers, leave Requires OAuth2 Code Grant off, and leave the privileged intents off (none are needed).
3. Reset and copy the bot token. Treat it like a password and never commit it.
4. Under OAuth2 → URL Generator, choose the scopes bot and applications.commands, and the permissions View Channels, Send Messages, Connect and Speak. Open the generated link to add the bot to your server.
5. For hidden voice channels, give the bot's role View Channel, Connect and Speak on that channel (or its category) explicitly.

# Running Locally

The token is read from the `DISCORD_TOKEN` environment variable.

### Windows PowerShell

`$env:DISCORD_TOKEN = "your-token"`

`.\gradlew run`

`bash`

### Linux / macOS

`DISCORD_TOKEN=your-token ./gradlew run`

In IntelliJ you can instead add DISCORD_TOKEN=... under Run → Edit Configurations → Environment variables. Optionally add --enable-native-access=ALL-UNNAMED as a VM option to silence native-library warnings.

# Deploying With Docker

The deploy/Dockerfile builds an image with Java 25, ffmpeg, yt-dlp and Deno. The bot's compiled libraries are copied in, and yt-dlp updates itself every time the container starts.

1. Build the bot: `./gradlew installDist` (on Windows: `.\gradlew installDist`). This creates `build/install/MusicBot/lib`.
2. Copy `deploy/Dockerfile` and the lib folder into one folder on your server.
3. Create a .env file in that folder containing `DISCORD_TOKEN=your-token`, and keep it private (chmod 600 .env).
4. Build and run:

`bash`

`docker build -t musicbot .`

`docker run -d --name musicbot --restart unless-stopped --env-file .env musicbot`

`docker logs -f musicbot`

To update: rebuild lib, copy it over the old one, then docker build, `docker rm -f musicbot`, and docker run again.

ZimaOS note: if docker build fails with `mkdir /root/.docker`: read-only file system, run it as `sudo env DOCKER_CONFIG=/tmp/dockercfg docker build -t musicbot` .

# Configurations

Settings live as constants at the top of `Main.java`:

Constant | Default	| Meaning

MAX_QUEUED_PER_USER |	10 |	Songs one person can have queued

MAX_QUEUE_SIZE |	100 |	Songs queued per server

PLAYLIST_LIMIT |	25 |	Songs taken from a playlist link

IDLE_LEAVE_MINUTES |	5 |	Leave after this long with nothing playing

ALONE_LEAVE_MINUTES |	2 |	Leave after this long alone in the channel

The scoring weights for picking the best YouTube result are in TrackMatcher.java.

# Troubleshooting
Songs stop playing: YouTube changes things regularly. Restart the container (`docker restart musicbot`) to pull the newest yt-dlp, and check docker logs.

"Unknown interaction" errors: usually a second copy of the bot is running somewhere (for example in your IDE). Both copies receive every command. Stop the extra one.

Broken pipe messages after `/skip`: harmless. It is the download process being cut off mid-song.

A song takes several seconds to start: the first song after `/play` needs a fresh lookup and stream setup (around 8 seconds on my server). Songs later in the queue start quickly because they are preloaded.

Bot joins but is silent: check the channel permissions (Connect and Speak), and the logs for yt-dlp or ffmpeg errors.

# Known limitations
Spotify links aren't supported yet.

Apple Music albums and playlists aren't supported, only single-song links.

Cached matches live in memory and reset when the bot restarts. A wrong match repeats until the cache expires or the bot restarts; rewording the request gives a fresh lookup.

iTunes limits how many searches one address can make per minute.

# Versions

Each release is tagged in Git (`v1.0`, `v1.1`, and so on), so any version can be checked out with `git checkout v1.0`.

# Legal

This project is for personal use. Downloading audio from YouTube may conflict with YouTube's terms of service, so use it at your own risk. It is not affiliated with or endorsed by Discord, YouTube, Apple, or any other service it talks to.

# License

License: MIT. See the License File.