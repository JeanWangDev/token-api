package com.token.api.pay.provider;

import com.token.api.pay.PayProperties;
import com.token.api.pay.PaymentProvider;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 聚合支付通道：<b>易支付（epay）兼容协议</b>，快米兔等国内聚合支付面板均按此实现。
 *
 * <p>协议要点（与其官方《epay 协议文档》一致）：
 * <ul>
 *   <li>签名：参数去掉 {@code sign}/{@code sign_type} 与空值，按参数名 ASCII 升序拼 {@code k=v&k=v}，
 *       末尾<b>直接拼接商户密钥</b>（不是 {@code &key=}），MD5 取 32 位小写；</li>
 *   <li>下单：POST 表单到 {@code /mapi.php}，返回 JSON {@code code=1} 并给 {@code payurl/qrcode/urlscheme}；</li>
 *   <li>查单：GET {@code /api.php?act=order&pid=&key=&out_trade_no=}，{@code status=1} 为已支付；</li>
 *   <li>回调：GET 表单，{@code trade_status=TRADE_SUCCESS}，处理成功响应正文必须是 {@code success}；</li>
 *   <li>退款：epay 无标准退款接口，返回不支持，由后台人工处理。</li>
 * </ul>
 *
 * 三个路径与通道 type 全部可配，换服务商只改配置；若对方是二次改造版，只需改 {@link #sign} 与
 * {@link #mapType} 两处。
 */
@Component
public class AggPayProvider implements PaymentProvider {

  private static final Logger log = LoggerFactory.getLogger(AggPayProvider.class);

  private final PayProperties props;
  private final com.fasterxml.jackson.databind.ObjectMapper mapper =
      new com.fasterxml.jackson.databind.ObjectMapper();
  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(6))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  public AggPayProvider(PayProperties props) {
    this.props = props;
  }

  @Override
  public String channel() {
    return "aggpay";
  }

  @Override
  public String displayName() {
    return "微信 / 支付宝";
  }

  @Override
  public String note() {
    return "扫码支付，回调实时到账；由聚合支付通道清算，T+1 结算至商户账户";
  }

  @Override
  public boolean enabled() {
    return props.getAggpay().configured();
  }

  /* ───────── 下单 ───────── */

  @Override
  public PayOrder create(PayContext ctx) {
    PayProperties.Aggpay cfg = props.getAggpay();
    if (!cfg.configured()) {
      throw new IllegalStateException(
          "聚合支付未配置：请设置 TOKEN_PAY_AGGPAY_BASE_URL / APP_ID(pid) / APP_SECRET(key)");
    }

    Map<String, String> params = buildParams(ctx, cfg);

    // ① 标准 epay：服务端 API 下单，直接返回 JSON
    Raw api = postForm(cfg.getCreatePath(), params);
    Map<String, Object> resp = api.status() < 400 ? tryParse(api.body()) : null;
    if (resp != null && "1".equals(String.valueOf(resp.get("code")))) {
      return orderFromJson(resp);
    }

    // ② 收银台页面模式：部分网关没有 mapi.php，POST submit.php 后从页面里取二维码
    log.info("API 下单不可用（HTTP {}），回退收银台页面模式", api.status());
    Raw cashier = postForm(cfg.getSubmitPath(), params);
    PayOrder pageOrder = orderFromCashier(cashier.body(), cfg);
    if (pageOrder != null) {
      return pageOrder;
    }

    String hint = resp != null
        ? text(resp.get("msg"), resp.get("message"), api.body())
        : api.body();
    throw new IllegalStateException("聚合支付下单失败：" + shorten(hint));
  }

  private Map<String, String> buildParams(PayContext ctx, PayProperties.Aggpay cfg) {
    Map<String, String> params = new LinkedHashMap<>();
    params.put("pid", cfg.getAppId());
    params.put("type", mapType(ctx.payType()));
    params.put("out_trade_no", ctx.orderNo());
    params.put("notify_url", ctx.notifyUrl());
    params.put("return_url", ctx.returnUrl() == null ? "" : ctx.returnUrl());
    params.put("name", ctx.subject());
    params.put("money", money(ctx.amountCny()));
    params.put("sitename", "AI Gateway");
    params.put("sign", sign(params, cfg.getAppSecret()));
    params.put("sign_type", "MD5");
    return params;
  }

  private PayOrder orderFromJson(Map<String, Object> resp) {
    String payUrl = text(resp.get("payurl"), resp.get("pay_url"));
    String qr = text(resp.get("qrcode"), resp.get("code_url"));
    String scheme = text(resp.get("urlscheme"));
    String tradeNo = text(resp.get("trade_no"));
    if (payUrl == null && qr == null && scheme == null) {
      throw new IllegalStateException("下单成功但未返回 payurl/qrcode/urlscheme，请核对通道是否已开通");
    }
    return new PayOrder(channel(), payUrl, qr != null ? qr : (payUrl != null ? payUrl : scheme),
        tradeNo, java.time.LocalDateTime.now().plusMinutes(props.getOrderTtlMinutes()));
  }

  /**
   * 从收银台页面里抠出扫码地址：优先取二维码图 src 上的 url 参数，其次用页面里的 TOKEN 拼 /scan/{token}。
   */
  private PayOrder orderFromCashier(String html, PayProperties.Aggpay cfg) {
    if (html == null || html.isBlank()) {
      return null;
    }
    if (html.contains("支付失败") || html.contains("已过期") || html.contains("商户不存在")) {
      String msg = html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
      throw new IllegalStateException("聚合支付收银台返回失败：" + shorten(msg));
    }
    String scanUrl = null;
    java.util.regex.Matcher qr = java.util.regex.Pattern
        .compile("qrcode_img_get\\?url=([^\"'&]+)").matcher(html);
    if (qr.find()) {
      scanUrl = java.net.URLDecoder.decode(qr.group(1), StandardCharsets.UTF_8);
    }
    if (scanUrl == null) {
      java.util.regex.Matcher tk = java.util.regex.Pattern
          .compile("TOKEN\\s*=\\s*\"([^\"]+)\"").matcher(html);
      if (tk.find()) {
        scanUrl = trimSlash(cfg.getBaseUrl()) + "/scan/" + tk.group(1);
      }
    }
    if (scanUrl == null) {
      return null;
    }
    int ttl = Math.min(props.getOrderTtlMinutes(), 20); // 收银台自身约 20 分钟过期
    // scanUrl 既是二维码内容，也是移动端可直达的 H5 支付页，前端可据此提供「打开支付页」
    return new PayOrder(channel(), scanUrl, scanUrl, null,
        java.time.LocalDateTime.now().plusMinutes(ttl));
  }

  /* ───────── 查单 ───────── */

  @Override
  public RemoteOrder query(String orderNo) {
    PayProperties.Aggpay cfg = props.getAggpay();
    if (!cfg.configured()) {
      return null;
    }
    String url = trimSlash(cfg.getBaseUrl()) + cfg.getQueryPath()
        + "?act=order"
        + "&pid=" + enc(cfg.getAppId())
        + "&key=" + enc(cfg.getAppSecret())
        + "&out_trade_no=" + enc(orderNo);
    try {
      HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url))
          .timeout(Duration.ofMillis(cfg.getReadTimeoutMs()))
          .header("Accept", "application/json")
          .GET().build();
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      Map<String, Object> data = parse(resp.body());
      String status = text(data.get("status"), data.get("trade_status"));
      boolean paid = status != null && ("1".equals(status) || "TRADE_SUCCESS".equalsIgnoreCase(status));
      return new RemoteOrder(orderNo, text(data.get("trade_no")), paid,
          parseMoney(text(data.get("money"))));
    } catch (Exception e) {
      log.warn("查单失败 order={} err={}", orderNo, e.getMessage());
      return null;
    }
  }

  /* ───────── 回调 ───────── */

  @Override
  public NotifyResult verifyNotify(Map<String, String> headers, Map<String, String> params, String body) {
    PayProperties.Aggpay cfg = props.getAggpay();
    if (!cfg.configured()) {
      return NotifyResult.fail("通道未配置");
    }

    Map<String, String> data = new LinkedHashMap<>();
    if (params != null && !params.isEmpty()) {
      data.putAll(params);
    } else if (body != null && !body.isBlank()) {
      try {
        Map<String, Object> parsed = parse(body);
        parsed.forEach((k, v) -> {
          if (v != null) {
            data.put(k, String.valueOf(v));
          }
        });
      } catch (Exception e) {
        return NotifyResult.fail("回调体无法解析");
      }
    }

    String sign = text(data.get("sign"));
    if (sign == null) {
      return NotifyResult.fail("回调缺少 sign");
    }
    String expect = sign(data, cfg.getAppSecret());
    if (!expect.equalsIgnoreCase(sign)) {
      return NotifyResult.fail("回调验签失败");
    }

    String pid = text(data.get("pid"));
    if (pid != null && !pid.equals(cfg.getAppId())) {
      return NotifyResult.fail("回调商户号不匹配");
    }

    String tradeStatus = text(data.get("trade_status"));
    if (tradeStatus != null && !"TRADE_SUCCESS".equalsIgnoreCase(tradeStatus)) {
      return NotifyResult.fail("交易状态非成功：" + tradeStatus);
    }

    String orderNo = text(data.get("out_trade_no"));
    if (orderNo == null) {
      return NotifyResult.fail("回调缺少 out_trade_no");
    }
    return new NotifyResult(true, orderNo, text(data.get("trade_no")),
        parseMoney(text(data.get("money"))), "ok");
  }

  @Override
  public RefundResult refund(String orderNo, BigDecimal amount, String reason) {
    // 易支付协议没有标准化退款接口：不假装成功，交给后台人工退款
    return RefundResult.unsupported("聚合支付通道不支持接口退款，请在商户后台发起退款");
  }

  /* ───────── 协议实现 ───────── */

  /**
   * 易支付签名：非空参数（排除 sign、sign_type）按名字升序拼 k=v&k=v，末尾直接拼 key，MD5 小写。
   */
  static String sign(Map<String, String> params, String secret) {
    String source = params.entrySet().stream()
        .filter(e -> e.getValue() != null && !e.getValue().isBlank())
        .filter(e -> !"sign".equals(e.getKey()) && !"sign_type".equals(e.getKey()))
        .sorted(Map.Entry.comparingByKey())
        .map(e -> e.getKey() + "=" + e.getValue())
        .collect(Collectors.joining("&")) + (secret == null ? "" : secret);
    try {
      MessageDigest md = MessageDigest.getInstance("MD5");
      byte[] digest = md.digest(source.getBytes(StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder(32);
      for (byte b : digest) {
        sb.append(String.format("%02x", b));
      }
      return sb.toString();
    } catch (Exception e) {
      throw new IllegalStateException("MD5 不可用", e);
    }
  }

  /** 前端支付方式 → 通道 type */
  private static String mapType(String payType) {
    if (payType == null) {
      return "alipay";
    }
    return switch (payType.toLowerCase()) {
      case "wechat", "wxpay", "weixin" -> "wxpay";
      case "alipay", "ali" -> "alipay";
      default -> payType.toLowerCase();
    };
  }

  private record Raw(int status, String body) {}

  private Map<String, Object> tryParse(String raw) {
    try {
      return parse(raw);
    } catch (Exception e) {
      return null;
    }
  }

  private static String shorten(String msg) {
    if (msg == null) {
      return "";
    }
    String flat = msg.replaceAll("\\s+", " ").trim();
    return flat.length() > 180 ? flat.substring(0, 180) : flat;
  }

  private Raw postForm(String path, Map<String, String> params) {
    PayProperties.Aggpay cfg = props.getAggpay();
    String form = params.entrySet().stream()
        .map(e -> enc(e.getKey()) + "=" + enc(e.getValue() == null ? "" : e.getValue()))
        .collect(Collectors.joining("&"));
    try {
      HttpRequest req = HttpRequest.newBuilder()
          .uri(URI.create(trimSlash(cfg.getBaseUrl()) + path))
          .timeout(Duration.ofMillis(cfg.getReadTimeoutMs()))
          .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
          .header("Accept", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
          .build();
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      String raw = resp.body();
      if (raw == null || raw.isBlank()) {
        throw new IllegalStateException("通道返回空响应，HTTP " + resp.statusCode());
      }
      return new Raw(resp.statusCode(), raw);
    } catch (Exception e) {
      throw new IllegalStateException("聚合支付请求失败：" + e.getMessage(), e);
    }
  }

  private Map<String, Object> parse(String raw) {
    try {
      return mapper.readValue(raw,
          new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
    } catch (Exception e) {
      throw new IllegalStateException("通道返回的不是 JSON：" + (raw == null ? "" : raw.substring(0, Math.min(160, raw.length()))));
    }
  }

  private static String money(BigDecimal amount) {
    return (amount == null ? BigDecimal.ZERO : amount).setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static BigDecimal parseMoney(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    return new BigDecimal(raw.trim()).setScale(2, RoundingMode.HALF_UP);
  }

  private static String text(Object... values) {
    for (Object v : values) {
      if (v != null && !String.valueOf(v).isBlank()) {
        return String.valueOf(v);
      }
    }
    return null;
  }

  private static String enc(String value) {
    return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
  }

  private static String trimSlash(String url) {
    String u = url == null ? "" : url.trim();
    return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
  }
}
