# Automatic Library, Trending and Movies & Series Headers Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Genre categories and a Trending category in Movies and Series, filled from TMDB only, plus sub-headers on Settings › Movies & Series.

**Architecture:** A new `tmdb_title` table caches each title's TMDB genres and popularity, keyed like `tmdb_score`. An app-scoped `AutoLibrary` fills it (genre lists daily, then a slow per-title pass) and holds the trending keys. `VodViewModel.categories` adds pseudo-categories (Trending −4, genres −100−id) resolved by `inCategory`, the same way Recently Added (−3) works.

**Tech Stack:** Kotlin, Room (DB 34 → 35, AutoMigration), OkHttp, kotlinx.serialization JSON, Compose; tests with Robolectric + MockWebServer.

**Spec:** `docs/superpowers/specs/2026-12-21-automatic-library-design.md`

## Global Constraints

- No request to the provider or a media server for genres; only `api.themoviedb.org`.
- Per-title pass ≤ 4 requests a second; on HTTP 429 pause 60 s; on 401 stop for the session.
- Genre lists: `/3/discover/{movie|tv}?with_genres=G&sort_by=popularity.desc`, pages 1–5, once a day per kind.
- Trending: `/3/trending/{movie|tv}/week`, pages 1–3, refreshed when older than 6 hours.
- Genre names from `/3/genre/{movie|tv}/list?language=<Locale.getDefault().language>`.
- Key format identical to `TmdbRatings.score`: `"MOVIE|<subtitleQuery(name).lowercase()>|<year or empty>"` (year from `(YYYY)`/`[YYYY]` in the name first).
- A genre category holds at most 600 titles (`GRID_LIMIT`), most popular first, once per title.
- Settings defaults: `vodTrending = true`, `vodAutoLibrary = false`, `vodAutoLibraryAll = true`.
- No Co-Authored-By line in commits.

## Review Focus

- No TMDB key, or a refused key: the switches show the needs-a-key note, no category appears, no request loops. (Task 2 test `refusedKeyStopsThePass`.)
- A title whose name has no year, or tags ("4K-TOP - X (2026)"): must hit the same key as the poster-tag lookup. (Task 1 test `keyMatchesScoreKey`.)
- The same film in two playlists: shows once per genre and in Trending. (Task 3 test `oncePerTitleAcrossPlaylists`.)
- A playlist switched off or the All Playlists switch off: only the active playlist's titles. (Task 3 test `scopeActiveOnly`.)
- A huge library (95k): building the map must stay off the main thread and not block the tab. (Task 3: computed in `Dispatchers.Default`, checked on TV in Task 5.)

---

### Task 1: TMDB title data (table, client calls, key)

**Files:**
- Modify: `app/src/main/java/org/imdtv/iptvtv/data/addons/Tmdb.kt`
- Modify: `app/src/main/java/org/imdtv/iptvtv/data/db/AppDatabase.kt` (version 35, `AutoMigration(from = 34, to = 35)`, entity, `tmdbTitleDao()`), and commit the exported schema `app/schemas/.../35.json`
- Test: `app/src/test/java/org/imdtv/iptvtv/data/addons/TmdbTitlesTest.kt`

**Interfaces:**
- Produces:
  - `@Entity("tmdb_title") data class TmdbTitleEntity(@PrimaryKey val key: String, val genres: String, val popularity: Double, val fetchedAt: Long)` (`genres` = comma-separated ids, `""` = none).
  - `@Dao interface TmdbTitleDao { suspend fun put(rows: List<TmdbTitleEntity>); suspend fun all(): List<TmdbTitleEntity>; suspend fun keys(): List<String>; fun observeCount(): Flow<Int> }`
  - `fun tmdbKey(series: Boolean, name: String, year: Int?): String?` (top-level; null when the cleaned title is blank). `TmdbRatings.score` uses it.
  - `data class TmdbTitle(val key: String, val genres: List<Int>, val popularity: Double)`
  - `TmdbClient.genres(key: String, series: Boolean, language: String): Map<Int, String>`
  - `TmdbClient.discover(key: String, series: Boolean, genre: Int, page: Int): List<TmdbTitle>`
  - `TmdbClient.trending(key: String, series: Boolean, page: Int): List<TmdbTitle>`
  - `TmdbClient.lookup(key: String, series: Boolean, name: String, year: Int?): TmdbTitle?` (first search result; null = no match)
  - Results' keys are built with `tmdbKey` from `title`/`name` and the year of `release_date`/`first_air_date`.

