require 'spec_helper'
require 'yaml'

# The e-mail for a forgotten password links to the instance. Its address is
# the one value the service takes from the settings file of the instance.
feature 'Forgotten password' do
  def base_url_of_the_settings_file
    YAML.load_file(PROJECT_DIR.join('spec', 'config', 'settings.local.yml'))
        .fetch('madek_external_base_url')
  end

  scenario 'the e-mail links to the address of the instance given in the settings file' do
    user = FactoryBot.create :user

    visit '/auth/sign-in/auth-systems/password/password/forgot'
    fill_in 'email-or-login', with: user.email
    click_on 'E-Mail senden'
    expect(page).to have_content \
      'Es wurde ein Mail mit einem Link zum Zurücksetzen des Passworts gesendet.'

    email = Email.find_by!(user_id: user.id)
    expect(email.to_address).to eq user.email
    expect(email.body).to include \
      "#{base_url_of_the_settings_file}/auth/sign-in/auth-systems/password/password/reset?token="
  end
end
