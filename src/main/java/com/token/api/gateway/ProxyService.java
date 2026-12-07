package com.token.api.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.token.api.common.BizException;
import com.token.api.common.Crypto;
import com.token.api.model.Dtos.KeyContext;
import com.token.api.model.Dtos.ModelRow;
import com.token.api.billing.PricingPolicy;
import com.token.api.repo.CatalogRepo;
import com.token.api.repo.KeyRepo;
import com.token.api.repo.UsageRepo;
import com.token.api.repo.UserRepo;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 网关核心：鉴权 → 配额 → 并发 → 转发（或 mock）→ 计量 → 结算。
 * 设计约束：结算失败绝不中断已经流向客户端的响应。
 */
@Service
public class ProxyService {

  private static final Logger log = LoggerFactory.getLogger(ProxyService.class);

  private final ObjectMapper mapper;
  private final KeyRepo keys;
  private final UserRepo users;
  private final UsageRepo usage;
  private final CatalogRepo catalog;
  private final ConcurrencyGate gate;
  private final AnthropicBridge bridge;
  private final PricingPolicy pricing;

  @Value("${token.upstream.enabled:false}")
  private boolean upstreamEnabled;
  @Value("${token.upstream.default-model:deepseek-chat}")
  private String defaultModel;
  @Value("${token.upstream.read-timeout-ms:600000}")
  private long readTimeoutMs;

  /** 多上游路由：一个请求该发往哪个渠道、上游模型叫什么 */
  private final UpstreamRouter router;

  private final HttpClient http;
  private final long connectTimeoutMs;

