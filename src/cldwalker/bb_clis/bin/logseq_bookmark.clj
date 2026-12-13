(ns cldwalker.bb-clis.bin.logseq-bookmark
  "Bookmark a URL by upserting a block with url/description properties and a tag."
  (:require [babashka.cli :as cli]
            [babashka.process :refer [shell]]
            [cldwalker.bb-clis.util.html :refer [fetch-title]]
            [cldwalker.bb-clis.util.logseq :as logseq-util]))

(defn- command [{:keys [opts]}]
  (let [{:keys [url graph description deadline referrerURL tag content pretend]} opts
        properties (cond-> {"url" url}
                     description (assoc "description" description)
                     deadline (assoc "deadline" deadline)
                     referrerURL (assoc "referrerURL" referrerURL))]
    (if pretend
      (println "Would add:" {:title (or content (fetch-title url) "Untitled")
                             :properties properties
                             :tags [tag]})
      (shell "logseq" "upsert" "block"
             "-g" graph
             "-c" (or content (fetch-title url) "Untitled")
             "--update-properties" (pr-str properties)
             "--update-tags" (pr-str [tag])))))

(def ^:private spec
  {:url {:positional true :coerce :string :desc "URL to bookmark" :require true}
   :graph {:alias :g
           :desc "Graph name"
           :default "personal"
           :complete-fn logseq-util/complete-graphs}
   :description {:alias :d :desc "Description for node"}
   :deadline {:alias :D :desc "Deadline for node"}
   :tag {:alias :t :desc "Tag for node" :default "Task"}
   :referrerURL {:alias :r :desc "Referrer URL for node"}
   :content {:alias :c :desc "Block content (default: fetched <title> or \"Untitled\")"}
   :pretend {:alias :n :desc "Print what would be added"}})

(defn -main [& args]
  (cli/dispatch [{:cmds [] :fn command :spec spec :args->opts [:url] :restrict-args true}]
                args
                {:prog "logseq-bookmark" :help true}))
