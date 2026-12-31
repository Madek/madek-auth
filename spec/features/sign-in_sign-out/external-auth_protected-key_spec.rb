require 'spec_helper'
require 'openssl'
require 'yaml'

# The private key of an authentication system can be stored protected by a
# passphrase. The database, its backups and its copies then hold the key only
# in encrypted form. The service takes the passphrases from a file, by the id of
# the authentication system (option --passwords-path); the service under test
# is started with spec/config/key-passphrases.yml.
feature 'Sign in via ext auth, private key protected by a passphrase',
  ci_group: :extauth do

  let(:passphrases) { YAML.load_file('spec/config/key-passphrases.yml') }
  let(:protected_id) { 'ext-test-auth-sys-protected' }
  let(:passphrase) { passphrases.fetch(protected_id) }

  let(:ext_auth_port) { ENV['TEST_AUTH_SYSTEM_PORT'] || '3167' }
  let(:ext_auth_name) { 'External Test Authentication System' }
  let(:ext_auth_key_pair) { Madek::Crypto::ECKey.new }
  let(:internal_key_pair) { Madek::Crypto::ECKey.new }

  def cipher
    OpenSSL::Cipher.new('aes-256-cbc')
  end

  # PKCS#8, "BEGIN ENCRYPTED PRIVATE KEY": the recommended form
  def protected_pkcs8(pem, passphrase)
    OpenSSL::PKey.read(pem).private_to_pem(cipher, passphrase)
  end

  # the older form of OpenSSL, "Proc-Type: 4,ENCRYPTED"
  def protected_traditional(pem, passphrase)
    OpenSSL::PKey.read(pem).to_pem(cipher, passphrase)
  end

  def create_auth_system(id, internal_private_key)
    auth_system = FactoryBot.create :auth_system,
      id: id,
      name: ext_auth_name,
      external_sign_in_url: "http://localhost:#{ext_auth_port}/sign-in",
      external_public_key: ext_auth_key_pair.public_key,
      internal_private_key: internal_private_key,
      internal_public_key: internal_key_pair.public_key,
      enabled: true
    # the test authentication system signs with its own key and checks the
    # request with the public key of this side
    File.write('./tmp/private_key.pem', ext_auth_key_pair.private_key)
    File.write('./tmp/public_key.pem', internal_key_pair.public_key)
    @user = FactoryBot.create :user
    auth_system.users << @user
    auth_system
  end

  def start_sign_in
    visit '/auth/sign-in?return-to=%2Fauth%2Finfo'
    fill_in 'email-or-login', with: @user.email
    click_on 'Weiter'
    click_on ext_auth_name
  end

  def expect_signed_in
    click_on 'Yes'
    sleep(0.5)
    expect(Addressable::URI.parse(current_url).path).to be == '/auth/info'
    session_data = YAML.load(find('code.user-session-data').text)
      .with_indifferent_access
    expect(session_data[:user_last_name]).to be == @user.last_name
    expect { UserSession.find(session_data[:session_id]) }.not_to raise_error
  end

  def request_statuses(id)
    ActiveRecord::Base.connection.execute(<<-SQL.strip_heredoc).map { |r| r['status'] }
      SELECT audited_responses.status FROM audited_requests
      JOIN audited_responses ON audited_requests.txid = audited_responses.txid
      WHERE audited_requests.path = '/auth/sign-in/auth-systems/external/#{id}/request'
      ORDER BY audited_requests.created_at ASC
    SQL
  end

  def expect_sign_in_not_started(id)
    # the request for the external sign-in is refused: there is nothing to
    # confirm at the external authentication system, and no session
    statuses = []
    50.times do
      statuses = request_statuses(id)
      break if statuses.any?
      sleep 0.1
    end
    expect(statuses).not_to be_empty
    expect(statuses).to all(be >= 500)
    expect(page).not_to have_button 'Yes'
    expect(UserSession.count).to be == 0
  end

  scenario 'the stored key is really protected' do
    stored = protected_pkcs8(internal_key_pair.private_key, passphrase)
    expect(stored).to include 'BEGIN ENCRYPTED PRIVATE KEY'
    expect(stored).not_to include internal_key_pair.private_key.lines[1].strip
    expect { OpenSSL::PKey.read(stored, 'not the passphrase') }.to raise_error OpenSSL::PKey::PKeyError
  end

  scenario 'sign-in with a protected key (PKCS#8) and its passphrase' do
    create_auth_system protected_id,
      protected_pkcs8(internal_key_pair.private_key, passphrase)
    start_sign_in
    expect_signed_in
    expect(request_statuses(protected_id)).to be == [200]
  end

  scenario 'sign-in with a protected key in the older form of OpenSSL' do
    stored = protected_traditional(internal_key_pair.private_key, passphrase)
    expect(stored).to include 'Proc-Type: 4,ENCRYPTED'
    create_auth_system protected_id, stored
    start_sign_in
    expect_signed_in
  end

  scenario 'a key without protection keeps working when a passphrase ' \
    'is configured for its authentication system' do
    create_auth_system protected_id, internal_key_pair.private_key
    start_sign_in
    expect_signed_in
  end

  scenario 'no sign-in with a protected key and no passphrase for it' do
    id = 'ext-test-auth-sys-no-passphrase'
    expect(passphrases).not_to have_key id
    create_auth_system id,
      protected_pkcs8(internal_key_pair.private_key, passphrase)
    start_sign_in
    expect_sign_in_not_started id
  end

  scenario 'no sign-in with a protected key and another passphrase' do
    create_auth_system protected_id,
      protected_pkcs8(internal_key_pair.private_key, 'another passphrase')
    start_sign_in
    expect_sign_in_not_started protected_id
  end

end
