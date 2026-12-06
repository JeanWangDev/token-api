package com.token.api.gateway;

import com.token.api.common.SecretBox;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 上游渠道注册表：渠道与密钥的<b>唯一真源是数据库</b>（channels 表）。
 *
 * <p>启动时把 active 渠道解密进内存；管理端改完立即 {@link #refresh()} 生效，不用重启。
 * 环境变量里的 provider 配置只在两种情况下兜底：
 * <ol>
 *   <li>首次启动、库里还没有任何密文时，把 env 里的 key 加密写入（一次性迁移）；</li>
 *   <li>库里一条可用渠道都没命中时，退回 env 配置，避免升级过程直接断流。</li>
 * </ol>
 */
@Component
public class ChannelRegistry {

  private static final Logger log = LoggerFactory.getLogger(ChannelRegistry.class);

  /** models 字段里的一条：本地模型名 [= 上游真实模型名] */
  public record Route(String local, String upstream) {}

  public record Channel(long id, String name, String type, String baseUrl, String path,
                        String proxyUrl, String apiKey, List<Route> routes, int weight,
                        int priority) {}

  /** env 里的 provider 与渠道的匹配特征 */
  private static final Map<String, String> HINTS = Map.of(
      "deepseek", "deepseek",
      "qwen", "aliyuncs",
      "kimi", "moonshot",
      "zhipu", "bigmodel",
      "openrouter", "openrouter");

  private final JdbcTemplate jdbc;
  private final SecretBox box;
  private final UpstreamProperties props;

  private volatile List<Channel> channels = List.of();
  private final AtomicInteger tick = new AtomicInteger();

  public ChannelRegistry(JdbcTemplate jdbc, SecretBox box, UpstreamProperties props) {
    this.jdbc = jdbc;
    this.box = box;
    this.props = props;
  }

  @PostConstruct
  void init() {
    try {
      refresh();
    } catch (Exception e) {
      // 表还没迁移完就启动的极端情况：不阻塞启动，路由回退 env
      log.warn("渠道注册表加载失败，暂时回退环境变量配置：{}", e.getMessage());
    }
  }

  public synchronized void refresh() {
    List<Channel> loaded = new ArrayList<>();
    jdbc.query("""
        SELECT id, name, type, base_url, path, proxy_url, models, weight, priority, api_key_enc
        FROM channels WHERE status = 'active'
        ORDER BY priority ASC, weight DESC, id ASC
        """, rs -> {
      long id = rs.getLong("id");
      String name = rs.getString("name");
      String type = trimTo(rs.getString("type"), "openai");
      String baseUrl = rs.getString("base_url");
      String path = rs.getString("path");
      String enc = rs.getString("api_key_enc");
      String key = box.decrypt(enc);

      // ① 首次迁移：库里没有密文，就用 env 里同厂商的 key 加密写入
      if (key == null || key.isBlank()) {
        Optional<Map.Entry<String, UpstreamProperties.Provider>> hit = matchEnv(name, baseUrl);
        if (hit.isPresent()) {
          UpstreamProperties.Provider p = hit.get().getValue();
          if (p.getApiKey() != null && !p.getApiKey().isBlank()) {
            key = p.getApiKey().trim();
            // env 里的 base-url 才是完整端点（可能带 /v1、/compatible-mode/v1），以它为准
            if (p.getBaseUrl() != null && !p.getBaseUrl().isBlank()) {
              baseUrl = p.getBaseUrl().trim();
            }
            type = trimTo(p.getType(), type);
            jdbc.update("""
                UPDATE channels SET api_key_enc = ?, base_url = ?, type = ?,
                  path = COALESCE(path, ?), key_updated_at = NOW()
                WHERE id = ?
                """, box.encrypt(key), baseUrl, type, defaultPath(type), id);
            log.info("渠道 [{}] 的密钥已从环境变量迁移入库（密文）", name);
          }
        }
      }
      if (key == null || key.isBlank()) {
        log.warn("渠道 [{}] 没有可用密钥，本次不参与路由", name);
        return;
      }
      loaded.add(new Channel(id, name, type, stripTrailingSlash(baseUrl),
          trimTo(path, defaultPath(type)), blankToNull(rs.getString("proxy_url")), key,
          parseRoutes(rs.getString("models")), rs.getInt("weight"), rs.getInt("priority")));
    });
    this.channels = List.copyOf(loaded);
    log.info("渠道注册表已加载 {} 条：{}", channels.size(),
        channels.stream().map(Channel::name).toList());
  }

  public List<Channel> active() {
    return channels;
  }

  /** 命中某个模型的可用渠道，已按 priority / weight 排好序（第一个是首选）。 */
  public List<Channel> candidates(String localModel) {
    List<Channel> hit = channels.stream()
        .filter(c -> c.routes().isEmpty()
            || c.routes().stream().anyMatch(r -> r.local().equalsIgnoreCase(localModel)))
        .sorted(Comparator.comparingInt(Channel::priority)
            .thenComparing(c -> -c.weight()))
        .toList();
    if (!hit.isEmpty()) {
      return hit;
    }
    // 没显式登记 models 时按模型名前缀猜厂商
    String guess = guessHint(localModel);
    if (guess == null) {
      return List.of();
    }
    return channels.stream()
        .filter(c -> (c.name() + c.baseUrl()).toLowerCase(Locale.ROOT).contains(guess))
        .toList();
  }

  /** 上游模型名：优先取渠道 models 里写的 "local=upstream"，否则同名。 */
  public String upstreamModel(Channel c, String localModel) {
    return c.routes().stream()
        .filter(r -> r.local().equalsIgnoreCase(localModel))
        .map(Route::upstream)
        .findFirst()
        .orElse(localModel);
  }

  /** 回写健康分与最近错误；每 10 次调用刷一次库，避免高频 UPDATE。 */
  public void mark(long channelId, boolean ok, String error, Integer probeMs) {
    if (channelId <= 0) {
      return;
    }
    boolean flush = ok ? tick.incrementAndGet() % 10 == 0 : true;
    if (!flush && probeMs == null) {
      return;
    }
    try {
      if (ok) {
        jdbc.update("""
            UPDATE channels SET health_score = LEAST(100, health_score + 0.2),
              last_error = NULL, last_probe_ms = COALESCE(?, last_probe_ms)
            WHERE id = ?
            """, probeMs, channelId);
      } else {
        jdbc.update("""
            UPDATE channels SET health_score = GREATEST(0, health_score - 3),
              last_error = ?, last_probe_ms = COALESCE(?, last_probe_ms)
            WHERE id = ?
            """, error == null ? "unknown" : truncate(error, 240), probeMs, channelId);
      }
    } catch (Exception e) {
      log.debug("健康分回写失败（忽略）：{}", e.getMessage());
    }
  }

  private Optional<Map.Entry<String, UpstreamProperties.Provider>> matchEnv(String name,
                                                                           String baseUrl) {
    String blob = ((name == null ? "" : name) + " " + (baseUrl == null ? "" : baseUrl))
        .toLowerCase(Locale.ROOT);
    return props.getProviders().entrySet().stream()
        .filter(e -> e.getValue() != null)
        .filter(e -> {
          String hint = HINTS.getOrDefault(e.getKey().toLowerCase(Locale.ROOT), e.getKey());
          return blob.contains(hint.toLowerCase(Locale.ROOT));
        })
        .findFirst();
  }

  private static String guessHint(String model) {
    String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
    if (m.startsWith("deepseek")) {
      return "deepseek";
    }
    if (m.startsWith("qwen")) {
      return "aliyuncs";
    }
    if (m.startsWith("kimi") || m.startsWith("moonshot")) {
      return "moonshot";
    }
    if (m.startsWith("glm")) {
      return "bigmodel";
    }
    return null;
  }

  private static String blankToNull(String v) {
    return v == null || v.isBlank() ? null : v.trim();
  }

  private static List<Route> parseRoutes(String models) {
    List<Route> out = new ArrayList<>();
    if (models == null || models.isBlank()) {
      return out;
    }
    for (String raw : models.split(",")) {
      String item = raw.trim();
      if (item.isEmpty()) {
        continue;
      }
      int eq = item.indexOf('=');
      if (eq > 0) {
        out.add(new Route(item.substring(0, eq).trim(), item.substring(eq + 1).trim()));
      } else {
        out.add(new Route(item, item));
      }
    }
    return out;
  }

  private static String defaultPath(String type) {
    return "anthropic".equalsIgnoreCase(type) ? "/messages" : "/chat/completions";
  }

  private static String stripTrailingSlash(String url) {
    if (url == null) {
      return "";
    }
    String u = url.trim();
    return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
  }

  private static String trimTo(String v, String fallback) {
    return v == null || v.isBlank() ? fallback : v.trim();
  }

  private static String truncate(String v, int max) {
    return v.length() <= max ? v : v.substring(0, max);
  }
}
