(ns music-bb.analysis
  "Query and analyze the parsed rekordbox EDN collection."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private default-edn "data/rekordbox.edn")

(defn load-library
  "Load the parsed library EDN."
  ([] (load-library default-edn))
  ([path]
   (edn/read-string (slurp path))))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- track-index
  "Build a map of track-id → track for fast lookup."
  [lib]
  (reduce (fn [m t] (assoc m (:track-id t) t))
          {} (:collection lib)))

(defn- all-playlists
  "Flatten the playlist tree into a seq of playlist nodes (no folders)."
  [lib]
  (->> (tree-seq :children :children {:children (:playlists lib)})
       (filter #(= (:type %) :playlist))))

(defn- format-time [secs]
  (when secs
    (let [m (quot secs 60) s (rem secs 60)]
      (format "%d:%02d" m s))))

(defn- print-tracks [tracks & {:keys [limit] :or {limit 50}}]
  (doseq [t (take limit tracks)]
    (println (format "  %-30s %-25s %6s BPM  key=%-4s  %s"
                     (subs (or (:name t) "?") 0 (min 30 (count (or (:name t) "?"))))
                     (subs (or (:artist t) "?") 0 (min 25 (count (or (:artist t) "?"))))
                     (or (:bpm t) "?")
                     (or (:key t) "?")
                     (or (format-time (:total-time t)) "?")))))

;; ---------------------------------------------------------------------------
;; BPM / Key distributions
;; ---------------------------------------------------------------------------

(defn bpm-histogram
  "Group tracks into BPM buckets (width 5)."
  [tracks]
  (->> tracks
       (filter :bpm)
       (group-by #(* 5 (quot (:bpm %) 5)))
       (sort-by key)))

(defn key-distribution
  "Frequency map of musical keys."
  [tracks]
  (->> tracks
       (filter #(and (:key %) (not (str/blank? (:key %)))))
       (group-by :key)
       (map (fn [[k v]] [k (count v)]))
       (sort-by second >)))

(defn genre-distribution [tracks]
  (->> tracks
       (filter #(and (:genre %) (not (str/blank? (:genre %)))))
       (group-by :genre)
       (map (fn [[k v]] [k (count v)]))
       (sort-by second >)))

(defn artist-track-counts [tracks]
  (->> tracks
       (filter #(and (:artist %) (not (str/blank? (:artist %)))))
       (group-by :artist)
       (map (fn [[a ts]] {:artist a :count (count ts)}))
       (sort-by :count >)))

;; ---------------------------------------------------------------------------
;; CLI commands
;; ---------------------------------------------------------------------------

(defn print-stats [{:keys [args]}]
  (let [lib (load-library (or (first args) default-edn))
        tracks (:collection lib)]
    (println "=== Rekordbox Collection Stats ===")
    (println (str "Total tracks:  " (count tracks)))
    (println (str "Total artists: " (count (distinct (keep :artist tracks)))))
    (println (str "Playlists:     " (count (all-playlists lib))))
    (println)
    (println "--- BPM Distribution ---")
    (doseq [[bucket ts] (bpm-histogram tracks)]
      (let [b (long bucket)]
        (println (format "  %3d-%3d BPM: %4d tracks  %s"
                         b (+ b 4) (count ts)
                         (apply str (repeat (min 60 (quot (count ts) 5)) "█"))))))
    (println)
    (println "--- Top 15 Keys ---")
    (doseq [[k cnt] (take 15 (key-distribution tracks))]
      (println (format "  %-4s %4d tracks" k cnt)))
    (println)
    (println "--- Top 15 Genres ---")
    (doseq [[g cnt] (take 15 (genre-distribution tracks))]
      (println (format "  %-20s %4d tracks" g cnt)))
    (println)
    (println "--- Top 20 Artists ---")
    (doseq [{:keys [artist count]} (take 20 (artist-track-counts tracks))]
      (println (format "  %-30s %4d tracks" artist count)))))

(defn list-artists [{:keys [args]}]
  (let [lib (load-library (or (first args) default-edn))
        artists (artist-track-counts (:collection lib))]
    (doseq [{:keys [artist count]} artists]
      (println (format "%-40s %4d" artist count)))))

(defn by-bpm [{:keys [args]}]
  (let [opts (apply hash-map args)
        mn (some-> (get opts "--min") Double/parseDouble)
        mx (some-> (get opts "--max") Double/parseDouble)
        lib (load-library)
        filtered (->> (:collection lib)
                      (filter :bpm)
                      (filter #(and (or (nil? mn) (>= (:bpm %) mn))
                                    (or (nil? mx) (<= (:bpm %) mx))))
                      (sort-by :bpm))]
    (println (format "Tracks with BPM %s-%s: %d"
                     (or mn "?") (or mx "?") (count filtered)))
    (print-tracks filtered)))

(defn by-key [{:keys [args]}]
  (let [opts (apply hash-map args)
        k (get opts "--key")
        lib (load-library)
        filtered (->> (:collection lib)
                      (filter #(= (:key %) k))
                      (sort-by :bpm))]
    (println (format "Tracks in key %s: %d" k (count filtered)))
    (print-tracks filtered)))

(defn list-playlists [{:keys [args]}]
  (let [lib (load-library (or (first args) default-edn))]
    (letfn [(print-tree [nodes depth]
              (doseq [n nodes]
                (let [indent (apply str (repeat depth "  "))]
                  (if (= (:type n) :folder)
                    (do (println (str indent "📁 " (:name n)))
                        (print-tree (:children n) (inc depth)))
                    (println (str indent "🎵 " (:name n)
                                  " (" (:entries n) " tracks)"))))))]
      (print-tree (:playlists lib) 0))))

(defn playlist-tracks [{:keys [args]}]
  (let [opts (apply hash-map args)
        pname (get opts "--name")
        lib (load-library)
        idx (track-index lib)
        pl (->> (all-playlists lib)
                (filter #(= (:name %) pname))
                first)]
    (if pl
      (do (println (format "Playlist: %s (%d tracks)" (:name pl) (count (:track-ids pl))))
          (let [tracks (keep idx (:track-ids pl))]
            (print-tracks tracks :limit 200)))
      (println (str "Playlist not found: " pname)))))
