(ns madek.auth.db.settings
  (:require
   [clj-yaml.core :as yaml]
   [clojure.string :as string]
   [environ.core :refer [env]]
   [honey.sql :refer [format] :rename {format sql-format}]
   [honey.sql.helpers :as sql]
   [madek.auth.db.core :refer [get-ds]]
   [madek.auth.db.type-conversion]
   [madek.auth.utils.cli :refer [long-opt-for-key]]
   [next.jdbc :as jdbc]
   [next.jdbc.connection :as connection]
   [next.jdbc.result-set :as jdbc-rs]
   [taoensso.timbre :refer [debug info warn error spy]]))

;; The settings file of the instance holds its secrets: the master secret,
;; the database password, API keys. This service needs one value from it, the
;; address of the instance for the links in its e-mails. Only the keys named
;; here are kept; the rest of the file never leaves `init`, and nothing of
;; the file is logged.
(def YAML_SETTINGS_KEYS [:madek_external_base_url])

(def DEFAULT_SETTINGS_FILES ["../config/settings.local.yml"
                             "../config/settings.yml"])

(def settings-file-key :settings-file)

(def cli-options
  [[nil (long-opt-for-key settings-file-key)
    (str "The settings file of the instance; without it the first of "
         (string/join ", " DEFAULT_SETTINGS_FILES) " that exists")
    :default (some-> settings-file-key env)]])

(defonce yaml-settings (atom nil))

(defn- settings-file [options]
  (or (some-> (settings-file-key options) string/trim not-empty)
      (some #(when (.exists (java.io.File. ^String %)) %) DEFAULT_SETTINGS_FILES)))

(defn init
  ([] (init {}))
  ([options]
   (reset! yaml-settings
           (try
             (if-let [file (settings-file options)]
               (let [settings (-> file slurp yaml/parse-string
                                  (select-keys YAML_SETTINGS_KEYS))]
                 (info "Settings file" file "- taken from it:" (vec (keys settings)))
                 settings)
               (warn "No settings file found, tried" DEFAULT_SETTINGS_FILES))
             (catch Exception e
               (warn (str "Error reading the settings file: " (.getMessage e))))))))

(def selected-columns
  [:brand_logo_url
   :brand_texts
   :site_titles
   :default_locale
   :available_locales
   :sitemap])

(defn settings [tx]
  (or (-> (apply sql/select selected-columns)
          (sql/from :app_settings)
          (sql/where [:= :id 0])
          sql-format
          (#(jdbc/execute-one! tx %)))
      (warn "There seem to be no (app-) settings; this instance might not be set up properly.")))

(defn smtp-settings [tx]
  (or (-> (sql/select [:default_from_address :smtp_default_from_address])
          (sql/from :smtp_settings)
          (sql/where [:= :id 0])
          sql-format
          (#(jdbc/execute-one! tx %)))
      (warn "There seem to be no smtp_settings; this instance might not be set up properly.")))

(defn wrap
  ([handler]
   (fn [request]
     (wrap handler request)))
  ([handler {tx :tx :as request}]
   (handler (assoc request :settings
                   (merge @yaml-settings
                          (settings tx)
                          (smtp-settings tx))))))
