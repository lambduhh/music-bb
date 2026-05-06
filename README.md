# music-bb

Babashka scripts for music data management — parsing, querying, and analyzing
DJ libraries, track metadata, lyrics, and musical patterns.

## Setup

Requires [Babashka](https://github.com/babashka/babashka) (v1.0+).

```bash
bb tasks   # list available commands
```

## Workflow

### 1. Parse your rekordbox library

```bash
bb parse-rekordbox                              # uses default ~/Music/PioneerDJ/rekordbox/rekordbox.xml
bb parse-rekordbox /path/to/rekordbox.xml        # or specify a path
```

This writes `data/rekordbox.edn` — your entire collection as queryable EDN.

### 2. Explore your collection

```bash
bb stats              # BPM histogram, key distribution, top artists/genres
bb artists            # all artists sorted by track count
bb playlists          # playlist tree
bb by-bpm --min 80 --max 120
bb by-key --key 9A
bb playlist-tracks --name "wompy"
```

### 3. Extend

Add new analysis scripts under `src/music_bb/`. The EDN data is a simple map:

```clojure
{:product   {:Name "rekordbox" :Version "7.2.10" :Company "AlphaTheta"}
 :parsed-at "2026-05-06T..."
 :stats     {:total-tracks 8385}
 :collection [{:track-id 51757189
               :name "Angel"
               :artist "Little Simz"
               :bpm 66.75
               :key "11A"
               :genre "Rap"
               :date-added "2025-05-15"
               :total-time 352
               :tempos [{:bpm 66.75 :metro "4/4" :offset 0.515 :beat 1}]
               :cue-points [{:name "Start" :type 0 :start 0.515 ...}]
               ...} ...]
 :playlists  [{:type :folder :name "ROOT"
               :children [{:type :playlist :name "wompy"
                           :entries 530 :track-ids [123 456 ...]} ...]} ...]}
```

## Planned

- Lyrics fetching and association (Genius/AZLyrics)
- Rhyme scheme analysis
- Theme/archetype classification
- Literary device detection
- Artist style fingerprinting (BPM × key × theme patterns)
- AIF/AIFF metadata extraction
- Harmonic mixing suggestions based on Camelot wheel
