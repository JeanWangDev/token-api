package com.token.api.gateway;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按渠道的出口代理构造 HttpClient。
 *
 * <p>本地联调时 OpenAI / Anthropic 需要走代理，而 DeepSeek、百炼必须直连，
 * 所以代理是「每个渠道一个」的属性，不能挂到全局 JVM 参数上。
 * 同一个代理地址复用同一个 client（连接池）。
 */
public final class OutboundClients {

  private static final Map<String, HttpClient> CACHE = new ConcurrentHashMap<>();

  private OutboundClients() {}

  public static HttpClient of(String proxyUrl, long connectTimeoutMs) {
    String key = (proxyUrl == null ? "" : proxyUrl.trim()) + "|" + connectTimeoutMs;
    return CACHE.computeIfAbsent(key, k -> build(proxyUrl, connectTimeoutMs));
  }

  private static HttpClient build(String proxyUrl, long connectTimeoutMs) {
    HttpClient.Builder builder = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(connectTimeoutMs))
        .version(HttpClient.Version.HTTP_1_1);
    InetSocketAddress addr = parse(proxyUrl);
    if (addr != null) {
      builder.proxy(ProxySelector.of(addr));
    }
    return builder.build();
  }

  /** 支持 "http://127.0.0.1:7897" / "127.0.0.1:7897" / "socks5://host:port" 的 host:port 部分 */
  static InetSocketAddress parse(String url) {
    if (url == null || url.isBlank()) {
      return null;
    }
    String s = url.trim();
    int scheme = s.indexOf("://");
    if (scheme > 0) {
      s = s.substring(scheme + 3);
    }
    int slash = s.indexOf('/');
    if (slash > 0) {
      s = s.substring(0, slash);
    }
    int colon = s.lastIndexOf(':');
    if (colon <= 0 || colon == s.length() - 1) {
      return null;
    }
    try {
      String host = s.substring(0, colon);
      int port = Integer.parseInt(s.substring(colon + 1));
      return InetSocketAddress.createUnresolved(host, port);
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
