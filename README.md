# couchdog-archive

**You don't need this.** Couchdog already has the Internet Archive set up for you: in its first-run setup, "Nothing to
install" turns on the copy that [couchdog.tv](https://couchdog.tv) hosts. Run your own only when that doesn't suit: you
want the Archive asked from your own address rather than couchdog.tv's, or the hosted copy is down. It gives the same
titles.

A connector for [Couchdog](https://couchdog.tv): a small server that speaks Couchdog's source protocol and offers
public-domain and Creative Commons movies and shows from the [Internet Archive](https://archive.org) as **streams**, which
Couchdog's own player plays straight from the Archive. Nothing is downloaded into the library, and there's no DRM and
no account.

It speaks protocol 1, revision 11 of the [source protocol](https://github.com/couchdog-tv/couchdog-source-protocol)
(tag `v1.r11`): streams (§6.7 of the spec: a title's `playable` with its credit and licence, `GET titles/{id}/play`,
the `playable_changed` event); its own updates (§9: in its container it updates itself, and Couchdog says when); and a
pairing page the household can open, with events sent back only to the Couchdog that paired (§5); and, hosted for
anyone on the internet, events Couchdog reads (§7, revision 6) and a code for the Couchdog that asks (§5, revision 8;
"Hosted" below). It has two sources:

```json
{"key": "films", "kind": "movie", "name": "Movies", "speed": "right_away", "gives": "stream", "pieces": ["reads_ahead"]}
{"key": "shows", "kind": "show", "name": "Shows", "speed": "right_away", "gives": "stream", "pieces": ["reads_ahead"]}
```

Couchdog pairs the ones it names: movies, shows or both.

## Installing it

The connector downloads nothing. Movies and shows play straight from the Archive, through Couchdog's server.

**You don't need this if you've added Internet Archive from couchdog.tv** in Couchdog: it gives the same titles, with nothing to
install. It's for people who want to run it themselves.

### On a Mac

Install it on the Mac that Couchdog runs on. You need an up-to-date Couchdog, and a Mac with Apple silicon (M1 or newer)
and macOS 13 or newer. If Couchdog runs in Docker, or on another computer, it can't reach a connector installed this way:
for Docker, use "With Docker Compose" below instead.

1. Open Terminal: press Command-Space, type `Terminal`, then press Return.
2. Copy this line, paste it into Terminal, and press Return:

   ```sh
   curl -fsSL https://github.com/couchdog-tv/couchdog-archive/releases/latest/download/install.sh | sh
   ```

   It asks for no password, and says when the connector is running.
3. Press Return again. Your browser opens the connector's page (`http://localhost:8810`), which shows a 6-digit code, and Copy.
4. In Couchdog, on a phone or the web, go to You › This Couchdog › Sources.
5. Choose Add a source, then Internet Archive under "Found on your network". Enter the code, then choose Connect.

If you already had the Internet Archive from couchdog.tv, Sources now shows both, and they give the same titles. To keep
only the one on your Mac, choose Disconnect beside "Internet Archive · from couchdog.tv".

**After the Mac restarts**, the connector starts when you sign in. To have that happen without you, turn on automatic
login: go to System Settings › Users & Groups, and next to "Automatically log in as", choose your name. Anyone who can
get to the Mac can then use it. With FileVault on, a Mac can't sign you in automatically.

**To update it**, there's nothing to do: it updates itself ("Updating it", below). If Couchdog ever says to install a
version by hand, run the same line again. Your pairing is kept.

**To uninstall it**, first disconnect it in Couchdog: go to You › This Couchdog › Sources, and choose Disconnect
beside Internet Archive. Then run:

```sh
curl -fsSL https://github.com/couchdog-tv/couchdog-archive/releases/latest/download/install.sh | sh -s -- uninstall
```

That keeps its data for a later install, which you then pair with a new code. To delete its data too:

```sh
curl -fsSL https://github.com/couchdog-tv/couchdog-archive/releases/latest/download/install.sh | sh -s -- uninstall --data
```

**If you already run it from source on this Mac**, stop that one first. To keep its pairing and its titles' ids, copy what's
in its data folder (`DATA_DIR`) into `~/Library/Application Support/Couchdog Internet Archive` before you install. Without
that, or if it listened on another port than 8810, pair it again.

**If something's wrong**, its log is `~/Library/Application Support/Couchdog Internet Archive/logs/connector.log`. Port
8810 has to be free on the Mac.

What the line does: it downloads the newest release from this repository, checks that it's signed with this project's
key, and installs it for you alone, with a Java of its own. Everything is in your Library: the program and its data in
`~/Library/Application Support/Couchdog Internet Archive`, which only you can read, and a launch agent,
`~/Library/LaunchAgents/tv.couchdog.archive.plist`, which starts it when you sign in, and again if it ends. If a new
version doesn't start, the one you had is put back. Only this Mac can reach it. It runs with its usual settings; to change any
("Configuration", below), run it from source instead.

### On Windows

Install it on the PC that Couchdog runs on. You need an up-to-date Couchdog, and 64-bit Windows 10 (version 1809) or
newer; on a PC with an Arm processor, Windows 11. If Couchdog runs in Docker, or on another computer, it can't reach a connector installed this way: for Docker, use
"With Docker Compose" below instead.

1. Download [Couchdog-Archive-Setup.exe](https://github.com/couchdog-tv/couchdog-archive/releases/latest/download/Couchdog-Archive-Setup.exe)
   and open it. Windows may show this warning, as it doesn't know the file yet:

   | 1. Click **More info** | 2. Click **Run anyway** |
   |---|---|
   | ![Windows protected your PC, a blue window with the More info link outlined](docs/windows-warning-1.png) | ![The same window with a Run anyway button, outlined, beside Don't run](docs/windows-warning-2.png) |

   A PC with Smart App Control on may not be able to install it yet.
2. Click Install. It asks for no administrator, and says when the connector is running.
3. Click Show the code. Your browser opens the connector's page (`http://localhost:8810`), which shows a 6-digit code, and Copy.
4. In Couchdog, on a phone or the web, go to You › This Couchdog › Sources.
5. Choose Add a source, then Internet Archive under "Found on your network". Enter the code, then choose Connect.

If you already had the Internet Archive from couchdog.tv, Sources now shows both, and they give the same titles. To keep
only the one on your PC, choose Disconnect beside "Internet Archive · from couchdog.tv".

**After the PC restarts**, the connector starts when you sign in. Windows can sign you in automatically:
[how to turn that on](https://couchdog.tv/help/windows-sign-in/). Anyone who can get to the PC can then use it without a password.

**Its icon is in the system tray**, Fortune on a terracotta square, maybe behind the arrow. Click it to open the connector's page.
Right-click it to see whether the connector is running, and to stop, start or restart it. Stopped, it stays so until you start it,
sign in again, or open Setup. To have the icon on a connector installed before it had one, open the newest Setup.

**To update it**, there's nothing to do: it updates itself ("Updating it", below). If Couchdog ever says to download
Setup, open it as in step 1. Your pairing is kept.

**To uninstall it**, first disconnect it in Couchdog: go to You › This Couchdog › Sources, and choose Disconnect beside
Internet Archive. Then, on the PC, open Settings › Apps and uninstall Couchdog Internet Archive. It asks whether to delete
its data too. Your movies and shows aren't touched.

**If you set it up by hand on this PC** (a scheduled task, as this page used to say), open Setup all the same. It shows one
command to run as administrator, which removes the old one's task, then installs a new one with the old one's settings. You
connect it to Couchdog again, as in steps 4 and 5. Your own `shows.json` and `checked.json` aren't brought over: copy them from
`C:\ProgramData\couchdog-archive` into `%LOCALAPPDATA%\Couchdog Internet Archive` if you made any. Then delete
`C:\ProgramData\couchdog-archive`, which still holds the old one's key to Couchdog, and `C:\couchdog-archive`.

**If something's wrong**, its log is in `%LOCALAPPDATA%\Couchdog Internet Archive\logs`. If another program has port 8810,
put another in `%LOCALAPPDATA%\Couchdog Internet Archive\connector.env` (`PORT=8820`), then choose Restart Couchdog Internet
Archive in the Start menu, and give Couchdog that address. That file takes the other settings too ("Configuration", below).

What Setup does: it puts the program, with a Java of its own, in `%LOCALAPPDATA%\Programs\Couchdog Internet Archive`, and
its data in `%LOCALAPPDATA%\Couchdog Internet Archive`, which other people of the PC can't read. A scheduled task of yours
starts it when you sign in, with no window, and again if it ends. If a new version doesn't start, the one you had is put
back. Only this PC can reach it.

### Where it runs, and whether Couchdog finds it

**What it needs**, except on a Mac or Windows (see above):
- A Couchdog new enough to play streams: one that speaks revision 2 of the source protocol (`gives: stream`).
- Docker (or Podman), or Java 21 or later, on the machine Couchdog runs on, or one it reaches over a tailnet.
- A little disk for its data folder: its pairings, its films' ids and a cache of what it read.

Couchdog's Sources screen finds a connector by knocking at the source protocol's default ports (8789 and 8790, then
8810 and 8811) on its own machine and its own addresses, and offers plain HTTP only there. This connector's default is
the second pair, 8810 (HTTP) and 8811 (HTTPS), so it can share a machine with another connector on the first. So it
finds this connector when they share a machine or a network namespace:

| How it runs | Found by Couchdog? | The connector's address | Couchdog's address to give |
|---|---|---|---|
| On the same machine as Couchdog, natively (Mac, Windows, systemd) | Yes | `http://localhost:8810` | `http://localhost:8787` |
| In a container sharing Couchdog's network (below) | Yes | `http://localhost:8810` | `http://localhost:8787` |
| In its own container on Couchdog's network | No: type its address | `http://couchdog-archive:8810` | `http://couchdog:8787` |
| On another machine | No: type its address | needs HTTPS, which is to come | |

### With Docker Compose, sharing Couchdog's network

In the same Compose project as Couchdog (`docs/docker.md` in Couchdog's repository), the connector shares Couchdog's
container's network, so to Couchdog it's on its own machine, at `localhost:8810`, and the Sources screen finds it. No
port is published:

1. Next to Couchdog's `compose.yml`, fetch the connector:

   ```bash
   git clone https://github.com/couchdog-tv/couchdog-archive.git
   ```

2. Add it to `compose.yml`, under `services:` (if Couchdog's service isn't called `couchdog`, use its name):

   ```yaml
     archive:
       build:
         context: ./couchdog-archive
         # Its version code (README, "Updating it"): set with `export ARCHIVE_CODE=$(git -C couchdog-archive rev-list --count HEAD)`.
         args:
           ARCHIVE_CODE: ${ARCHIVE_CODE:-}
       container_name: couchdog-archive
       restart: unless-stopped
       # Couchdog's own network: it finds the connector at localhost:8810.
       network_mode: "service:couchdog"
       depends_on:
         - couchdog
       volumes:
         - ./archive-data:/data
       # Optional: a smaller catalogue to start with (500 films by default).
       # environment:
       #   MAX_TITLES: "100"
   ```

3. Start it, and read its pairing code from its log (6 digits, good for 10 minutes; a fresh one follows):

   ```bash
   export ARCHIVE_CODE=$(git -C couchdog-archive rev-list --count HEAD)
   docker compose up -d archive
   docker compose logs archive | grep "Pairing code"
   ```

   Sharing Couchdog's network, its pairing page is only on Couchdog's side: `http://localhost:8810/` from inside
   Couchdog's container, not from a phone. To open it on a phone or a laptop on the home network, publish its port on
   the host's LAN address, under **Couchdog's** service (a service sharing another's network can't publish ports of its
   own), with the host's address in place of `192.0.2.20`:

   ```yaml
     couchdog:
       # ...as it is, and:
       ports:
         - "192.0.2.20:8810:8810"
   ```

   Then `docker compose up -d couchdog archive`, and open `http://192.0.2.20:8810/` on the phone. Publish it on the LAN
   address only, never on every interface of a machine the internet reaches.

4. In Couchdog's Sources screen, it's offered as "Internet Archive". Pair it with its code. Couchdog's address for its
   events is `http://localhost:8787`: if the screen suggests another, change it to that.

**When Couchdog's container is recreated** (Watchtower updating it, or `docker compose up` for Couchdog), the connector
is left on the network of a container that's gone, and Couchdog can't reach it until it's recreated too:

```bash
docker compose up -d --force-recreate archive
```

Run that after updating Couchdog, or let Compose do both together (`docker compose up -d` for the whole project). If
Watchtower updates Couchdog, add the connector to the same Watchtower run, or restart it after (`docker restart
couchdog-archive` isn't enough: it has to be recreated).

The connector updates itself in its container ("Updating it", below). Building the image again (`git -C
couchdog-archive pull`, the `export ARCHIVE_CODE` above, then `docker compose up -d --build archive`) is only for when a release needs a newer image,
which Couchdog then says. Its pairing, its films' ids and the versions it updated itself to are kept in
`archive-data/`, so keep that folder with Couchdog's own data when you back up.

**In its own container instead** (without `network_mode`, on the project's network), it works, but Couchdog doesn't
find it: in the Sources screen, type `http://couchdog-archive:8810`, and give Couchdog's address as
`http://couchdog:8787`.

### With Podman, sharing Couchdog's network

As a quadlet beside Couchdog's own (here `couchdog.service`, its container `couchdog`; use your names),
`~/.config/containers/systemd/couchdog-archive.container`, after building the image (`podman build -t
couchdog-archive --build-arg ARCHIVE_CODE=$(git -C couchdog-archive rev-list --count HEAD) ./couchdog-archive`):

```ini
[Unit]
Description=Couchdog's Internet Archive connector
# Started, stopped and restarted with Couchdog, so it's never left on a network that's gone.
Requires=couchdog.service
After=couchdog.service
PartOf=couchdog.service

[Container]
Image=localhost/couchdog-archive
ContainerName=couchdog-archive
Network=container:couchdog
Environment=PORT=8810
Volume=%h/.local/share/couchdog-archive:/data:Z

[Service]
Restart=on-failure

[Install]
WantedBy=default.target
```

Then `systemctl --user daemon-reload && systemctl --user start couchdog-archive`. `PartOf` restarts it whenever
Couchdog's unit restarts, so it follows Couchdog's container onto its new network.

Its pairing code is in its log: `podman logs couchdog-archive 2>&1 | grep "Pairing code"`. Its pairing page is only on
Couchdog's side, as with Compose above. To open it on a phone, publish its port on the host's LAN address in
**Couchdog's** quadlet (a container on another's network can't publish its own), with the host's address in place of
`192.0.2.20`, then `systemctl --user daemon-reload && systemctl --user restart couchdog`:

```ini
[Container]
# ...as it is, and:
PublishPort=192.0.2.20:8810:8810
```

Rootless Podman's port forwarding can show every request through it as from one address, which says nothing of who
sent it. That's fine for the page, but a pairing through it is taken only for a Couchdog address `COUCHDOG_ADDRESSES`
names (see "Configuration"). Couchdog itself pairs over `localhost`, never through it.

### Without Docker

With Java 21 or later:

```bash
git clone https://github.com/couchdog-tv/couchdog-archive.git
cd couchdog-archive
./gradlew installDist
DATA_DIR=$HOME/.local/share/couchdog-archive HOST=127.0.0.1 build/install/couchdog-archive/bin/couchdog-archive
```

To keep it running on Linux, a systemd user unit, `~/.config/systemd/user/couchdog-archive.service`:

```ini
[Unit]
Description=Couchdog's Internet Archive connector

[Service]
Environment=DATA_DIR=%h/.local/share/couchdog-archive
Environment=PORT=8810
Environment=HOST=127.0.0.1
ExecStart=%h/couchdog-archive/build/install/couchdog-archive/bin/couchdog-archive
Restart=on-failure

[Install]
WantedBy=default.target
```

Then `systemctl --user enable --now couchdog-archive`, and `journalctl --user -u couchdog-archive | grep "Pairing code"`
for the code. `HOST=127.0.0.1` keeps it to this machine: Couchdog on the same machine finds it at
`http://localhost:8810`, and its pairing page opens only here. To open the page on a phone, listen on the machine's
LAN address too (`HOST=0.0.0.0`, or that address) and open `http://192.0.2.20:8810/`, with the machine's address in
place of `192.0.2.20`. If Couchdog runs in a container, a connector bound to the host's 127.0.0.1 can't be reached
from there (not by `host.containers.internal` or `host.docker.internal` either): run the connector in a container
sharing Couchdog's network instead (above).

Pick another `PORT` if 8810 is taken.

### Uninstalling it

1. **Disconnect it in Couchdog first**, so Couchdog forgets it rather than showing a source it can't reach: on a phone or
   the web, go to You › This Couchdog › Sources, and choose Disconnect beside Internet Archive.

   Couchdog tells the connector, which forgets the pairing too. Its films leave Couchdog's library; what people
   watched of them, and their place in each, stays with Couchdog.

2. **Then remove it**, the way it was installed:
   - **Mac**: with the commands in "On a Mac" above.
   - **Podman**: `systemctl --user stop couchdog-archive`, delete its `.container` file and `systemctl --user
     daemon-reload`, then `~/.local/share/couchdog-archive` and the image (`podman rmi couchdog-archive`).
   - **Docker Compose**: `docker compose rm -sf archive`, take its block out of `compose.yml`, then delete
     `archive-data/` and the `couchdog-archive` folder (and `docker image prune` for the image it built).
   - **systemd**: `systemctl --user disable --now couchdog-archive`, delete
     `~/.config/systemd/user/couchdog-archive.service`, then `~/.local/share/couchdog-archive` and the clone.
   - **Windows**: in Settings › Apps, as "On Windows" above says.
   - **Windows, set up by hand** (a scheduled task): in PowerShell as Administrator, stop it, then delete it and its data,
     which holds its key to Couchdog:

     ```powershell
     Stop-ScheduledTask -TaskName "Couchdog Internet Archive"
     Unregister-ScheduledTask -TaskName "Couchdog Internet Archive" -Confirm:$false
     Remove-Item -Recurse -Force C:\ProgramData\couchdog-archive, C:\couchdog-archive
     ```

   Its data folder holds its pairings' tokens, if you didn't disconnect it: delete it unless you'll install it again. On a
   Mac, `uninstall` keeps it, and `uninstall --data` deletes it. On Windows, it asks.

## Updating it

**Upgrading from a version that listened on 8789.** The default port is now 8810. Couchdog keeps the address it
paired at, so a connector that moved would go quiet. Run natively (from source, a scheduled task, a unit) without
`PORT` set and with a pairing already saved in its data folder, it keeps listening on 8789 and says so once in its
log; set `PORT=8810` and pair again to move (or `PORT=8789` to stay there for good). A container is different: its image
sets `PORT`, so a rebuilt image listens on 8810, and a compose file or quadlet that published 8789 must publish 8810
instead, and the pairing be made again at the new address.

**In its container, it updates itself**, the way Couchdog's own server and Relayarr do: the image's entrypoint is
[relaunch](https://github.com/couchdog-tv/relaunch) (MIT, `launcher/relaunch.sh`, pinned to release 1.0.0 by its
`SHA256SUMS`), a launcher that runs the newest good version of the connector it has, and goes back by itself from one
that doesn't start well. Nothing needs the container recreated, a container socket or root, and a Podman quadlet that's
`PartOf` Couchdog's unit is never restarted by it: the update happens inside the running container.

**On a Mac and on Windows, it updates itself the same way**: what the installer puts there runs the same launcher (on
Windows its `relaunch.jar`), which takes the same signed bundles, and "the image" below is then what was installed, with a
runtime number of each one's own. Not paired, it looks at night in the computer's own time.

- **Each release** publishes a signed **app bundle** (`couchdog-archive-<version>.tar.gz`: its `bundle.info`, then the
  jars) and its update list, `couchdog-archive.json`, on GitHub (`.github/workflows/release.yml`). The bundle is
  signed with the connector's own RSA key, whose private half only the release workflow can read and whose public half
  is in the image (`launcher/update-key.pem`); the launcher runs nothing else that's not in the image.
- **Paired with Couchdog, Couchdog says when** (spec §9): `GET /couchdog/v1/update` says its version, the newest
  release and how far its download has got; Couchdog's first `POST` starts the download, and one once it's ready
  switches to it (`202`), at night when nothing is playing, or when whoever set Couchdog up taps Update now. Getting
  the update restarts nothing.
- **Not paired**, it looks for itself once a night (3 to 6 in its `TZ`: UTC unless the container's `TZ` is set, such as
  `TZ=America/Chicago`), and switches by itself once the update is ready.
- **Build the image with its version code** (`--build-arg ARCHIVE_CODE=$(git rev-list --count HEAD)`, as the examples
  above do): the launcher runs the newest version it has, by code, and an image built without one is code 0, so once
  it has updated itself to a release, an image built later without the code never runs. The count is main's: a fork's
  own commits count differently.
- **Switching**: it checks the bundle (size, sha256, signature, and that it's this connector's newer release), hands it
  to the launcher and stops. The launcher checks it again, runs it **on trial**, and keeps it once it answers its
  health check (`GET /health`, naming its own version code) within 3 minutes; otherwise it goes back to the version
  before, and that release isn't tried again. Couchdog shows why ("Internet Archive connector 0.1.12 didn't start well
  …") until a newer one is out.
- **On trial**, a version makes no change to its data folder that the version before it can't read. Today no version
  changes the shape of its files; one that must waits until the launcher has marked it good.
- **A newer image**: a release that needs more of the image than this one has (a newer runtime number) isn't taken;
  Couchdog says to build the image again (`git pull`, then the build and recreate in "Installing it"), on a Mac to
  run its install command again, or on Windows to open the newest Setup.

It reads its update list once a day, with one anonymous request that says only that it's this connector and which
version: `RELEASE_CHECK=off` turns that and its nightly look off (Couchdog can still ask). Run from source, natively
(systemd), there's no launcher: it says where it stands (`update: reports`), and updates the way it was
installed.

## What it offers, and the rights filter

Not everything in the Archive's collections is free to share: uploaders describe their items themselves, and some
uploads infringe. So the connector lists an item only when **both** hold:

- **Its rights say it can be shared**: its `licenseurl` is one of the Creative Commons licences (`/licenses/by/`,
  `by-sa`, `by-nc`, `by-nd`, `by-nc-sa`, `by-nc-nd`, any version), the old public domain dedication
  (`/licenses/publicdomain/`), CC0 (`/publicdomain/zero/`) or the Public Domain Mark (`/publicdomain/mark/`), at
  creativecommons.org; and its `rights` field doesn't say "all rights reserved". Any other item is left out.
- **It names its film in IMDb**: `external-identifier` (`urn:imdb:tt0063350`), an `imdb` field, or a single IMDb title
  link in its description. Several different IMDb ids on one item are a guess, so it's left out. A TMDB id is passed on when the item gives one. Couchdog matches
  titles by these ids, never by a name.

A single IMDb title link in an item's description (`imdb.com/title/tt…`) counts too, as most items name their film
only that way; an item linking to several different titles is left out. `IMDB_FROM_DESCRIPTION=false` turns this off.

**The licence is the uploader's own claim.** The Archive doesn't check it, and the connector can't either: it trusts
what the item says, and leaves out what doesn't say it plainly. Whoever runs it decides whether that's good enough for
them. Where it isn't (a server shown to the public, say), `CATALOGUE=checked` lists only the items in a list checked by
hand: see "The checked list" below.

Every item left out, and why, is written to the log once (again only if the reason changes).

Of the items that qualify, it lists **one title per IMDb id**, streamed from the best file among the uploads. Length
comes first, so an extra, a trailer or a reel never stands in for the film:

- Within an item, only H.264 MP4s count ("h.264", "h.264 IA", "h.264 HD", "h.264 MPEG4", "512Kb MPEG4", "MPEG4"; an MP4
  named as anything else, HEVC say, doesn't), and of those only the ones at least 90% as long as the longest (or as the
  item's `runtime`, when it gives one).
- The film is at least `MIN_MINUTES` long (40), unless the item's `runtime` says it's shorter. An item with nothing that
  long is left out.
- Among those, the highest resolution, then bitrate, then size. Across uploads of one film the same, but if their
  files disagree on its length by more than 10%, which is the film is a guess: it's left out.

What a title plays is the file's address at `https://archive.org/download/<identifier>/<file>`. The connector checks
that it still answers (a HEAD request, at most 5 seconds) each time Couchdog asks. Answered 403, 404 or 410, the file is
gone: the play is `not_found`, the title stops offering a `playable` at once (with a `playable_changed` event), and at
the next read another of its files or uploads may take its place. Any other failure (408, 429, a 5xx, no answer) is
`503 not_ready`, passing the Archive's `Retry-After` on, and the film stays. Each play carries the words a title's page should show
(`credit`: the film, its creator and its licence) and the licence's address.

## Shows

The shows come from the Archive's `classic_tv` collection (`ARCHIVE_TV_QUERY`), with the same rights filter as the
films. An upload there can be a whole series, a season or a single episode, and most name their show only in words, so
a show is named by one of these, in this order, **and never by a guess**. Any doubt leaves the item out:

1. **The curated list**, [`src/main/resources/shows.json`](src/main/resources/shows.json): which Archive items are a
   show, by exact identifier (or a narrow prefix), with its IMDb, TMDB and TheTVDB ids checked by hand. If the item
   carries an IMDb id of its own, it must be the list's, or an episode Wikidata says is part of that series (P179).
2. **The item's own IMDb id** (in `external-identifier` or `imdb`; **never a link in its description**, which can be to
   anything), only when Wikidata knows it as a television series whose label or alias is the name in the item's title,
   and whose run holds the title's year when it gives one.
3. **Wikidata**, by the show's name and year from the item's title ("Tate (TV Series 1960)"; a year in brackets is
   preferred). Wikidata is asked, in SPARQL, for the items whose English or multilingual label or alias is exactly that
   name, and that are television series. Among them, the one whose run (start to end, P580 to P582, a year either side)
   holds the title's year is the show. **The year is required**: Wikidata gives one name to several series (an alias of
   "The Adventures of Sherlock Holmes" is the 1984 Granada series, not the 1954 one on the Archive), so an item with no
   year in its title is left out of this route. These also leave it out:
   - two series with that name whose runs hold the year (a 1967 "Sherlock Holmes" upload: the 1967 and the BBC 1965–68
     series);
   - a same-named series with no dates at all, which can't be ruled out;
   - a series with several IMDb ids.

A **television series** on Wikidata, for all three, is an item whose own class (P31) is one real series use
(television series, miniseries, anthology series, television serial, animated or anime series, sitcom, soap opera,
telenovela, and the drama, comedy, children's, documentary, reality and puppet series), never through a subclass, and
that isn't also, by any subclass, an episode, a season or a film. Episode classes hang under "television series"
("three-part episode": Stargate Universe's "Air"), and so does at least one film (*Bender's Big Score*). Answers are
cached in the data folder for 30 days, asked one at a time with the same User-Agent. Wikidata not answering leaves the
item for the next read.

From Wikidata also come the show's year (its start), its description (the show's, never an upload's, which is often one
episode's synopsis; the list's `overview` when it gives one), its episodes' duration (P2047), and its original language
(P364): an upload whose `language` says otherwise (a dub) is left out.

All the items naming one show (one IMDb id) make one title, with seasons and episodes from all of them. A show's
episodes from items a read didn't reach (a cap, a blip) stay as they were; only an item read again and no longer
qualifying takes its episodes away. Every item left out is logged once, with why.

**Episodes** are numbered from their file names: `S01E02` (or `s-01-e-02`, `BonanzaS02e02`), `1x02`, `Season 1 Episode
2`. A one-episode upload may give its number in its title instead ("Bonanza - The Abduction Ep 2x08"). Numbering from 1
with no season ("Sherlock Holmes 01 The Case of …") is read as season 1 only for a show the list marks
`"singleSeason": true`. These are passed over, logged:

- a part ("Part 1", "pt 2", "CD1") or two episodes in one file (`s01e01e02`, `s01e01-02`, `1x01-1x02`);
- a file whose name before the number is another show's (only the show's name or alias, or that followed by a dash and
  the episode's title, will do);
- one number on two files of one upload whose lengths differ by more than 5%;
- uploads named by episode title alone (Dragnet's "The Big Fraud", You Bet Your Life's "Secret Word: Water"), which
  can't be numbered.

Each episode's file is chosen the way films' are: H.264 MP4s, length first, then resolution, bitrate and size. The length
must fit the show: within half to 130% of Wikidata's episode duration when it gives one (often the time slot), else
within 70% to 160% of its season's median and at least 40% of the show's, and never under `MIN_EPISODE_MINUTES`. The same
episode in several uploads keeps the best copy, and its name and credit are that copy's own (the films' form: "Bonanza
S01E19 A Rose for Lotta, NBC. Public Domain Mark 1.0."; where it streams from is the page's to say). When copies disagree on the
episode's name, quality doesn't decide: the upload the list names exactly does, else the name most uploads give, else
the episode is left out. Each episode keeps its id for good, by its show's IMDb id, season and number.

A season's `aired` and `total` are the highest episode number held there, not how many are held, so a season with gaps
(Bonanza's 19 to 32) doesn't read as complete. The Archive doesn't say how many episodes a season had, so a season past
its last held episode can still be short.

### Adding a show to the list

Add an entry to [`src/main/resources/shows.json`](src/main/resources/shows.json) (and send a pull request), or, for
your own copy only, to a `shows.json` in the data folder, whose entries come first:

```json
{"shows": [
  {"name": "Tate", "year": 1960, "imdb": "tt0053545", "tmdb": "14457", "tvdb": "77506",
   "identifiers": ["tateseason1"], "singleSeason": true, "note": "13 episodes, one season."}
]}
```

- `identifiers` are exact Archive identifiers, and the way to name uploads. `prefixes` match every identifier starting
  with them: only for a series uploaded an episode an item under one pattern, and narrow (`the-lone-ranger-1949-s-`, not
  `the-lone-ranger`; at least 10 characters). One or the other is needed, and an identifier can be under one show only.
- `aliases`: other names its files use before the episode number. `overview`: the show's description, when Wikidata's
  won't do.
- `imdb` is the series' IMDb id (`tt…`, the series, not an episode); `tmdb` (TMDB's TV id) and `tvdb` when known. Check
  them against the series' Wikidata, TMDB or IMDb page, by its name **and** its years. Entries with the same IMDb id must
  give the same TMDB and TheTVDB ids.
- `singleSeason`: only for a show that ran one season, so files numbered from 1 are its episodes in order.
- `keepNumbers`: only for a show whose files carry its own episode numbers (a series uploaded whole, as it aired). Without
  it, a season's episodes are numbered in order, 1 to n, however the files number them (a season of files 19 and 32 is
  episodes 1 and 2); their ids stay with the files, and the numbers can shift when an episode joins or leaves the
  season.
- `episodeNames`: the show's own names for episodes, by the number in the file's name (`{"S01E19": "The Mustang"}`).
  Without one, an episode is named by words made of its file's name ("DeathOnSunMountain" is "Death on Sun Mountain").

The connector checks the file when it starts, and refuses to start with a message if an entry isn't right (but for an
`episodeNames` key that isn't like `S01E19`: that one is left out, and the log says so).

## The checked list

With `CATALOGUE=checked`, the connector lists **only the items in a hand-checked list**, films and shows, and nothing
else: it reads them by identifier, in place of the searches, so every other item is left out unread (the log says so
once, at start). Each entry says how its rights were checked, beyond the uploader's own licence field: a film's known
public-domain status (with its reason and source), or a Creative Commons licence from its maker. Off (`all`, the
default), nothing changes.

The list ships with the connector, [`src/main/resources/checked.json`](src/main/resources/checked.json): Blender's open
films (Creative Commons, by Blender's own pages) and sound films of 1929 and 1930 (public domain in the US, their term
over; two British ones only there), each in a file that plays as it is (H.264 and AAC), and none with music still in
copyright; and three shows, grey ones taken knowingly: 14 episodes of One Step Beyond (1959–61) in 720p (most of its
episodes are public domain, by Wikipedia; its score's own copyright wasn't checked), and Sherlock Holmes (1954) and
Bonanza in SD (their episodes not renewed, their themes still in copyright). A `checked.json` in the data folder
adds to it: an entry there for an identifier the shipped list has takes its place, and `leaveOut` takes shipped entries
away.

```json
{"leaveOut": ["Sintel"],
 "titles": [
  {"identifier": "springopenmovie", "kind": "film", "name": "Spring", "year": 2019, "imdb": "tt9249278", "tmdb": "593048",
   "file": "springopenmovie.mp4", "licence": "https://creativecommons.org/licenses/by/4.0/",
   "credit": "Spring (2019). © Blender Foundation | cloud.blender.org/spring. CC BY 4.0.",
   "checked": "CC BY 4.0 by Blender Studio's own page, studio.blender.org/projects/spring; music composed for it."},
  {"identifier": "an-archive-identifier", "kind": "show", "episodes": ["S01E01", "S01E02"],
   "licence": "https://creativecommons.org/licenses/by-sa/4.0/", "credit": "Its makers. CC BY-SA 4.0.",
   "checked": "How the show's rights, and its music's, were checked, with the sources."}
]}
```

- `kind` is `film` or `show`; `licence` (a Creative Commons licence or public domain, as in the rights filter),
  `credit` and `checked` are required. What a checked title says is the check's, never the uploader's: its licence and
  credit, and a film's name, year, `overview` (none unless the entry gives one) and ids.
- A film needs `name` and `imdb`; `tmdb` and `year` when known. If the item names another IMDb id, it's left out. `file`
  is the file to stream, chosen by hand: it must be one of the item's H.264 MP4s with a length, and it's streamed
  whatever its length (a short film too), and never another of the item's files. Without one, the file is chosen as for
  any film. `credit` is the film's whole credit line.
- A show must be in `shows.json` (see "Shows"), which names it; an entry here has no ids of its own. `episodes`, when
  given, are the only ones of the item listed, by the number in their files' names (`S01E02`); left out, all of them
  are. Episodes keep their files' numbers (never renumbered 1 to n), and each one's credit is the episode, then the
  entry's `credit` ("Show S01E02 Its Name. Its makers. CC BY-SA 4.0.").
- An entry's item that no longer qualifies (its file gone, its ids in doubt) is left out, and the log says why, as for
  any item. `MAX_TITLES`, `MAX_SHOWS` and the candidates' caps don't apply: the list is its own.
- Titles read before the setting was turned on, or before an entry changed, aren't served until a read has listed them
  as the list says, and that read's events tell Couchdog of every one that went or changed.

The connector checks the file when it starts, and refuses to start with a message if an entry isn't right (a field it
doesn't know, a required one missing, an empty `episodes`, a licence that isn't Creative Commons or public domain). To
add a title to the shipped list, send a pull request with how its rights were checked, and its entry in `described.json`
with its pictures (next section): a test fails without one.

## What it says of its titles

[`src/main/resources/described.json`](src/main/resources/described.json) has, for each title of the checked list, what
its page shows in a Couchdog with no title source to ask: an `overview` in our own words, `genres`, a `poster` (2:3) and
a `wide` picture (16:9), by IMDb id. They're given for the same titles in the whole catalogue too. The pictures are in
`src/main/resources/pictures/`: `<IMDb id>.jpg` and `<IMDb id>-wide.jpg`.

- **Every picture says why it may be shown**: its `source` (a page), `licence` (Creative Commons or public domain, as
  for a title), `credit`, `changed` (what was done to it, which Creative Commons asks for), and `checked`, how its rights
  were found out. The connector refuses to start without them. **`GET /pictures` is a page that credits every one**, for
  whoever shows them to link.
- **Posters** are the makers' own under Creative Commons (their page is the `source`), or an American one from the year
  the film came out, whose copyright there has ended; it may not have elsewhere. A scan's own site says nothing of a
  poster's age, and some are from a poster site or IMDb: `checked` says so for each. A later release's poster is often
  still protected, so look for what dates it: its studio's name then, the auction of an original sheet.
- **Where there's none**, a frame of the film with its name on it. A film under a no-derivatives licence has no `poster`,
  which would have to be cut to shape, and its `wide` is the whole frame (Agent 327).
- An `overview` of your own, in the data folder's `checked.json` or `shows.json`, comes before the one here.
- Couchdog's apps load a picture from its address themselves, so it's at `PICTURES_BASE`, the hosted connector by default:
  a connector at home is often reached by its Couchdog alone. `PICTURES_BASE=off` gives none. Every connector serves its
  own at `GET /pictures/<name>`, uncounted: small files from memory, kept by whoever loaded them. Under another version's
  address (`?v=`) it answers with its own picture, not to be kept.
- **The hosted one has a new picture first.** The release workflow asks it for each: when it doesn't have them all, the
  release is a pre-release, which no connector updates to by itself. Update the hosted one to it by its version, then run
  the workflow again with that version as `finish`, which asks again and makes it the latest (never over a newer one).
  Keep the time between short: a connector built from `main` meanwhile names pictures that aren't there yet.
- **What the hosted one sees**: whoever's app loads a picture, by its internet address, and which picture. It keeps
  neither ("Hosted").

## How it reads the Archive

- The scrape API caches its answers by the fields and count asked for, ignoring the query and the cursor, so it can
  answer one query with another's rows, or a page with the first page. The connector asks each query's each page for a
  field named after it and the read (one no item has), which keeps them apart and each read fresh. A page whose cursor
  repeats fails the read, keeping what was read before.
- The catalogue comes from the scrape API (`/services/search/v1/scrape`, paged by cursor) over the configured query,
  most-downloaded first, then each candidate's `/metadata/<identifier>`. Items whose search row has no shareable
  licence aren't read any further.
- It reads at start and then every 24 hours, gently: at most two requests to the Archive at a time (plays have their
  own), backing off when the Archive answers 429 or 503 (as its `Retry-After` says), and a User-Agent naming the
  connector and this repository. An answer may take up to a minute, as a later page of the search often takes 10 to 15
  seconds. A page that takes longer, or doesn't come, is asked for up to 4 times, and an item twice. Each item's
  metadata is cached in the data folder for about 7 days (each item's age within 10% of it, so they don't all expire
  at once), so a restart doesn't fetch everything again. An item that couldn't be read is asked for last by the next
  read, and one that goes on failing is put off for 2 days, then 4, then 7. Wikidata gets 10 seconds, and after three
  failures in a row isn't asked for 4 minutes: the shows it would have named wait for the next read.
- **The first read** lists what it finds every 20 seconds, so the first movies are there within a minute. Its page and its
  health say how far it has got ("Finding movies. 1,200 of 5,000 checked."). A later read lists its new titles at its end.
- A read stops once it has `MAX_TITLES` films, or has looked at `MAX_CANDIDATES` rows of the query.
- When a film's stream comes, goes or gets a new version (its file's checksum changes), it sends Couchdog a
  `playable_changed` event.
- If the Archive can't be reached, or a read fails any other way, it keeps offering what it read last, and its health
  says so. What a read found before the Archive cut it off is listed too, and the next read goes on from there (within
  `REFRESH_HOURS`, and not after a restart). Six failures in a row end a read, whether the Archive doesn't answer or
  answers that it's in trouble, and so does half an hour of waiting in all. A search that ends
  early and would drop more than a fifth of the films listed is taken for a short answer, not for films gone, and
  counts as a failed read. A background job that fails is logged, shown in health, and goes on.

## Configuration

Environment variables, all optional:

| Variable | Default | What it is |
|---|---|---|
| `PORT` | `8810` | The port it serves on: a connector's default for plain HTTP (8811 is for HTTPS). |
| `ANNOUNCE` | in a container | Announce it by mDNS (`_couchdog-source._tcp`): unset, only when it runs in a container; `on` or `off` to say. |
| `HOST` | `0.0.0.0` | The address it listens on. |
| `COUCHDOG_ADDRESSES` | none | Couchdog addresses a pairing may name wherever it came from, apart by commas: each whole, a scheme, host and port (`http://192.0.2.10:8787`), never a host on any port. For address translation (a container's published port, a rootless container's forwarding) and pairing from another machine than Couchdog's. See "Pairing" below. |
| `BEHIND_FORWARDING` | in a container, its default gateways | Whether a request comes through port forwarding or a proxy, so where it came from says nothing of who sent it: `on` for every request, `off` for none. Unset, a request from one of the container's default gateways, IPv4 or IPv6, does (a published port or a rootless container's forwarding), and nothing does outside a container. Such a pairing is taken only for an address `COUCHDOG_ADDRESSES` names. **Behind a reverse proxy, or any other forwarder that isn't the container's gateway, set it to `on`** (see "Behind a reverse proxy" below). |
| `DATA_DIR` | `./data` | Its data folder: its instance, pairings, title ids, the last catalogue and the metadata cache. |
| `ARCHIVE_QUERY` | `collection:feature_films AND mediatype:movies` | The Archive search the catalogue is read from. |
| `ARCHIVE_SORT` | `downloads desc` | The order rows come in; empty for the Archive's own. |
| `MAX_TITLES` | `500` | At most this many films. |
| `MAX_CANDIDATES` | `5000` | At most this many rows of the query looked at in one read. |
| `REFRESH_HOURS` | `24` | How often the catalogue is read again. |
| `METADATA_MAX_AGE_DAYS` | `7` | How long an item's cached metadata is used. |
| `MIN_MINUTES` | `40` | A film is at least this long, unless its item's runtime says it's shorter. |
| `IMDB_FROM_DESCRIPTION` | `true` | Take a single IMDb title link in an item's description as its id; `false` to turn it off. |
| `ARCHIVE_TV_QUERY` | `collection:classic_tv AND mediatype:movies` | The Archive search the shows are read from. |
| `MAX_SHOWS` | `100` | At most this many shows. |
| `MAX_SHOW_CANDIDATES` | `5000` | At most this many rows of the TV query looked at in one read. |
| `MIN_EPISODE_MINUTES` | `5` | An episode's file is at least this long, whatever the show's typical length. |
| `RELEASE_CHECK` | `on` | Read its own releases once a day, and update itself at night while it isn't paired ("Updating it"); `off` to turn both off. Always off when hosted. |
| `CATALOGUE` | `all` | `checked` to list only the items in the hand-checked list: see "The checked list" above. |
| `PICTURES_BASE` | `https://archive.couchdog.tv/pictures` | Where the titles' pictures are said to be ("What it says of its titles"): an address Couchdog's apps reach from anywhere. `off` to give none, so no app loads any from there. |
| `HOSTED` | `off` | `on` to run it for anyone on the internet: see "Hosted" below. |

A value it can't use (not a number, or out of range: `REFRESH_HOURS` and `MAX_TITLES` at least 1, say) stops it at
startup with a message naming the setting.

The data folder keeps:

- `instance`: the connector's instance id, made at its first start and kept for good.
- `pairings.json`: its pairings, their tokens, their events (7 days of them) and the ids last listed, readable by its
  owner alone where the OS allows (POSIX permissions `rw-------`, or on Windows an ACL naming only the owner).
- `ids.json`: each film's id, by IMDb id. Ids are never used again, even for a film that went.
- `show-ids.json`, `episode-ids.json`: each show's id by IMDb id, and each episode's by IMDb id, season and number.
- `shows-catalogue.json`, `shows-left-out.json`, `wikidata/` and `shows.json` (optional): the shows read, what was left
  out and why, Wikidata's cached answers, and your own additions to the curated list.
- `failing.json`, `shows-failing.json`: the items that couldn't be read, and until when each is put off.
- `checked.json` (optional): your own additions to the checked list, read with `CATALOGUE=checked`.
- `catalogue.json`, `left-out.json` and `metadata/`: what it read, what it left out and why, and the metadata cache
  (one file per item, named by a hash of its identifier).
- `begun.json`: when what's still going on began (a list that was lost, a problem), so a restart doesn't count it afresh.
- `launcher/` (in its container, on a Mac and on Windows): the versions it updated itself to, each kept as its signed bundle, and
  the update it's getting or holds ready ("Updating it").

Each file is flushed to the disk before it replaces the old one. What can be rebuilt is: a damaged `catalogue.json`,
`left-out.json`, `begun.json` or cache entry, even one that is no longer text, is logged and started afresh. If a Couchdog is paired, `pairings.json`
still has what was listed: until a read has found as much again, or two in a row have got to the end with the same and
nothing refused, or one has got to the end three days or more after the loss, the lists answer `503` (`not_ready`), so Couchdog keeps the titles it knows. If the ids are lost too, new ones start
far past the old, so an id never comes to mean another title. What can't stops it at startup, saying which file and
why: a damaged `pairings.json` (its tokens can't be made again: restore it, or remove it and pair again), a damaged
`ids.json`, `show-ids.json` or `episode-ids.json`, a catalogue without its ids files (its titles would get new ids),
or a `shows.json` or `checked.json` entry that isn't right.

## Running it from source

For working on it, with Java 21 or later:

```bash
./gradlew run                       # or: ./gradlew installDist && build/install/couchdog-archive/bin/couchdog-archive
MAX_TITLES=20 ./gradlew run         # a small catalogue, to try it
./gradlew test
```

With Docker:

```bash
docker build -t couchdog-archive --build-arg ARCHIVE_CODE=$(git rev-list --count HEAD) .
# Sharing Couchdog's container's network (here called couchdog): found by Couchdog at localhost:8810.
docker run -d --name couchdog-archive --network container:couchdog -v couchdog-archive:/data couchdog-archive
docker logs couchdog-archive        # the pairing code is in the log
```

The conformance kit, at the revision it speaks (it builds the kit, starts the connector with a small catalogue read
from the Archive, and runs the kit against it; the report is left in `build/conformance/`):

```bash
scripts/conformance.sh
```

It reads the live Archive: a run that stops saying it couldn't read the Internet Archive (or waited over 5 minutes for
its first reads) is the Archive being slow or unreachable, not the connector failing a check.

Recreate it whenever Couchdog's container is recreated (`docker rm -f couchdog-archive`, then the `docker run` again),
as in "With Docker Compose" above. On a network of its own beside Couchdog (`--network <couchdog's network>`) it works
too, typed by its address (`http://couchdog-archive:8810`), but isn't found.

**Don't publish its port on every interface** (`-p 8810:8810`) of a machine the internet reaches: publish it on the
LAN address alone (`-p 192.0.2.20:8810:8810`), as "With Docker Compose" above says. It speaks plain HTTP, meant for the
same machine, the containers' own network, the home network's page or a tailnet, never the internet.

The Mac package (`mac/`), on Linux or a Mac, and what tries it on a Mac with someone signed in, which installs it in a home
folder of its own, updates it, breaks it and uninstalls it:

```bash
./gradlew bundleDir && mac/build-package.sh
mac/install-test.sh build/couchdog-archive-mac-arm64-0.1.0.tar.gz
```

Windows' Setup (`windows/`), on Windows with [Inno Setup 7](https://jrsoftware.org/isinfo.php), in PowerShell:

```powershell
.\gradlew.bat bundleDir; windows\build-installer.ps1
```

`windows\install-test.ps1` tries it: it installs, moves and removes, so only on a PC nobody uses. Each pull request's
checks do, a PC for each scenario.

## Pairing it with Couchdog

### Found on your network

Today's Couchdog finds connectors **by knocking**: at the protocol's default ports (8789 and 8790, 8810 and 8811) on its
own machine and its own addresses, and it offers plain HTTP only there. So it finds this connector natively on the same
machine, or in a container sharing Couchdog's network (see "Where it runs" above). Anywhere else, type the connector's
address.

The connector also **announces itself** by mDNS/DNS-SD, as the spec's "Finding connectors" allows: `_couchdog-source._tcp`
at its port, with TXT `name=Internet Archive` and `tls=0`. That's for finders that follow the spec more widely; today's
Couchdog doesn't need it. It announces by default only in a container (`/.dockerenv`, `/run/.containerenv`, or the
`container` variable), where multicast stays on the container's network. On bare metal it would tell the whole LAN of
a plain-HTTP pairing endpoint, so there it stays quiet unless `ANNOUNCE=on`, and never announces on a container bridge
(docker0, br-*, virbr*, cni-*, podman*). It announces only on the private addresses it listens on (none with
`HOST=127.0.0.1`), says goodbye when it stops, and if it can't announce, says so once in its log and carries on.

### Pairing

1. Start it. Its log shows a **pairing code** (6 digits, good for 10 minutes), and so does its **pairing page** at
   `/` (`http://localhost:8810/` on its own machine): the code that's good now, large, with a button that copies it, and a
   fresh one by itself when it changes. The page is for the household: it's shown to this machine, a private network (`10.0.0.0/8`,
   `172.16.0.0/12`, `192.168.0.0/16`, link-local, IPv6 unique local) and a tailnet (`100.64.0.0/10`, and Tailscale's
   IPv6 range); anyone else gets `403` and a page saying where the code is. It's plain HTTP, so it has no certificate
   check to show. Its handshake says where it is (`"pairing": {"page": "/", "said": "Open Internet Archive's page and
   enter the code it shows."}`), so Couchdog can link it.
2. In Couchdog's **Sources** screen, as whoever set Couchdog up: where Couchdog finds it (on its own machine, or
   sharing its network), it's offered as "Internet Archive"; otherwise add it by its address. Enter the code, and give
   the address the connector reaches Couchdog at (`http://localhost:8787` when they share a machine or a network).

   Without the screen, it's two calls to Couchdog's server, with that person's sign-in token (`$TOKEN`) and Couchdog's
   address (`$COUCHDOG`, such as `http://localhost:8787`), here for the connector sharing Couchdog's network:

   ```bash
   # What answers at the connector's address, as Couchdog sees it:
   curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -d '{"address": "http://localhost:8810"}' "$COUCHDOG/sources/connectors/check"
   # Pair, with the code from its log, and the address the connector reaches Couchdog at:
   curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -d '{"address": "http://localhost:8810", "code": "123456", "couchdogAddress": "http://localhost:8787"}' "$COUCHDOG/sources/connectors"
   ```

   Its movies show in Couchdog as it finds them, the first within a minute and the rest over the next few; its shows take
   longer. Each page says "Streams from Internet Archive" with the title's credit.
3. Couchdog pairs (`POST /couchdog/pair`, a body of at most 64 KB, as with every request); the connector answers a token, an event stream for `films`, and no root
   folders (a stream source has no files). A connector can be paired with several Couchdogs; pairing again from the
   same one replaces its old pairing.

**Events go back only to the Couchdog that paired** (§5). The pairing's `couchdog.address` must name the address the
pairing request came from, or a name that resolves to it; a request from the connector's own machine may name any of
that machine's addresses (`localhost` when they share a machine or a network). An IPv4-mapped IPv6 address counts as
its IPv4 address. Events then go to the address that was checked, never to the name looked up again. Anything else is
refused as `bad_request`, saying what was named, where the request came from and what `COUCHDOG_ADDRESSES` allows; the
refusal neither uses the code nor counts against it. Where an address is translated on the way (a published port, a
rootless container's forwarding), or Couchdog pairs from another machine than the one it names, list Couchdog's
address in `COUCHDOG_ADDRESSES`, whole: `COUCHDOG_ADDRESSES=http://192.0.2.10:8787`. A pairing made before this rule
keeps its address.

Where a request came from is only worth something when nothing stands between it and the connector. The connector
notices forwarding by itself only in a container, from its default gateways (IPv4 and IPv6). **Behind a reverse proxy,
or any other forwarder, set `BEHIND_FORWARDING=on`** (next section).

### Behind a reverse proxy

A reverse proxy in front of the connector (nginx or Caddy on its machine forwarding to `127.0.0.1:8810`, or a Traefik
or Caddy container beside it) makes every request come from the proxy: from loopback, or from the proxy container's
address. Left as it is, a pairing through the proxy could then name any port on this machine, or on the proxy's, and
the connector would send its events there. So behind a proxy:

1. Set `BEHIND_FORWARDING=on`. Then no request's own address is taken: a pairing must name an address the next
   setting lists.
2. List Couchdog's address, whole, in `COUCHDOG_ADDRESSES`, as the connector reaches it:
   `COUCHDOG_ADDRESSES=http://192.0.2.10:8787`.

```bash
BEHIND_FORWARDING=on COUCHDOG_ADDRESSES=http://192.0.2.10:8787 build/install/couchdog-archive/bin/couchdog-archive
```

**The pairing page then shows the code to whoever reaches it through the proxy**, since every request looks like the
proxy's own. Make the proxy reachable only from the household's network (its LAN address or a tailnet, never the
internet). Even so, a pairing can only send events to the addresses `COUCHDOG_ADDRESSES` names.

**Plain HTTP only, for now**: run it on the same machine as Couchdog, sharing its network, on their containers' own
network, or over a tailnet, as the spec allows. HTTPS with a certificate of its own (and its check shown beside the code) is to come; it
already pins Couchdog's certificate when Couchdog's address is HTTPS. Nothing here is meant to be reachable from the
internet, except a connector run hosted (next section).

### Hosted

With `HOSTED=on`, one connector at a public address serves any household's Couchdog: Couchdog reads its events (its
handshake says `"events": "read"`, revision 6), so it sends none and checks no pairing's address. It needs a Couchdog
that speaks revision 6. What changes:

- **Its page is for anyone, and each visitor gets a code of their own**: good for 10 minutes and used once. A cookie
  keeps it for the visit, so the page can reload without making a new one. Nothing shows how many Couchdogs are paired.
  The code is never in the log.
- **A code for the Couchdog that asks** (revision 8): its handshake's `pairing` says `"on_request": true`, and `POST
  /couchdog/pair/code` (`{"revision": 8}`) gives the Couchdog that asks a code of its own, as a visit to the page does,
  so Couchdog's setup adds the Internet Archive in one click. It gives nobody more than the page: anyone may visit it,
  and every pairing is served alike. Only a request of JSON is answered (`bad_request` otherwise), which a page on
  another site can't send without the browser asking first, and nothing here answers that (no CORS); a request a
  browser marks as a page's (`Origin`, `Sec-Fetch-Site`, `Sec-Fetch-Mode`) is refused too, so a proxy in front that
  adds CORS can't undo it. So no web page takes a visitor's codes through this route. Each code asked for counts
  against the address as a visit does, under the same limits.
- **The page makes a code only for a visit**: a top-level navigation (`Sec-Fetch-Dest: document`, `Sec-Fetch-Mode:
  navigate`), or a request without those headers (an older browser, curl). Loaded by another site as an image, a frame
  or a script, it makes none, and it can't be framed (`Content-Security-Policy: frame-ancestors 'none'`,
  `X-Frame-Options: DENY`), so no other site can spend a visitor's codes, which their Couchdog may share an address
  with. The page's own script asks for it again every few seconds, marked `X-Page-Update`: it's given the code its
  visit already has, or told that code no longer works, never a new one. A request so marked from another site gets
  nothing.
- **Limits**, all in `Pairings`, counted by network: an IPv6 address's /64 (what one household or server is given),
  an IPv4 address itself. Each is counted again for the wider network one party is given (an IPv6 /48, an IPv4 /24),
  which may have five times as many:
  - a network is given at most 10 codes an hour (`429` after that), which covers a visitor who reloads the page
    without cookies;
  - at most 20 wrong codes an hour from a network, as the spec says (`too_many`);
  - at most 20 pairings held by one network, so a few can't fill the cap below. Each pairing keeps a salted hash of
    its network for this, never the address;
  - at most 10,000 networks counted at once, so the counts' memory stays bounded: past that, the oldest network seen
    is let go, never a new one refused;
  - at most 1,000 codes waiting to be used at once, so a random guess finds one at most once in 1,000;
  - at most 2,000 pairings, because `pairings.json` holds every pairing's 7 days of events and is written whole
    whenever an event is;
  - a pairing no call has used for 30 days is forgotten. A Couchdog reads its events every minute or two, so 30 days
    of silence means it's gone without unpairing, and the time also covers a server left off for a holiday. It can
    pair again from the page.
- **Households are kept apart**: each pairing has its own token, streams and test events, and a token reads only its
  own pairing's. Plays look the file up at the Archive 8 at a time, each pairing one at a time and each
  wider network 2 at a time (`503 not_ready` for a second meanwhile), so no household or party holds everyone's. A pairing has at most 4 test events an hour (Couchdog asks for one as it
  pairs), saved within a minute. Pairing again never ends an earlier pairing, even with the same instance id, so nobody can end another
  household's pairing by naming its instance. An unused one is let go after 30 days.
- **No play log**: a play asks only for the file's address at the Internet Archive, and Couchdog's player fetches the
  film from the Archive itself. Nothing a play asks for is logged or kept, including a failed request's path. A play
  that finds a file gone writes no event either: the next read of the catalogue finds it. The page says so.
- **No log of its pictures either**: Couchdog's apps load them from here, whichever connector named them, so it sees
  their addresses and which pictures they load, and writes neither down. They aren't counted in the limits.
- **Only a Couchdog that speaks revision 6 is paired** (`bad_request` otherwise), as the spec has an open connector
  do, and nothing is ever sent on a pairing it made.
- **It doesn't update itself**: no household's Couchdog may restart it for everyone. Whoever runs it updates it.

**Behind a TLS-terminating reverse proxy**, which is how it's meant to run: the proxy serves the public `https` name
with a certificate a public authority issued for it, and forwards to the connector's plain HTTP port. Set
`BEHIND_FORWARDING=on`, and have the proxy send `X-Forwarded-For` and `X-Forwarded-Proto` (nginx: `proxy_set_header
X-Forwarded-For $proxy_add_x_forwarded_for; proxy_set_header X-Forwarded-Proto $scheme;`, Caddy does both by itself).
The visitor's address is the last `X-Forwarded-For` entry, the one the proxy added, and the page's cookie is `Secure`
when the visitor came over https (`X-Forwarded-Proto`). Those headers are believed only from a connection from this
machine or a private network, where the proxy is: anyone reaching the port itself is counted by their own address.
Even so, reach the connector's port only through the proxy (`HOST=127.0.0.1`, or a container port published on
loopback alone). Without `BEHIND_FORWARDING=on`, every request is the proxy's, and the limits then count all visitors
together. The handshake's `pairing` is the path `/`, on whatever address Couchdog
calls, so Couchdog links the public page. Couchdog checks such a connector by its name (revision 6), with no
certificate to confirm.

```bash
HOSTED=on BEHIND_FORWARDING=on HOST=127.0.0.1 build/install/couchdog-archive/bin/couchdog-archive
```

## What it answers

| Call | Answer |
|---|---|
| `GET /` | Its pairing page, for the household (`403` to anyone else); hosted, each visitor's own code (`429` or `503` when it can't give one). |
| `GET /couchdog/source` | The handshake, with `pairing` (revision 5) and `update`: `updates_itself` in its container, on a Mac and on Windows, `reports` run from source; hosted, `"events": "read"` (revision 6) and no `update`. |
| `GET /couchdog/v1/update`, `POST /couchdog/v1/update` | Its own update (§9), for any pairing's token: where it stands; asked, `202` while it switches to an update it holds ready, `409` otherwise (with `download` while it's getting one). |
| `GET /health` | `{"app": "couchdog-archive", "versionCode": <n>}`: the launcher's health check. |
| `GET /icon.png` | Its icon, for its pages. |
| `GET /pictures` | A page with each picture's credit, licence, source and what was changed. |
| `GET /pictures/{name}` | A title's picture, to anyone, without a pairing. |
| `POST /couchdog/pair`, `DELETE /couchdog/pair` | Pairing and unpairing (§5). |
| `POST /couchdog/pair/code` | Hosted, a code for the Couchdog that asks (§5, revision 8): `{code, until}`, only to a body of JSON with `revision` 8 or later (`bad_request` otherwise), counted as a visit (`too_many`, `not_ready`). Run for a household, `404`: its code is on its page. |
| `GET titles`, `titles/{id}`, `titles?ids=` | Its films or shows, in pages in id order; found by `imdb`, `tmdb` or (shows) `tvdb`. A show's `hasFile` is true when any episode is playable, and its and each season's `files` count playable episodes. |
| `GET titles/{id}/episodes`, `episodes/{id}/show` | A show's episodes, each with its `playable`; the show an episode is in. |
| A film's or an episode's `playable` | `{version, lengthMs, credit, licence}`: revision 3's `credit` and `licence` are the same words its `Play` gives, so a title's page can show them without a Play. A change to the credit or licence alone, with the same file, sends `playable_changed` too. |
| `GET titles/{id}/play`, `episodes/{id}/play` | A film's or an episode's `Play`: `{url, form: "file", version, lengthMs, sizeBytes, credit, licence}`, an https archive.org address (it redirects to the server holding the file). No `expiresIn`: the Archive's addresses don't expire. |
| `GET health` | `fine`, `problems` (the Archive can't be read) or `cannot_tell` (the first read hasn't finished; what it has found so far is offered meanwhile). While it can't tell, `said` says how far that read has got ("Finding shows. 3,300 of 5,000 checked."). With a catalogue already there, a later read leaves it `fine`. |
| `GET upcoming` | Nothing. |
| `GET events`, `POST events/test` | Its event stream (`playable_changed`, naming a show's episodes when only some changed; `test`), 7 days kept, delivered to Couchdog and sent again until taken; hosted, read by Couchdog. Past what's kept, `410 gone` with `from`, the earliest still kept (revision 6). |
| `POST get`, `POST stop`, `GET disk`, `GET imports`, `GET titles/{id}/files`, every piece but `reads_ahead` | `unsupported`: a stream source brings nothing into the library. |
| A film's episodes, a show's play | `not_found`. |

## Licence

MIT (see `LICENSE`). The Java in the Mac package is [Eclipse Temurin](https://adoptium.net)'s, under the GPL with the
Classpath Exception, with its licences in `program/java/Contents/Home/legal`; so is the one in Windows' Setup, with its in
`runtime\legal`. The connector's pairing, events and
idempotency follow the conformance kit's fake connector in `couchdog-tv/couchdog-source-protocol` (MIT). The films it offers are each under their own licence, which every stream
names. `windows/pictures/` and `src/main/resources/icon.png` aren't MIT: they're Couchdog's own name and dog. The pictures in `src/main/resources/pictures/` aren't MIT either: each is under its own licence, with its credit, in
`described.json` and at `GET /pictures`.
