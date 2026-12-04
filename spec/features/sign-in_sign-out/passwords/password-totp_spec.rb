require 'spec_helper'
require 'openssl'

# The auth service runs with TOTP_SECRET and TOTP_ENFORCE_FOR_ADMINS=true.

def totp_code(secret_base32, step = Time.now.to_i / 30)
  alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'
  bits = secret_base32.delete(' ').chars.map { |c| alphabet.index(c).to_s(2).rjust(5, '0') }.join
  key = [bits[0, bits.length / 8 * 8]].pack('B*')
  hmac = OpenSSL::HMAC.digest('SHA1', key, [step].pack('Q>'))
  offset = hmac[-1].ord & 0x0f
  format('%06d', (hmac[offset, 4].unpack1('N') & 0x7fffffff) % 1_000_000)
end

def sign_in_with_password(user)
  visit '/auth/sign-in?return-to=%2Fauth%2Finfo'
  fill_in 'email-or-login', with: user.email
  click_on 'Weiter'
  fill_in :password, with: user.password
  click_on 'Anmelden'
end

def submit_code(code, button: 'Bestätigen')
  fill_in :code, with: code
  click_on button
end

def expect_signed_in
  expect(page).to have_current_path('/auth/info', ignore_query: true)
  expect { find('code.user-session-data') }.not_to raise_error
end

def sign_out(user)
  click_on user.last_name
  find('form button', text: 'Abmelden').click
  expect(page).to have_current_path('/', ignore_query: true)
end

def wait_for(seconds = 5)
  deadline = Time.now + seconds
  sleep 0.1 until yield || Time.now > deadline
  expect(yield).to be_truthy
end

# sets up TOTP through the UI and returns the secret shown for manual entry
def set_up_totp(user)
  sign_in_with_password(user)
  expect(page).to have_content 'Zweiten Faktor einrichten'
  expect(page).to have_css 'img.totp-qr-code'
  secret = find('code.totp-secret').text
  submit_code(totp_code(secret), button: 'Einrichten und anmelden')
  expect_signed_in
  secret
end

feature 'Sign in with password and TOTP second factor' do

  context 'an admin' do
    before :each do
      @user = FactoryBot.create :user
      FactoryBot.create :admin, user: @user
    end

    scenario 'sets up TOTP on the first sign-in, then has to enter a code' do
      secret = set_up_totp(@user)
      expect(UserTotp.find_by(user_id: @user.id).confirmed_at).to be
      expect(UserSession.where(user_id: @user.id).count).to be== 1
      sign_out(@user)

      sign_in_with_password(@user)
      expect(page).to have_content 'Bestätigungscode'
      expect(page).not_to have_css 'img.totp-qr-code'
      expect(UserSession.where(user_id: @user.id)).to be_empty

      submit_code('000000')
      expect(page).to have_content 'Falscher Code'
      expect(UserSession.where(user_id: @user.id)).to be_empty

      # the next step's code; the current one was used by the setup
      submit_code(totp_code(secret, Time.now.to_i / 30 + 1))
      expect_signed_in
    end

    scenario 'a code can not be used twice' do
      secret = set_up_totp(@user)
      used_step = UserTotp.find_by(user_id: @user.id).last_used_step
      sign_out(@user)

      sign_in_with_password(@user)
      submit_code(totp_code(secret, used_step))
      expect(page).to have_content 'Falscher Code'
    end

    scenario 'five wrong codes lock the second factor for a while' do
      secret = set_up_totp(@user)
      sign_out(@user)

      sign_in_with_password(@user)
      expect(page).to have_content 'Bestätigungscode'
      (1..4).each do |n|
        submit_code('000000')
        wait_for { UserTotp.find_by(user_id: @user.id).failed_attempts == n }
      end
      submit_code('000000')
      wait_for { UserTotp.find_by(user_id: @user.id).locked_until.present? }
      expect(UserTotp.find_by(user_id: @user.id).locked_until).to be > Time.now
      expect(page).to have_content 'Falscher Code'

      submit_code(totp_code(secret, Time.now.to_i / 30 + 1))
      expect(page).to have_content 'Zu viele falsche Codes'
      expect(UserSession.where(user_id: @user.id).count).to be== 0
    end
  end

  context 'a user without admin rights' do
    before :each do
      @user = FactoryBot.create :user
    end

    scenario 'signs in with the password only' do
      sign_in_with_password(@user)
      expect_signed_in
      expect(UserTotp.find_by(user_id: @user.id)).to be_nil
    end
  end
end
