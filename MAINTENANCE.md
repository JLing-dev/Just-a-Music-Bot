# Maintenance Guide

How to run, update and troubleshoot this bot. Placeholders such as `<server>`, `<user>` and `~/musicbot` stand for your own values. Nothing in this guide is specific to one machine.

## Contents

- [Project layout](#project-layout)
- [How the bot works](#how-the-bot-works)
- [Releasing a new version](#releasing-a-new-version)
- [Deploying to a server](#deploying-to-a-server)
- [Everyday commands](#everyday-commands)
- [Configuration](#configuration)
- [Updating dependencies](#updating-dependencies)
- [Troubleshooting](#troubleshooting)
- [Security and the bot token](#security-and-the-bot-token)
- [Discord settings](#discord-settings)
- [Making changes](#making-changes)

## Project layout

| File | Purpose |
| --- | --- |
| `Main.java` | Slash commands, per-server queue, loop/shuffle/remove, audio streaming, auto-leave, permission check, problem reports. Settings are constants at the top |
| `TrackMatcher.java` | Scores YouTube results (length, title, artist, "Topic" channels, penalty words) and holds the `/wrongsong` blacklist. Tune the weights here |
| `ItunesClient.java` | iTunes search (one or several results) and Apple Music link lookup |
| `TrackInfo.java` | Small record: title, artist, duration |
| `ResolveCache.java` | Cache of matched songs, saved to `DATA_DIR/cache.tsv` and loaded at startup |
| `YtDlp.java` | Runs yt-dlp and turns its error output into a readable reason |
| `deploy/Dockerfile` | Recipe for the server image |
| `build.gradle.kts` | Dependencies and the version number |

On the server, the deployment folder contains:

| Item | Purpose |
| --- | --- |
| `Dockerfile` | Copied from `deploy/Dockerfile` |
| `lib/` | The compiled bot and its libraries (output of `installDist`) |
| `.env` | Holds `DISCORD_TOKEN=...`. Never committed to Git |
| `data/` | Mounted into the container. Holds the saved match cache (`cache.tsv`) |

## How the bot works

`/play` takes text or a link. Text is looked up in the iTunes Search API to find the real title, artist and length. yt-dlp then fetches the top 10 YouTube results, `TrackMatcher` scores them, and the winner is streamed: yt-dlp pipes the audio into ffmpeg, which produces raw 48 kHz stereo PCM that JDA sends to Discord (voice encryption is handled by JDAVE). Links skip the matching: a YouTube link plays exactly that video, and an Apple Music song link is matched like text.

Matches are cached on disk. If a song cannot be downloaded, the bot posts the reason in the channel where commands were last used. The bot needs Java 25, JDA 6.3.0 or newer, ffmpeg, yt-dlp and Deno.

## Releasing a new version

Each release is a Git tag (`v1.0`, `v1.1`, ...). Tags are permanent snapshots, so any version can be restored later.

1. Change the version in `build.gradle.kts`, for example `version = "1.3"`.
2. From the project folder:

```bash
git pull --no-rebase --no-edit
git add .
git status
git commit -m "Version 1.3: short note on what changed"
git tag -a v1.3 -m "Version 1.3"
git push --follow-tags
```

`git status` is a sanity check: you should not see `build/`, `.idea/`, `.gradle/`, `data/` or any `.env` file.

**If the push is rejected** ("non-fast-forward" or "fetch first"), the remote has commits you do not have:

```bash
git pull --no-rebase --no-edit
git push --follow-tags
```

**If Git says `You have not concluded your merge`**, an earlier merge was never finished. Check `git status`, make sure no conflict markers (`<<<<<<<`) remain, then run `git commit --no-edit` and pull and push again.

**If a merge conflict is reported**, open the named files, keep the text you want, delete the marker lines, then `git add <file>` and `git commit --no-edit`.

**If Git opens Vim**, press Esc, type `:wq` and press Enter. To avoid this, run `git config --global core.editor <your-editor>` once.

**Look at an old version:** `git checkout v1.0`, then `git checkout main` to come back.

Habits that avoid trouble: always pull before you push, and make changes locally rather than editing files in the hosting website's editor, which creates commits your computer does not have.

## Deploying to a server

An update only takes effect after you upload the new `lib` **and** rebuild the image. The Dockerfile copies `lib` into the image at build time, so replacing `lib` without rebuilding changes nothing.

**On your computer**

1. Stop any local copy of the bot that uses the same token.
2. Build: `./gradlew installDist` (Windows: `.\gradlew installDist`). The result is `build/install/<project-name>/lib`.

**On the server**

3. Delete the old libraries first, so stale `.jar` files cannot be left behind (two versions of one library on the classpath can break the bot):

```bash
rm -rf ~/musicbot/lib
```

4. Upload the new `lib` folder:

```bash
scp -r build/install/<project-name>/lib <user>@<server>:~/musicbot/
```

5. Rebuild the image and recreate the container. Put each command on one line, because a broken line continuation causes confusing errors:

```bash
cd ~/musicbot
mkdir -p data
docker build -t musicbot .
docker rm -f musicbot
docker run -d --name musicbot --restart unless-stopped --env-file .env -v "$(pwd)/data:/app/data" musicbot
docker logs --tail 30 musicbot
```

The `data` mount is what keeps the saved cache across rebuilds, so always include it.

6. Check the logs. After the yt-dlp update lines you should see `Loaded N saved matches.` (or a note that none exist yet), then `... is online!`. If the `saved matches` line is missing, the old code is still running.
7. Make sure only one bot container is running: `docker ps`.

If only the Dockerfile changed, skip steps 2 to 4 and just rebuild and restart.

Some NAS-style systems have a read-only root file system, and `docker build` fails with `mkdir /root/.docker: read-only file system`. Run it as `sudo env DOCKER_CONFIG=/tmp/dockercfg docker build -t musicbot .`.

## Everyday commands

Run these on the server.

| Goal | Command |
| --- | --- |
| Is it running? | `docker ps` |
| Recent logs | `docker logs --tail 80 musicbot` |
| Follow logs live | `docker logs -f musicbot` (Ctrl+C to stop following) |
| Restart (also updates yt-dlp) | `docker restart musicbot` |
| Stop / start | `docker stop musicbot` / `docker start musicbot` |
| Remove the container | `docker rm -f musicbot` |
| List containers made from the image | `docker ps -a --filter ancestor=musicbot` |
| yt-dlp version inside the container | `docker exec musicbot yt-dlp --version` |
| Test a download from the container | `docker exec musicbot yt-dlp -f bestaudio -g "https://www.youtube.com/watch?v=<video-id>"` (a long link means it works) |
| Clear the saved match cache | `rm data/cache.tsv`, then `docker restart musicbot` |

Add `sudo` where your system needs it.

## Configuration

Constants at the top of `Main.java`:

| Constant | Default | Meaning |
| --- | --- | --- |
| `MAX_QUEUED_PER_USER` | 10 | Songs one person can have queued |
| `MAX_QUEUE_SIZE` | 100 | Songs queued per server |
| `PLAYLIST_LIMIT` | 25 | Songs taken from a playlist link |
| `IDLE_LEAVE_MINUTES` | 5 | Leave after this long with nothing playing (or paused) |
| `ALONE_LEAVE_MINUTES` | 2 | Leave after this long alone in the channel |
| `SEARCH_EXPIRY_MS` | 5 minutes | How long a `/search` dropdown stays valid |

Environment variables:

| Variable | Meaning |
| --- | --- |
| `DISCORD_TOKEN` | The bot token (required) |
| `DATA_DIR` | Where the saved cache is kept (default `data`, which is `/app/data` in the container) |

Matching weights live in `TrackMatcher.java`. The console prints every candidate with its score each time a song is matched, which is the easiest way to tune them.

## Updating dependencies

- JDA must be 6.3.0 or newer. JDAVE (`jdave-api` plus the native libraries for your platforms) must use the same version on all lines. Java 25 is required.
- Check the latest versions on Maven Central or each project's releases page, change them in `build.gradle.kts`, sync Gradle, test locally, then release as a new version.
- yt-dlp updates itself each time the container starts. A copy installed on your own computer for testing does not, so update it yourself.

## Troubleshooting

| Symptom | Likely cause and fix |
| --- | --- |
| Songs stop playing or fail | YouTube changed something. Restart the container (`docker restart musicbot`) to pull the newest yt-dlp, then check the logs |
| "YouTube is blocking the bot right now (bot check)", or `Sign in to confirm you're not a bot` in the logs | YouTube flagged the connection. Test with the `docker exec` download command above. Easing off for a few hours often helps, since heavy testing and preloading make many requests. Other options are cookies from a **throwaway** account (never your main one; accounts can be banned), a PO-token provider, or a proxy. See the yt-dlp wiki |
| "Couldn't play X: ..." in the channel | The reason after the colon says what failed (rate limit, HTTP 403, private or age-restricted video, blocked country, network). Full details are in the logs |
| The bot says "thinking..." forever | An error happened after the command was acknowledged. Check the logs for a stack trace. Make sure commands are wrapped in a `try/catch` that replies on errors, and that the old version is not still running (next row) |
| New features are missing after a deploy | The old image is still running. Upload the new `lib` **and** rebuild the image. Confirm with the `Loaded N saved matches` log line |
| "Unknown interaction" in the logs | A second copy of the bot is running (an IDE, another container). Stop the extra one. If you cannot find it, reset the token |
| `Broken pipe` or `Error muxing a packet` | Harmless. A download or conversion process was cut off on purpose (skip, replace, preload discard) |
| The first song takes several seconds | Normal: lookup plus stream setup (about 2 s search and 5 s opening the stream). Songs later in a queue start quickly because they are preloaded |
| The bot joins but is silent | Check Connect and Speak permissions, the logs for yt-dlp errors, and that the JDA and JDAVE versions match |
| The bot will not join a voice channel | It replies with exactly which permissions are missing (View Channel, Connect, Speak) or that the channel is full. Fix them on that channel or its category |
| New commands are not showing | Reload Discord (Ctrl+R on desktop), or wait a few minutes |
| `/loop song` does not repeat | `/skip` always moves on. The loop only repeats when a song ends by itself. A song that fails within about 3 seconds is dropped, not repeated |
| `/wrongsong` keeps the same song | It only swaps the **video**. If the wrong **track** was found, use `/search`. After rejecting a video, the next best is often a lyrics upload of the same recording |
| A wrong match keeps coming back after a restart | The cache survives restarts. Run `/wrongsong`, which saves the corrected match, or clear the cache (see Everyday commands). The `/wrongsong` blacklist itself resets on restart |
| `docker build` says the Dockerfile is not found | You are in the wrong folder. `cd` to the deployment folder first |
| `docker run` says the name is already in use | `docker rm -f musicbot`, then run it again |
| `invalid reference format` on `docker run` | A typo or a broken line continuation. Put the whole command on one line |

## Security and the bot token

- The token lives only in `.env` on the server, and in your IDE's run configuration for local testing. Never put it in code, a commit, a screenshot or a chat.
- Keep `.env` readable only by you: `chmod 600 .env`.
- If the token might have leaked, reset it in the Discord Developer Portal (your application → **Bot → Reset Token**), then update `.env` and recreate the container:

```bash
cd ~/musicbot
read -rs TOKEN; printf 'DISCORD_TOKEN=%s\n' "$TOKEN" > .env; chmod 600 .env; unset TOKEN
docker rm -f musicbot
docker run -d --name musicbot --restart unless-stopped --env-file .env -v "$(pwd)/data:/app/data" musicbot
```

Update the token in your local run configuration too. A leaked token should be treated as compromised even if the repository is private. Deleting it in a later commit does not remove it from Git history.

## Discord settings

- **Invite scopes:** `bot` and `applications.commands`.
- **Permissions:** View Channels, Send Messages, Connect and Speak. Do not give Administrator. The bot needs Send Messages in the channel where commands are used, to post problem reports.
- **Intents:** no privileged intents are needed.
- **Private voice channels:** the bot's role needs View Channel, Connect and Speak on each one (or on its category).
- **Limiting commands to one channel:** use Server Settings → Integrations → your bot. Server admins bypass these restrictions.

## Making changes

- **Use a separate bot application and token for development.** Two copies of one bot both answer every command, which causes "Unknown interaction" errors. Invite the development bot to a test server.
- A quick manual test after a change:
  - `/play` a song by name (misspell it on purpose), a YouTube link, a playlist link and an Apple Music song link
  - `/queue`, `/skip`, `/pause`, `/resume`, `/shuffle`, `/remove` and `/loop` with a few songs queued
  - `/search`, then pick a result
  - `/wrongsong` on a song that was matched from text
  - `/play` from a voice channel the bot cannot join, to check the permission message
- Local runs create a `data/` folder for the cache. Keep `data/`, `build/`, `.gradle/`, `.idea/` and `.env` in `.gitignore`.

## Known limitations

- Spotify links are not supported.
- Apple Music albums and playlists are not supported, only single songs.
- YouTube can block downloads from time to time. The bot reports it but cannot get around it by itself.
- The `/wrongsong` blacklist is forgotten when the bot restarts.
- iTunes limits how many searches one address can make per minute.
