require 'openssl'

# The auth service under test runs with TOTP_SECRET and TOTP_REQUIRED_FOR,
# default all as in cider-ci/task-components/service.yml.
TOTP_REQUIRED_FOR = ENV['TOTP_REQUIRED_FOR'].presence || 'all'

def totp_code(secret_base32, step = Time.now.to_i / 30)
  alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'
  bits = secret_base32.delete(' ').chars.map { |c| alphabet.index(c).to_s(2).rjust(5, '0') }.join
  key = [bits[0, bits.length / 8 * 8]].pack('B*')
  hmac = OpenSSL::HMAC.digest('SHA1', key, [step].pack('Q>'))
  offset = hmac[-1].ord & 0x0f
  format('%06d', (hmac[offset, 4].unpack1('N') & 0x7fffffff) % 1_000_000)
end

# after the password: completes the TOTP setup and returns the secret
def complete_totp_setup
  expect(page).to have_content 'Zweiten Faktor einrichten'
  secret = find('code.totp-secret').text
  fill_in :code, with: totp_code(secret)
  click_on 'Einrichten und anmelden'
  secret
end

# for specs signing in a user without admin rights with a password
def complete_totp_setup_if_required_for_all
  complete_totp_setup if TOTP_REQUIRED_FOR == 'all'
end
