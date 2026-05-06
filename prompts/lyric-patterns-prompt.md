# music-bb — Copilot Implementation Prompt

You are extending an existing Clojure/Babashka project at `lambduhh/music-bb`. The project already parses a Rekordbox XML library export into queryable EDN. Your job is to add lyrics ingestion and lyrical/musical pattern analysis on top of that foundation, with a storage layer designed to migrate from EDN to a local Datomic database.

Read this entire document before writing any code. Match the existing project's style: idiomatic Clojure, Babashka-compatible by default, small focused namespaces, docstrings on all public fns.

---

## 1. Existing project state

```
music-bb/
├── bb.edn
├── src/music_bb/
│   └── (existing namespaces: rekordbox parser, stats, queries)
├── data/
│   └── rekordbox.edn          ← already generated
└── README.md
```

The current EDN data shape (do not alter — only extend with new keys per track):

```clojure
{:product    {:Name "rekordbox" :Version "..." :Company "AlphaTheta"}
 :parsed-at  "2026-05-06T..."
 :stats      {:total-tracks 8385}
 :collection [{:track-id    51757189
               :name        "Angel"
               :artist      "Little Simz"
               :bpm         66.75
               :key         "11A"
               :genre       "Rap"
               :date-added  "2025-05-15"
               :total-time  352
               :tempos      [...]
               :cue-points  [...]} ...]
 :playlists  [...]}
```

Existing `bb` tasks (do not break): `parse-rekordbox`, `stats`, `artists`, `playlists`, `by-bpm`, `by-key`, `playlist-tracks`.

---

## 2. What to build

Three coordinated subsystems, plus a storage abstraction:

1. **Lyrics ingestion** — fetch lyrics from Genius and AZLyrics, cache to disk, attach references to tracks.
2. **Lyrical analysis** — rhyme schemes, literary devices, archetypes, story/emotional arcs, stylistic fingerprinting.
3. **Storage protocol** — EDN today, Datomic tomorrow, single swap point.

Year-of-release should also be extracted; if the rekordbox XML carries a year tag, surface it on the track. If it does not, leave a `:year nil` slot for future ID3/AIFF enrichment.

---

## 3. Babashka compatibility constraint

Default to Babashka-runnable code. Use only libraries available in or ship-able with bb:

- `babashka.http-client` (built-in) for HTTP
- `babashka.fs` for filesystem
- `clojure.string`, `clojure.edn`, `clojure.data.xml`
- `org.clj-commons/hickory` if needed for HTML parsing (verify bb compat — fall back to regex extraction if not)
- `cheshire` (built-in) for JSON

**Do NOT** add JVM-only dependencies to bb-runnable namespaces. Anything requiring the JVM (Datomic, OpenNLP, Stanford CoreNLP, `clojure.core.async` with full functionality) goes in a separate `:jvm` alias in `deps.edn` and lives in its own clearly-marked namespace.

If a feature genuinely needs JVM-only tooling (e.g. CMU phoneme dictionary lookup with proper data structures, or Datomic), build it under a `music-bb.jvm.*` namespace and add a `deps.edn` with a `:jvm` alias. Document the split in the README.

---

## 4. New namespace layout

```
src/music_bb/
├── lyrics/
│   ├── scrape.clj          ; fetch from Genius + AZLyrics
│   ├── cache.clj           ; on-disk lyric storage
│   └── attach.clj          ; associate cached lyrics to tracks
├── analysis/
│   ├── rhyme.clj           ; end rhyme, internal rhyme, multisyllabic, slant
│   ├── literary.clj        ; alliteration, assonance, consonance, metaphor, repetition
│   ├── theme.clj           ; archetype classification, emotional arc, story arc
│   ├── style.clj           ; rhyme density, vocabulary richness, syllabic patterns
│   └── run.clj             ; orchestrator — analyze-track / analyze-collection
├── storage/
│   ├── protocol.clj        ; Storage protocol
│   ├── edn.clj             ; EdnStorage implementation
│   └── datomic.clj         ; DatomicStorage stub + schema sketch (under :jvm alias)
└── jvm/                    ; only if JVM-only features are needed
    └── ...
```

