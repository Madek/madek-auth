(ns madek.auth.state
  (:require
   [cuerdas.core :as str]
   [environ.core :refer [env]]
   [madek.auth.utils.core :refer [presence]]
   [madek.auth.utils.yaml :as yaml]
   [taoensso.timbre :refer [debug info warn error spy]]))

(def cli-options
  [[nil "--passwords-path PASSWORDS-PATH"
    (str "Path to a YAML file with the passphrases of protected private keys, "
         "by the id of the authentication system")
    :default (some-> :passwords-path env presence)]])

;; The passphrases of the private keys of authentication systems, by the id of
;; the authentication system. A private key can be stored protected by a
;; passphrase; the database, its backups and its copies then hold it only in
;; encrypted form, and only this service can use it.
(defonce passwords* (atom {}))

(defn init [options]
  (info "state init with options:" (str (select-keys options [:passwords-path])))
  (when (:passwords-path options)
    (reset! passwords* (or (-> (:passwords-path options) slurp yaml/parse) {}))
    (info "passphrases for the private keys of:"
          (->> @passwords* keys (map name) sort (str/join ", ")))))
