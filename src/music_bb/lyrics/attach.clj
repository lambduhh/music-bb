(ns music-bb.lyrics.attach
  "Associate cached lyrics with tracks. Orchestrates fetching, caching,
   and attaching lyrics references to the collection."
  (:require [music-bb.lyrics.scrape :as scrape]
            [music-bb.lyrics.cache :as cache]
            [clojure.edn :as edn]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Core operations
;; ---------------------------------------------------------------------------

(defn ensure-lyrics
  "If lyrics not cached, fetch and cache. Returns the lyrics string or nil."
  [track]
  (if (cache/cached? track)
    (cache/read-cached track)
    (let [result (scrape/fetch-lyrics (:artist track) (:name track))]
      (if (= :none (:source result))
        nil
        (do (cache/write-cache track
                               (:lyrics result)
                               {:source (:source result)
                                :url    (:url result)})
            (:lyrics result))))))

(defn attach-lyrics-to-track
  "Returns track with :lyrics-path and :lyrics-source assoc'd.
   Does NOT inline the full lyrics text into the EDN — keep the EDN small."
  [track]
  (if (cache/cached? track)
    (let [meta-info (cache/read-meta track)]
      (assoc track
             :lyrics-path (cache/lyric-path track)
             :lyrics-source (or (:source meta-info) :unknown)
             :lyrics-fetched-at (:fetched-at meta-info)))
    track))

(defn- rap-genre?
  "Check if a track's genre matches common rap/hip-hop labels."
  [track]
  (when-let [g (:genre track)]
    (let [g-lower (str/lower-case g)]
      (or (str/includes? g-lower "rap")
          (str/includes? g-lower "hip-hop")
          (str/includes? g-lower "hip hop")
          (str/includes? g-lower "r&b")))))

(defn attach-lyrics-to-collection
  "Map attach-lyrics-to-track across the :collection vector.
   Skips non-rap genres by default unless :all? true is passed.
   Reports progress every 25 tracks. Idempotent — safe to re-run."
  [data & {:keys [all? rate-limit-ms genre]
           :or   {all? false rate-limit-ms 1500}}]
  (let [tracks (:collection data)
        genre-pred (if all?
                     (constantly true)
                     (if genre
                       (fn [t] (when-let [g (:genre t)]
                                 (str/includes? (str/lower-case g)
                                                (str/lower-case genre))))
                       rap-genre?))
        eligible (filter genre-pred tracks)
        total (count eligible)]
    (println (str "Processing " total " tracks for lyrics..."))
    (let [updated-tracks
          (reduce
           (fn [acc [idx t]]
             (let [i (inc idx)]
               (when (zero? (mod i 25))
                 (println (str "  Progress: " i "/" total)))
               (if (genre-pred t)
                 (do
                   (when-not (cache/cached? t)
                     (ensure-lyrics t)
                     (Thread/sleep rate-limit-ms))
                   (conj acc (attach-lyrics-to-track t)))
                 (conj acc t))))
           []
           (map-indexed vector tracks))]
      (println (str "Done. Cached lyrics for "
                    (count (filter cache/cached? eligible))
                    "/" total " eligible tracks."))
      (assoc data :collection updated-tracks))))

;; ---------------------------------------------------------------------------
;; CLI entry point
;; ---------------------------------------------------------------------------

(defn fetch-lyrics-cli
  "CLI entry point for bb fetch-lyrics task."
  [{:keys [args]}]
  (let [opts (apply hash-map (or (seq args) []))
        all? (contains? (set args) "--all")
        genre (get opts "--genre")
        edn-path "data/rekordbox.edn"
        data (edn/read-string (slurp edn-path))
        updated (attach-lyrics-to-collection data
                                              :all? all?
                                              :genre genre)]
    (spit edn-path (pr-str updated))
    (println (str "Updated " edn-path))))

;; ---------------------------------------------------------------------------
;; Rich comment — REPL reliability ratchet
;; ---------------------------------------------------------------------------

(comment
  ;; ---- Load your collection ----
  (def data (edn/read-string (slurp "data/rekordbox.edn")))
  (count (:collection data))

  ;; ---- Inspect genres in your library ----
  (->> (:collection data)
       (keep :genre)
       frequencies
       (sort-by val >)
       (take 20))

  ;; ---- Find rap tracks ----
  (def rap-tracks (filter rap-genre? (:collection data)))
  (count rap-tracks)

  ;; ---- Pick a specific track to test ----
  (def sample-track (first (filter #(= "Angel" (:name %)) (:collection data))))
  sample-track

  ;; ---- Fetch lyrics for one track ----
  (ensure-lyrics sample-track)

  ;; ---- Check what got cached ----
  (cache/cached? sample-track)
  (cache/read-meta sample-track)
  (subs (or (cache/read-cached sample-track) "") 0 200) ;; first 200 chars

  ;; ---- Attach metadata to track (no fetch, just annotate) ----
  (attach-lyrics-to-track sample-track)

  ;; ---- Batch: fetch lyrics for first 5 rap tracks ----
  (def small-data (update data :collection #(vec (take 5 (filter rap-genre? %)))))
  (def result (attach-lyrics-to-collection small-data :all? true :rate-limit-ms 2000))
  (->> (:collection result)
       (map (juxt :name :artist :lyrics-source)))

  ;; ---- Check which tracks have lyrics cached ----
  (->> (:collection data)
       (filter cache/cached?)
       (map (juxt :name :artist))
       (take 20))

  ;; ---- Check which rap tracks are MISSING lyrics ----
  (->> (:collection data)
       (filter rap-genre?)
       (remove cache/cached?)
       (map (juxt :name :artist))
       (take 20))

  :rcf)