---

## 5. Subsystem specifications

### 5.1 `music-bb.lyrics.scrape`

Public API:

```clojure
(defn fetch-lyrics
  "Fetch lyrics for a track. Tries Genius first, falls back to AZLyrics.
   Returns {:source :genius/:azlyrics :url <str> :lyrics <str>}
   or {:source :none :reason <kw>} if not found.
   Polite: respects a 1.5s delay between requests, retries with backoff on 429/5xx."
  [artist title]
  ...)

(defn genius-search-url [artist title] ...)
(defn azlyrics-direct-url [artist title] ...)
```

Implementation requirements:

- Build URL slugs by lowercasing, stripping featured-artist parens (`(feat. X)`, `[ft. Y]`), removing punctuation, replacing spaces with hyphens (Genius) or removing spaces entirely (AZLyrics).
- Genius lyrics live inside `<div data-lyrics-container="true">` blocks — extract all matches and join with newlines.
- AZLyrics lyrics live in an unmarked `<div>` after the `<!-- Usage of azlyrics.com content...` HTML comment — locate that comment and extract the next div's text.
- Strip HTML tags, decode entities (`&amp;`, `&#39;`, etc.), normalize whitespace (collapse runs of blank lines to a single blank line, but **preserve verse breaks**).
- Set a real-looking `User-Agent` header. Do not parallelize — one request at a time.
- On 404 from Genius, try the search endpoint and pick the first result whose primary artist case-insensitively matches.
- Return `{:source :none :reason :not-found}` rather than throwing.

### 5.2 `music-bb.lyrics.cache`

```clojure
(defn cache-dir [] "data/lyrics")

(defn lyric-path
  "Deterministic on-disk path for a track's lyrics, keyed on track-id."
  [track]
  ;; returns "data/lyrics/<track-id>.txt"
  ...)

(defn read-cached [track] ...)         ; → string or nil
(defn write-cache  [track lyrics] ...) ; writes plain UTF-8 text
(defn cached?      [track] ...)        ; → boolean
```

Plain `.txt`. One file per track. Filename is the track-id, not the artist/title — track-id is stable across renames. Also write a sidecar `data/lyrics/<track-id>.meta.edn` containing `{:source :genius :url "..." :fetched-at <inst>}` so we know provenance without re-scraping.

### 5.3 `music-bb.lyrics.attach`

```clojure
(defn ensure-lyrics
  "If lyrics not cached, fetch and cache. Returns the lyrics string or nil."
  [track] ...)

(defn attach-lyrics-to-track
  "Returns track with :lyrics-path and :lyrics-source assoc'd.
   Does NOT inline the full lyrics text into the EDN — keep the EDN small."
  [track] ...)

(defn attach-lyrics-to-collection
  "Map attach-lyrics-to-track across the :collection vector.
   Skips non-rap genres by default unless :all? true is passed.
   Reports progress every 25 tracks. Idempotent — safe to re-run."
  [data & {:keys [all? rate-limit-ms] :or {all? false rate-limit-ms 1500}}]
  ...)
```

Tracks gain `:lyrics-path` (string), `:lyrics-source` (`:genius`/`:azlyrics`/`:none`), and `:lyrics-fetched-at` (inst). The lyrics text itself stays on disk.

Add a new bb task: `bb fetch-lyrics [--all] [--genre Rap]`.

### 5.4 `music-bb.analysis.rhyme`

