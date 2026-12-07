(ns cldwalker.bb-clis.bin.logseq-publish-graph
  "Publishes a Logseq graph's journals and pages as a static site of quickblog
  posts.

  `create` writes quickblog posts into a quickblog directory's posts/:

  * A post per journal page that has a top-level block that isn't a task. A
    post is named and dated after its journal's day, titled after its journal
    and tagged journal. Its body is the journal's blocks as a nested html list
    where each block shows its tags beside its title and its properties in a
    drawer underneath it. A block's bullet links to its permalink, which the
    site's css shows by itself. Blocks tagged Task are hidden at every level.
  * A post per page that isn't built-in or an alias. A post is named after a
    slug of its page's title, dated after the page's creation and tagged page.
    Its body is the page's properties and a sortable Linked References table of
    the tagged pages and blocks that ref it or its aliases. Its tags are beside
    its title.
  * A post per class that tags a published page or block and per class they
    extend, named after the class e.g. Article.md. It has breadcrumbs up to its
    root class and a sortable table of what it tags and their page refs. A
    classes.md post counts classes by their index, has a collapsible Entities
    section with entity counts and a sortable table of classes, and the class
    hierarchy.
    These are preview posts so they're left out of the index, archive, tags and
    feeds. They're always recreated and ones for classes no longer in the
    graph's posts are deleted.

  `rebuild` recreates posts, deletes posts of journals, pages and classes no
  longer in the graph and re-renders the whole site.

  Graph data comes from ~/logseq/graphs/GRAPH/graph.edn when it exists, which
  logseq-graph-backup writes, and otherwise from `logseq graph export`. Journal
  titles and page creation dates come from `logseq query`. Posts are written by
  `bb quickblog new` with the resources/logseq-publish-graph/post.md Selmer
  template and the site is rendered with that directory's quickblog templates,
  which hold the site's html and css customizations."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [cheshire.core :as json]
            [cldwalker.bb-clis.cli :as cli-util]
            [cldwalker.bb-clis.util.logseq :as logseq-util]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import (java.text Normalizer Normalizer$Form)
           (java.time Instant LocalDate ZoneId)))

(def ^:private templates-dir
  "Resource directory of the post template and the site's quickblog templates"
  "logseq-publish-graph")

(def ^:private post-template (str templates-dir "/post.md"))

(defn- resource-path
  "Filesystem path of `resource`, for bb quickblog options that take one"
  [resource]
  (str (io/file (io/resource resource))))

(defn- read-resource-edn [resource]
  (or (some-> (io/resource resource) slurp edn/read-string)
      (cli-util/error "Unable to find" resource "on classpath")))

;; Links
;; =====

