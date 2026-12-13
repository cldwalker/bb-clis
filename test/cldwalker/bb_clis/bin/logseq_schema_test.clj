(ns cldwalker.bb-clis.bin.logseq-schema-test
  (:require [cldwalker.bb-clis.bin.logseq-schema :as schema]
            [cldwalker.bb-clis.test.logseq-migrate-fake :as fake]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private graph-state
  "A graph with user Person and alternateName conflicts, a user class extending
  Person, a non-conflicting user class, and an alias on Person"
  {:classes [["Person" :user.class/Person-x fake/person-uuid]
             ["Kid" :user.class/Kid-z fake/kid-uuid]]
   :properties [["alternateName" :user.property/alternateName-y fake/alt-uuid :default]]
   :tagged {:user.class/Person-x [fake/page-entity]}
   :valued {:user.property/alternateName-y [(assoc fake/block-entity :user.property/alternateName-y {:block/title "Al"})]}
   :extends [[:user.class/Kid-z 12 fake/kid-uuid :user.class/Person-x]]
   :aliases [[:user.class/Person-x fake/alias-uuid]]
   :db-ids {:user.class/Person-x 10 :user.property/alternateName-y 11}
   :existing #{:schema.class/Thing :schema.property/url}
   :uuids {:schema.class/Person fake/new-person-uuid}})

(defn- run-migrate [opts]
  (fake/run graph-state #(#'schema/migrate opts)))

(deftest migrate-pretend
  (let [{:keys [out imports shells]} (run-migrate {:graph "g" :pretend true})]
    (testing "previews conflicts and their association counts without changing the graph"
      (is (= [] imports))
      (is (= [] shells))
      (is (str/includes? out "- 1 properties: alternateName\n- 1 classes: Person\n"))
      (is (str/includes? out "2 entities associated 2 times"))
      (is (str/includes? out "  alternateName - 1\n  Person - 1\n")))))

(deftest migrate-imports
  (let [{:keys [imports]} (run-migrate {:graph "g"})
        [rename add copy] imports]
    (is (= 3 (count imports)))
    (testing "renames originals out of the way"
      (is (= {:pages-and-blocks [{:page {:block/uuid fake/person-uuid :block/title "logseq-schema.Person" :build/properties {}}}
                                 {:page {:block/uuid fake/alt-uuid :block/title "logseq-schema.alternateName" :build/properties {}}}]}
             rename)))
    (testing "adds the schema.org replacements"
      (is (= #{:schema.class/Person} (set (keys (:classes add)))))
      (is (= #{:schema.property/alternateName :schema.property/url} (set (keys (:properties add))))))
    (testing "copies tags, values, extends and aliases onto the replacements"
      (is (= {:properties {:schema.property/alternateName
                           {:block/title "alternateName" :logseq.property/type :default :db/cardinality :db.cardinality/one}}
              :pages-and-blocks
              [{:page {:block/uuid fake/page-uuid :build/tags [:schema.class/Person]}}
               {:page {:block/uuid fake/kid-uuid :build/properties {:logseq.property.class/extends #{:schema.class/Person}}}}
               {:page {:block/uuid fake/new-person-uuid :block/alias #{[:block/uuid fake/alias-uuid]} :build/properties {}}}
               {:page {:block/uuid fake/page-uuid}
                :blocks [{:block/uuid fake/block-uuid :block/title "b"
                          :build/properties {:schema.property/alternateName "Al"}}]}]}
             copy)))))

(deftest migrate-class-and-property-schemas
  (let [state (assoc graph-state
                     :class-properties [[13 :user.class/Contact-w :user.property/alternateName-y]
                                        ;; an original's own class properties go away with it
                                        [10 :user.class/Person-x :user.property/alternateName-y]]
                     :property-classes [[14 :user.property/knows-v :user.class/Person-x]
                                        [14 :user.property/knows-v :user.class/Kid-z]
                                        ;; an original's own property classes go away with it
                                        [11 :user.property/alternateName-y :user.class/Person-x]])]
    (testing "classes with an original class property and properties restricted to an original class get the replacements"
      (is (= [["logseq" "upsert" "tag" "-g" "g" "--id" "13" "--add-properties" "[:schema.property/alternateName]"]
              ["logseq" "upsert" "page" "-g" "g" "--id" "14" "--update-properties"
               "{:logseq.property/classes [:schema.class/Person :user.class/Kid-z :user.class/Person-x]}"]]
             (:shells (fake/run state #(#'schema/migrate {:graph "g"}))))))
    (testing "--pretend doesn't update them"
      (is (= [] (:shells (fake/run state #(#'schema/migrate {:graph "g" :pretend true}))))))))

(deftest migrate-keeps-originals
  (testing "without --delete-existing, the originals and their associations are left alone"
    (let [{:keys [out shells error]} (run-migrate {:graph "g"})]
      (is (nil? error))
      (is (= [] shells))
      (is (str/includes? out "Kept the originals")))))

(deftest migrate-removes-originals
  (let [{:keys [shells]} (run-migrate {:graph "g" :delete-existing true})]
    (is (= [["logseq" "upsert" "page" "-g" "g" "--id" "20" "--remove-tags" "[:user.class/Person-x]"]
            ["logseq" "upsert" "block" "-g" "g" "--id" "21" "--remove-properties" "[:user.property/alternateName-y]"]
            ["logseq" "upsert" "page" "-g" "g" "--id" "12" "--update-properties" "{:logseq.property.class/extends [:schema.class/Person]}"]
            ["logseq" "remove" "property" "-g" "g" "--id" "11"]
            ["logseq" "remove" "tag" "-g" "g" "--id" "10"]]
           shells))))

(deftest migrate-incomplete
  (testing "errors without removing originals when entities are still associated"
    (let [{:keys [error shells]} (fake/run (assoc graph-state :remaining 1)
                                           #(#'schema/migrate {:graph "g" :delete-existing true}))]
      (is (str/includes? error "Migration incomplete"))
      (is (not-any? #(= "remove" (second %)) shells)))))

(deftest migrate-nothing
  (is (str/includes? (:out (fake/run (assoc graph-state :classes [] :properties []) #(#'schema/migrate {:graph "g"})))
                     "No user classes or properties found to migrate.")))

(deftest migrate-skips-index-entities
  (testing "classes and properties already from schema.org aren't conflicts"
    (let [state (-> graph-state
                    (update :classes conj ["Thing" :schema.class/Thing #uuid "00000000-0000-0000-0000-000000000030"])
                    (update :properties conj ["url" :schema.property/url #uuid "00000000-0000-0000-0000-000000000031" :url]))
          {:keys [out]} (fake/run state #(#'schema/migrate {:graph "g" :pretend true}))]
      (is (str/includes? out "- 1 properties: alternateName\n- 1 classes: Person\n")))))

(deftest add-schema
  (let [state {:existing #{:schema.class/Thing :schema.property/url}}]
    (testing "imports a new class but not its existing ancestor, declaring the url it uses"
      (let [{:keys [out imports]} (fake/run state #(#'schema/add-schema ["Person"] {:graph "g"}))
            [edn] imports]
        (is (str/includes? out "Adding 1 class and 0 properties - [:Person]"))
        (is (= [:schema.class/Person] (keys (:classes edn))))
        (is (= #{:schema.class/Thing} (get-in edn [:classes :schema.class/Person :build/class-extends])))
        (is (= {:schema.property/url {:block/title "url" :logseq.property/type :url :db/cardinality :db.cardinality/one}}
               (:properties edn)))))
    (testing "--pretend prints the EDN instead of importing it"
      (let [{:keys [out imports]} (fake/run state #(#'schema/add-schema ["Person"] {:graph "g" :pretend true}))]
        (is (= [] imports))
        (is (= (first (:imports (fake/run state #(#'schema/add-schema ["Person"] {:graph "g"}))))
               (edn/read-string (subs out (str/index-of out "{")))))))
    (testing "errors on args that aren't in schema.org"
      (is (= "These are not properties or classes in schema.org: [:Nope]"
             (:error (fake/run state #(#'schema/add-schema ["Person" "Nope"] {:graph "g"}))))))))
