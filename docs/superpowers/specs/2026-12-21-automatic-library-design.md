# Automatic Library, Trending, and Movies & Series settings headers

Date: 21 Dec 2026. For 1.3.0, tonight.

## Why

Big provider libraries are sorted by service (Netflix Movies, Amazon Kids), not by what you feel like watching. The user wants
Movies and Series to sort themselves by genre (like the automatic guide does for channels) and to show what's popular right
now, without putting any extra load on the provider (one connection, and its lists carry no genre).

## Goals

- **Automatic Library:** genre categories (Horror, Action, Comedy…) in Movies and in Series, filled by themselves.
- **All Playlists** switch for it, on by default: the genres gather titles from every playlist in use.
- **Trending:** this week's trending films (or series) that the library has, in TMDB's order.
- **Settings › Movies & Series** gets sub-headers and a sensible order.

## Non-goals and anti-goals

- No request to the provider (or Plex/Jellyfin servers) for genres. Ever. Anti-goal: anything that loops over the
  provider's detail call.
- No genre guessing from titles or category names beyond what TMDB and the sources already say.
- Not a recommendation engine; no per-user history.

## Constraints

- Everything here needs the user's own TMDB key (Settings › Movies & Series › TMDB Ratings). Without a key the switches
  show "Needs a TMDB key" and the categories don't appear.
- TMDB: about 50 requests a second allowed; we stay at about 4 a second, back off on 429, stop on 401.
- Libraries can be huge (Plex here: ~95,000 films). Work runs in the background, is cached for good, and only new titles
  are looked up afterwards.
- 14 languages: genre names come from TMDB in the app's language (`/3/genre/{movie|tv}/list?language=xx`), so no new
  translated strings for genres. New setting labels need translating (13 languages; a cheaper agent may do the wording).

## Approaches

1. **TMDB genre lists only** (discover by genre, popular first, ~100 requests): quick, but only well-known titles.
2. **TMDB per-title lookup only** (the search the poster tags already do, keeping its genres): nearly every title, but
   the first pass over a big library takes hours.
3. **Both (chosen by the user):** genre lists fill the categories within minutes; the per-title pass completes them over
   the first night. Titles whose source already gives genres (Plex/Jellyfin lists, Xtream series lists) use those names,
   mapped to TMDB's genre ids by English name, without a lookup.

## Design

### Data

- New table `tmdb_title` (DB 34 → 35, plain add-table migration):
  `key` ("MOVIE|title|year", same normalisation as `tmdb_score`: `subtitleQuery(name)` lowercased, year from the name or
  the item), `genres` (comma-separated TMDB genre ids, "" = looked up, none), `popularity` (Double), `fetchedAt`.
  Filled by both the genre lists and the per-title pass. Kept for good (no expiry); a title not found is stored with
  `genres = ""` so it isn't asked again.
- The existing per-title score lookup (`TmdbRatings.score`) also writes `tmdb_title` from the same search answer
  (`genre_ids`, `popularity`), so poster tags fill the library for free.
- Trending: the last fetched list (keys in order) and its time in the settings DataStore (or a small table); refreshed when
  older than 6 hours and the Movies/Series tab opens.

### Background work (`AutoLibrary`, app-scoped, in the container)

Runs while the app is open, when Automatic Library is on and a key is set:
1. Genre lists, once a day per kind: for each TMDB genre, `/3/discover/{movie|tv}?with_genres=G&sort_by=popularity.desc`,
   pages 1–5. Store each result in `tmdb_title`.
2. Per-title pass: titles of the playlists in use whose key isn't in `tmdb_title` and whose own genre text doesn't map,
   newest first, ~4 a second. Pauses on 429 for a minute; stops for the session on 401. A media server's title with genre
   text is mapped by name and not looked up.

### Categories (`VodViewModel.categories`)

- **Trending** (id −4), after Continue Watching and Recently Added: library titles matching the trending keys, in
  TMDB's order, once per title. Shown when the switch is on, a key is set, and at least one title matches.
- **Genre categories** (id −100 − genreId), after Trending, alphabetical by genre name: titles whose key has that genre,
  most popular first (TMDB popularity), once per title, up to 600. A genre with no titles isn't shown.
- Scope: All Playlists on = every playlist in use (`providerRepository.inUse`); off = the active playlist only.
- The key → genres map is loaded into memory and rebuilt when `tmdb_title` or the library changes (debounced), off the
  main thread. The match of library titles to keys is computed in Kotlin from (id, name, year).
- They behave like Recently Added in every theme: rows, rails and grids, and `inCategory` resolves the negative ids.

### Settings › Movies & Series

- **Tabs & Layout:** Show Movies & Series Tabs, Sort By, All as One List.
- **Categories:** Recently Added Category, Trending (default on), Automatic Library (default off), All Playlists
  (default on, shown only when Automatic Library is on).
- **Playing:** Auto-Play Next Episode, External Player.
- **TMDB:** TMDB Ratings ›.
- New settings go into AppSettings, SettingsRepository and backups, like `vodRecentlyAdded`.

## Left to the builder

- Exact page count per genre (start with 5) and the per-title rate (start with 4/s).
- Whether the per-title pass also pauses while a stream plays (default: no; TMDB calls don't touch the provider).
- How the "needs a key" note shows on the rows (follow TMDB Ratings' row).
