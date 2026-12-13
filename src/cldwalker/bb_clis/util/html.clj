(ns cldwalker.bb-clis.util.html
  "HTML utility functions."
  (:require [babashka.http-client :as http])
  (:import [org.jsoup Jsoup]))

(defn- parse-title
  "Returns the `<title>` text of an HTML string with entities decoded and
  whitespace normalized, or nil if there is no title"
  [html]
  (not-empty (.title (Jsoup/parse html))))

(defn fetch-title
  "Fetches URL and returns its `<title>`, or nil if it can't be fetched or has
  none. Prints what it found"
  [url]
  (try
    (let [title (parse-title (or (:body (http/get url {:timeout 5000})) ""))]
      (println "Fetched title:" (pr-str title))
      (or title
          (do (println "Unable to find url's title") nil)))
    (catch java.net.http.HttpTimeoutException _
      (println "Timed out while fetching url for title")
      nil)
    (catch Exception _
      (println "Unable to find url's title")
      nil)))
