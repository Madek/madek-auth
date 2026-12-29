require 'spec_helper'
require 'json'
require 'net/http'

# The service takes the values of a sign-in from the JSON body of the request:
# the password, the code of the second factor, the tokens. Each of them is a
# single value. A request that sends something else in their place is answered
# with 422 and reaches no handler.
feature 'Values in the body of the sign-in requests' do
  before :each do
    @user = FactoryBot.create :user
  end

  def post_json(path, params, body)
    request = Net::HTTP::Post.new("#{path}?#{URI.encode_www_form(params)}")
    request['Accept'] = 'application/json'
    request['Content-Type'] = 'application/json'
    request['Cookie'] = 'madek-auth_anti-csrf-token=request-values-spec'
    request['madek-auth_anti-csrf-token'] = 'request-values-spec'
    request.body = JSON.generate(body)
    Net::HTTP.start(http_host, http_port) do |connection|
      connection.request(request)
    end
  end

  def sign_in(body)
    post_json('/auth/sign-in/auth-systems/password/password/sign-in',
              { 'email-or-login' => @user.login }, body)
  end

  def reset_password(body)
    post_json('/auth/sign-in/auth-systems/password/password/reset', {}, body)
  end

  def external_sign_in(body)
    post_json('/auth/sign-in/auth-systems/external/some-system/sign-in', {}, body)
  end

  scenario 'a password sent as text is checked' do
    expect(sign_in(password: @user.password).code).to eq '200'
    expect(sign_in(password: 'not the password').code).to eq '401'
  end

  scenario 'a request without a password is rejected' do
    expect(sign_in({}).code).to eq '422'
    expect(sign_in(password: nil).code).to eq '422'
  end

  scenario 'a number in place of the password is rejected' do
    expect(sign_in(password: 12_345).code).to eq '422'
  end

  scenario 'a list in place of the password is rejected, also when it holds the password' do
    expect(sign_in(password: [@user.password]).code).to eq '422'
    expect(UserSession.where(user_id: @user.id).count).to eq 0
  end

  { 'an object' => { 'a' => 'b' },
    'a list of objects' => [{ 'a' => 'b' }],
    'an object in an object' => { 'a' => { 'b' => 'c' } } }.each do |name, value|
    scenario "#{name} in place of the password is rejected" do
      response = sign_in(password: value)
      expect(response.code).to eq '422'
      expect(JSON.parse(response.body)['message']).to be_present
      expect(response['Set-Cookie'].to_s).not_to include 'session'
      expect(UserSession.where(user_id: @user.id).count).to eq 0
    end

    scenario "#{name} in place of the code or the token of the second factor is rejected" do
      expect(sign_in(token: 'some-token', code: value).code).to eq '422'
      expect(sign_in(token: value, code: '123456').code).to eq '422'
    end

    scenario "#{name} in a value that no handler reads is rejected too" do
      expect(sign_in(password: @user.password, more: value).code).to eq '422'
    end

    scenario "#{name} in the body of a password reset is rejected" do
      expect(reset_password(token: value, password: 'A-new-passw0rd!').code).to eq '422'
      expect(reset_password(token: 'ABCDEFGH', password: value).code).to eq '422'
    end

    scenario "#{name} in place of the token of an external sign-in is rejected" do
      expect(external_sign_in(token: value).code).to eq '422'
    end
  end
end
