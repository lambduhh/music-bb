(ns music-bb.lyrics.scrape
  "Fetch lyrics from Genius (API search + HTML scrape) with AZLyrics fallback.
   Polite: respects rate limits, retries with backoff on 429/5xx."
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Config
;; ---------------------------------------------------------------------------

(def ^:private user-agent
  "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")

(defn- genius-token []
  (System/getenv "GENIUS_API_TOKEN"))

(def ^:private default-delay-ms 1500)

;; ---------------------------------------------------------------------------
;; Text normalization
;; ---------------------------------------------------------------------------

(defn- strip-featured
  "Remove featured artist tags like (feat. X), [ft. Y], (with Z)."
  [s]
  (-> s
      (str/replace #"(?i)\s*[\(\[]\s*(?:feat\.?|ft\.?|with)\s+[^\)\]]+[\)\]]" "")
      str/trim))

(defn- slug-genius
  "Build a Genius-style URL slug: lowercase, strip punctuation, hyphens for spaces."
  [s]
  (-> s
      strip-featured
      str/lower-case
      (str/replace #"&" "and")
      (str/replace #"[^a-z0-9\s-]" "")
      str/trim
      (str/replace #"\s+" "-")))

(defn- slug-azlyrics
  "Build an AZLyrics-style URL slug: lowercase, remove all non-alphanumeric."
  [s]
  (-> s
      strip-featured
      str/lower-case
      (str/replace #"[^a-z0-9]" "")))

;; ---------------------------------------------------------------------------
;; HTML extraction helpers
;; ---------------------------------------------------------------------------

(defn- decode-entities
  "Decode common HTML entities."
  [s]
  (-> s
      (str/replace "&amp;" "&")
      (str/replace "&lt;" "<")
      (str/replace "&gt;" ">")
      (str/replace "&quot;" "\"")
      (str/replace "&#39;" "'")
      (str/replace "&apos;" "'")
      (str/replace #"&#(\d+);" (fn [[_ code]] (str (char (Integer/parseInt code)))))
      (str/replace #"&#x([0-9a-fA-F]+);" (fn [[_ hex]] (str (char (Integer/parseInt hex 16)))))))

(defn- strip-html-tags
  "Remove HTML tags, preserving <br> as newlines."
  [s]
  (-> s
      (str/replace #"(?i)<br\s*/?>" "\n")
      (str/replace #"<[^>]+>" "")
      decode-entities))

(defn- normalize-whitespace
  "Collapse runs of blank lines to a single blank line, trim leading/trailing."
  [s]
  (-> s
      str/trim
      (str/replace #"\r\n" "\n")
      (str/replace #"\n{3,}" "\n\n")))

;; ---------------------------------------------------------------------------
;; HTTP helpers
;; ---------------------------------------------------------------------------

(defn- http-get
  "GET with user-agent, following redirects. Returns response or nil on error."
  [url & {:keys [headers]}]
  (try
    (http/get url {:headers (merge {"User-Agent" user-agent} headers)
                   :throw false})
    (catch Exception _e nil)))

(defn- retryable-status? [status]
  (or (= status 429) (>= status 500)))

(defn- fetch-with-retry
  "Fetch URL with exponential backoff on 429/5xx. Max 3 attempts."
  [url & {:keys [headers]}]
  (loop [attempt 0
         delay-ms 2000]
    (let [resp (http-get url :headers headers)]
      (cond
        (nil? resp)
        nil

        (and (retryable-status? (:status resp)) (< attempt 2))
        (do (Thread/sleep delay-ms)
            (recur (inc attempt) (* delay-ms 2)))

        :else resp))))

;; ---------------------------------------------------------------------------
;; Genius: API search + HTML scrape
;; ---------------------------------------------------------------------------

(defn genius-search-url
  "Build a direct Genius song URL from artist + title slugs."
  [artist title]
  (str "https://genius.com/" (slug-genius artist) "-" (slug-genius title) "-lyrics"))

(defn- genius-api-search
  "Search Genius API for a song, return the best-match URL or nil."
  [artist title]
  (when-let [token (genius-token)]
    (let [query (str artist " " (strip-featured title))
          resp (fetch-with-retry
                (str "https://api.genius.com/search?q=" (java.net.URLEncoder/encode query "UTF-8"))
                :headers {"Authorization" (str "Bearer " token)})]
      (when (and resp (= 200 (:status resp)))
        (let [data (json/parse-string (:body resp) true)
              hits (get-in data [:response :hits])
              artist-lower (str/lower-case (strip-featured artist))
              match (->> hits
                         (filter #(= "song" (get-in % [:type])))
                         (filter (fn [hit]
                                   (let [primary (str/lower-case
                                                  (get-in hit [:result :primary_artist :name] ""))]
                                     (or (str/includes? primary artist-lower)
                                         (str/includes? artist-lower primary)))))
                         first)]
          (get-in match [:result :url]))))))

(defn- extract-genius-lyrics
  "Extract lyrics text from a Genius song page HTML body."
  [html]
  (let [containers (re-seq #"(?s)<div[^>]*data-lyrics-container=\"true\"[^>]*>(.*?)</div>" html)]
    (when (seq containers)
      (->> containers
           (map second)
           (str/join "\n")
           strip-html-tags
           normalize-whitespace))))

(defn- fetch-genius-lyrics
  "Try to fetch lyrics from Genius. Returns {:source :genius :url ... :lyrics ...} or nil."
  [artist title]
  (let [;; Try direct URL first
        direct-url (genius-search-url artist title)
        resp (fetch-with-retry direct-url)]
    (if (and resp (= 200 (:status resp)))
      (when-let [lyrics (extract-genius-lyrics (:body resp))]
        {:source :genius :url direct-url :lyrics lyrics})
      ;; Fall back to API search
      (when-let [api-url (genius-api-search artist title)]
        (Thread/sleep default-delay-ms)
        (let [resp2 (fetch-with-retry api-url)]
          (when (and resp2 (= 200 (:status resp2)))
            (when-let [lyrics (extract-genius-lyrics (:body resp2))]
              {:source :genius :url api-url :lyrics lyrics})))))))

;; ---------------------------------------------------------------------------
;; AZLyrics fallback
;; ---------------------------------------------------------------------------

(defn azlyrics-direct-url
  "Build a direct AZLyrics URL from artist + title."
  [artist title]
  (let [a (slug-azlyrics artist)
        ;; AZLyrics strips leading "the" from artist
        a (str/replace a #"^the" "")
        t (slug-azlyrics title)]
    (str "https://www.azlyrics.com/lyrics/" a "/" t ".html")))

(defn- extract-azlyrics-lyrics
  "Extract lyrics from AZLyrics HTML. Lyrics follow the usage comment."
  [html]
  (let [;; Find content after the usage comment
        pattern #"(?s)<!-- Usage of azlyrics\.com content.*?-->\s*<div>(.*?)</div>"
        match (re-find pattern html)]
    (when match
      (-> (second match)
          strip-html-tags
          normalize-whitespace))))

(defn- fetch-azlyrics-lyrics
  "Try to fetch lyrics from AZLyrics. Returns map or nil."
  [artist title]
  (let [url (azlyrics-direct-url artist title)
        resp (fetch-with-retry url)]
    (when (and resp (= 200 (:status resp)))
      (when-let [lyrics (extract-azlyrics-lyrics (:body resp))]
        {:source :azlyrics :url url :lyrics lyrics}))))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn fetch-lyrics
  "Fetch lyrics for a track. Tries Genius first, falls back to AZLyrics.
   Returns {:source :genius/:azlyrics :url <str> :lyrics <str>}
   or {:source :none :reason <kw>} if not found.
   Polite: respects a 1.5s delay between requests, retries with backoff on 429/5xx."
  [artist title]
  (or (fetch-genius-lyrics artist title)
      (do (Thread/sleep default-delay-ms)
          (fetch-azlyrics-lyrics artist title))
      {:source :none :reason :not-found}))

;; ---------------------------------------------------------------------------
;; Rich comment — REPL reliability ratchet
;; ---------------------------------------------------------------------------

(comment
  ;; ---- URL slug builders ----
  ;; Evaluate each to verify slug logic against known URLs

  (genius-search-url "Little Simz" "Angel")
  ;; => "https://genius.com/little-simz-angel-lyrics"

  (genius-search-url "Kendrick Lamar" "HUMBLE.")
  ;; => "https://genius.com/kendrick-lamar-humble-lyrics"

  (genius-search-url "JAY-Z" "99 Problems")
  ;; => "https://genius.com/jay-z-99-problems-lyrics"

  (genius-search-url "Drake" "God's Plan")
  ;; => "https://genius.com/drake-gods-plan-lyrics"

  ;; Featured artist stripping
  (genius-search-url "Little Simz" "Point and Kill (feat. Obongjayar)")
  ;; => "https://genius.com/little-simz-point-and-kill-lyrics"

  (genius-search-url "Doja Cat" "Kiss Me More [ft. SZA]")
  ;; => "https://genius.com/doja-cat-kiss-me-more-lyrics"

  (genius-search-url "Jack Harlow" "First Class (with Fergie)")
  ;; => "https://genius.com/jack-harlow-first-class-lyrics"

  ;; AZLyrics URLs
  (azlyrics-direct-url "Little Simz" "Angel")
  ;; => "https://www.azlyrics.com/lyrics/littlesimz/angel.html"

  (azlyrics-direct-url "Kendrick Lamar" "HUMBLE.")
  ;; => "https://www.azlyrics.com/lyrics/kendricklamar/humble.html"

  (azlyrics-direct-url "The Roots" "What They Gonna Do")
  ;; => "https://www.azlyrics.com/lyrics/roots/whattheygonnado.html"

  (azlyrics-direct-url "Little Simz" "Point and Kill (feat. Obongjayar)")
  ;; => "https://www.azlyrics.com/lyrics/littlesimz/pointandkill.html"

  ;; ---- HTML extraction ----
  (strip-html-tags "hello<br>world<br/>line3")
  ;; => "hello\nworld\nline3"

  (decode-entities "rock &amp; roll &#39;til you drop")
  ;; => "rock & roll 'til you drop"

  (normalize-whitespace "\n\nfoo\n\n\n\nbar\n\n\nbaz\n\n")
  ;; => "foo\n\nbar\n\nbaz"

  ;; ---- Live fetch (hits the network!) ----
  ;; Genius API search
  (genius-token) ;; should return your token

  ;; Full fetch — try a known track
  (fetch-lyrics "Kendrick Lamar" "HUMBLE.")
  ;; => {:source :genius :url "..." :lyrics "..."}

  (fetch-lyrics "Little Simz" "Venom")
  ;; => should find lyrics

  ;; Track that probably won't be found
  (fetch-lyrics "Unknown Artist 12345" "Nonexistent Song XYZ")
  ;; => {:source :none :reason :not-found}

  :rcf)