```clojure
(defn split-lines
  "Split lyrics into bar-lines, dropping section headers like [Verse 1], [Hook]."
  [lyrics] ...)

(defn last-word [line] ...)
(defn last-syllables [line n] ...)

(defn end-rhyme-scheme
  "Labels each line A, B, C... by the rhyme of its final word.
   Two lines share a label when their last 1-2 stressed syllables rhyme.
   Returns [{:line <str> :label \"A\" :end-word <str>} ...]"
  [lines] ...)

(defn internal-rhymes
  "Detect within-line rhymes. Returns [{:line-idx N :pairs [[w1 w2] ...]}]."
  [lines] ...)

(defn multisyllabic-rhymes
  "Detect rhymes spanning 2+ syllables across line endings.
   Returns [{:lines [i j] :syllables [s1 s2] :length N}]."
  [lines] ...)

(defn slant-rhymes [lines] ...)

(defn rhyme-density
  "Total rhyme hits per bar, including end + internal."
  [lines] ...)

(defn analyze-rhymes [lyrics]
  ;; aggregates the above into one map
  )
```

For phonetic matching, start simple: vowel-suffix matching on the last syllable (works well for end rhymes in English rap). If accuracy is insufficient, add CMU pronouncing dictionary support under the `music-bb.jvm.*` tree — load `cmudict.txt` (commit a copy under `resources/` if its license allows, otherwise document download instructions).

### 5.5 `music-bb.analysis.literary`

```clojure
(defn alliteration
  "Sequences of 2+ adjacent words sharing initial consonant sound.
   Returns [{:line-idx N :sequence [\"flowing\" \"freely\" \"fearless\"] :sound \"f\"}]."
  [lines] ...)

(defn assonance
  "Repeated vowel sounds within or across nearby lines."
  [lines] ...)

(defn consonance [lines] ...)

(defn repetition
  "Anaphora (line-start repetition), epistrophe (line-end), and refrains."
  [lines] ...)

(defn metaphor-candidates
  "Heuristic surface-pattern matches: 'X is/are Y', 'like a Y', 'I'm a Y'.
   Flag for human review — false positives expected."
  [lines] ...)

(defn enjambment
  "Lines where syntactic units run past the line break.
   Heuristic: line ends without terminal punctuation AND next line
   begins lowercase / with a conjunction or preposition."
  [lines] ...)

(defn analyze-literary [lyrics] ...)
```

### 5.6 `music-bb.analysis.theme`

Lexicon-driven classification. Define lexicons as data, not code:

```clojure
(def archetype-lexicons
  {:hustle        #{"grind" "hustle" "work" "shine" "stack" "bag" "boss" "climb"}
   :love          #{"love" "heart" "kiss" "girl" "ride or die" "forever"}
   :loss          #{"gone" "miss" "memory" "rest in peace" "rip" "passed"}
   :place         #{"block" "city" "hood" "streets" "borough" "trap"}
   :triumph       #{"won" "winning" "made it" "champion" "throne" "king" "queen"}
   :struggle      #{"pain" "fight" "broke" "hungry" "cold" "hard times"}
   :faith         #{"god" "pray" "blessed" "amen" "spirit" "soul"}
   :celebration   #{"party" "club" "drink" "vibe" "weekend" "turn up"}
   :introspection #{"think" "wonder" "lost" "alone" "mind" "reflect"}})
```

Public fns:

```clojure
(defn archetype-scores
  "Score each archetype by lexicon hits, normalized by lyric length.
   Returns sorted seq of [archetype score] pairs."
  [lyrics] ...)

(defn classify-archetype
  "Top archetype + secondary if within 25% of primary score."
  [lyrics] ...)

(defn emotional-keywords
  "Tag every emotional word found with valence (+1/-1/0) and arousal (low/high).
   Use a small built-in valence lexicon — keep it data-driven and editable."
  [lyrics] ...)

(defn emotional-arc
  "Sliding-window valence across the song. Returns
   [{:bar-range [0 8] :valence -0.4 :arousal :high} ...]."
  [lyrics] ...)

(defn story-arc
  "Heuristic detection of narrative structure across verses/sections.
   Returns {:setup <str> :conflict <str> :climax <str> :resolution <str>}
   when detectable, otherwise {:type :non-narrative}."
  [lyrics] ...)
```