  public ProxyService(ObjectMapper mapper, KeyRepo keys, UserRepo users, UsageRepo usage,
                      CatalogRepo catalog, ConcurrencyGate gate, AnthropicBridge bridge,
                      UpstreamRouter router, PricingPolicy pricing,
                      @Value("${token.upstream.connect-timeout-ms:5000}") long connectTimeoutMs) {
    this.mapper = mapper;
    this.keys = keys;
    this.users = users;
    this.usage = usage;
    this.catalog = catalog;
    this.gate = gate;
    this.bridge = bridge;
    this.router = router;
    this.pricing = pricing;
    this.connectTimeoutMs = connectTimeoutMs;
    this.http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(connectTimeoutMs))
        .version(HttpClient.Version.HTTP_1_1)
        .build();
  }

  public KeyContext authenticate(String authorization) {
    if (authorization == null || !authorization.startsWith("Bearer ")) {
      throw BizException.unauthorized("缺少 API 密钥，请在 Authorization 头中携带 Bearer sk-xxx");
    }
    String raw = authorization.substring(7).trim();
    if (!raw.startsWith("sk-")) {
      throw BizException.unauthorized("密钥格式不正确");
    }
    KeyContext ctx = keys.findContextByHash(Crypto.sha256Hex(raw))
        .orElseThrow(() -> BizException.unauthorized("API 密钥无效或已停用"));
    if (ctx.expiresAt() != null && ctx.expiresAt().isBefore(LocalDateTime.now())) {
      throw BizException.unauthorized("API 密钥已过期");
    }
    return ctx;
  }

  public StreamingResponseBody chat(String endpoint, String rawBody,
                                    KeyContext ctx, String ip, HttpServletResponse response) {
    if (ctx.balance() == null || ctx.balance().signum() <= 0) {
      throw BizException.paymentRequired("余额不足，请先充值");
    }
    if (ctx.quotaLimit() != null && ctx.quotaLimit().signum() > 0
        && ctx.quotaUsed() != null && ctx.quotaUsed().compareTo(ctx.quotaLimit()) >= 0) {
      throw BizException.paymentRequired("该密钥额度已用尽");
    }
    String model = extractModel(rawBody);
    // 先解析上游：模型不存在要在占用并发名额之前就报错，避免白占名额
    List<UpstreamRouter.Target> targets = upstreamEnabled ? router.resolveAll(model) : List.of();
    Optional<ModelRow> modelRow = catalog.findModel(model);
    if (upstreamEnabled && modelRow.isEmpty()) {
      throw new BizException("模型不存在：" + model, 400);
    }
    // 并发名额只 acquire 一次，与 finally 里的 release 一一对应。
    // 历史 bug：这里曾重复 acquire 两次而只 release 一次，计数器只增不减，
    // 密钥发到十几条请求后就会永久 429，必须重启才恢复。
    if (!gate.tryAcquire(ctx.tokenId(), ctx.concurrency())) {
      throw new BizException("并发超限，请稍后重试", 429);
    }

    BigDecimal inputPrice = modelRow.map(ModelRow::inputPrice).orElse(new BigDecimal("3"));
    BigDecimal outputPrice = modelRow.map(ModelRow::outputPrice).orElse(new BigDecimal("15"));
    // 价格由模型所属分组的倍率决定（客户看到的价格 = 实际扣费价格）；
    // 密钥分组只用于并发与权限，不再参与计价，避免「页面显示 3 折、实际扣全款」
    BigDecimal ratio = modelRow.map(ModelRow::ratio)
        .filter(r -> r != null && r.signum() > 0)
        .orElse(ctx.ratio() == null ? BigDecimal.ONE : ctx.ratio());

    String requestId = "req_" + Crypto.randomOrderNo();
    int inputTokens = estimateTokens(rawBody);
    int[] effectiveInput = {inputTokens};
    boolean anthropic = endpoint.endsWith("/messages");
    boolean stream = extractStream(rawBody);

    StreamingResponseBody body = out -> {
      long start = System.currentTimeMillis();
      long[] ttfb = {0};
      int outputTokens = 0;
      String status = "success";
      String errorCode = null;
      try {
        if (targets.isEmpty()) {
          // 没有任何上游配置：回内置 mock，仅用于本地联调与演示
          if (!stream) {
            String reply = mockReply(model);
            int outTok = estimateTokens(reply);
            ttfb[0] = System.currentTimeMillis() - start;
            out.write(jsonBody(requestId, model, anthropic, reply, effectiveInput[0], outTok)
                .getBytes(StandardCharsets.UTF_8));
            out.flush();
            outputTokens = outTok;
          } else {
            outputTokens = streamMock(endpoint, model, anthropic, inputTokens, out, ttfb, start);
          }
        } else if (!stream) {
          // 非流式：按优先级逐条渠道尝试，任何一条成功即返回
          boolean ok = false;
          Exception last = null;
          for (UpstreamRouter.Target t : targets) {
            try {
              boolean bridgeO2A = !anthropic && "anthropic".equalsIgnoreCase(t.type());
              String upstreamRequest = bridgeO2A
                  ? bridge.openaiToAnthropicRequest(rawBody, 4096)
                  : rawBody;
              byte[] payload = fetchUpstreamOnce(
                  upstreamBody(upstreamRequest, model, false, t), t);
              String text = new String(payload, StandardCharsets.UTF_8);
              if (bridgeO2A) {
                text = bridge.anthropicToOpenaiResponse(text, model);
              }
              int outTok = Math.max(matchInt(text, "output_tokens", "completion_tokens"), 1);
              int inTok = matchInt(text, "input_tokens", "prompt_tokens");
              ttfb[0] = System.currentTimeMillis() - start;
              out.write(text.getBytes(StandardCharsets.UTF_8));
              out.flush();
              if (inTok > 0) {
                effectiveInput[0] = inTok;
              }
              outputTokens = outTok;
              router.mark(t.channelId(), true, null, null);
              ok = true;
              break;
            } catch (Exception e) {
              last = e;
              router.mark(t.channelId(), false, e.getMessage(), null);
              log.warn("渠道 [{}] 非流式失败，切下一条：{}", t.provider(), e.toString(), e);
            }
          }
          if (!ok) {
            throw last != null ? last : new IOException("没有可用上游渠道");
          }
        } else {
          // 流式：只在「一个字节都没写给客户端」时才允许切下一条渠道，避免内容重放
          boolean ok = false;
          Exception last = null;
          for (UpstreamRouter.Target t : targets) {
            CountingOutput counter = new CountingOutput(out);
            try {
              boolean bridgeO2A = !anthropic && "anthropic".equalsIgnoreCase(t.type());
              ttfb[0] = 0;
              if (bridgeO2A) {
                int[] tokens = streamUpstreamAnthropic(rawBody, model, t, counter, ttfb, start);
                outputTokens = tokens[1];
                if (tokens[0] > 0) {
                  effectiveInput[0] = tokens[0];
                }
              } else {
                UpstreamResult result = streamUpstream(endpoint,
                    upstreamBody(rawBody, model, true, t), model, t, counter, ttfb, start);
                outputTokens = result.outputTokens();
                if (result.inputTokens() > 0) {
                  effectiveInput[0] = result.inputTokens();
                }
              }
              router.mark(t.channelId(), true, null, null);
              ok = true;
              break;
            } catch (Exception e) {
              if (counter.count() > 0) {
                // 已经开始回传内容，无法重放
                ok = true;
                throw e;
              }
              last = e;
              router.mark(t.channelId(), false, e.getMessage(), null);
              log.warn("渠道 [{}] 流式握手失败，切下一条：{}", t.provider(), e.getMessage());
            }
          }
          if (!ok) {
            throw last != null ? last : new IOException("没有可用上游渠道");
          }
        }
      } catch (IOException clientGone) {
        status = "aborted";
        errorCode = "client_closed";
        log.info("客户端断开：{}", clientGone.getMessage());
      } catch (Exception e) {
        status = "error";
        errorCode = "upstream_error";
        log.warn("上游异常 requestId={}", requestId, e);
        try {
          // 还没往外写过任何字节，就把真实状态码给客户端（502），
          // 否则上游挂了也回 200，客户 SDK 不会抛错、只会拿到空内容。
          if (!response.isCommitted()) {
            response.setStatus(502);
          }
          writeErrorFrame(out, anthropic, "upstream_error", e.getMessage());
        } catch (IOException ignored) {
          // 已经写不出去了，正常
        }
      } finally {
        gate.release(ctx.tokenId(), ctx.concurrency());
        int latency = (int) (System.currentTimeMillis() - start);
        settle(ctx, model, effectiveInput[0], outputTokens, inputPrice, outputPrice, ratio,
            endpoint, latency, (int) ttfb[0], status, errorCode, ip, requestId);
      }
    };

    response.setStatus(200);
    response.setContentType(stream
        ? "text/event-stream;charset=UTF-8"
        : "application/json;charset=UTF-8");
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
    response.setHeader("X-Accel-Buffering", "no");
    response.setHeader("X-Request-Id", requestId);
    return body;
  }

  private record UpstreamResult(int inputTokens, int outputTokens) {}

  /**
   * 统计已经写给客户端的字节数：>0 说明响应已开始，
   * 此时上游再失败就不能换渠道重放（会把内容吐两遍）。
   */
  private static final class CountingOutput extends java.io.FilterOutputStream {
    private long n;

    CountingOutput(OutputStream out) {
      super(out);
    }

    long count() {
      return n;
    }

    @Override
    public void write(int b) throws IOException {
      out.write(b);
      n++;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      out.write(b, off, len);
      n += len;
    }
  }

  /**
   * 转发前改写请求体：① 本地模型名换成该上游的真实模型名；② OpenAI 协议的流式请求补
   * include_usage，否则拿不到真实 token 数、只能估算扣费。
   */
  private String upstreamBody(String rawBody, String localModel, boolean stream,
                              UpstreamRouter.Target target) {
    boolean needUsage = stream && !"anthropic".equalsIgnoreCase(target.type());
    if (target.model() == null && !needUsage) {
      return rawBody;
    }
    try {
      com.fasterxml.jackson.databind.node.ObjectNode node =
          (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(rawBody);
      if (target.model() != null) {
        node.put("model", target.model());
      }
      if (needUsage && node.get("stream_options") == null) {
        com.fasterxml.jackson.databind.node.ObjectNode opts = node.putObject("stream_options");
        opts.put("include_usage", true);
      }
      return mapper.writeValueAsString(node);
    } catch (Exception e) {
      log.warn("请求体改写失败，按原文转发：{}", e.getMessage());
      return rawBody;
    }
  }

  private String extractModel(String rawBody) {
    try {
      JsonNode node = mapper.readTree(rawBody);
      JsonNode model = node.get("model");
      if (model != null && !model.asText().isBlank()) {
        return model.asText();
      }
    } catch (Exception ignored) {
      // 解析失败时走默认模型
    }
    return defaultModel;
  }

  private int estimateTokens(String text) {
    return Math.max(1, (int) Math.ceil(text.length() / 4.0));
  }

  // ───────────────────────── mock 上游 ─────────────────────────

  private int streamMock(String endpoint, String model, boolean anthropic, int inputTokens,
                         OutputStream out, long[] ttfb, long start) throws IOException, InterruptedException {
    ttfb[0] = System.currentTimeMillis() - start;
    String reply = mockReply(model);
    List<String> chunks = new ArrayList<>();
    for (int i = 0; i < reply.length(); i += 6) {
      chunks.add(reply.substring(i, Math.min(reply.length(), i + 6)));
    }

    String id = "chatcmpl-" + System.currentTimeMillis();
    if (anthropic) {
      write(out, ttfb, "event: message_start\ndata: {\"type\":\"message_start\",\"message\":"
          + "{\"id\":\"msg_" + id + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\""
          + model + "\",\"usage\":{\"input_tokens\":" + inputTokens + ",\"output_tokens\":1}}}\n\n");
      write(out, ttfb, "event: content_block_start\ndata: {\"type\":\"content_block_start\","
          + "\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n");
      for (String chunk : chunks) {
        write(out, ttfb, "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
            + "\"delta\":{\"type\":\"text_delta\",\"text\":" + quote(chunk) + "}}\n\n");
        Thread.sleep(18);
      }
      write(out, ttfb, "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n");
      int outputTokens = estimateTokens(reply);
      write(out, ttfb, "event: message_delta\ndata: {\"type\":\"message_delta\","
          + "\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":" + outputTokens + "}}\n\n");
      write(out, ttfb, "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
      return outputTokens;
    }

    long created = System.currentTimeMillis() / 1000;
    String head = "{\"id\":\"" + id + "\",\"object\":\"chat.completion.chunk\",\"created\":" + created
        + ",\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"},"
        + "\"finish_reason\":null}]}";
    write(out, ttfb, "data: " + head + "\n\n");
    for (String chunk : chunks) {
      String frame = "{\"id\":\"" + id + "\",\"object\":\"chat.completion.chunk\",\"created\":" + created
          + ",\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":"
          + quote(chunk) + "},\"finish_reason\":null}]}";
      write(out, ttfb, "data: " + frame + "\n\n");
      Thread.sleep(18);
    }
    int outputTokens = estimateTokens(reply);
    String tail = "{\"id\":\"" + id + "\",\"object\":\"chat.completion.chunk\",\"created\":" + created
        + ",\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
        + "\"usage\":{\"prompt_tokens\":" + inputTokens + ",\"completion_tokens\":" + outputTokens
        + ",\"total_tokens\":" + (inputTokens + outputTokens) + "}}";
    write(out, ttfb, "data: " + tail + "\n\n");
    write(out, ttfb, "data: [DONE]\n\n");
    return outputTokens;
  }

  private String mockReply(String model) {
    return "这是来自 " + model + " 的模拟响应。当前网关运行在演示模式，"
        + "没有连接真实上游渠道；接入上游后，这里会原样转发模型输出。"
        + "计费、并发、密钥、日志链路都是真实执行的，可以在仪表盘看到本次消耗。";
  }

  /** 非流式 JSON 响应体，兼容 OpenAI 与 Anthropic 两种结构 */
  private String jsonBody(String requestId, String model, boolean anthropic, String reply,
                          int inputTokens, int outputTokens) {
    long created = System.currentTimeMillis() / 1000;
    if (anthropic) {
      return "{\"id\":\"msg_" + requestId + "\",\"type\":\"message\",\"role\":\"assistant\","
          + "\"model\":" + quote(model) + ",\"content\":[{\"type\":\"text\",\"text\":"
          + quote(reply) + "}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":"
          + inputTokens + ",\"output_tokens\":" + outputTokens + "}}";
    }
    return "{\"id\":\"chatcmpl-" + requestId + "\",\"object\":\"chat.completion\",\"created\":"
        + created + ",\"model\":" + quote(model)
        + ",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
        + quote(reply) + "},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":"
        + inputTokens + ",\"completion_tokens\":" + outputTokens + ",\"total_tokens\":"
        + (inputTokens + outputTokens) + "}}";
  }

  private boolean extractStream(String rawBody) {
    try {
      JsonNode node = mapper.readTree(rawBody);
      JsonNode flag = node.get("stream");
      return flag != null && flag.asBoolean(false);
    } catch (Exception ignored) {
      return false;
    }
  }

  /** 渠道配了出口代理就用带代理的 client，否则复用默认连接池 */
  private HttpClient clientFor(UpstreamRouter.Target target) {
    String proxy = target.proxyUrl();
    if (proxy == null || proxy.isBlank()) {
      return http;
    }
    return OutboundClients.of(proxy, connectTimeoutMs);
  }

  /** 非流式上游调用：直接取完整响应体 */
  private byte[] fetchUpstreamOnce(String rawBody, UpstreamRouter.Target target) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target.baseUrl() + target.path()))
        .timeout(Duration.ofMillis(readTimeoutMs))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(rawBody, StandardCharsets.UTF_8));
    if ("anthropic".equalsIgnoreCase(target.type())) {
      builder.header("x-api-key", target.apiKey()).header("anthropic-version", "2023-06-01");
    } else {
      builder.header("Authorization", "Bearer " + target.apiKey());
    }
    HttpResponse<byte[]> response = clientFor(target).send(builder.build(),
        HttpResponse.BodyHandlers.ofByteArray());
    if (response.statusCode() >= 400) {
      throw new IOException("上游 " + target.provider() + " 返回 " + response.statusCode() + ": "
          + new String(response.body(), StandardCharsets.UTF_8));
    }
    return response.body();
  }

  /** 客户端 OpenAI 协议 → 上游 Anthropic 协议（流式），边读边翻译 */
  private int[] streamUpstreamAnthropic(String rawBody, String model, UpstreamRouter.Target target,
                                        OutputStream out, long[] ttfb, long start) throws Exception {
    String upstreamRequest = upstreamBody(bridge.openaiToAnthropicRequest(rawBody, 4096), model, true, target);
    return streamAnthropicOnce(upstreamRequest, model, target, out, ttfb, start);
  }

  private int[] streamAnthropicOnce(String rawBody, String model, UpstreamRouter.Target target,
                                    OutputStream out, long[] ttfb, long start) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create(target.baseUrl() + target.path()))
        .timeout(Duration.ofMillis(readTimeoutMs))
        .header("Content-Type", "application/json")
        .header("Accept", "text/event-stream")
        .header("x-api-key", target.apiKey())
        .header("anthropic-version", "2023-06-01")
        .POST(HttpRequest.BodyPublishers.ofString(rawBody, StandardCharsets.UTF_8))
        .build();
    HttpResponse<InputStream> response = clientFor(target).send(request,
        HttpResponse.BodyHandlers.ofInputStream());
    if (response.statusCode() >= 400) {
      String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
      throw new IOException("上游 " + target.provider() + " 返回 " + response.statusCode() + ": " + errorBody);
    }
    ttfb[0] = System.currentTimeMillis() - start;
    return bridge.streamAnthropicToOpenai(response.body(), out, model, ttfb);
  }

  // ───────────────────────── 真实上游 ─────────────────────────

  private UpstreamResult streamUpstream(String endpoint, String rawBody, String model,
                                        UpstreamRouter.Target target,
                                        OutputStream out, long[] ttfb, long start) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target.baseUrl() + target.path()))
        .timeout(Duration.ofMillis(readTimeoutMs))
        .header("Content-Type", "application/json")
        .header("Accept", "text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(rawBody, StandardCharsets.UTF_8));
    if ("anthropic".equalsIgnoreCase(target.type())) {
      builder.header("x-api-key", target.apiKey()).header("anthropic-version", "2023-06-01");
    } else {
      builder.header("Authorization", "Bearer " + target.apiKey());
    }

    HttpResponse<InputStream> response = clientFor(target).send(builder.build(),
        HttpResponse.BodyHandlers.ofInputStream());
    if (response.statusCode() >= 400) {
      String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
      throw new IOException("上游 " + target.provider() + " 返回 " + response.statusCode() + ": " + errorBody);
    }

    StringBuilder captured = new StringBuilder();
    ttfb[0] = System.currentTimeMillis() - start;
    byte[] buffer = new byte[4096];
    try (InputStream in = response.body()) {
      int n;
      while ((n = in.read(buffer)) != -1) {
        out.write(buffer, 0, n);
        out.flush();
        if (ttfb[0] == 0) {
          ttfb[0] = 1; // 首字节已到，真实毫秒由调用方补，这里只做标记
        }
        if (captured.length() < 2_000_000) {
          captured.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
        }
      }
    }
    int outputTokens = matchInt(captured.toString(), "output_tokens", "completion_tokens");
    int inputTokens = matchInt(captured.toString(), "input_tokens", "prompt_tokens");
    return new UpstreamResult(inputTokens, outputTokens > 0 ? outputTokens : estimateTokens(captured.toString()));
  }

  private int matchInt(String text, String first, String second) {
    return Math.max(maxInt(text, first), maxInt(text, second));
  }

  private int maxInt(String text, String key) {
    java.util.regex.Matcher m = java.util.regex.Pattern
        .compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(text);
    int best = 0;
    while (m.find()) {
      best = Math.max(best, Integer.parseInt(m.group(1)));
    }
    return best;
  }

  // ───────────────────────── 工具 ─────────────────────────

  private void write(OutputStream out, long[] ttfb, String frame) throws IOException {
    out.write(frame.getBytes(StandardCharsets.UTF_8));
    out.flush();
    if (ttfb[0] == 0) {
      ttfb[0] = 1;
    }
  }

  private void writeErrorFrame(OutputStream out, boolean anthropic, String code, String message)
      throws IOException {
    String safe = message == null ? "上游异常" : message.replace("\"", "'");
    if (anthropic) {
      out.write(("event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"" + code
          + "\",\"message\":\"" + safe + "\"}}\n\n").getBytes(StandardCharsets.UTF_8));
    } else {
      out.write(("data: {\"error\":{\"type\":\"" + code + "\",\"message\":\"" + safe + "\"}}\n\n")
          .getBytes(StandardCharsets.UTF_8));
    }
    out.flush();
  }

  private String quote(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  private void settle(KeyContext ctx, String model, int inputTokens, int outputTokens,
                      BigDecimal inputPrice, BigDecimal outputPrice, BigDecimal ratio,
                      String endpoint, int latencyMs, int ttfbMs, String status, String errorCode,
                      String ip, String requestId) {
    try {
      BigDecimal standard = BigDecimal.valueOf(inputTokens).divide(BigDecimal.valueOf(1_000_000))
          .multiply(inputPrice)
          .add(BigDecimal.valueOf(outputTokens).divide(BigDecimal.valueOf(1_000_000)).multiply(outputPrice))
          .setScale(6, RoundingMode.HALF_UP);
      BigDecimal actual = standard.multiply(ratio).multiply(pricing.factor(ctx.userId()))
          .setScale(6, RoundingMode.HALF_UP);

      if (actual.signum() > 0 && !"error".equals(status)) {
        users.addBalance(ctx.userId(), actual.negate());
        keys.addQuotaUsed(ctx.tokenId(), actual);
        BigDecimal after = users.balanceOf(ctx.userId());
        users.insertLedger(ctx.userId(), "consume", actual.negate(), after, requestId,
            "调用 " + model);
      }

      usage.insertLog(new UsageRepo.LogInsert(requestId, ctx.userId(), ctx.tokenId(), model,
          ctx.groupId(), endpoint, inputTokens, outputTokens, 0, actual, standard,
          latencyMs, ttfbMs, status, errorCode, ip, false));
    } catch (Exception e) {
      log.error("结算失败 requestId={}，需人工核对", requestId, e);
    }
  }
}
