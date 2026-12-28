require 'spec_helper'
require 'cgi'
require 'json'
require 'net/http'
require 'yaml'

# Everybody can read the source of the pages of this service, signed in or
# not. They carry settings for the frontend in an attribute of <body>. The
# service reads the settings file of the instance, which holds its secrets:
# nothing of that file may reach a page.
feature 'The settings in the pages of the service' do
  PUBLIC_SETTINGS = %w[default_locale site_titles brand_texts brand_logo_url].freeze

  def get(path, headers = {})
    Net::HTTP.start(http_host, http_port) do |connection|
      connection.get(path, { 'Accept' => 'text/html' }.merge(headers))
    end
  end

  def page_settings(body)
    attribute = body[/data-settings="([^"]*)"/, 1]
    expect(attribute).to be_present
    JSON.parse(CGI.unescape(CGI.unescapeHTML(attribute)))
  end

  # every value of the stand-in settings file, see spec/config/settings.local.yml
  def values_of_the_settings_file
    leaves = lambda do |value|
      value.is_a?(Hash) ? value.values.flat_map(&leaves) : [value.to_s]
    end
    leaves.call(YAML.load_file(PROJECT_DIR.join('spec', 'config', 'settings.local.yml')))
  end

  ['/auth/sign-in', '/auth/info', '/auth', '/auth/no-such-page'].each do |path|
    scenario "of #{path} are the public ones only, without a session" do
      response = get(path)
      expect(response.code).to eq '200'
      expect(page_settings(response.body).keys - PUBLIC_SETTINGS).to be_empty
    end

    scenario "of #{path} contain nothing of the settings file of the instance" do
      body = get(path).body
      values = values_of_the_settings_file
      expect(values).to include 'spec-master-secret-not-for-the-page'
      values.each do |value|
        expect(body).not_to include(value), "the page contains '#{value}'"
        expect(CGI.unescape(body)).not_to include(value), "the page contains '#{value}'"
      end
    end
  end

  scenario 'are what the frontend shows: locale, titles and logo' do
    settings = page_settings(get('/auth/sign-in').body)
    app_setting = AppSetting.find(0)
    expect(settings['default_locale']).to eq app_setting.default_locale
    expect(settings['site_titles']).to eq app_setting.site_titles
    expect(settings['brand_texts']).to eq app_setting.brand_texts
  end
end