Lexicons live in `resources/lexicons/` as EDN files so they can be tuned without code changes.

### 5.7 `music-bb.analysis.style`

```clojure
(defn syllable-count [word] ...)        ; vowel-group heuristic
(defn syllables-per-line [lines] ...)
(defn vocabulary-richness
  "Type-token ratio. Returns {:tokens N :types N :ttr 0.42}."
  [lyrics] ...)
(defn line-length-variance [lines] ...)
(defn flow-fingerprint
  "Composite stylistic profile: rhyme density, syllabic variance,
   internal-rhyme ratio, vocabulary richness."
  [lyrics] ...)
```

### 5.8 `music-bb.analysis.run`

Orchestrator. This is what `bb analyze` calls.

```clojure
(defn analyze-track
  "Run all analyzers on a track that has cached lyrics.
   Reads lyrics from disk via lyrics.cache.
   Returns track with :analysis assoc'd:

   {:analysis {:rhyme    {...}
               :literary {...}
               :theme    {...}
               :style    {...}
               :analyzed-at <inst>
               :analyzer-version \"0.1.0\"}}

   No-op (returns track unchanged) when no cached lyrics exist."
  [track] ...)

(defn analyze-collection
  "Analyze every track with lyrics. Skips already-analyzed tracks unless
   :force? true. Reports progress. Returns updated data map."
  [data & {:keys [force?]}] ...)
```

Add bb tasks: `bb analyze`, `bb analyze --force`, `bb analyze-track --id <track-id>`.

---

## 6. Storage protocol

This is the migration seam. Implement the protocol now; ship the EDN backend now; sketch the Datomic backend with schema and stub fns.

```clojure
;; src/music_bb/storage/protocol.clj
(ns music-bb.storage.protocol)

(defprotocol Storage
  (load-collection  [this])
  (save-collection  [this data])
  (get-track        [this track-id])
  (save-track       [this track])
  (query-tracks     [this criteria])  ; criteria = map of attr → predicate
  (tracks-without-lyrics    [this])
  (tracks-without-analysis  [this]))
```

`EdnStorage` (default, bb-compatible):

```clojure
;; src/music_bb/storage/edn.clj
(defrecord EdnStorage [path]
  Storage
  (load-collection [_] (-> path slurp clojure.edn/read-string))
  (save-collection [_ data] (spit path (pr-str data)))
  ...)

(defn make-storage
  ([] (->EdnStorage "data/rekordbox.edn"))
  ([path] (->EdnStorage path)))
```

`DatomicStorage` (sketched, JVM-only):

