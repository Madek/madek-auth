require 'spec_helper'
require 'json'
require 'net/http'

# The sign-in pages ask the service which authentication systems a name can
# use. Whoever asks is not signed in, so the answers tell what the pages need
# to go on and nothing about the user behind the name.
feature 'Answers of the service before sign-in' do
  AUTH_SYSTEM_KEYS = %w[auth_system_id auth_system_name auth_system_type auth_system_url].freeze

  before :each do
    @user = FactoryBot.create :user
  end

  def get_json(path, params)
    Net::HTTP.start(http_host, http_port) do |connection|
      connection.get("#{path}?#{URI.encode_www_form(params)}", 'Accept' => 'application/json')
    end
  end

  scenario 'asked by e-mail address, the list holds the authentication systems only' do
    response = get_json('/auth/sign-in/auth-systems/', 'email-or-login' => @user.email)
    expect(response.code).to eq '200'
    systems = JSON.parse(response.body)
    expect(systems.map { |system| system['auth_system_id'] }).to eq ['password']
    systems.each { |system| expect(system.keys.sort).to eq AUTH_SYSTEM_KEYS }
    expect(response.body).not_to include @user.id
    expect(response.body).not_to include @user.login
  end

  scenario 'asked by login, the list holds the authentication systems only' do
    response = get_json('/auth/sign-in/auth-systems/', 'email-or-login' => @user.login)
    expect(response.code).to eq '200'
    systems = JSON.parse(response.body)
    expect(systems.map { |system| system['auth_system_id'] }).to eq ['password']
    systems.each { |system| expect(system.keys.sort).to eq AUTH_SYSTEM_KEYS }
    expect(response.body).not_to include @user.id
    expect(response.body).not_to include @user.email
  end

  scenario 'the password system is described without its row and without the user' do
    response = get_json('/auth/sign-in/auth-systems/password/password/request',
                        'email-or-login' => @user.login)
    expect(response.code).to eq '200'
    expect(JSON.parse(response.body).keys.sort).to eq AUTH_SYSTEM_KEYS
    expect(response.body).not_to include @user.id
    expect(response.body).not_to include @user.email
  end

  scenario 'an unknown name gets an empty list' do
    response = get_json('/auth/sign-in/auth-systems/', 'email-or-login' => 'nobody-of-this-name')
    expect(response.code).to eq '200'
    expect(JSON.parse(response.body)).to eq []
  end
end
