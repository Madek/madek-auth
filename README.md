Madek-AUTH
==========

Authentication service for Madek.


## AuthSystem PKI

To generate a key pair:

    openssl ecparam -name prime256v1 -genkey -noout -out tmp/key.pem
    openssl ec -in tmp/key.pem -pubout -out tmp/public.pem


### Passphrase Protected Keys

The private key of an authentication system can be stored protected by a
passphrase. The database, its backups and its copies then hold the key in
encrypted form only, and only the auth service can use it:

    openssl pkcs8 -topk8 -v2 aes-256-cbc -iter 600000 \
      -in tmp/key.pem -out tmp/key-protected.pem -passout 'pass:MYSECRET'

The server takes the passphrases from a YAML file, option `--passwords-path`
(or the environment variable `PASSWORDS_PATH`): pairs of key and passphrase,
where the key is **equal to the id** of the authentication system. Use a long
random passphrase. A private key without protection is used as it is, also
when a passphrase is configured for its authentication system.

The older form of OpenSSL (`openssl ec -aes256 ... -passout`, a key with
`Proc-Type: 4,ENCRYPTED`) is read too, but it derives its key from the
passphrase with a single round of MD5.

The deploy role installs the file from the inventory variable
`madek_auth_key_passphrases` and hands it to the service as a systemd
credential.






## Development

Requirements:
* linux, MacOS
* asdf-vm

Run the backend service:

    ./bin/clj-dev server

Start frontend watch compilation:

    ./bin/cljs-watch

Start stylesheet watch compilation:

    ./bin/css-watch

Start test authentication system:

    ./bin/test-auth-system

Run a test:

    ./bin/rspec 'spec/features/sign-in_sign-out/external-auth_spec.rb'



### Notes

* OTP-library https://github.com/suvash/one-time


## Copyright and license

Madek is (C) Zürcher Hochschule der Künste (Zurich University of the Arts).

Madek is Free Software under the GNU General Public License (GPL) v3, see the included LICENSE file for license details.

Visit our main website at http://www.zhdk.ch and the IT center
at http://itz.zhdk.ch