- [ ] **Step 1: Write the failing tests** in `TmdbTitlesTest` (Robolectric + MockWebServer, as `TmdbTest`):
  - `keyMatchesScoreKey`: `tmdbKey(false, "4K-TOP - How to Rob a Bank (2026)", null) == "MOVIE|how to rob a bank|2026"` — confirm the exact cleaned text against `subtitleQuery` and assert the same key the score cache writes for that name.
  - `discoverParsesGenresAndPopularity`: body `{"results":[{"title":"Alien","release_date":"1979-05-25","genre_ids":[27,878],"popularity":55.5}]}` → `[TmdbTitle("MOVIE|alien|1979", [27, 878], 55.5)]`; request path `/3/discover/movie`, `with_genres=27`, `page=2`, `sort_by=popularity.desc`.
  - `trendingSeriesUsesNameAndFirstAirDate`: `/3/trending/tv/week`, `{"results":[{"name":"Severance","first_air_date":"2022-02-18","genre_ids":[18],"popularity":9.0}]}` → key `"SERIES|severance|2022"`.
  - `genresAreLocalised`: `/3/genre/movie/list?language=de` body `{"genres":[{"id":27,"name":"Horror"}]}` → `{27: "Horror"}`.
- [ ] **Step 2: Run** `./gradlew testDebugUnitTest --tests '*TmdbTitlesTest*'` — expect FAIL (unresolved references).
- [ ] **Step 3: Implement** the entity, DAO, `tmdbKey`, client calls in `Tmdb.kt` (reuse the private `get`, which already maps 401/429 to `TmdbRefused`); make `TmdbRatings.score` build its key with `tmdbKey`, and also `put` a `TmdbTitleEntity` from the search answer's `genre_ids`/`popularity` (give `TmdbRatings` a nullable `titles: TmdbTitleDao?` constructor parameter, default null, so `TmdbTest`'s fake keeps compiling). Bump DB to 35.
- [ ] **Step 4: Run** the new tests and `*TmdbTest*` — expect PASS.
- [ ] **Step 5: Commit** `TMDB titles: genres and popularity cached per title (DB 35)`.

### Task 2: AutoLibrary background filler and trending

