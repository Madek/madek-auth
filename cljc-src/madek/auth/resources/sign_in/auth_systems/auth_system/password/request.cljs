(ns madek.auth.resources.sign-in.auth-systems.auth-system.password.request
  (:require
   [cljs.core.async :refer [<! go go-loop]]
   [cljs.pprint :refer [pprint]]
   [clojure.string :as string]
   [lambdaisland.uri :as uri]
   [madek.auth.html.components :refer [change-username-button]]
   [madek.auth.html.forms.core :as forms]
   [madek.auth.http.client.core :as http-client]
   [madek.auth.localization :refer [translate]]
   [madek.auth.routes :refer [navigate! path]]
   [madek.auth.state :as state :refer [debug?* hidden-routing-state-component]]
   [madek.auth.utils.core :refer [presence]]
   [madek.auth.utils.json :as json]
   [reagent.core :as reagent :refer [reaction] :rename {atom ratom}]
   [taoensso.timbre :refer [debug error info spy warn]]))

(def auth-system* (ratom nil))
(def data* (ratom {}))
(def validation-message* (ratom nil))

; set when the password was correct and a TOTP code is required
(def second-factor* (ratom nil))
(def code-data* (ratom {}))
(def code-message* (ratom nil))

(defn continue [resp-data]
  (if-let [return-to (not-empty (get-in @state/routing* [:query-params :return-to]))]
    (navigate! return-to :reload true)
    (navigate! "/my" :reload true)))

(defn request-auth-system [& _]
  (reset! auth-system* nil)
  (go (some->>
       {} http-client/request :chan <!
       http-client/filter-success :body
       (reset! auth-system*))))

(defn password-mismatch? [req]
  (-> req :response :body :message (= "Password mismatch")))

(def password-mismatch?*
  (reaction
   (->> @http-client/requests*
        (map second)
        (sort-by :timestamp)
        (filter password-mismatch?)
        first)))

(def waiting?*
  (reaction
   (->> @http-client/requests*
        (map second)
        (sort-by :timestamp)
        last
        (#(and % (-> % :response not))))))

(defn submit-sign-in []
  (go (some->
       {:url (path :sign-in-user-auth-system-sign-in
                   (:path-params @state/routing*)
                   (:query-params @state/routing*))
        :method :post
        :modal-on-request false
        :modal-filter #(-> % password-mismatch? not)
        :json-params @data*}
       http-client/request :chan <!
       http-client/filter-success :body
       (#(if (:second_factor %)
           (do (reset! code-data* {})
               (reset! code-message* nil)
               (reset! second-factor* %))
           (continue %))))))

(def code-error-messages
  {"Code mismatch" :totp-message-code-mismatch
   "Too many failed attempts" :totp-message-locked
   "Sign-in expired" :totp-message-expired})

(defn submit-code []
  (reset! code-message* nil)
  (go (let [resp (some-> {:url (path :sign-in-user-auth-system-sign-in
                                     (:path-params @state/routing*)
                                     (:query-params @state/routing*))
                          :method :post
                          :modal-on-request false
                          :modal-filter #(-> % :response :body :message
                                             code-error-messages not)
                          :json-params {:token (:token @second-factor*)
                                        :code (:code @code-data*)}}
                         http-client/request :chan <!)]
        (if (:success resp)
          (continue (:body resp))
          (when-let [msg (-> resp :body :message code-error-messages)]
            (reset! code-message* (translate msg)))))))

(defn page-debug []
  [:<> (when @debug?*
         [:div.debug
          [:hr]
          [:h4 "Page debug"]
          [:pre.bg-light
           [:code
            (with-out-str (pprint @data*))]]])])

(defn form []
  (let [email-or-login (get-in @state/routing* [:query-params :email-or-login])
        validation-message @validation-message*
        password-mismatch? @password-mismatch?*]
    [:form
     {:on-submit (fn [e]
                   (.preventDefault e)
                   (reset! validation-message* nil)
                   (if (-> @data* :password presence)
                     (submit-sign-in)
                     (reset! validation-message* (translate :step3-message-password-required))))}
     (if validation-message
       [:div.form-row.validation-message validation-message]
       ; else
       (when password-mismatch?
         [:div.form-row.validation-message (translate :step3-message-login-failed)]))

     [:div.form-row
      [:div.bold.mb-2 (translate :step2-username-label)]
      [:div email-or-login]]

     [:div
      [forms/input-component data* [:password]
       :type :password :classes "form-row" :label (translate :step3-password-label) :auto-focus? true]]

     [:div.form-row
      [:button.primary-button
       {:type :submit}
       (translate :step3-submit-label)
       (when @waiting?* "...")]]
     [:div.form-row
      [:a
       {:href (path :sign-in-user-auth-system-password-forgot
                    (:path-params @state/routing*)
                    (some-> @state/state*
                            :routing
                            :query-params
                            (select-keys [:return-to :lang :email-or-login])))}
       (translate :forgot-password-label)]]
     [:div
      [change-username-button
       {:href (path :sign-in {} (some-> @state/state* :routing
                                        :query-params (select-keys [:return-to :lang])))}
       (translate :step3-change-username-label)]]]))

(defn totp-setup [{secret :secret qr-code :qr_code}]
  [:<>
   [:div.form-row (translate :totp-setup-instructions)]
   [:div.form-row
    [:img.totp-qr-code {:src qr-code :width 200 :height 200
                        :alt (translate :totp-setup-qr-code-alt)}]]
   [:div.form-row
    [:div.bold.mb-2 (translate :totp-setup-secret-label)]
    [:code.totp-secret (->> secret (partition-all 4) (map #(apply str %))
                            (string/join " "))]]])

(defn code-form []
  (let [{kind :second_factor :as second-factor} @second-factor*]
    [:form
     {:on-submit (fn [e]
                   (.preventDefault e)
                   (if (-> @code-data* :code presence)
                     (submit-code)
                     (reset! code-message* (translate :totp-message-code-required))))}
     (when (= kind "totp_setup") [totp-setup second-factor])
     (when-let [msg @code-message*]
       [:div.form-row.validation-message msg])
     [:div
      [forms/input-component code-data* [:code]
       :classes "form-row" :label (translate :totp-code-label) :auto-focus? true]]
     [:div.form-row
      [:button.primary-button
       {:type :submit}
       (translate (if (= kind "totp_setup") :totp-setup-submit-label :totp-submit-label))
       (when @waiting?* "...")]]
     [:div
      [change-username-button
       {:href (path :sign-in {} (some-> @state/state* :routing
                                        :query-params (select-keys [:return-to :lang])))}
       (translate :step3-change-username-label)]]]))

(defn page []
  [:div.card-page
   [hidden-routing-state-component
    :did-change (fn [& args]
                  (reset! second-factor* nil)
                  (apply request-auth-system args))]
   [:div.card-page__head [:h1 (translate :login-box-title)]]
   [:div.card-page__body {:style {:min-height "20em"}}
    [:<>
     [:h2.form-row
      (if-let [kind (:second_factor @second-factor*)]
        (translate (if (= kind "totp_setup") :totp-setup-title :totp-title))
        (-> @auth-system* :auth_system_name (or "\u00A0")))]
     (if @second-factor* [code-form] [form])]]
   [page-debug]])

(def components
  {:page page})
