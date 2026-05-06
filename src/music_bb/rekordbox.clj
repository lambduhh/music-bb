(ns music-bb.rekordbox
  "Parse rekordbox.xml export into EDN for analysis.
   Preserves: tracks, tempos, cue points, and playlist hierarchy."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.edn :as edn]))

;; ---------------------------------------------------------------------------
;; XML parsing (using built-in babashka xml support)
;; ---------------------------------------------------------------------------

(defn- parse-xml [path]
  (with-open [rdr (io/reader path)]
    (clojure.data.xml/parse rdr)))

;; We avoid the dep and use bb's built-in — but data.xml alpha may not
;; be on the bb classpath. Fall back to babashka.xml if needed.
(defn- safe-parse-xml [path]
  (try
    ;; babashka has clojure.xml/parse built in
    (clojure.xml/parse (io/input-stream path))
    (catch Exception _
      (throw (ex-info "Could not parse XML" {:path path})))))

;; ---------------------------------------------------------------------------
;; Attribute helpers
;; ---------------------------------------------------------------------------

(defn- parse-number [s]
  (when (and s (not (str/blank? s)))
    (try (let [n (Double/parseDouble s)]
           (if (== n (long n)) (long n) n))
         (catch Exception _ s))))

(defn- coerce-track-attrs [attrs]
  (let [num-keys #{:TrackID :Size :TotalTime :DiscNumber :TrackNumber
                   :Year :AverageBpm :BitRate :SampleRate :PlayCount :Rating}]
    (reduce-kv (fn [m k v]
                 (assoc m k (if (num-keys k) (parse-number v) v)))
               {} attrs)))

;; ---------------------------------------------------------------------------
;; Track extraction
;; ---------------------------------------------------------------------------

(defn- extract-tempo [el]
  (when (= (:tag el) :TEMPO)
    (let [a (:attrs el)]
      {:bpm     (parse-number (:Bpm a))
       :metro   (:Metro a)
       :offset  (parse-number (:Inizio a))
       :beat    (parse-number (:Battito a))})))

(defn- extract-position-mark [el]
  (when (= (:tag el) :POSITION_MARK)
    (let [a (:attrs el)]
      {:name  (:Name a)
       :type  (parse-number (:Type a))
       :start (parse-number (:Start a))
       :num   (parse-number (:Num a))
       :red   (parse-number (:Red a))
       :green (parse-number (:Green a))
       :blue  (parse-number (:Blue a))})))

(defn- extract-track [el]
  (when (= (:tag el) :TRACK)
    (let [attrs (coerce-track-attrs (:attrs el))
          children (:content el)]
      (merge
       {:track-id     (:TrackID attrs)
        :name         (:Name attrs)
        :artist       (:Artist attrs)
        :composer     (:Composer attrs)
        :album        (:Album attrs)
        :genre        (:Genre attrs)
        :kind         (:Kind attrs)
        :size         (:Size attrs)
        :total-time   (:TotalTime attrs)
        :disc-number  (:DiscNumber attrs)
        :track-number (:TrackNumber attrs)
        :year         (:Year attrs)
        :bpm          (:AverageBpm attrs)
        :date-added   (:DateAdded attrs)
        :bit-rate     (:BitRate attrs)
        :sample-rate  (:SampleRate attrs)
        :play-count   (:PlayCount attrs)
        :rating       (:Rating attrs)
        :location     (:Location attrs)
        :remixer      (:Remixer attrs)
        :key          (:Tonality attrs)
        :label        (:Label attrs)
        :mix          (:Mix attrs)
        :grouping     (:Grouping attrs)
        :comments     (:Comments attrs)}
       (let [tempos (keep extract-tempo children)
             marks  (keep extract-position-mark children)]
         (cond-> {}
           (seq tempos) (assoc :tempos (vec tempos))
           (seq marks)  (assoc :cue-points (vec marks))))))))

;; ---------------------------------------------------------------------------
;; Playlist extraction
;; ---------------------------------------------------------------------------

(defn- extract-playlist-node [el]
  (when (= (:tag el) :NODE)
    (let [a (:attrs el)]
      (if (= (:Type a) "0")
        ;; folder
        {:type     :folder
         :name     (:Name a)
         :children (vec (keep extract-playlist-node (:content el)))}
        ;; playlist
        {:type      :playlist
         :name      (:Name a)
         :entries   (parse-number (:Entries a))
         :track-ids (vec (keep (fn [child]
                                 (when (= (:tag child) :TRACK)
                                   (parse-number (get-in child [:attrs :Key]))))
                               (:content el)))}))))

;; ---------------------------------------------------------------------------
;; Top-level parse
;; ---------------------------------------------------------------------------

(defn parse-rekordbox
  "Parse a rekordbox XML file, returning an EDN map with :collection and :playlists."
  [path]
  (let [root     (safe-parse-xml path)
        children (:content root)
        product  (first (filter #(= (:tag %) :PRODUCT) children))
        coll-el  (first (filter #(= (:tag %) :COLLECTION) children))
        pl-el    (first (filter #(= (:tag %) :PLAYLISTS) children))
        tracks   (vec (keep extract-track (:content coll-el)))
        playlists (when pl-el
                    (vec (keep extract-playlist-node (:content pl-el))))]
    {:product   (select-keys (:attrs product) [:Name :Version :Company])
     :parsed-at (str (java.time.Instant/now))
     :source    (str path)
     :stats     {:total-tracks (count tracks)}
     :collection tracks
     :playlists  playlists}))

;; ---------------------------------------------------------------------------
;; CLI entry point
;; ---------------------------------------------------------------------------

(defn parse-and-save!
  "Parse rekordbox.xml and write EDN to data/rekordbox.edn"
  [{:keys [args]}]
  (let [xml-path (or (first args)
                     (str (System/getProperty "user.home")
                          "/Music/PioneerDJ/rekordbox/rekordbox.xml"))
        out-path "data/rekordbox.edn"]
    (println (str "Parsing: " xml-path))
    (let [data (parse-rekordbox xml-path)]
      (.mkdirs (io/file "data"))
      (spit out-path (pr-str data))
      (println (str "Wrote " (count (:collection data)) " tracks → " out-path))
      (println (str "Playlists: "
                    (count (filter #(= (:type %) :playlist)
                                  (tree-seq :children :children
                                            {:children (:playlists data)}))))))))
