(ns madek.auth.resources.sign-in.auth-systems.auth-system.password.sign-in
  (:require
   [cuerdas.core :as str]
   [honey.sql :refer [format] :rename {format sql-format}]
   [honey.sql.helpers :as sql]
   [logbug.debug :refer [debug-ns]]
   [madek.auth.db.core :refer [get-ds]]
   [madek.auth.http.session :refer [create-user-session-response]]
   [madek.auth.resources.sign-in.auth-systems.sql :as auth-systems-sql]
   [madek.auth.routes :refer [path]]
   [madek.auth.totp :as totp]
   [madek.auth.utils.core :refer [presence]]
   [next.jdbc :as jdbc]
   [taoensso.timbre :refer [debug error info spy warn]]
   [tick.core :as time]))

(defn auth-system-user-password-hash-query [email-or-login]
  (-> (sql/from :users)
      (sql/where (auth-systems-sql/user-cond email-or-login))
      (sql/join :auth_systems_users [:= :auth_systems_users.user_id :users.id])
      (sql/join :auth_systems [:= :auth_systems_users.auth_system_id :auth_systems.id])
      (sql/where [:= :auth_systems.id "password"])
      (sql/where [:or
                  [:= :auth_systems_users.expires_at nil]
                  [:> :auth_systems_users.expires_at [:now]]])
      (sql/select [:auth_systems_users.data :password_hash]
                  [:auth_systems.id :auth_system_id]
                  [:users.id :user_id])))

;; The password and the name come from the request. Both are passed as
;; parameters of the statement and never as a part of it: :lift binds a value
;; whatever its type is.

(defn password-check-query [password password-hash]
  (sql/select [[:= [:lift password-hash]
                [:crypt [:lift password] [:lift password-hash]]]
               :password_matches]))

(defn password-response [auth_system_id email-or-login password {tx :tx :as request}]
  (debug auth_system_id email-or-login)
  (cond
    (not (string? email-or-login))
    {:status 422 :body {:message "The e-mail address or login must be given once and as text."}}

    (not (string? password))
    {:status 422 :body {:message "The password must be given as text."}}

    :else
    (if-let [res (some-> email-or-login
                         auth-system-user-password-hash-query
                         (sql-format :inline false)
                         (#(jdbc/execute-one! tx %)))]
      (if (some-> (password-check-query password (:password_hash res))
                  (sql-format :inline false)
                  (#(jdbc/execute-one! tx %)) :password_matches)
        (if (totp/required? (:user_id res) tx)
          (totp/second-factor-response res tx)
          (create-user-session-response res request))
        {:status 401 :body {:message "Password mismatch"}})
      {:status 401 :body {:message "Password authentication is not available"}})))

;; Two steps when a second factor is required: the password, then the code
;; together with the pending sign-in token the first step returned.
(defn handler [{{auth_system_id :auth_system_id
                 email-or-login :email-or-login} :params
                {password :password token :token code :code} :body
                :as request}]
  (if token
    (totp/code-response token code request)
    (password-response auth_system_id email-or-login password request)))

;;; debug ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;(debug-ns *ns*)
