(ns music-bb.lyrics.cache
  "On-disk lyric storage. One .txt file per track, keyed by track-id.
   Sidecar .meta.edn files store provenance (source, URL, fetch timestamp)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]))

(defn cache-dir
  "Root directory for cached lyrics."
  []
  "data/lyrics")

(defn lyric-path
  "Deterministic on-disk path for a track's lyrics, keyed on track-id."
  [track]
  (str (cache-dir) "/" (:track-id track) ".txt"))

(defn meta-path
  "Sidecar metadata path for a track's lyrics."
  [track]
  (str (cache-dir) "/" (:track-id track) ".meta.edn"))

(defn cached?
  "Returns true if lyrics are cached for the given track."
  [track]
  (fs/exists? (lyric-path track)))

(defn read-cached
  "Read cached lyrics for a track. Returns string or nil."
  [track]
  (let [path (lyric-path track)]
    (when (fs/exists? path)
      (slurp path))))

(defn read-meta
  "Read the sidecar metadata for a track's cached lyrics. Returns map or nil."
  [track]
  (let [path (meta-path track)]
    (when (fs/exists? path)
      (edn/read-string (slurp path)))))

(defn write-cache
  "Write lyrics text and sidecar metadata to disk.
   Creates the cache directory if it doesn't exist."
  [track lyrics meta-info]
  (let [dir (cache-dir)]
    (fs/create-dirs dir)
    (spit (lyric-path track) lyrics)
    (spit (meta-path track)
          (pr-str (assoc meta-info :fetched-at (str (java.time.Instant/now)))))))

;; ---------------------------------------------------------------------------
;; Rich comment — REPL reliability ratchet
;; ---------------------------------------------------------------------------

(comment
  ;; ---- Path construction ----
  (lyric-path {:track-id 51757189})
  ;; => "data/lyrics/51757189.txt"

  (meta-path {:track-id 51757189})
  ;; => "data/lyrics/51757189.meta.edn"

  ;; ---- Round-trip write → read ----
  (let [track {:track-id 99999}]
    (write-cache track
                 "First verse here\n\nSecond verse here"
                 {:source :genius :url "https://genius.com/test"})
    {:cached?  (cached? track)
     :lyrics   (read-cached track)
     :meta     (read-meta track)})

  ;; ---- Idempotence: re-write same track ----
  (let [track {:track-id 99999}]
    (write-cache track "Updated lyrics" {:source :azlyrics :url "https://azlyrics.com/test"})
    {:lyrics (read-cached track)
     :source (:source (read-meta track))})

  ;; ---- Check a real track from your collection ----
  (cached? {:track-id 51757189})

  ;; ---- Cleanup test data ----
  (let [track {:track-id 99999}]
    (babashka.fs/delete-if-exists (lyric-path track))
    (babashka.fs/delete-if-exists (meta-path track))
    (cached? track))
  ;; => false

  :rcf)
