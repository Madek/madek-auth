(ns madek.auth.totp
  "TOTP second factor (RFC 6238: SHA-1, 6 digits, 30 s steps) for password
  sign-in. The per-user secrets must be readable to verify codes, so they are
  stored AES-GCM encrypted with a key derived from --totp-secret, which comes
  from the deploy configuration and not from the database."
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.string :as str]
   [environ.core :refer [env]]
   [honey.sql :refer [format] :rename {format sql-format}]
   [honey.sql.helpers :as sql]
   [madek.auth.db.core :refer [get-ds]]
   [madek.auth.http.session :refer [create-user-session-response]]
   [madek.auth.utils.core :refer [presence]]
   [next.jdbc :as jdbc]
   [taoensso.timbre :refer [debug error info warn]])
  (:import
   [com.google.zxing BarcodeFormat EncodeHintType]
   [com.google.zxing.common BitMatrix]
   [com.google.zxing.qrcode QRCodeWriter]
   [com.google.zxing.qrcode.decoder ErrorCorrectionLevel]
   [java.net URLEncoder]
   [java.nio ByteBuffer]
   [java.nio.charset StandardCharsets]
   [java.security MessageDigest SecureRandom]
   [java.util Base64]
   [javax.crypto Cipher Mac]
   [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(def ISSUER "Madek")
(def STEP_SECONDS 30)
(def MAX_FAILED_ATTEMPTS 5)
(def LOCK_MINUTES 15)
(def PENDING_SIGN_IN_SECONDS 300)

;;; config ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def cli-options
  [[nil "--totp-secret TOTP_SECRET"
    "Secret the TOTP secrets are encrypted with; the same on all instances sharing a database"
    :default (some-> :totp-secret env presence)]
   [nil "--totp-required-for TOTP_REQUIRED_FOR"
    "Who must use TOTP when signing in with a password: none, admins or all"
    :default (or (some-> :totp-required-for env presence) "none")
    :validate [#{"none" "admins" "all"} "Must be one of none, admins, all"]]])

(defonce config* (atom nil))

(defn- sha256 ^bytes [^String s]
  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8)))

(defn init [{secret :totp-secret required-for :totp-required-for
             :or {required-for "none"}}]
  (when (and (not= "none" required-for) (not (presence secret)))
    (throw (ex-info "--totp-required-for requires --totp-secret" {})))
  (reset! config* (when (presence secret)
                    {:required-for (keyword required-for)
                     :encryption-key (sha256 (str "madek-totp-encryption:" secret))
                     :signing-key (sha256 (str "madek-totp-signing:" secret))}))
  (info "TOTP" (if @config*
                 (str "configured, required for: " required-for)
                 "not configured")))

;;; crypto ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private random (SecureRandom.))

(defn- random-bytes ^bytes [n]
  (let [bs (byte-array n)] (.nextBytes ^SecureRandom random bs) bs))

(defn- aes-gcm-cipher ^Cipher [mode ^bytes iv ^String user-id]
  (doto (Cipher/getInstance "AES/GCM/NoPadding")
    (.init (int mode)
           (SecretKeySpec. ^bytes (:encryption-key @config*) "AES")
           (GCMParameterSpec. 128 iv))
    ; binds the ciphertext to the user, rows can't be moved to another user
    (.updateAAD (.getBytes user-id StandardCharsets/UTF_8))))

(defn encrypt-secret [^bytes secret user-id]
  (let [iv (random-bytes 12)
        ciphertext (.doFinal (aes-gcm-cipher Cipher/ENCRYPT_MODE iv (str user-id)) secret)]
    (.encodeToString (Base64/getEncoder)
                     (byte-array (concat iv ciphertext)))))

(defn decrypt-secret ^bytes [^String encrypted user-id]
  (let [bs (.decode (Base64/getDecoder) encrypted)
        iv (java.util.Arrays/copyOfRange bs 0 12)
        ciphertext (java.util.Arrays/copyOfRange bs 12 (alength bs))]
    (.doFinal (aes-gcm-cipher Cipher/DECRYPT_MODE iv (str user-id)) ciphertext)))

;;; codes ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn code-at
  "HOTP value (RFC 4226) of the 6-digit code for the given time step."
  [^bytes secret step]
  (let [mac (doto (Mac/getInstance "HmacSHA1")
              (.init (SecretKeySpec. secret "HmacSHA1")))
        h (.doFinal mac (.array (.putLong (ByteBuffer/allocate 8) (long step))))
        offset (bit-and (aget h 19) 0x0f)
        value (bit-or (bit-shift-left (bit-and (aget h offset) 0x7f) 24)
                      (bit-shift-left (bit-and (aget h (+ offset 1)) 0xff) 16)
                      (bit-shift-left (bit-and (aget h (+ offset 2)) 0xff) 8)
                      (bit-and (aget h (+ offset 3)) 0xff))]
    (clojure.core/format "%06d" (mod value 1000000))))

(defn current-step []
  (quot (System/currentTimeMillis) (* 1000 STEP_SECONDS)))

(defn matching-step
  "The time step (now, or one step before or after) whose code equals code."
  [secret code]
  (let [code-bytes (.getBytes (str code) StandardCharsets/UTF_8)
        now (current-step)]
    (some (fn [step]
            (when (MessageDigest/isEqual
                   code-bytes (.getBytes ^String (code-at secret step) StandardCharsets/UTF_8))
              step))
          [(dec now) now (inc now)])))

(def ^:private base32-alphabet "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")

(defn base32
  "RFC 4648 base32 without padding, as authenticator apps expect it."
  [^bytes bs]
  (let [bits (apply str (map #(subs (Integer/toBinaryString (+ 256 (bit-and % 0xff))) 1) bs))
        bits (str bits (apply str (repeat (mod (- 5 (mod (count bits) 5)) 5) "0")))]
    (apply str (map #(nth base32-alphabet (Integer/parseInt (apply str %) 2))
                    (partition 5 bits)))))

;;; setup data ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- url-encode [s]
  (str/replace (URLEncoder/encode (str s) "UTF-8") "+" "%20"))

(defn otpauth-uri [secret-base32 account]
  (str "otpauth://totp/" (url-encode ISSUER) ":" (url-encode account)
       "?secret=" secret-base32 "&issuer=" (url-encode ISSUER)
       "&algorithm=SHA1&digits=6&period=" STEP_SECONDS))

(defn qr-code-data-uri [^String text]
  (let [^BitMatrix m (.encode (QRCodeWriter.) text BarcodeFormat/QR_CODE 0 0
                              {EncodeHintType/ERROR_CORRECTION ErrorCorrectionLevel/M
                               EncodeHintType/MARGIN (int 2)})
        w (.getWidth m)
        h (.getHeight m)
        path (str/join (for [y (range h) x (range w) :when (.get m x y)]
                         (str "M" x "," y "h1v1h-1z")))
        svg (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " w " " h "\""
                 " shape-rendering=\"crispEdges\">"
                 "<rect width=\"100%\" height=\"100%\" fill=\"#fff\"/>"
                 "<path fill=\"#000\" d=\"" path "\"/></svg>")]
    (str "data:image/svg+xml;base64,"
         (.encodeToString (Base64/getEncoder) (.getBytes svg StandardCharsets/UTF_8)))))

;;; pending sign-in token ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- pending-token [user-id auth-system-id]
  (jwt/sign {:user_id (str user-id)
             :auth_system_id auth-system-id
             :purpose "totp"
             :exp (+ (quot (System/currentTimeMillis) 1000) PENDING_SIGN_IN_SECONDS)}
            (:signing-key @config*) {:alg :hs256}))

(defn- unsign-pending-token [token]
  (try (let [claims (jwt/unsign token (:signing-key @config*) {:alg :hs256})]
         (when (= "totp" (:purpose claims)) claims))
       (catch Exception e
         (debug "invalid pending sign-in token" (.getMessage e))
         nil)))

;;; db ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- admin? [user-id tx]
  (-> (sql/select [[:exists (-> (sql/select 1) (sql/from :admins)
                                (sql/where [:= :user_id user-id]))] :admin])
      sql-format
      (#(jdbc/execute-one! tx %))
      :admin))

(defn- totp-row [user-id tx]
  (-> (sql/select :* [[:coalesce [:> :locked_until [:now]] false] :locked])
      (sql/from :user_totps) (sql/where [:= :user_id user-id])
      sql-format
      (#(jdbc/execute-one! tx %))))

(defn- account-name [user-id tx]
  (-> (sql/select :email :login) (sql/from :users) (sql/where [:= :id user-id])
      sql-format
      (#(jdbc/execute-one! tx %))
      ((fn [{:keys [email login]}] (or (presence email) login)))))

(defn- record-failure!
  "Counts a wrong code. Uses its own transaction: the request's transaction is
  rolled back because the response is an error."
  [user-id]
  (-> (sql/update :user_totps)
      (sql/set {:failed_attempts [:case [:>= [:+ :failed_attempts 1] MAX_FAILED_ATTEMPTS] 0
                                  :else [:+ :failed_attempts 1]]
                :locked_until [:case [:>= [:+ :failed_attempts 1] MAX_FAILED_ATTEMPTS]
                               [:raw (str "now() + interval '" LOCK_MINUTES " minutes'")]
                               :else :locked_until]})
      (sql/where [:= :user_id user-id])
      sql-format
      (#(jdbc/execute-one! (get-ds) %))))

(defn- record-success!
  "Marks step as used; false if it (or a later step) was used already."
  [user-id step tx]
  (-> (sql/update :user_totps)
      (sql/set {:last_used_step step
                :failed_attempts 0
                :locked_until nil
                :confirmed_at [:coalesce :confirmed_at [:now]]})
      (sql/where [:= :user_id user-id]
                 [:or [:= :last_used_step nil] [:< :last_used_step step]])
      sql-format
      (#(jdbc/execute-one! tx %))
      :next.jdbc/update-count
      (= 1)))

;;; sign-in steps ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn required? [user-id tx]
  (case (:required-for @config*)
    :all true
    :admins (boolean (admin? user-id tx))
    false))

(defn second-factor-response
  "Answer to a correct password when TOTP is required: ask for the code, or
  start the setup if the user has no confirmed TOTP yet."
  [{user-id :user_id auth-system-id :auth_system_id} tx]
  (let [row (totp-row user-id tx)
        token (pending-token user-id auth-system-id)]
    (if (:confirmed_at row)
      {:status 200 :body {:second_factor "totp" :token token}}
      (let [secret (random-bytes 20)
            secret-base32 (base32 secret)
            uri (otpauth-uri secret-base32 (account-name user-id tx))]
        (-> (sql/delete-from :user_totps) (sql/where [:= :user_id user-id])
            sql-format (#(jdbc/execute! tx %)))
        (-> (sql/insert-into :user_totps)
            (sql/values [{:user_id user-id
                          :secret_encrypted (encrypt-secret secret user-id)}])
            sql-format (#(jdbc/execute! tx %)))
        {:status 200 :body {:second_factor "totp_setup" :token token
                            :secret secret-base32 :otpauth_uri uri
                            :qr_code (qr-code-data-uri uri)}}))))

(defn- message [status msg] {:status status :body {:message msg}})

(defn code-response
  "Answer to the code step: creates the session if the code is valid."
  [token code {tx :tx :as request}]
  (if-not @config*
    (message 422 "TOTP is not configured")
    (if-let [{user-id-str :user_id auth-system-id :auth_system_id} (unsign-pending-token token)]
      (let [user-id (java.util.UUID/fromString user-id-str)
            row (totp-row user-id tx)
            code (some-> code str (str/replace #"\s" ""))]
        (cond
          (not row) (message 401 "Sign-in expired")
          (:locked row) (message 429 "Too many failed attempts")
          :else
          (let [secret (try (decrypt-secret (:secret_encrypted row) user-id)
                            (catch Exception e
                              (error "TOTP secret can't be decrypted, check --totp-secret; user:"
                                     user-id (.getMessage e))
                              nil))]
            (if-not secret
              (message 500 "Second factor unreadable, contact support")
              (let [step (and code (re-matches #"\d{6}" code) (matching-step secret code))]
                (if (and step (record-success! user-id step tx))
                  (create-user-session-response {:user_id user-id
                                                 :auth_system_id auth-system-id}
                                                request)
                  (do (record-failure! user-id)
                      (message 401 "Code mismatch"))))))))
      (message 401 "Sign-in expired"))))
