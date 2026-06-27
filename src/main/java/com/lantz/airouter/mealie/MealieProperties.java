package com.lantz.airouter.mealie;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "mealie")
public class MealieProperties {
    private String baseUrl;
    private String token;
    private String anthropicApiKey;
    private String anthropicModel = "claude-sonnet-4-6";
    private int anthropicMaxTokens = 2000;

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getAnthropicApiKey() {
        return anthropicApiKey;
    }

    public void setAnthropicApiKey(String anthropicApiKey) {
        this.anthropicApiKey = anthropicApiKey;
    }

    public String getAnthropicModel() {
        return anthropicModel;
    }

    public void setAnthropicModel(String anthropicModel) {
        this.anthropicModel = anthropicModel;
    }

    public int getAnthropicMaxTokens() {
        return anthropicMaxTokens;
    }

    public void setAnthropicMaxTokens(int anthropicMaxTokens) {
        this.anthropicMaxTokens = anthropicMaxTokens;
    }
}