(defn- escape-html [s]
  (str/escape (str s) {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;" \' "&#39;"}))

(defn- link-html [{:keys [title url external?]}]
  (str "<a" (when external? " class=\"external\" target=\"_blank\" rel=\"noopener\"")
       " href=\"" (escape-html url) "\">" (escape-html title) "</a>"))

(defn- slug
  "Converts a page `title` to a lowercase, url and file name safe slug e.g.
  aaron-sanchez-guerra for Aaron Sánchez-Guerra"
  [title]
  (let [s (-> (Normalizer/normalize (str title) Normalizer$Form/NFD)
              (str/replace #"\p{M}" "")
              str/lower-case
              (str/replace #"[^a-z0-9]+" "-")
              (str/replace #"^-|-$" ""))]
    (if (str/blank? s) "page" s)))

(defn- page-files
  "Maps lowercased `titles` to unique post file names without an extension.
  Titles with the same slug, or a slug in `reserved`, get a numeric suffix in
  title order"
  [titles reserved]
  (into {}
        (mapcat (fn [[s titles']]
                  (map-indexed (fn [i title]
                                 (let [n (if (reserved s) (inc i) i)]
                                   [(str/lower-case title) (if (zero? n) s (str s "-" (inc n)))]))
                               titles'))
                (group-by slug (sort titles)))))

(defn- class-files
  "Maps class `idents` to post file names without an extension e.g. Article.
  Errors when names only differ by case since file systems may ignore case"
  [idents]
  (let [files (into {} (map (juxt identity #(str/replace (name %) #"[^A-Za-z0-9_-]+" "-")) idents))]
    (when-let [dupes (seq (keep #(when (> (count (val %)) 1) (val %))
                                (group-by (comp str/lower-case files) idents)))]
      (cli-util/error "These classes would have the same post file:" (pr-str (vec dupes))))
    files))

(defn- journal-date
  "Converts a journal day e.g. 20260510 to its YYYY-MM-DD date"
  [day]
  (let [s (str day)]
    (str (subs s 0 4) "-" (subs s 4 6) "-" (subs s 6 8))))

(def ^:private logseq-schema-urls
  "Schema.org urls of built-in logseq properties that mean the same thing"
  {:logseq.property/description "https://schema.org/description"})

(defn- ident-link
  "Links a :schema or :tagaholic class or property `ident` to its url in its
  index.edn, and built-in properties in [[logseq-schema-urls]] to schema.org.
  Schema.org links are external. Returns nil for other idents"
  [indexes ident]
  (if-let [url (logseq-schema-urls ident)]
    {:title (name ident) :external? true :url url}
    (when-let [[_ site kind] (some->> (namespace ident)
                                      (re-matches #"(schema|tagaholic)\..*(class|property)"))]
      {:title (name ident)
       :external? (= "schema" site)
       :url (or (get-in indexes [site (if (= "class" kind) :classes :properties)
                                 (keyword (name ident)) :build/properties :url])
                (cli-util/error "No" (str site) "index.edn url found for" ident))})))

(defn- class-site
  "Site whose index class `ident` is from, \"schema\" or \"tagaholic\", or nil
  for other classes"
  [ident]
  (some->> (namespace ident) (re-matches #"(schema|tagaholic)\..*class") second))

(defn- ident-html
  "Renders `ident` as `label`, linked when it has an [[ident-link]]"
  [ctx ident label]
  (if-let [link (ident-link (:indexes ctx) ident)]
    (link-html (assoc link :title label))
    (escape-html label)))

(defn- class-link
  "Links a class `ident` to its class post, or nil when it has none"
  [ctx ident]
  (when-let [file (get-in ctx [:class-files ident])]
    {:title (name ident) :url (str file ".html")}))

(defn- class-html
  "Renders class `ident` as `label` linked to its class post, or else like
  [[ident-html]]"
  [ctx ident label]
  (if-let [link (class-link ctx ident)]
    (link-html (assoc link :title label))
    (ident-html ctx ident label)))

;; Nodes
;; =====

(defn- task? [block]
  (contains? (set (:build/tags block)) :logseq.class/Task))

(defn- empty-block? [block]
  (and (str/blank? (:block/title block))
       (every? (comp empty? block) [:build/tags :build/properties :build/children])))

(defn- publishable?
  "Journal `blocks` are published when one of them isn't a task or empty"
  [blocks]
  (boolean (some #(not (or (task? %) (empty-block? %))) blocks)))

(defn- page-node
  "Node for an export page with its title and the url of its post. An alias
  page links to what it's an alias for. Journals and pages without a post have
  no url"
  [ctx {:build/keys [journal] :block/keys [title uuid]}]
  (cond
    journal
    {:title (get-in ctx [:journal-titles journal] (journal-date journal))
     :url (when (contains? (:published-days ctx) journal)
            (str (journal-date journal) ".html"))}
    (get-in ctx [:alias-owners uuid])
    (assoc (get-in ctx [:alias-owners uuid]) :title title)
    :else
    {:title title
     :url (some-> (get-in ctx [:page-files (str/lower-case title)]) (str ".html"))}))

(defn- block-nodes
  "Maps uuids of `blocks` and their descendants to nodes that link to their
  page's post. Blocks hidden by being or being under a task have no url"
  [page-url hidden? blocks]
  (mapcat (fn [{:block/keys [uuid title] :as block}]
            (let [hidden? (or hidden? (task? block) (nil? page-url))]
              (cond->> (block-nodes page-url hidden? (:build/children block))
                uuid
                (cons [uuid {:title title
                             :url (when-not hidden? (str page-url "#" (:publish/id block)))}]))))
          blocks))

(defn- with-block-ids
  "Gives `blocks` and their descendants a :publish/id for their html id, which
  is their uuid or else their position e.g. b-0-2"
  ([blocks] (with-block-ids "b" blocks))
  ([prefix blocks]
   (vec (map-indexed (fn [i block]
                       (let [path (str prefix "-" i)]
                         (cond-> (assoc block :publish/id (str (or (:block/uuid block) path)))
                           (:build/children block) (update :build/children #(with-block-ids path %)))))
                     blocks))))

(defn- class-node
  "Node for a class or property, which links to its class post or its index.edn url"
  [ctx ident title]
  (or (class-link ctx ident) (ident-link (:indexes ctx) ident) {:title title}))

(defn- graph-nodes
  "Maps uuids of an export's pages, blocks, classes and properties to nodes,
  which are maps with a :title and an optional :url"
  [ctx export]
  (into {}
        (concat
         (mapcat (fn [{:keys [page blocks]}]
                   (let [node (page-node ctx page)]
                     (cond->> (block-nodes (:url node) false blocks)
                       (:block/uuid page) (cons [(:block/uuid page) node]))))
                 (:pages-and-blocks export))
         (keep (fn [[ident {:block/keys [uuid title]}]]
                 (when uuid [uuid (class-node ctx ident title)]))
               (merge (:classes export) (:properties export))))))

(defn- alias-uuids [export]
  (set (map second (mapcat :block/alias (concat (map :page (:pages-and-blocks export))
                                                (vals (:classes export))
                                                (vals (:properties export)))))))

(defn- alias-owners
  "Maps alias uuids to nodes of the pages, classes and properties they're an
  alias for"
  [ctx export]
  (into {}
        (for [[ent node] (concat
                          (map (fn [{:keys [page]}] [page (page-node ctx page)])
                               (:pages-and-blocks export))
                          (map (fn [[ident ent]] [ent (class-node ctx ident (:block/title ent))])
                               (merge (:classes export) (:properties export))))
              [_ uuid] (:block/alias ent)]
          [uuid node])))

;; Text
;; ====

(def ^:private ref-re #"\[\[(.+?)\]\]")

(defn- ref-node
  "Node of a page ref's text, which is a uuid or a page title"
  [ctx ref]
  (if-let [uuid (parse-uuid ref)]
    (get-in ctx [:nodes uuid])
    (if-let [day (get-in ctx [:journal-days ref])]
      (page-node ctx {:build/journal day})
      (if-let [page (get-in ctx [:pages-by-name (str/lower-case ref)])]
        (page-node ctx page)
        {:title ref}))))

(defn- plain-title
  "Replaces page refs in `title` with their titles. `seen` refs aren't
  replaced to avoid cycles"
  [ctx title seen]
  (str/replace (str title) ref-re
               (fn [[match ref]]
                 (if-let [node (and (not (seen ref)) (ref-node ctx ref))]
                   (plain-title ctx (:title node) (conj seen ref))
                   match))))

(defn- ref-title
  "Title of a page ref's `node` with the refs in it replaced by their titles"
  [ctx ref node]
  (plain-title ctx (:title node) #{ref}))

(defn- ref-html [ctx ref]
  (if-let [node (ref-node ctx ref)]
    (let [title (ref-title ctx ref node)]
      (if (:url node)
        (link-html (assoc node :title title))
        (escape-html title)))
    (escape-html (str "[[" ref "]]"))))

(defn- ref-target
  "What a page ref's text refers to: its uuid or, for a title, its page's uuid
  or else its page's title when it has a page and otherwise the title"
  [ctx ref]
  (or (parse-uuid ref)
      (when-let [page (get-in ctx [:pages-by-name (str/lower-case ref)])]
        (or (:block/uuid page) (:block/title page)))
      ref))

(defn- entity-refs
  "Distinct [[ref-target]]s of the page refs in a page or block's title and
  description, in the order they appear"
  [ctx {:block/keys [title] :as ent}]
  (->> [title (get-in ent [:build/properties :logseq.property/description])]
       (filter string?)
       (mapcat #(map second (re-seq ref-re %)))
       (map #(ref-target ctx %))
       distinct
       vec))

(def ^:private inline-re
  "Matches a page ref, a markdown link or a url"
  #"\[\[(.+?)\]\]|\[([^\]]+)\]\((https?://[^)\s]+)\)|https?://[^\s<>\"]+")

(defn- inline-html [ctx [match ref link-title link-url]]
  (cond
    ref (ref-html ctx ref)
    link-url (link-html {:title link-title :url link-url :external? true})
    :else (let [[_ url trailing] (re-matches #"(.*?)([.,;:!?)]*)" match)]
            (str (link-html {:title url :url url :external? true})
                 (escape-html trailing)))))

(defn- text-html [s]
  (str/replace (escape-html s) #"\r?\n" "<br>"))

(defn- render-text
  "Renders block or property `text` as html, linking its page refs, markdown
  links and urls. Newlines become <br> so the html has no blank lines"
  [ctx text]
  (let [m (re-matcher inline-re text)]
    (loop [start 0 out []]
      (if (.find m)
        (recur (.end m) (conj out
                              (text-html (subs text start (.start m)))
                              (inline-html ctx (re-groups m))))
        (apply str (conj out (text-html (subs text start))))))))

;; Blocks
;; ======

(declare blocks-html)

(defn- keyword-label
  "Label of a keyword property value e.g. todo for :logseq.property/status.todo"
  [k]
  (last (str/split (name k) #"\.")))

(defn- value-html [ctx v]
  (cond
    (string? v) (render-text ctx v)
    (keyword? v) (ident-html ctx v (keyword-label v))
    (and (vector? v) (= :block/uuid (first v))) (ref-html ctx (str (second v)))
    (and (vector? v) (= :build/page (first v)))
    (let [node (page-node ctx (second v))]
      (if (:url node) (link-html node) (escape-html (:title node))))
    :else (escape-html (pr-str v))))

(defn- unescape-newlines
  "Replaces literal \\n in `s` with newlines. Descriptions imported from
  schema.org have them"
  [s]
  (str/replace s "\\n" "\n"))

(defn- property-html
  "Renders a property as its name and values. Block values are a nested list"
  [ctx [k v]]
  (let [{blocks true values false}
        (group-by #(boolean (and (map? %) (:build/property-value %)))
                  (if (set? v) (sort-by str v) [v]))
        values (cond->> values
                 (= :logseq.property/description k) (map #(cond-> % (string? %) unescape-newlines)))]
    (str "<li><span class=\"property-name\">" (ident-html ctx k (name k)) "</span>: "
         (str/join ", " (map #(value-html ctx %) values))
         (blocks-html ctx blocks)
         "</li>")))

(defn- properties-html [ctx properties]
  (when (seq properties)
    (str "<ul class=\"block-properties\">"
         (str/join (map #(property-html ctx %) (sort-by (comp name key) properties)))
         "</ul>")))

(defn- tags-html [ctx tags]
  (when (seq tags)
    (str "<span class=\"block-tags\">"
         (str/join " " (map #(class-html ctx % (str "#" (name %))) (sort-by name tags)))
         "</span>")))

(defn- block-url
  "A block's url property, which its title links to instead of being shown as a
  property"
  [block]
  (let [url (get-in block [:build/properties :schema.property/url])]
    (when (string? url) url)))

(defn- block-text
  "A block's title as one line of plain text, or its url when it has no title"
  [ctx {:block/keys [title] :as block}]
  (if (str/blank? title)
    (or (block-url block) "")
    (str/replace (plain-title ctx title #{}) #"\s*\n\s*" " ")))

(defn- title-html [ctx {:block/keys [title] :as block}]
  (if-let [url (block-url block)]
    (link-html {:title (block-text ctx block) :url url})
    (render-text ctx (str title))))

(defn- block-html
  "Renders a block with its bullet, tags, properties and children, or nil when
  it's empty or a task. A block with an id has a bullet that links to its
  permalink. Counts rendered blocks and hidden tasks in :stats"
  [ctx {:publish/keys [id] :as block}]
  (cond
    (task? block) (do (swap! (:stats ctx) update :tasks inc) nil)
    (empty-block? block) nil
    :else
    (do (swap! (:stats ctx) update :blocks inc)
        (str "<li" (when id (str " id=\"" id "\"")) ">"
             (if id
               (str "<a class=\"block-bullet\" href=\"#" id "\" aria-label=\"Permalink\"></a>")
               "<span class=\"block-bullet\"></span>")
             (title-html ctx block)
             (tags-html ctx (:build/tags block))
             (properties-html ctx (cond-> (:build/properties block)
                                    (block-url block) (dissoc :schema.property/url)))
             (blocks-html ctx (:build/children block))
             "</li>"))))

(defn- blocks-html [ctx blocks]
  (when-let [items (seq (keep #(block-html ctx %) blocks))]
    (str "<ul class=\"blocks\">\n" (str/join "\n" items) "\n</ul>")))

;; Posts
;; =====

(defn- read-edn-file [file]
  (edn/read-string {:default tagged-literal} (slurp (fs/file file))))

(defn- export-graph
  "Reads `graph`'s :graph-human edn export from its graph.edn if it exists or
  else from `logseq graph export`. `fresh` always exports"
  [graph fresh]
  (let [graph-edn (fs/path (fs/home) "logseq" "graphs" graph "graph.edn")]
    (if (and (not fresh) (fs/exists? graph-edn))
      (read-edn-file graph-edn)
      (let [file (fs/create-temp-file {:prefix "logseq-publish-graph" :suffix ".edn"})
            export (try
                     (when (zero? (:exit (shell {:out :string :continue true}
                                                "logseq" "graph" "export" "-g" graph "-t" "edn"
                                                "-e" "{:export-type :graph-human}" "--file" (str file))))
                       (read-edn-file file))
                     (finally (fs/delete-if-exists file)))]
        (or export (cli-util/error "Unable to export graph" graph))))))

(defn- journal-titles [graph]
  (into {} (logseq-util/logseq-query
            graph
            '[:find ?day ?title :where [?p :block/journal-day ?day] [?p :block/title ?title]]
            nil)))

(defn- page-dates
  "Maps lowercased page names to the YYYY-MM-DD local dates they were created"
  [graph]
  (into {}
        (map (fn [[page-name created]]
               [page-name (str (.toLocalDate (.atZone (Instant/ofEpochMilli created)
                                                      (ZoneId/systemDefault))))]))
        (logseq-util/logseq-query
         graph
         '[:find ?name ?created :where [?p :block/name ?name] [?p :block/created-at ?created]]
         nil)))

(defn- published-page?
  "Non-journal pages are published unless they're built-in or an alias"
  [alias-uuids page]
  (not (or (:build/journal page)
           (get-in page [:build/properties :logseq.property/built-in?])
           (get-in page [:build/properties :logseq.property.user/email])
           (contains? alias-uuids (:block/uuid page)))))

(defn- tagged-blocks
  "`blocks` and their descendants that have tags, skipping tasks and what's under them"
  [blocks]
  (mapcat (fn [block]
            (when-not (task? block)
              (cond->> (tagged-blocks (:build/children block))
                (seq (:build/tags block)) (cons block))))
          blocks))

(defn- tagged-entity
  "Map of a journal or `page`, or of a journal's `block`, with its :tags and its
  :refs from [[entity-refs]]"
  [ctx page block]
  (let [ent (or block page)]
    (cond-> {:tags (:build/tags ent) :refs (entity-refs ctx ent) :page page}
      block (assoc :block block))))

(defn- tagged-entities
  "Published journals, pages and journal blocks that have tags as maps from
  [[tagged-entity]]"
  [ctx export]
  (mapcat (fn [{:keys [page blocks]}]
            (cond
              (:build/journal page)
              (when (contains? (:published-days ctx) (:build/journal page))
                (cond->> (map #(tagged-entity ctx page %) (tagged-blocks blocks))
                  (seq (:build/tags page)) (cons (tagged-entity ctx page nil))))
              (and (seq (:build/tags page)) (published-page? (:alias-uuids ctx) page))
              [(tagged-entity ctx page nil)]))
          (:pages-and-blocks export)))

(defn- class-parents
  "Classes that class `ident` extends, sorted by name so the first one is stable"
  [classes ident]
  (sort-by name (get-in classes [ident :build/class-extends])))

(defn- with-ancestors
  "Set of class `idents` and every class they extend. Errors on an extends cycle"
  [classes idents]
  (letfn [(visit [seen path ident]
            (when (path ident)
              (cli-util/error "Class" ident "has an extends cycle"))
            (if (seen ident)
              seen
              (reduce #(visit %1 (conj path ident) %2)
                      (conj seen ident)
                      (class-parents classes ident))))]
    (reduce #(visit %1 #{} %2) #{} idents)))

(defn- group-by-each
  "Like group-by but `f` returns several keys and an item is in each of their
  groups"
  [f coll]
  (reduce (fn [m x] (reduce #(update %1 %2 (fnil conj []) x) m (f x))) {} coll))

(defn- read-indexes
  "Class and property indexes by site, which [[ident-link]] links idents to"
  []
  {"schema" (read-resource-edn "schema-org-index.edn")
   "tagaholic" (read-resource-edn "tagaholic-me-index.edn")})

(defn- refs-context
  "Context for [[tagged-entities]] and [[linked-refs]], which only needs
  `export`"
  [export]
  (let [ctx {;; From all journals so links between journals work when only some are selected
             :published-days (set (keep #(when (publishable? (:blocks %)) (get-in % [:page :build/journal]))
                                        (:pages-and-blocks export)))
             :alias-uuids (alias-uuids export)
             :pages-by-name (into {} (map (juxt (comp str/lower-case :block/title) identity)
                                          (remove :build/journal (map :page (:pages-and-blocks export)))))}
        entities (tagged-entities ctx export)]
    (assoc ctx
           :tagged-entities entities
           ;; Maps ref targets to the tagged entities that ref them
           :linked-refs (group-by-each :refs entities))))

(defn- graph-context
  "Context for rendering `export`'s posts and links between them"
  [graph export]
  (let [pages (map :page (:pages-and-blocks export))
        titles (journal-titles graph)
        ctx (assoc (refs-context export)
                   :indexes (read-indexes)
                   :classes (:classes export)
                   :journal-titles titles
                   :journal-days (zipmap (vals titles) (keys titles))
                   :page-dates (page-dates graph))
        aliases (:alias-uuids ctx)
        entities (:tagged-entities ctx)
        ;; Ancestors get class posts too so the hierarchy and breadcrumbs link to them
        class-files' (class-files (with-ancestors (:classes export) (distinct (mapcat :tags entities))))
        ;; Class and classes posts take precedence over page posts with the same file name
        reserved (set (map str/lower-case (cons "classes" (vals class-files'))))
        ctx (assoc ctx
                   :class-files class-files'
                   :page-files (page-files (map :block/title (filter #(published-page? aliases %) pages))
                                           reserved))
        ctx (assoc ctx :alias-owners (alias-owners ctx export))]
    (assoc ctx :nodes (graph-nodes ctx export))))

(defn- page-description
  "A page's description as one line of plain text for a post's Description,
  with page refs and markdown links replaced by their titles"
  [ctx page]
  (when-let [description (get-in page [:build/properties :logseq.property/description])]
    (-> (plain-title ctx (unescape-newlines description) #{})
        (str/replace #"\[([^\]]+)\]\(https?://[^)\s]+\)" "$1")
        (str/replace #"\s+" " ")
        str/trim)))

(defn- journal-post [ctx {:keys [page blocks]}]
  (let [day (:build/journal page)
        date (journal-date day)
        stats (atom {:blocks 0 :tasks 0})
        body (blocks-html (assoc ctx :stats stats) blocks)]
    (merge {:type :journal
            :arg date
            :date date
            :file (str date ".md")
            :title (or (get-in ctx [:journal-titles day])
                       (cli-util/error "No title found for journal" date))
            :tags ["journal"]
            :logseq-tags (tags-html ctx (:build/tags page))
            :description (page-description ctx page)
            :publish? (publishable? blocks)
            :entities (count (remove #(or (task? %) (empty-block? %)) blocks))
            :body body}
           @stats)))

(defn- count-label [n singular plural]
  (str n " " (if (= 1 n) singular plural)))

(defn- there-are
  "Starts a sentence that counts `n` things e.g. There are 2 classes"
  [n singular plural]
  (str "There " (if (= 1 n) "is " "are ") (count-label n singular plural)))

(defn- entity-row
  "Table row of a tagged entity: its link, its classes when `class-column?`,
  its page refs except `exclude-refs` and the date of its journal or page. A
  block links to its anchor in its journal's post. The row's data-type has its
  type and its data-refs has its shown refs' titles as a JSON array for
  filtering"
  [ctx {:keys [class-column? exclude-refs]} {:keys [page block refs tags]}]
  (let [node (page-node ctx page)
        day (:build/journal page)
        date (if day (journal-date day) (get-in ctx [:page-dates (str/lower-case (:block/title page))] ""))
        refs (map str (remove (set exclude-refs) refs))
        ref-titles (keep #(some->> (ref-node ctx %) (ref-title ctx %)) refs)]
    {:date date
     :html (str "<tr data-type=\"" (cond block "Block" day "Journal" :else "Page")
                "\" data-refs=\"" (escape-html (json/generate-string ref-titles)) "\"><td>"
                (if block
                  (link-html {:title (block-text ctx block) :url (str (:url node) "#" (:publish/id block))})
                  (link-html node))
                (when class-column?
                  (str "</td><td>" (str/join ", " (map #(class-html ctx % (name %)) (sort-by name tags)))))
                "</td><td>" (str/join ", " (map #(ref-html ctx %) refs))
                "</td><td>" (if block (link-html (assoc node :title date)) date)
                "</td></tr>")}))

(defn- entities-table-html
  "Sortable table of tagged `entities`, newest first, or nil when there are
  none. `class-column?` adds a Class column of their classes and
  `exclude-refs`, which are [[ref-target]]s, are left out of their References
  with a header tooltip saying so. The site's sortable table script sorts its
  columns"
  [ctx entities & {:keys [class-column? exclude-refs] :as opts}]
  ;; sort-by is stable so blocks in the same journal keep their order
  (when-let [rows (seq (sort-by :date #(compare %2 %1) (map #(entity-row ctx opts %) entities)))]
    (str "<table class=\"sortable class-entities\">\n"
         "<thead><tr><th>Name</th>" (when class-column? "<th>Class</th>")
         (if (seq exclude-refs)
           (str "<th title=\"This column shows all references except for the current page to minimize "
                "redundant info.\">References</th>")
           "<th>References</th>")
         "<th data-order=\"desc\">Date</th></tr></thead>\n"
         "<tbody>\n" (str/join "\n" (map :html rows)) "\n</tbody>\n</table>")))

(defn- page-targets
  "[[ref-target]]s that ref `page`: its uuid or else its title, and its aliases"
  [{:block/keys [uuid title] :as page}]
  (cons (or uuid title) (map second (:block/alias page))))

(defn- linked-refs
  "Tagged entities that ref `page` or its aliases, except the page itself"
  [ctx page]
  (->> (page-targets page)
       (mapcat (:linked-refs ctx))
       (remove #(and (= page (:page %)) (nil? (:block %))))
       distinct))

(defn- page-post
  "Post of a page's properties with its tags beside its title and a Linked
  References table of [[linked-refs]] with their count. Unlike blocks, a page's
  url is shown as a property"
  [ctx {:block/keys [title] :as page}]
  (let [properties (properties-html ctx (:build/properties page))
        linked (linked-refs ctx page)
        table (entities-table-html ctx linked :class-column? true :exclude-refs (page-targets page))]
    {:type :page
     :arg title
     :date (or (get-in ctx [:page-dates (str/lower-case title)])
               (cli-util/error "No creation date found for page" title))
     :file (str (get-in ctx [:page-files (str/lower-case title)]) ".md")
     :title title
     :tags ["page"]
     :logseq-tags (tags-html ctx (:build/tags page))
     :description (page-description ctx page)
     :publish? true
     :body (not-empty (str/join "\n" (cond-> []
                                        properties (conj (str "<div class=\"page-properties\">" properties "</div>"))
                                        table (conj (str "<h2>Linked References</h2>\n"
                                                         "<p class=\"linked-refs-count\">"
                                                         (count-label (count linked) "entity" "entities") "</p>\n"
                                                         table)))))
     :blocks 0
     :tasks 0}))

(defn- breadcrumbs-html
  "Links to the classes that class `ident` extends, from the root class e.g.
  Thing down to its parent, followed by its title. A class with multiple
  parents is followed through its first one"
  [ctx ident title]
  (when-let [ancestors (seq (reverse (rest (take-while some? (iterate #(first (class-parents (:classes ctx) %))
                                                                      ident)))))]
    (str "<p class=\"breadcrumbs\">"
         (str/join " &gt; " (concat (map #(link-html (class-link ctx %)) ancestors) [(escape-html title)]))
         "</p>\n")))

(defn- class-post
  "Preview post of a class's breadcrumbs, properties and a table of what it
  tags"
  [ctx class-entities ident]
  (let [ent (get-in ctx [:classes ident])
        title (or (:block/title ent) (name ident))
        entities (get class-entities ident [])
        properties (properties-html
                    ctx (or (not-empty (:build/properties ent))
                            (some->> (ident-link (:indexes ctx) ident) :url (hash-map :schema.property/url))))
        table (entities-table-html ctx entities)]
    {:type :class
     :arg title
     :date (get-in ctx [:page-dates (str/lower-case title)] (str (LocalDate/now)))
     :file (str (get-in ctx [:class-files ident]) ".md")
     :title title
     :tags []
     :preview true
     :description (page-description ctx ent)
     :publish? true
     :body (str (breadcrumbs-html ctx ident title)
                (when properties (str "<div class=\"page-properties\">" properties "</div>\n"))
                "<p class=\"class-count\">" (count-label (count entities) "entity" "entities") "</p>"
                (when table (str "\n" table)))
     :blocks 0
     :tasks 0}))

(defn- class-hierarchy-html
  "Nested lists of class `idents` linked to their class posts, from the root
  class e.g. Thing down. Classes with subclasses are open <details> so they
  collapse without js. Classes are sorted by name and a class with multiple
  parents is under each of them"
  [ctx idents]
  (let [parents (into {} (map (juxt identity #(class-parents (:classes ctx) %))) idents)
        sort-idents #(sort-by (comp str/lower-case name) %)
        children (update-vals (reduce-kv (fn [m child ps] (reduce #(update %1 %2 (fnil conj []) child) m ps))
                                         {} parents)
                              sort-idents)
        item (fn item [ident]
               (let [link (link-html (class-link ctx ident))]
                 (str "<li>"
                      (if-let [child-idents (children ident)]
                        (str "<details open><summary>" link "</summary>"
                             "<ul>" (str/join (map item child-idents)) "</ul></details>")
                        link)
                      "</li>")))]
    (str "<ul class=\"class-hierarchy\">"
         (str/join (map item (sort-idents (filter (comp empty? parents) idents))))
         "</ul>")))

(defn- classes-summary
  "Sentence counting class `idents` by the index they're from"
  [idents]
  (let [sites (frequencies (map class-site idents))
        site-counts (cond-> [(str (get sites "schema" 0) " schema.org")
                             (str (get sites "tagaholic" 0) " tagaholic.me")]
                      (sites nil) (conj (str (sites nil) " other")))]
    (str (there-are (count idents) "class" "classes") " with "
         (str/join ", " (butlast site-counts)) " and " (last site-counts) " classes.")))

(defn- entities-summary
  "Sentence counting tagged `entities` by whether they're pages or blocks.
  Journals are pages"
  [entities]
  (let [blocks (count (filter :block entities))]
    (str (there-are (count entities) "entity" "entities") " with "
         (count-label (- (count entities) blocks) "page entity" "page entities") " and "
         (count-label blocks "block entity" "block entities") ".")))

(defn- classes-post
  "Preview post of class counts, a collapsible Entities section of entity
  counts and a sortable table of classes with how many entities they tag, and
  the class hierarchy"
  [ctx class-entities]
  (let [idents (keys (:class-files ctx))
        ;; Ancestors that tag nothing are only in the hierarchy
        tagging (filter class-entities idents)]
    {:type :classes
     :arg "classes"
     :date (str (LocalDate/now))
     :file "classes.md"
     :title "Classes"
     :tags []
     :preview true
     :publish? true
     :body (str "<p>" (classes-summary idents) "</p>\n"
                "<details class=\"section\" open><summary><h2>Entities</h2></summary>\n"
                "<p>" (entities-summary (distinct (mapcat val class-entities))) "</p>\n"
                "<table class=\"sortable classes\">\n"
                "<thead><tr><th>Class</th><th data-order=\"desc\">Entities</th></tr></thead>\n<tbody>\n"
                (str/join "\n" (for [ident (sort-by (juxt #(- (count (class-entities %))) name) tagging)]
                                 (str "<tr><td>" (link-html (class-link ctx ident)) "</td><td>"
                                      (count (class-entities ident)) "</td></tr>")))
                "\n</tbody>\n</table>\n</details>\n"
                "<h2>Hierarchy</h2>\n" (class-hierarchy-html ctx idents))
     :blocks 0
     :tasks 0}))

(defn- select-posts
  "Selects `posts` whose journal date, page title or class name is in `args`,
  or all `posts` when there are no `args`. Errors on args that aren't in the
  graph"
  [posts args]
  (if (empty? args)
    posts
    (let [by-arg (into {} (map (juxt (comp str/lower-case :arg) identity) posts))
          args' (distinct (map str/lower-case args))]
      (when-let [unknown (seq (remove by-arg args'))]
        (cli-util/error "These are not journal dates, pages or classes in the graph:"
                        (pr-str (vec (sort unknown)))))
      (map by-arg args'))))

(defn- graph-posts
  "Reads `graph` and returns a post for each of its journals, published pages
  and classes. Only posts with :publish? are written"
  [{:keys [graph fresh]}]
  (let [export (-> (export-graph graph fresh)
                   (update :pages-and-blocks (partial mapv #(update % :blocks with-block-ids))))
        ctx (graph-context graph export)
        {journals true pages false} (group-by (comp boolean :build/journal :page)
                                              (:pages-and-blocks export))
        class-entities (group-by-each :tags (:tagged-entities ctx))]
    (concat (map #(journal-post ctx %) (sort-by (comp :build/journal :page) journals))
            (->> (map :page pages)
                 (filter #(published-page? (:alias-uuids ctx) %))
                 (sort-by :block/title)
                 (map #(page-post ctx %)))
            (map #(class-post ctx class-entities %) (sort-by name (keys (:class-files ctx))))
            (when (seq class-entities) [(classes-post ctx class-entities)]))))

(defn- site-dir [dir]
  (let [dir (fs/expand-home dir)]
    (when-not (fs/directory? dir) (cli-util/error "Directory" (str dir) "does not exist"))
    dir))

(defn- post-path [dir post]
  (fs/path dir "posts" (:file post)))

(defn- summary-post?
  "Class and classes posts summarize other posts so they're always recreated
  and removed when stale"
  [post]
  (contains? #{:class :classes} (:type post)))

(defn- quickblog-new-args
  "Args for `bb quickblog new`. Options it doesn't know are passed to the post
  template"
  [template-file {:keys [file title date tags preview logseq-tags description entities body] :as post}]
  (cond-> (into ["bb" "quickblog" "new" "--file" file "--title" title "--date" date
                 "--template-file" template-file "--tags"]
                tags)
    preview (conj "--preview" "true")
    (summary-post? post) (conj "--summary" "true")
    logseq-tags (conj "--logseq-tags" logseq-tags)
    description (conj "--description" description)
    entities (conj "--entities" (str entities))
    body (conj "--body" body)))

(defn- run-quickblog
  "Runs `bb quickblog` with `args` in `dir`. Its output is only shown when
  `verbose` or when it fails"
  [dir verbose args]
  (let [cmd (into ["bb" "quickblog"] args)]
    (if verbose
      (apply shell {:dir (str dir)} cmd)
      (let [{:keys [exit out err]} (apply shell {:dir (str dir) :out :string :err :string :continue true} cmd)]
        (when-not (zero? exit)
          (print out)
          (binding [*out* *err*] (print err) (flush))
          (cli-util/error "bb quickblog" (first args) "failed with exit code" exit))))))

(defn- write-posts
  "Writes `posts` with `bb quickblog new`, or only lists them when `pretend`,
  and reports created journals, pages, classes and blocks and tasks hidden from
  them and from `unpublished` journals"
  [posts unpublished dir {:keys [pretend verbose]}]
  (let [template-file (resource-path post-template)
        counts (frequencies (map :type posts))]
    (doseq [post posts]
      (if pretend
        (println "Would create" (str (post-path dir post)))
        (run-quickblog dir verbose (drop 2 (quickblog-new-args template-file post)))))
    (println (if pretend "Would create" "Created")
             (str (get counts :journal 0) " journals, " (get counts :page 0) " pages and "
                  (get counts :class 0) " classes with")
             (reduce + (map :blocks posts)) "blocks in" (str (fs/path dir "posts")))
    (println "Hid" (reduce + (map :tasks (concat posts unpublished))) "tasks")))

(defn- post-headers
  "Header lines of a post file, which end at its first blank line"
  [file]
  (with-open [rdr (io/reader (fs/file file))]
    (doall (take-while (complement str/blank?) (line-seq rdr)))))

(defn- summary-file?
  "Whether a post file has the Logseq-summary header that class and classes
  posts are written with"
  [file]
  (boolean (some #(re-matches #"Logseq-summary:\s*true" %) (post-headers file))))

(defn- graph-file?
  "Whether a post file is a class or classes post or, by its only tag, a
  journal or page post"
  [file]
  (boolean (some #(re-matches #"Logseq-summary:\s*true|Tags:\s*(journal|page)\s*" %) (post-headers file))))

(defn- remove-stale-posts
  "Deletes posts in `dir` that `stale-file?` and that aren't in `all-posts`,
  e.g. for classes that no longer tag anything or for deleted pages, or only
  lists them when `pretend`"
  [dir all-posts stale-file? pretend]
  (let [current (set (map (comp str/lower-case :file) all-posts))
        stale (->> (fs/glob (fs/path dir "posts") "*.md")
                   (remove #(contains? current (str/lower-case (fs/file-name %))))
                   (filter stale-file?)
                   (sort-by str))]
    (doseq [file stale]
      (if pretend
        (println "Would delete stale" (str file))
        (do (fs/delete file) (println "Deleted stale" (str file)))))))

(defn- create [{:keys [dir pretend args] :as opts}]
  (let [dir (site-dir dir)
        all-posts (graph-posts opts)
        {publish true unpublished false} (group-by :publish? (select-posts all-posts args))
        {existing true new-posts false}
        (group-by #(and (not (summary-post? %)) (fs/exists? (post-path dir %))) publish)]
    (remove-stale-posts dir all-posts summary-file? pretend)
    (when-not pretend
      (run! #(fs/delete-if-exists (post-path dir %)) (filter summary-post? new-posts)))
    (write-posts new-posts unpublished dir opts)
    (when (seq existing)
      (println "Skipped" (count existing) "posts that already exist"))))

(defn- run-site-quickblog
  "Runs `bb quickblog` with `args` on the site in `dir`, or only reports it
  when `pretend`"
  [dir {:keys [pretend verbose]} & args]
  (if pretend
    (println "Would run" (pr-str (str/join " " (into ["bb" "quickblog"] args))) "in" (str dir))
    (run-quickblog dir verbose args)))

(def ^:private html-page-markers
  "Text that only a rendered html page of the given type has. Journal and page
  posts link to their quickblog tag page and class posts have their count"
  {:journal "tags/journal.html"
   :page "tags/page.html"
   :class "class=\"class-count\""})

(defn- class-namespace
  "Graph namespace e.g. :schema of the first of `indexes` with a class named
  `class-name` whose url a class page's `html` links to, or nil when none do.
  Urls tell apart classes with the same name in different indexes"
  [indexes class-name html]
  (some (fn [index]
          (when-let [url (get-in index [:classes (keyword class-name) :build/properties :url])]
            (when (str/includes? html (str "href=\"" (escape-html url) "\""))
              (:graph-namespace index))))
        indexes))

(def ^:private entity-row-re
  "Matches the start of a class post's table row, capturing its entity's type
  and url"
  #"<tr data-type=\"(Page|Journal|Block)\"[^>]*><td><a[^>]* href=\"([^\"]*)\">")

(defn- class-pages-stats
  "Counts `class-pages`, a map of class names to their html, by the index
  their class is from, in index order with classes from no index last, and
  counts the distinct pages and blocks they tag. Journals count as pages"
  [class-pages]
  (let [indexes (map (read-indexes) ["tagaholic" "schema"])
        namespaces (frequencies (map (fn [[class-name html]] (class-namespace indexes class-name html))
                                     class-pages))
        ;; An entity tagged with several classes is in each of their tables
        entity-types (into {} (mapcat #(map (fn [[_ type url]] [url type]) (re-seq entity-row-re (val %))))
                           class-pages)]
    {:class-namespaces (cond-> (mapv #(let [ns (:graph-namespace %)] [(name ns) (get namespaces ns 0)])
                                     indexes)
                         (namespaces nil) (conj ["others" (namespaces nil)]))
     :entities (frequencies (map #(if (= "Block" %) :block :page) (vals entity-types)))}))

(defn- site-stats
  "Counts a site's rendered html pages in public/ by type, along with
  [[class-pages-stats]]"
  [dir]
  (let [files (into {} (map (juxt #(fs/strip-ext (fs/file-name %)) (comp slurp fs/file)))
                    (fs/glob (fs/path dir "public") "*.html"))]
    (merge {:html (count files)}
           (update-vals html-page-markers (fn [marker] (count (filter #(str/includes? % marker) (vals files)))))
           (class-pages-stats (filter #(str/includes? (val %) (:class html-page-markers)) files)))))

(defn- stats-message [{:keys [html journal page class class-namespaces entities]}]
  (let [{pages :page blocks :block :or {pages 0 blocks 0}} entities]
    (str html " html pages: " journal " journals, " page " pages, " class " classes and "
         (- html journal page class) " others\n"
         class " classes: " (str/join ", " (map (fn [[label n]] (str n " " label)) class-namespaces)) "\n"
         (+ pages blocks) " entities: " pages " pages, " blocks " blocks")))

(defn- rebuild [{:keys [dir pretend args] :as opts}]
  (let [dir (site-dir dir)
        all-posts (graph-posts opts)
        posts (select-posts all-posts args)
        {publish true unpublished false} (group-by :publish? posts)
        ;; Includes unpublished journals so their stale posts are removed
        existing-files (filter fs/exists? (map #(post-path dir %) posts))
        ;; quickblog watch's cache, which clean doesn't remove
        watch-cache-dir (fs/path dir ".work" "dev")]
    (run-site-quickblog dir opts "clean")
    (remove-stale-posts dir all-posts graph-file? pretend)
    (if pretend
      (println "Would delete" (count existing-files) "posts and" (str watch-cache-dir))
      (do (run! fs/delete existing-files)
          (fs/delete-tree watch-cache-dir)))
    (write-posts publish unpublished dir opts)
    (run-site-quickblog dir opts "render" "--templates-dir" (resource-path templates-dir))
    (when-not pretend
      (println (str "Generated " (stats-message (site-stats dir)))))))

(defn- stats [{:keys [dir]}]
  (println (stats-message (site-stats (site-dir dir)))))

(defn- print-refs
  "Prints a table of published pages with linked references and how many they
  have, most first. Reads the graph like [[export-graph]] without fresh"
  [{:keys [graph]}]
  (let [export (export-graph graph false)
        ctx (refs-context export)
        rows (->> (map :page (:pages-and-blocks export))
                  (filter #(published-page? (:alias-uuids ctx) %))
                  (keep #(let [n (count (linked-refs ctx %))]
                           (when (pos? n) {"Name" (:block/title %) "Count" n})))
                  (sort-by (juxt #(- (get % "Count")) #(str/lower-case (get % "Name")))))]
    (if (seq rows)
      (pprint/print-table ["Name" "Count"] rows)
      (println "No page posts have linked references"))))

(def ^:private common-spec
  {:graph {:alias :g
           :coerce :string
           :default "personal"
           :desc "Graph to publish"
           :complete-fn logseq-util/complete-graphs}
   :dir {:alias :d
         :default "~/code/repo/knowledge-graph"
         :desc "quickblog directory whose posts/ is written to"}
   :pretend {:alias :n
             :coerce :boolean
             :desc "Only report what would be done"}
   :verbose {:alias :v
             :coerce :boolean
             :desc "Show bb quickblog's output, which is otherwise only shown when it fails"}
   :fresh {:alias :f
           :coerce :boolean
           :desc "Export the graph even if ~/logseq/graphs/GRAPH/graph.edn exists"}
   :args {:coerce [:string]
          :desc "Journal dates as YYYY-MM-DD, page titles or class names. Defaults to all"}})

(def ^:private table
  [{:cmds ["create"]
    :fn (fn [{:keys [opts]}] (create opts))
    :spec common-spec
    :args->opts (repeat :args)
    :doc "Create a quickblog post for each journal that has a top-level block
  that isn't a task, for each page that isn't built-in or an alias and for each
  class that tags them, or only the given ones. Existing journal and page posts
  are left unchanged. Class posts are always recreated."}
   {:cmds ["rebuild"]
    :fn (fn [{:keys [opts]}] (rebuild opts))
    :spec common-spec
    :args->opts (repeat :args)
    :doc "Recreate posts for all or the given journals, pages and classes and
  render the site from scratch: runs `bb quickblog clean`, deletes their posts,
  posts of journals, pages and classes no longer in the graph and watch's cache,
  creates them and runs `bb quickblog render` with this CLI's templates. Other
  posts are left alone. Stop `bb quickblog watch` first."}
   {:cmds ["stats"]
    :fn (fn [{:keys [opts]}] (stats opts))
    :spec (select-keys common-spec [:dir])
    :doc "Count the site's rendered html pages in public/ by journal, page,
  class and other, its class pages by the index their class is from and the
  pages and blocks they tag"}
   {:cmds ["refs"]
    :fn (fn [{:keys [opts]}] (print-refs opts))
    :spec (select-keys common-spec [:graph])
    :doc "List page posts that have linked references with how many they have,
  most first. Reads ~/logseq/graphs/GRAPH/graph.edn"}])

(defn -main [& args]
  (cli/dispatch table args {:prog "logseq-publish-graph" :help true}))
