package com.token.api.gateway;

import com.token.api.common.BizException;
import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 把「网关对外模型名」解析成「某个上游 + 该上游的真实模型名」。
 *
 * 解析优先级：
 * 1) token.upstream.routes 显式配置：本地名=provider[:上游名]
 * 2) 旧版单上游 model-map（本地名=上游名），provider 固定 default
 * 3) 模型名前缀命中 provider 名：deepseek-* → deepseek
 * 4) 兜底 default provider
 */
@Component
public class UpstreamRouter {

  private static final Logger log = LoggerFactory.getLogger(UpstreamRouter.class);

  /** 只配了 api-key 时用这些官方默认地址 */
  private static final Map<String, String> DEFAULT_BASE = Map.of(
      "deepseek", "https://api.deepseek.com/v1",
      "qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1",
      "kimi", "https://api.moonshot.cn/v1",
      "zhipu", "https://open.bigmodel.cn/api/paas/v4");

  public record Target(String provider, String type, String baseUrl, String apiKey,
                       String path, String model) {}

  private final UpstreamProperties props;
  /** 规范化的 provider：name → 完整配置 */
  private final Map<String, Target> providers = new LinkedHashMap<>();
  /** 显式路由：本地模型名 → provider */
  private final Map<String, String> routeProvider = new ConcurrentHashMap<>();
  /** 显式路由：本地模型名 → 上游模型名 */
  private final Map<String, String> routeModel = new ConcurrentHashMap<>();
  /** 旧版 model-map：本地名 → 上游名 */
  private final Map<String, String> legacyModelMap = new ConcurrentHashMap<>();

  public UpstreamRouter(UpstreamProperties props) {
    this.props = props;
  }

  @PostConstruct
  void init() {
    providers.clear();
    // 1) 多 provider
    props.getProviders().forEach((rawName, p) -> {
      if (rawName == null || rawName.isBlank() || p == null) {
        return;
      }
      String name = rawName.trim().toLowerCase(Locale.ROOT);
      String base = firstNonBlank(p.getBaseUrl(), DEFAULT_BASE.get(name));
      if (base == null) {
        log.warn("上游 {} 没有 base-url，已跳过", name);
        return;
      }
      if (p.getApiKey() == null || p.getApiKey().isBlank()) {
        log.warn("上游 {} 未配置 api-key，调用时会直接报错", name);
      }
      String type = p.getType() == null ? "openai" : p.getType().trim().toLowerCase(Locale.ROOT);
      String path = firstNonBlank(p.getPath(),
          "anthropic".equals(type) ? "/messages" : "/chat/completions");
      providers.put(name, new Target(name, type, stripTrailingSlash(base),
          p.getApiKey() == null ? "" : p.getApiKey().trim(), path, null));
    });

    // 2) 旧版单上游 → default
    if (providers.isEmpty() && props.getBaseUrl() != null && !props.getBaseUrl().isBlank()) {
      String type = props.getType() == null ? "openai" : props.getType().trim().toLowerCase(Locale.ROOT);
      String path = "anthropic".equals(type) ? "/messages" : "/v1/chat/completions";
      providers.put("default", new Target("default", type,
          stripTrailingSlash(props.getBaseUrl().trim()),
          props.getApiKey() == null ? "" : props.getApiKey().trim(), path, null));
    }

    // 3) 路由表
    parseRoutes(props.getRoutes());
    parseLegacyMap(props.getModelMap());

    log.info("上游已加载 {} 个渠道：{}", providers.size(), providers.keySet());
    if (!routeProvider.isEmpty()) {
      log.info("显式模型路由 {} 条：{}", routeProvider.size(), routeProvider);
    }
    if (!legacyModelMap.isEmpty()) {
      log.info("兼容 model-map {} 条：{}", legacyModelMap.size(), legacyModelMap);
    }
  }

  private void parseRoutes(String raw) {
    if (raw == null || raw.isBlank()) {
      return;
    }
    for (String pair : raw.split(",")) {
      int eq = pair.indexOf('=');
      if (eq <= 0) {
        continue;
      }
      String local = pair.substring(0, eq).trim();
      String right = pair.substring(eq + 1).trim();
      int colon = right.indexOf(':');
      String provider = (colon > 0 ? right.substring(0, colon) : right).trim().toLowerCase(Locale.ROOT);
      String upstreamModel = colon > 0 ? right.substring(colon + 1).trim() : local;
      routeProvider.put(local, provider);
      routeModel.put(local, upstreamModel);
    }
  }

  private void parseLegacyMap(String raw) {
    if (raw == null || raw.isBlank()) {
      return;
    }
    for (String pair : raw.split(",")) {
      int eq = pair.indexOf('=');
      if (eq > 0) {
        legacyModelMap.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
      }
    }
  }

  /** 是否有可用上游（enabled 且至少配了一个渠道） */
  public boolean available() {
    return props.isEnabled() && !providers.isEmpty();
  }

  public boolean enabled() {
    return props.isEnabled();
  }

  /**
   * 解析本次请求该走哪个上游。找不到可用渠道时抛 502，让调用方明确知道是配置问题，
   * 而不是悄悄回一条 mock 假回复。
   */
  public Target resolve(String localModel) {
    String model = localModel == null || localModel.isBlank() ? props.getDefaultModel() : localModel;

    String providerName = routeProvider.get(model);
    String upstreamModel = routeModel.getOrDefault(model, model);

    if (providerName == null) {
      String mapped = legacyModelMap.get(model);
      if (mapped != null) {
        upstreamModel = mapped;
        providerName = providers.containsKey("default") ? "default" : null;
      }
    }
    if (providerName == null) {
      providerName = guessProvider(model);
    }
    if (providerName == null && providers.containsKey("default")) {
      providerName = "default";
    }
    if (providerName == null) {
      throw new BizException("模型 " + model + " 没有配置上游渠道，请检查 TOKEN_UPSTREAM_ROUTES", 502);
    }

    Target t = providers.get(providerName);
    if (t == null) {
      throw new BizException("路由指向了不存在的上游渠道：" + providerName, 502);
    }
    if (t.apiKey() == null || t.apiKey().isBlank()) {
      throw new BizException("上游渠道 " + providerName + " 未配置 API Key", 502);
    }
    return new Target(t.provider(), t.type(), t.baseUrl(), t.apiKey(), t.path(), upstreamModel);
  }

  /** 模型名自带厂商前缀时直接命中，比如 deepseek-chat、qwen3-max、kimi-k2 */
  private String guessProvider(String model) {
    String lower = model.toLowerCase(Locale.ROOT);
    for (String name : providers.keySet()) {
      if (!"default".equals(name) && lower.startsWith(name)) {
        return name;
      }
    }
    if (lower.startsWith("glm") && providers.containsKey("zhipu")) {
      return "zhipu";
    }
    return null;
  }

  private static String stripTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }

  private static String firstNonBlank(String a, String b) {
    return a != null && !a.isBlank() ? a : b;
  }
}
