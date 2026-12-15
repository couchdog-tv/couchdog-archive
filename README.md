# couchdog-archive

A connector for [Couchdog](https://couchdog.tv): a small server that speaks Couchdog's source protocol and offers
public-domain and Creative Commons films from the [Internet Archive](https://archive.org) as **streams**, which
Couchdog's own player plays straight from the Archive. Nothing is downloaded into the library, and there's no DRM and
no account.

It speaks protocol 1, revision 2 (streams, §6.7 of the spec: a title's `playable`, `GET titles/{id}/play`, the
`playable_changed` event), with one source:

```json
{"key": "films", "kind": "movie", "name": "Films", "speed": "right_away", "gives": "stream", "pieces": ["reads_ahead"]}
```

Films only for now; TV (the Archive's `classic_tv`) can come where episodes can be numbered with confidence.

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
them.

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
(`credit`: the film, its creator, its licence and the item's page) and the licence's address.

## How it reads the Archive

- The catalogue comes from the scrape API (`/services/search/v1/scrape`, paged by cursor) over the configured query,
  most-downloaded first, then each candidate's `/metadata/<identifier>`. Items whose search row has no shareable
  licence aren't read any further.
- It reads at start and then every 24 hours, gently: at most two requests to the Archive at a time (plays have their
  own), backing off when the Archive answers 429 or 503 (as its `Retry-After` says), and a User-Agent naming the
  connector and this repository. Each item's metadata is cached in the data folder for about 7 days (each item's age
  within 10% of it, so they don't all expire at once), so a restart doesn't fetch everything again.
- A read stops once it has `MAX_TITLES` films, or has looked at `MAX_CANDIDATES` rows of the query.
- When a film's stream comes, goes or gets a new version (its file's checksum changes), it sends Couchdog a
  `playable_changed` event.
- If the Archive can't be reached, or a read fails any other way, it keeps offering what it read last, and its health
  says so. A search that ends early and would drop more than a fifth of the films listed is taken for a short answer,
  not for films gone, and counts as a failed read. A background job that fails is logged, shown in health, and goes on.

## Configuration

Environment variables, all optional:

| Variable | Default | What it is |
|---|---|---|
| `PORT` | `8790` | The port it serves on. |
| `HOST` | `0.0.0.0` | The address it listens on. |
| `DATA_DIR` | `./data` | Its data folder: its instance, pairings, title ids, the last catalogue and the metadata cache. |
| `ARCHIVE_QUERY` | `collection:feature_films AND mediatype:movies` | The Archive search the catalogue is read from. |
| `ARCHIVE_SORT` | `downloads desc` | The order rows come in; empty for the Archive's own. |
| `MAX_TITLES` | `500` | At most this many films. |
| `MAX_CANDIDATES` | `5000` | At most this many rows of the query looked at in one read. |
| `REFRESH_HOURS` | `24` | How often the catalogue is read again. |
| `METADATA_MAX_AGE_DAYS` | `7` | How long an item's cached metadata is used. |
| `MIN_MINUTES` | `40` | A film is at least this long, unless its item's runtime says it's shorter. |
| `IMDB_FROM_DESCRIPTION` | `true` | Take a single IMDb title link in an item's description as its id; `false` to turn it off. |

A value it can't use (not a number, or out of range: `REFRESH_HOURS` and `MAX_TITLES` at least 1, say) stops it at
startup with a message naming the setting.

The data folder keeps:

- `instance`: the connector's instance id, made at its first start and kept for good.
- `pairings.json`: its pairings, their tokens and their events (7 days of them), readable by its owner alone where the
  OS allows (POSIX permissions `rw-------`, or on Windows an ACL naming only the owner).
- `ids.json`: each film's id, by IMDb id. Ids are never used again, even for a film that went.
- `catalogue.json`, `left-out.json` and `metadata/`: what it read, what it left out and why, and the metadata cache
  (one file per item, named by a hash of its identifier).

Each file is flushed to the disk before it replaces the old one. What can be rebuilt is: a damaged `catalogue.json`,
`left-out.json` or cache entry is logged and read afresh from the Archive. What can't stops it at startup, saying
which file and why: a damaged `pairings.json` (its tokens can't be made again: restore it, or remove it and pair again),
a damaged `ids.json`, or `catalogue.json` without `ids.json` (its films would get new ids).

## Running it

With Java 21 or later:

```bash
./gradlew run                       # or: ./gradlew installDist && build/install/couchdog-archive/bin/couchdog-archive
MAX_TITLES=20 ./gradlew run         # a small catalogue, to try it
./gradlew test
```

With Docker:

```bash
docker build -t couchdog-archive .
# Published on this machine only: Couchdog on the same machine reaches it at http://localhost:8790.
docker run -d --name couchdog-archive -p 127.0.0.1:8790:8790 -v couchdog-archive:/data couchdog-archive
docker logs couchdog-archive        # the pairing code is in the log

# Or not published at all, on a Docker network Couchdog's container shares: Couchdog reaches it at
# http://couchdog-archive:8790.
docker network create couchdog
docker run -d --name couchdog-archive --network couchdog -v couchdog-archive:/data couchdog-archive
```

**Don't publish its port on every interface** (`-p 8790:8790`). Anyone who can reach it while a code is good can pair,
and a pairing tells the connector where to send events. It speaks plain HTTP and is meant for the same machine, the
containers' own network or a tailnet, never a LAN or the internet.

## Pairing it with Couchdog

1. Start it. Its log shows a **pairing code** (6 digits, good for 10 minutes), and so does its own page at
   `http://<host>:8790/`, which always shows a fresh one, but only when it's asked from this machine or a private
   network (loopback, 10/8, 172.16/12, 192.168/16, link-local, IPv6 unique local, or a tailnet's 100.64/10).
2. In Couchdog, add a source with the connector's address (`http://<host>:8790`) and the code.
3. Couchdog pairs (`POST /couchdog/pair`, a body of at most 64 KB, as with every request); the connector answers a token, an event stream for `films`, and no root
   folders (a stream source has no files). A connector can be paired with several Couchdogs; pairing again from the
   same one replaces its old pairing.

**Plain HTTP only, for now**: run it on the same machine as Couchdog, on their containers' own network, or over a
tailnet, as the spec allows. HTTPS with a certificate of its own (and its check shown beside the code) is to come; it
already pins Couchdog's certificate when Couchdog's address is HTTPS. Nothing here is meant to be reachable from the
internet.

## What it answers

| Call | Answer |
|---|---|
| `GET /couchdog/source` | The handshake. |
| `POST /couchdog/pair`, `DELETE /couchdog/pair` | Pairing and unpairing (§5). |
| `GET titles`, `titles/{id}`, `titles?ids=` | Its films, in pages in id order; found by `imdb` or `tmdb`. |
| `GET titles/{id}/play` | The `Play`: `{url, form: "file", version, lengthMs, sizeBytes, credit, licence}`, an https archive.org address (it redirects to the server holding the file). No `expiresIn`: the Archive's addresses don't expire. |
| `GET health` | `fine`, `problems` (the Archive can't be read) or `cannot_tell` (before the first read). |
| `GET upcoming` | Nothing. |
| `GET events`, `POST events/test` | Its event stream (`playable_changed`, `test`), 7 days kept, delivered to Couchdog and sent again until taken. |
| `POST get`, `POST stop`, `GET disk`, `GET imports`, `GET titles/{id}/files`, every piece but `reads_ahead` | `unsupported`: a stream source brings nothing into the library. |
| Episodes | `not_found`: films only. |

## Licence

MIT (see `LICENSE`). Its pairing, events and idempotency follow the conformance kit's fake connector in
`jacobtabak/couchdog-source-protocol` (MIT). The films it offers are each under their own licence, which every stream
names.