- Lives under `src/music_bb/storage/datomic.clj` with a top-of-file comment marking it as JVM-only.
- Add a `:jvm` alias to `deps.edn` (create `deps.edn` if it doesn't exist) pulling `com.datomic/local`.
- Implement the `Storage` protocol against an in-process Datomic Local database.
- Schema sketch (write this out as a `def schema` map even if the impl is stubbed):

```clojure
(def schema
  [{:db/ident :track/id              :db/valueType :db.type/long    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :track/name            :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :track/artist          :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :track/bpm             :db/valueType :db.type/double  :db/cardinality :db.cardinality/one}
   {:db/ident :track/key             :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :track/genre           :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :track/year            :db/valueType :db.type/long    :db/cardinality :db.cardinality/one}
   {:db/ident :track/date-added      :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}
   {:db/ident :track/total-time      :db/valueType :db.type/long    :db/cardinality :db.cardinality/one}
   {:db/ident :track/lyrics-path     :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :track/lyrics-source   :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :track/analysis        :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one :db/isComponent true}

   {:db/ident :analysis/rhyme        :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one :db/isComponent true}
   {:db/ident :analysis/literary     :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one :db/isComponent true}
   {:db/ident :analysis/theme        :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one :db/isComponent true}
   {:db/ident :analysis/style        :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one :db/isComponent true}
   {:db/ident :analysis/analyzed-at  :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}

   {:db/ident :rhyme/scheme          :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :rhyme/density         :db/valueType :db.type/double  :db/cardinality :db.cardinality/one}
   {:db/ident :rhyme/internal-count  :db/valueType :db.type/long    :db/cardinality :db.cardinality/one}
   {:db/ident :rhyme/multisyllabic-count :db/valueType :db.type/long :db/cardinality :db.cardinality/one}

   {:db/ident :theme/primary-archetype   :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :theme/secondary-archetype :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :theme/valence             :db/valueType :db.type/double  :db/cardinality :db.cardinality/one}
   {:db/ident :theme/emotional-keywords  :db/valueType :db.type/string  :db/cardinality :db.cardinality/many}

   {:db/ident :style/vocabulary-richness :db/valueType :db.type/double :db/cardinality :db.cardinality/one}
   {:db/ident :style/avg-syllables-per-line :db/valueType :db.type/double :db/cardinality :db.cardinality/one}])
```

Implement `edn->datoms` translation: take the current `:collection` vector and emit transaction data conformant to the schema. Stub the actual `d/transact` call behind a comment for now. Add a `bb migrate-to-datomic` task that prints the planned transaction count and exits without running unless `--execute` is passed.

---

## 7. Workflow integration

After your changes, the end-to-end pipeline is:

```bash
bb parse-rekordbox        # already exists — produces data/rekordbox.edn
bb fetch-lyrics --genre Rap   # NEW — populates data/lyrics/*.txt + sidecars
bb analyze                # NEW — adds :analysis to each track in EDN
bb analyze --force        # re-run analysis on already-analyzed tracks
bb stats                  # extend existing — add archetype distribution, avg rhyme density
bb migrate-to-datomic     # NEW — dry-run by default, --execute to commit
```

Update README.md "Workflow" and "Planned" sections accordingly. Move the items you implement out of "Planned" and into a new "Analysis" section with usage examples.

---

## 8. Testing

Use `clojure.test` (bb-compatible). Tests live in `test/music_bb/`. At minimum:

- `lyrics/scrape_test.clj` — URL-slug builders against real-world track names with featured artists, parens, ampersands.
- `lyrics/cache_test.clj` — round-trip read/write, idempotence.
- `analysis/rhyme_test.clj` — known rhyme pairs (perfect, slant, multisyllabic) labeled correctly. Use 8-line sample verses.
- `analysis/literary_test.clj` — alliteration and anaphora detection on hand-crafted lines.
- `analysis/theme_test.clj` — archetype classification on known-genre stanzas (a hustle bar, a love bar, a loss bar).
- `storage/edn_test.clj` — protocol conformance.

Add a `bb test` task running `clojure.test/run-tests` across the test namespaces.

---

## 9. Deliverables checklist

- [ ] All namespaces in §4 created with full public APIs and docstrings
- [ ] `bb fetch-lyrics` task working end-to-end on a sample of 10 rap tracks
- [ ] `bb analyze` task producing `:analysis` blocks on tracks with cached lyrics
- [ ] `Storage` protocol with `EdnStorage` fully implemented and `DatomicStorage` stubbed with schema
- [ ] `deps.edn` with `:jvm` alias if any JVM-only namespaces were created
- [ ] `resources/lexicons/` populated with at least `archetypes.edn` and `valence.edn`
- [ ] Test suite passing under `bb test`
- [ ] README updated: new workflow, new tasks, architectural notes on the EDN→Datomic migration path
- [ ] No regressions to existing `bb` tasks

---

## 10. Style notes

- Prefer pure functions; isolate I/O at the edges (scrape, cache, storage).
- Pass data, not records, between analysis namespaces — keeps everything REPL-friendly and testable.
- Write docstrings for every public fn, including expected input/output shapes.
- No premature abstraction — don't introduce multimethods or protocols beyond `Storage` until a second use case appears.
- `clj-kondo` clean: no warnings.
- When in doubt, mirror the existing namespace style already present in `src/music_bb/`.
