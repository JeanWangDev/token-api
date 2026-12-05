package com.token.api.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.token.api.model.Dtos.UserRow;
import com.token.api.repo.UserRepo;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Google OAuth 2.0 登录（授权码模式）。
 *
 * <p>未配置 client-id / client-secret 时不会炸，而是把用户带回前端登录页并提示
 * {@code error=oauth_not_configured}，方便先上线邮箱登录、后补社交登录。
 */
@Service
public class GoogleOAuthService {

  private static final Logger log = LoggerFactory.getLogger(GoogleOAuthService.class);
  private static final String AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
  private static final String TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
  private static final String USERINFO_ENDPOINT = "https://www.googleapis.com/oauth2/v3/userinfo";
  private static final String STATE_COOKIE = "g_oauth_state";
  private static final BigDecimal SIGNUP_BONUS = new BigDecimal("1.00");

  private final UserRepo users;
  private final AuthService authService;
  private final ObjectMapper json;
  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  public GoogleOAuthService(UserRepo users, AuthService authService, ObjectMapper json) {
    this.users = users;
    this.authService = authService;
    this.json = json;
  }

  @Value("${token.oauth.google.client-id:}")
  private String clientId;

  @Value("${token.oauth.google.client-secret:}")
  private String clientSecret;

  @Value("${token.oauth.google.redirect-uri:}")
  private String redirectUriOverride;

  @Value("${token.oauth.web-origin:http://localhost:3000}")
  private String webOrigin;

  @Value("${token.oauth.api-origin:http://localhost:8080}")
  private String apiOrigin;

  public boolean configured() {
    return clientId != null && !clientId.isBlank()
        && clientSecret != null && !clientSecret.isBlank();
  }

  private String redirectUri() {
    return (redirectUriOverride != null && !redirectUriOverride.isBlank())
        ? redirectUriOverride
        : apiOrigin + "/api/auth/oauth/google/callback";
  }

  /** 302 到 Google 授权页 */
  public void start(HttpServletResponse resp, String mode) {
    if (!configured()) {
      redirect(resp, webOrigin + "/login?error=oauth_not_configured");
      return;
    }
    String state = UUID.randomUUID().toString().replace("-", "");
    Cookie cookie = new Cookie(STATE_COOKIE, state);
    cookie.setPath("/");
    cookie.setHttpOnly(true);
    cookie.setMaxAge(300);
    resp.addCookie(cookie);

    String url = AUTH_ENDPOINT
        + "?client_id=" + enc(clientId)
        + "&redirect_uri=" + enc(redirectUri())
        + "&response_type=code"
        + "&scope=" + enc("openid email profile")
        + "&state=" + enc(state)
        + "&prompt=select_account"
        + (("register".equals(mode)) ? "&access_type=offline" : "");
    redirect(resp, url);
  }

  /** Google 回调：换 token → 取用户 → 建号/绑定 → 签发本站 JWT → 带回前端 */
  @Transactional
  public void callback(HttpServletRequest req, HttpServletResponse resp, String code, String state) {
    try {
      if (!configured()) {
        redirect(resp, webOrigin + "/login?error=oauth_not_configured");
        return;
      }
      if (code == null || code.isBlank()) {
        redirect(resp, webOrigin + "/login?error=" + enc("Google 未返回授权码"));
        return;
      }
      String cookieState = readCookie(req, STATE_COOKIE);
      if (state == null || cookieState == null || !cookieState.equals(state)) {
        redirect(resp, webOrigin + "/login?error=" + enc("登录状态校验失败，请重试"));
        return;
      }

      JsonNode token = postForm(TOKEN_ENDPOINT, Map.of(
          "code", code,
          "client_id", clientId,
          "client_secret", clientSecret,
          "redirect_uri", redirectUri(),
          "grant_type", "authorization_code"));

      String accessToken = token.path("access_token").asText(null);
      if (accessToken == null) {
        log.warn("Google token exchange failed: {}", token);
        redirect(resp, webOrigin + "/login?error=" + enc("Google 授权失败，请重试"));
        return;
      }

      JsonNode info = getJson(USERINFO_ENDPOINT, accessToken);
      String subject = info.path("sub").asText(null);
      String email = info.path("email").asText(null);
      boolean emailVerified = info.path("email_verified").asBoolean(false);
      String name = info.path("name").asText("");
      String picture = info.path("picture").asText(null);

      if (subject == null || email == null) {
        redirect(resp, webOrigin + "/login?error=" + enc("未能获取 Google 账号信息"));
        return;
      }
      if (!emailVerified) {
        redirect(resp, webOrigin + "/login?error=" + enc("Google 邮箱未验证，无法登录"));
        return;
      }

      long userId = upsertUser(subject, email, name, picture);
      users.touchLogin(userId);

      Map<String, Object> session = authService.sessionFor(userId);
      String jwt = String.valueOf(session.get("token"));
      redirect(resp, webOrigin + "/auth/callback?token=" + enc(jwt));
    } catch (Exception e) {
      log.error("Google OAuth callback failed", e);
      try {
        redirect(resp, webOrigin + "/login?error=" + enc("登录失败：" + e.getMessage()));
      } catch (Exception ignored) {
        // 响应已提交
      }
    }
  }

  private long upsertUser(String subject, String email, String name, String picture) {
    // 1) 已绑定过的第三方身份
    var bound = users.findByOAuth("google", subject);
    if (bound.isPresent()) {
      return bound.get().id();
    }
    // 2) 同邮箱的本地账号 → 直接绑定
    String normalized = email.trim().toLowerCase();
    var byEmail = users.findByEmail(normalized);
    if (byEmail.isPresent()) {
      long id = byEmail.get().id();
      users.bindOAuth(id, "google", subject, picture);
      return id;
    }
    // 3) 全新用户
    String display = (name == null || name.isBlank())
        ? normalized.substring(0, normalized.indexOf('@'))
        : (name.length() > 30 ? name.substring(0, 30) : name);
    long id = users.insertOAuth(normalized, display, "google", subject, picture,
        com.token.api.common.Crypto.randomReferralCode());
    users.creditSignupBonus(id, SIGNUP_BONUS, "注册赠送体验额度");
    return id;
  }

  /* ── HTTP helpers ── */

  private JsonNode postForm(String url, Map<String, String> form) throws Exception {
    StringBuilder body = new StringBuilder();
    for (var e : form.entrySet()) {
      if (body.length() > 0) body.append('&');
      body.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
    }
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(20))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        .build();
    HttpResponse<String> res = http.send(request, HttpResponse.BodyHandlers.ofString());
    return json.readTree(res.body());
  }

  private JsonNode getJson(String url, String bearer) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(20))
        .header("Authorization", "Bearer " + bearer)
        .GET()
        .build();
    HttpResponse<String> res = http.send(request, HttpResponse.BodyHandlers.ofString());
    return json.readTree(res.body());
  }

  private static String enc(String v) {
    return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
  }

  private static String readCookie(HttpServletRequest req, String name) {
    Cookie[] list = req.getCookies();
    if (list == null) return null;
    for (Cookie c : list) {
      if (name.equals(c.getName())) return c.getValue();
    }
    return null;
  }

  private static void redirect(HttpServletResponse resp, String location) {
    resp.setStatus(302);
    resp.setHeader("Location", location);
  }
}
