package com.token.api.channel;

import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import com.token.api.common.SecretBox;
import com.token.api.gateway.ChannelRegistry;
import com.token.api.gateway.OutboundClients;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 上游渠道管理：密钥存在 channels.api_key_enc（AES-GCM 密文），接口只回掩码。
 *
 * <p>只有 admin 能读写；写操作完成立刻 refresh 注册表，不用重启进程。
 */
@RestController
@RequestMapping("/api/admin/channels")
public class ChannelAdminController {

  private static final Logger log = LoggerFactory.getLogger(ChannelAdminController.class);

  private final JdbcTemplate jdbc;
  private final SecretBox box;
  private final ChannelRegistry registry;
  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(8)).build();

  public ChannelAdminController(JdbcTemplate jdbc, SecretBox box, ChannelRegistry registry) {
    this.jdbc = jdbc;
    this.box = box;
    this.registry = registry;
  }

  public record UpsertRequest(String name, String type, String baseUrl, String path,
                              String proxyUrl, String models, Integer weight, Integer priority,
                              String status, String apiKey, String region) {}

  @GetMapping
  public ApiResponse<Map<String, Object>> list(@AuthenticationPrincipal LoginUser user) {
    requireAdmin(user);
    List<Map<String, Object>> items = jdbc.query("""
        SELECT id, name, type, base_url, path, proxy_url, region, models, weight, priority, status,
               health_score, api_key_enc, key_updated_at, last_error, last_probe_ms
        FROM channels ORDER BY priority ASC, id ASC
        """, (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong("id"));
      m.put("name", rs.getString("name"));
      m.put("type", rs.getString("type"));
      m.put("baseUrl", rs.getString("base_url"));
      m.put("path", rs.getString("path"));
      m.put("proxyUrl", rs.getString("proxy_url"));
      m.put("region", rs.getString("region"));
      m.put("models", rs.getString("models"));
      m.put("weight", rs.getInt("weight"));
      m.put("priority", rs.getInt("priority"));
      m.put("status", rs.getString("status"));
      m.put("healthScore", rs.getBigDecimal("health_score"));
      String enc = rs.getString("api_key_enc");
      String plain = box.decrypt(enc);
      m.put("keyMasked", plain == null ? "" : SecretBox.mask(plain));
      m.put("hasKey", plain != null && !plain.isBlank());
      m.put("keyUpdatedAt", rs.getTimestamp("key_updated_at"));
      m.put("lastError", rs.getString("last_error"));
      m.put("lastProbeMs", rs.getObject("last_probe_ms"));
      return m;
    });
    return ApiResponse.ok(Map.of("items", items));
  }

  @PostMapping
  public ApiResponse<Map<String, Object>> create(@AuthenticationPrincipal LoginUser user,
                                                 @RequestBody UpsertRequest req) {
    requireAdmin(user);
    if (req.name() == null || req.name().isBlank()) {
      throw new BizException("请填写渠道名称", 400);
    }
    jdbc.update("""
        INSERT INTO channels (name, type, base_url, path, proxy_url, region, models, weight,
          priority, status, health_score, api_key_enc, key_updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 100, ?, NOW())
        """, req.name().trim(), trimTo(req.type(), "openai"), req.baseUrl(), req.path(),
        blankToNull(req.proxyUrl()), req.region(), trimTo(req.models(), ""),
        req.weight() == null ? 100 : req.weight(),
        req.priority() == null ? 1 : req.priority(), trimTo(req.status(), "active"),
        req.apiKey() == null || req.apiKey().isBlank() ? null : box.encrypt(req.apiKey().trim()));
    registry.refresh();
    return ApiResponse.ok(Map.of("refreshed", true));
  }

  @PutMapping("/{id}")
  public ApiResponse<Map<String, Object>> update(@AuthenticationPrincipal LoginUser user,
                                                 @PathVariable long id,
                                                 @RequestBody UpsertRequest req) {
    requireAdmin(user);
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM channels WHERE id = ?", id);
    if (rows.isEmpty()) {
      throw new BizException("渠道不存在", 404);
    }
    // apiKey 为空表示「不改密钥」，避免每次保存都要把明文再传一遍
    if (req.apiKey() != null && !req.apiKey().isBlank()) {
      jdbc.update("UPDATE channels SET api_key_enc = ?, key_updated_at = NOW() WHERE id = ?",
          box.encrypt(req.apiKey().trim()), id);
    }
    jdbc.update("""
        UPDATE channels SET name = COALESCE(?, name), type = COALESCE(?, type),
          base_url = COALESCE(?, base_url), path = COALESCE(?, path),
          proxy_url = COALESCE(?, proxy_url),
          region = COALESCE(?, region), models = COALESCE(?, models),
          weight = COALESCE(?, weight), priority = COALESCE(?, priority),
          status = COALESCE(?, status)
        WHERE id = ?
        """, blankToNull(req.name()), blankToNull(req.type()), blankToNull(req.baseUrl()),
        blankToNull(req.path()), blankToNull(req.proxyUrl()), blankToNull(req.region()),
        blankToNull(req.models()),
        req.weight(), req.priority(), blankToNull(req.status()), id);
    registry.refresh();
    return ApiResponse.ok(Map.of("refreshed", true));
  }

  @DeleteMapping("/{id}")
  public ApiResponse<Void> remove(@AuthenticationPrincipal LoginUser user, @PathVariable long id) {
    requireAdmin(user);
    jdbc.update("DELETE FROM channels WHERE id = ?", id);
    registry.refresh();
    return ApiResponse.ok(null);
  }

  /** 探活：真发一条 1-token 请求，返回 HTTP 状态与耗时，顺便回写 last_probe_ms */
  @PostMapping("/{id}/probe")
  public ApiResponse<Map<String, Object>> probe(@AuthenticationPrincipal LoginUser user,
                                                @PathVariable long id) {
    requireAdmin(user);
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM channels WHERE id = ?", id);
    if (rows.isEmpty()) {
      throw new BizException("渠道不存在", 404);
    }
    Map<String, Object> row = rows.get(0);
    String plain = box.decrypt((String) row.get("api_key_enc"));
    if (plain == null || plain.isBlank()) {
      throw new BizException("该渠道还没有配置密钥", 400);
    }
    String type = trimTo((String) row.get("type"), "openai");
    String base = stripTrailingSlash((String) row.get("base_url"));
    String path = trimTo((String) row.get("path"),
        "anthropic".equals(type) ? "/messages" : "/chat/completions");
    String model = firstModel((String) row.get("models"), "deepseek-flash");

    long start = System.currentTimeMillis();
    Map<String, Object> result = new LinkedHashMap<>();
    try {
      String body = "anthropic".equals(type)
          ? "{\"model\":\"" + model + "\",\"max_tokens\":1,\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}"
          : "{\"model\":\"" + model + "\",\"max_tokens\":1,"
              + "\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}";
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
          .timeout(Duration.ofSeconds(20))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
      if ("anthropic".equals(type)) {
        b.header("x-api-key", plain).header("anthropic-version", "2023-06-01");
      } else {
        b.header("Authorization", "Bearer " + plain);
      }
      String proxy = (String) row.get("proxy_url");
      HttpResponse<String> resp = clientFor(proxy).send(b.build(),
          HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      int ms = (int) (System.currentTimeMillis() - start);
      boolean ok = resp.statusCode() < 400;
      result.put("ok", ok);
      result.put("status", resp.statusCode());
      result.put("ms", ms);
      result.put("model", model);
      result.put("sample", truncate(resp.body(), 240));
      jdbc.update("UPDATE channels SET last_probe_ms = ?, last_error = ?, "
          + "health_score = CASE WHEN ? THEN LEAST(100, health_score + 1) "
          + "ELSE GREATEST(0, health_score - 5) END WHERE id = ?",
          ms, ok ? null : truncate(resp.body(), 240), ok, id);
      return ApiResponse.ok(result);
    } catch (Exception e) {
      int ms = (int) (System.currentTimeMillis() - start);
      jdbc.update("UPDATE channels SET last_probe_ms = ?, last_error = ?, "
          + "health_score = GREATEST(0, health_score - 5) WHERE id = ?", ms,
          truncate(e.getMessage(), 240), id);
      result.put("ok", false);
      result.put("ms", ms);
      result.put("error", e.getMessage());
      return ApiResponse.ok(result);
    }
  }

  private void requireAdmin(LoginUser user) {
    if (user == null || !user.isAdmin()) {
      throw new BizException("需要管理员权限", 403);
    }
  }

  private static String firstModel(String models, String fallback) {
    if (models == null || models.isBlank()) {
      return fallback;
    }
    String first = models.split(",")[0].trim();
    int eq = first.indexOf('=');
    return eq > 0 ? first.substring(eq + 1).trim() : first;
  }

  /**
   * 按该渠道的密钥去上游拉真实模型清单（GET {base}/models），同步进 model_catalog。
   *
   * <p>已存在的模型只补到渠道 models 字段，不动价格与开关；新发现的模型以
   * enabled=0、价格 0 落库，等管理员补齐价格后再上线，避免"白送"。
   */
  @PostMapping("/{id}/sync-models")
  public ApiResponse<Map<String, Object>> syncModels(@AuthenticationPrincipal LoginUser user,
                                                     @PathVariable long id) {
    requireAdmin(user);
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM channels WHERE id = ?", id);
    if (rows.isEmpty()) {
      throw new BizException("渠道不存在", 404);
    }
    Map<String, Object> row = rows.get(0);
    String plain = box.decrypt((String) row.get("api_key_enc"));
    if (plain == null || plain.isBlank()) {
      throw new BizException("该渠道还没有配置密钥", 400);
    }
    String base = stripTrailingSlash((String) row.get("base_url"));
    long start = System.currentTimeMillis();
    List<String> found = new ArrayList<>();
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/models"))
          .timeout(Duration.ofSeconds(20))
          .header("Authorization", "Bearer " + plain)
          .GET().build();
      HttpResponse<String> resp = clientFor((String) row.get("proxy_url")).send(req,
          HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (resp.statusCode() >= 400) {
        throw new BizException("上游 " + resp.statusCode() + "：" + truncate(resp.body(), 200), 502);
      }
      com.fasterxml.jackson.databind.JsonNode node =
          MAPPER.readTree(resp.body()).path("data");
      for (com.fasterxml.jackson.databind.JsonNode item : node) {
        String mid = item.path("id").asText("");
        // 只要对话类；语音、图像、向量、实时、审核等端点这里用不上，别塞进路由白名单
        if (!mid.isBlank() && isChatModel(mid)) {
          found.add(mid);
        }
      }
    } catch (BizException e) {
      throw e;
    } catch (Exception e) {
      throw new BizException("拉取模型列表失败：" + e.getMessage(), 502);
    }
    found.sort(String::compareTo);
    List<String> added = new ArrayList<>();
    Integer groupId = jdbc.query("""
        SELECT id FROM model_groups ORDER BY ratio ASC LIMIT 1
        """, (rs, i) -> rs.getInt("id")).stream().findFirst().orElse(null);
    for (String m : found) {
      Integer exists = jdbc.queryForObject(
          "SELECT COUNT(*) FROM model_catalog WHERE name = ?", Integer.class, m);
      if (exists != null && exists > 0) {
        continue;
      }
      if (groupId == null) {
        break;
      }
      jdbc.update("""
          INSERT INTO model_catalog (name, vendor, group_id, input_price, output_price,
            cache_price, context_limit, endpoints, description, enabled)
          VALUES (?, ?, ?, 0, 0, 0, 0, 'chat', '待补价格', 0)
          """, m, vendorOf((String) row.get("name")), groupId);
      added.add(m);
    }
    if (!found.isEmpty()) {
      jdbc.update("UPDATE channels SET models = ? WHERE id = ?", String.join(",", found), id);
      registry.refresh();
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("found", found);
    out.put("added", added);
    out.put("ms", (int) (System.currentTimeMillis() - start));
    return ApiResponse.ok(out);
  }

  private java.net.http.HttpClient clientFor(String proxyUrl) {
    return OutboundClients.of(proxyUrl, 20_000);
  }

  private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
      new com.fasterxml.jackson.databind.ObjectMapper();

  private static final List<String> NON_CHAT = List.of("tts", "transcribe", "audio", "realtime",
      "image", "embedding", "whisper", "moderation", "search", "live", "omni-moderation");

  /** 粗筛：名字里带语音/图像/向量等能力的直接排除，只留下文本对话模型 */
  private static boolean isChatModel(String id) {
    String m = id.toLowerCase();
    for (String bad : NON_CHAT) {
      if (m.contains(bad)) {
        return false;
      }
    }
    return true;
  }

  /** 与 model_catalog 既有的厂商名保持同一拼写，前端按字符串精确匹配品牌标识 */
  private static String vendorOf(String channelName) {
    if (channelName == null) {
      return "OpenAI";
    }
    String n = channelName.toLowerCase();
    if (n.contains("openai") || n.contains("gpt")) {
      return "OpenAI";
    }
    if (n.contains("deepseek")) {
      return "DeepSeek";
    }
    if (n.contains("百炼") || n.contains("qwen") || n.contains("阿里")) {
      return "Alibaba";
    }
    if (n.contains("claude") || n.contains("anthropic")) {
      return "Anthropic";
    }
    if (n.contains("gemini") || n.contains("google")) {
      return "Google";
    }
    if (n.contains("kimi") || n.contains("moonshot")) {
      return "Moonshot";
    }
    return "OpenAI";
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

  private static String blankToNull(String v) {
    return v == null || v.isBlank() ? null : v.trim();
  }

  private static String truncate(String v, int max) {
    if (v == null) {
      return null;
    }
    return v.length() <= max ? v : v.substring(0, max);
  }

  /** 展示用：把渠道列表按厂商分组（前端也可以自己分） */
  public static List<String> parseModels(String models) {
    List<String> out = new ArrayList<>();
    if (models == null) {
      return out;
    }
    for (String s : models.split(",")) {
      if (!s.isBlank()) {
        out.add(s.trim());
      }
    }
    return out;
  }

  static BigDecimal hundred() {
    return new BigDecimal("100");
  }
}