**Files:**
- Create: `app/src/main/java/org/imdtv/iptvtv/data/addons/AutoLibrary.kt`
- Modify: `app/src/main/java/org/imdtv/iptvtv/AppContainer.kt` (`val autoLibrary by lazy { AutoLibrary(tmdbClient, db, settings, providerRepository, appScope) }` — use the container's existing app scope)
- Modify: `app/src/main/java/org/imdtv/iptvtv/data/db/Daos.kt`: `MovieDao.titles(providerIds: List<Long>): List<TitleRow>` and same on `SeriesDao`, `data class TitleRow(val id: Long, val providerId: Long, val name: String, val year: Int?, val addedAt: Long)`
- Test: `app/src/test/java/org/imdtv/iptvtv/data/addons/AutoLibraryTest.kt`

**Interfaces:**
- Consumes: Task 1.
- Produces:
  - `class AutoLibrary` with `val trending: StateFlow<Map<Kind, List<String>>>` (keys in TMDB order), `val genreNames: StateFlow<Map<Kind, Map<Int, String>>>`, `val version: StateFlow<Int>` (bumped after each batch written), `fun start()` (idempotent; called when the Movies or Series tab opens and from settings changes).
  - `internal suspend fun runOnce(key: String, kinds: List<Kind>, now: Long)` — one full cycle, for tests: genre names → trending (if older than 6 h) → genre lists (if older than a day) → per-title pass over titles of `providerRepository.inUse(active, kind)` whose key isn't in `tmdb_title`, newest `addedAt` first, ≤ 4/s (a `delay(250)` between calls).
  - Times of the last genre-list and trending fetch kept in memory and in the settings DataStore (`tmdb_lists_at_<kind>`, `tmdb_trending_at_<kind>`, trending keys `tmdb_trending_<kind>` as one newline-joined string).
  - Runs only when a key is set and (`vodAutoLibrary` or `vodTrending`); genre lists and the per-title pass only when `vodAutoLibrary`.

- [ ] **Step 1: Write the failing tests** (MockWebServer dispatcher answering by path; in-memory Room DB via `Room.inMemoryDatabaseBuilder`):
  - `fillsGenreListsThenLooksUpTheRest`: library has "Alien (1979)" and "Obscure Film"; discover returns Alien; search for Obscure Film returns `genre_ids [18]` → `tmdb_title` has both keys; no `/3/search` request for Alien.
  - `notFoundIsStoredAndNotAskedAgain`: search returns `{"results":[]}` → row with `genres == ""`; a second `runOnce` makes no search request.
  - `refusedKeyStopsThePass`: every call answers 401 → after `runOnce`, exactly one request was made and nothing is stored.
  - `trendingKeepsTmdbOrder`: trending pages give B then A → `trending.value[Kind.MOVIE] == listOf(keyB, keyA)`.
- [ ] **Step 2: Run** `./gradlew testDebugUnitTest --tests '*AutoLibraryTest*'` — expect FAIL.
- [ ] **Step 3: Implement** `AutoLibrary` and the DAO queries. On `TmdbRefused(BUSY)` wait 60 s and continue; on `REFUSED` stop the cycle. Write rows in batches of 50.
- [ ] **Step 4: Run** the tests — expect PASS.
- [ ] **Step 5: Commit** `Automatic library: TMDB genre lists, per-title pass and trending in the background`.

### Task 3: Categories in Movies and Series

**Files:**
- Create: `app/src/main/java/org/imdtv/iptvtv/ui/vod/AutoCategories.kt` (pure functions)
- Modify: `app/src/main/java/org/imdtv/iptvtv/ui/vod/VodViewModel.kt` (`categories`, `inCategory`, `grid` exclusions, search scope, constants `TRENDING_ID = -4L`, `GENRE_BASE = -100L`)
- Modify: `app/src/main/java/org/imdtv/iptvtv/ui/vod/VodScreens.kt:430` (the lead partition treats ids `< 0` other than playlists as lead, i.e. Trending and genres sit with Continue/Recent)
- Test: `app/src/test/java/org/imdtv/iptvtv/ui/vod/AutoCategoriesTest.kt`

**Interfaces:**
- Consumes: Task 1 `tmdbKey`, `TmdbTitleEntity`; Task 2 `AutoLibrary.trending`, `genreNames`, `version`, `TitleRow`.
- Produces:
  - `fun genreIndex(titles: List<TitleRow>, cache: Map<String, TmdbTitleEntity>, series: Boolean): Map<Int, List<Long>>` — genre id → item ids, most popular first, once per key (the first playlist in `titles` order wins), at most 600 each.
  - `fun trendingIds(titles: List<TitleRow>, trending: List<String>, series: Boolean): List<Long>` — in trending order, once per key.
  - Categories order: Continue Watching, Recently Added, Trending ("Trending" string), then genres alphabetical by localised name, then the playlist's own.

- [ ] **Step 1: Write the failing tests:**
  - `oncePerTitleAcrossPlaylists`: rows (1, p1, "Alien (1979)") and (2, p2, "Alien [1979]"), cache Alien → `[27]` → `genreIndex(...)[27] == listOf(1L)`.
  - `mostPopularFirst`: two horror titles with popularity 5 and 50 → the 50 one first.
  - `scopeActiveOnly`: the view model passes only the active playlist's rows when `vodAutoLibraryAll` is off — test `genreIndex` with p1 rows only returns no p2 ids (scope selection itself checked on TV).
  - `trendingOrderAndMissingTitlesSkipped`: trending [B, X, A], library has A and B → `[idB, idA]`.
- [ ] **Step 2: Run** `./gradlew testDebugUnitTest --tests '*AutoCategoriesTest*'` — expect FAIL.
- [ ] **Step 3: Implement** `AutoCategories.kt`; in `VodViewModel` compute the index with `mapLatest` on `Dispatchers.Default` from `(kind, providers in scope, autoLibrary.version, settings)`, keep it in a `StateFlow<Map<Int, List<Long>>>`, add the categories with counts, resolve `TRENDING_ID` / `GENRE_BASE - id` in `inCategory` via `items(kind, ids.take(limit))`, exclude them from `allOneList` and from category search scope (as `RECENT_ID`). Call `c.autoLibrary.start()` from the view model's init.
- [ ] **Step 4: Run** the tests and the full suite `./gradlew testDebugUnitTest` — expect PASS.
- [ ] **Step 5: Commit** `Movies & Series: Trending and automatic genre categories`.

### Task 4: Settings, headers, backups, strings

**Files:**
- Modify: `app/src/main/java/org/imdtv/iptvtv/data/settings/AppSettings.kt`, `SettingsRepository.kt`, `app/src/main/java/org/imdtv/iptvtv/data/backup/Backup.kt` (three booleans, as `vodRecentlyAdded`)
- Modify: `app/src/main/java/org/imdtv/iptvtv/ui/settings/SettingsScreen.kt` (`SettingsGroup.VOD` block)
- Modify: `app/src/main/res/values/strings_set_b.xml` and the 13 `values-xx/strings_set_b.xml`; `strings_vod.xml` (+13) for `vod_trending`
- Test: extend the existing backup round-trip test (find it with `grep -rl vodRecentlyAdded app/src/test`) with the three fields.

**Interfaces:**
- Produces: `AppSettings.vodTrending`, `vodAutoLibrary`, `vodAutoLibraryAll`; strings `set_h_vod_layout` "Tabs & Layout", `set_h_vod_categories` "Categories", `set_h_vod_playing` "Playing", `set_h_vod_tmdb` "TMDB", `set_b_vod_trending` "Trending" / `_expl` "This week's most popular films and series on TMDB that your playlists have. Needs a TMDB key.", `set_b_auto_library` "Automatic Library" / `_expl` "Sorts movies and series into Horror, Action, Comedy and more, using TMDB. Needs a TMDB key.", `set_b_auto_library_all` "All Playlists" / `_expl` "The genres gather titles from every playlist in use", `set_b_needs_tmdb_key` "Needs a TMDB key: Settings › Movies & Series › TMDB Ratings", `vod_trending` "Trending".

- [ ] **Step 1: Write the failing test** assertion in the backup round-trip test for the three fields (non-default values survive).
- [ ] **Step 2: Run** it — expect FAIL.
- [ ] **Step 3: Implement** settings plumbing and the page: `SettingsHeading(R.string.set_h_vod_layout, top = false)` then the rows in the spec's order. Trending and Automatic Library rows use their `_expl`, replaced by `set_b_needs_tmdb_key` when `s.tmdbKey` is blank; All Playlists shows only when Automatic Library is on. Turning either switch on calls `autoLibrary.start()`. Translations: 13 languages for the new strings (cheaper agent allowed for wording only).
- [ ] **Step 4: Run** the full suite — expect PASS; validate all strings XML parse.
- [ ] **Step 5: Commit** `Settings › Movies & Series: sub-headers; Trending, Automatic Library and All Playlists switches`.

### Task 5: TV check and release

- [ ] **Step 1:** `./gradlew assembleTvTest`, `adb -s <tv-ip>:<port> install -r app/build/outputs/apk/tvTest/app-tvTest.apk`; on the Chromecast (iptv-org playlist active, DNS block for any launch that might land on Playlist 1): turn on Automatic Library; within a few minutes Movies shows Trending and genre categories with posters; Series too; the tab stays responsive (no jank while the index builds); logcat shows only `api.themoviedb.org` requests from the filler (`IptvTmdb` tag, no URLs or key logged).
- [ ] **Step 2:** All Playlists off → genres shrink to the active playlist; on again. Key blank (test app only) → needs-a-key note, no categories.
- [ ] **Step 3:** Release notes lines for the three features; `assembleRelease`, smoke test on the Chromecast, Play Protect check, stage `imd-tv.apk`.
