package com.token.api.gateway;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 上游渠道配置。支持同时挂多个厂商（DeepSeek / 通义 / Kimi / 智谱 / OpenRouter ...），
 * 每个 provider 一套 base-url + api-key，按模型名路由。
 *
 * <pre>
 * token:
 *   upstream:
 *     enabled: true
 *     default-model: deepseek-chat
 *     routes: "deepseek-chat=deepseek,deepseek-reasoner=deepseek,kimi-k2=kimi:kimi-k2-turbo-preview"
 *     providers:
 *       deepseek: { base-url: https://api.deepseek.com/v1, api-key: sk-xxx }
 * </pre>
 */
@Component
@ConfigurationProperties(prefix = "token.upstream")
public class UpstreamProperties {

  private boolean enabled = false;
  private String defaultModel = "deepseek-chat";
  private long connectTimeoutMs = 5000;
  private long readTimeoutMs = 600000;

  /** 模型路由：本地模型名=provider[:上游模型名]，逗号分隔 */
  private String routes = "";

  /** 兼容旧版单上游配置（只有一套 base-url/api-key 时走这里，provider 名固定为 default） */
  private String type = "openai";
  private String baseUrl;
  private String apiKey;
  private String modelMap = "";

  /** 兜底出口代理（只对没单独配代理的 env provider 生效），如 http://127.0.0.1:7897 */
  private String proxy;

  private Map<String, Provider> providers = new LinkedHashMap<>();

  public String getProxy() { return proxy; }
  public void setProxy(String proxy) { this.proxy = proxy; }

  public static class Provider {
    /** openai | anthropic */
    private String type = "openai";
    private String baseUrl;
    private String apiKey;
    /** 留空则按 type 推导：openai → /chat/completions，anthropic → /messages */
    private String path;
    private boolean enabled = true;

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
  }

  public boolean isEnabled() { return enabled; }
  public void setEnabled(boolean enabled) { this.enabled = enabled; }
  public String getDefaultModel() { return defaultModel; }
  public void setDefaultModel(String defaultModel) { this.defaultModel = defaultModel; }
  public long getConnectTimeoutMs() { return connectTimeoutMs; }
  public void setConnectTimeoutMs(long connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }
  public long getReadTimeoutMs() { return readTimeoutMs; }
  public void setReadTimeoutMs(long readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }
  public String getRoutes() { return routes; }
  public void setRoutes(String routes) { this.routes = routes; }
  public String getType() { return type; }
  public void setType(String type) { this.type = type; }
  public String getBaseUrl() { return baseUrl; }
  public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
  public String getApiKey() { return apiKey; }
  public void setApiKey(String apiKey) { this.apiKey = apiKey; }
  public String getModelMap() { return modelMap; }
  public void setModelMap(String modelMap) { this.modelMap = modelMap; }
  public Map<String, Provider> getProviders() { return providers; }
  public void setProviders(Map<String, Provider> providers) {
    this.providers = providers == null ? new LinkedHashMap<>() : providers;
  }
}
