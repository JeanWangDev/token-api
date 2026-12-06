package com.token.api.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.token.api.billing.PricingPolicy;
import com.token.api.common.BizException;
import com.token.api.common.Crypto;
import com.token.api.gateway.OutboundClients;
import com.token.api.gateway.UpstreamRouter;
import com.token.api.repo.UsageRepo;
import com.token.api.repo.UserRepo;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 控制台对话：会话入库 + 流式输出 + 按 token 扣余额。
 *
 * <p>与 /v1 转发共用一套渠道路由（{@link UpstreamRouter}）与计价口径
 * （model_catalog 单价 × model_groups 倍率），但计费主体是登录用户而不是 API 密钥，
 * 所以这里直接写 users 余额与 ledger，api_tokens 只借用一条用于归档用量日志。
 */
@Service
public class ChatService {

  private static final Logger log = LoggerFactory.getLogger(ChatService.class);

  private final ChatRepo repo;
  private final UpstreamRouter router;
  private final UserRepo users;
  private final UsageRepo usage;
  private final PricingPolicy pricing;
  private final ObjectMapper mapper = new ObjectMapper();
  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(20)).build();

  public ChatService(ChatRepo repo, UpstreamRouter router, UserRepo users, UsageRepo usage,
                     PricingPolicy pricing) {
    this.repo = repo;
    this.router = router;
    this.users = users;
    this.usage = usage;
    this.pricing = pricing;
  }

  public List<Map<String, Object>> conversations(long userId) {
    return repo.list(userId, 100).stream().map(c -> {
      Map<String, Object> m = new java.util.LinkedHashMap<>();
      m.put("id", c.id());
      m.put("title", c.title());
      m.put("model", c.model());
      m.put("messageCount", c.messageCount());
      m.put("totalCost", c.totalCost());
      m.put("updatedAt", c.updatedAt());
      return m;
    }).toList();
  }

  public List<Map<String, Object>> messages(long userId, long conversationId) {
    repo.requireOwn(userId, conversationId);
    return repo.messages(conversationId).stream().map(m -> {
      Map<String, Object> x = new java.util.LinkedHashMap<>();
      x.put("id", m.id());
      x.put("role", m.role());
      x.put("content", m.content());
      x.put("model", m.model());
      x.put("cost", m.cost());
      x.put("status", m.status());
      x.put("createdAt", m.createdAt());
      return x;
    }).toList();
  }

  public long create(long userId, String title, String model) {
    return repo.create(userId, title == null || title.isBlank() ? "新对话" : title.trim(), model);
  }

  public void rename(long userId, long id, String title) {
    repo.requireOwn(userId, id);
    repo.rename(userId, id, title == null || title.isBlank() ? "新对话" : title.trim());
  }

  public void delete(long userId, long id) {
    repo.requireOwn(userId, id);
    repo.delete(userId, id);
  }

  public record StreamRequest(String content, String model) {}

  /** 发送一条用户消息，并把模型回复以 SSE 增量推给前端；结束时把回复与费用落库。 */
  public StreamingResponseBody send(long userId, long conversationId, StreamRequest req) {
    String content = req.content() == null ? "" : req.content().trim();
    if (content.isEmpty()) {
      throw new BizException("消息不能为空", 400);
    }
    repo.requireOwn(userId, conversationId);
    String model = req.model() == null || req.model().isBlank()
        ? repo.find(userId, conversationId).map(ChatRepo.Conversation::model).orElse("")
        : req.model().trim();
    if (model.isBlank()) {
      throw new BizException("请选择模型", 400);
    }

    BigDecimal balance = users.balanceOf(userId);
    if (balance == null || balance.signum() <= 0) {
      throw BizException.paymentRequired("余额不足，请先充值");
    }

    List<UpstreamRouter.Target> targets = router.resolveAll(model);
    if (targets.isEmpty()) {
      throw new BizException("模型「" + model + "」暂无可用上游渠道（请检查渠道配置与密钥）", 400);
    }

    ChatRepo.Price price = repo.modelPrice(model).orElse(null);
    BigDecimal inputPrice = price == null ? new BigDecimal("3") : price.input();
    BigDecimal outputPrice = price == null ? new BigDecimal("15") : price.output();
    BigDecimal ratio = price == null || price.ratio() == null ? BigDecimal.ONE : price.ratio();

    List<ChatRepo.Message> history = repo.messages(conversationId);
    boolean firstUserTurn = history.isEmpty();
    // 先落用户消息，模型失败也能保留提问
    repo.addMessage(conversationId, "user", content, null, 0, 0, BigDecimal.ZERO, "ok");
    repo.touch(conversationId, model, BigDecimal.ZERO, true);
    if (firstUserTurn) {
      repo.updateTitle(conversationId, content.length() > 24 ? content.substring(0, 24) : content);
    }
    ArrayNode messages = buildMessages(history, content, model);
    String requestId = "chat_" + Crypto.randomOrderNo();
    long tokenId = repo.firstTokenId(userId).orElse(0L);

    return out -> {
      long start = System.currentTimeMillis();
      StringBuilder answer = new StringBuilder();
      int[] tokens = {0, 0};
      String status = "success";
      String errorCode = null;
      try {
        streamOnce(targets.get(0), messages, model, out, answer, tokens);
      } catch (Exception e) {
        status = "error";
        errorCode = "upstream_error";
        log.warn("对话上游失败 requestId={} model={}", requestId, model, e);
        writeFrame(out, Map.of("error", "上游调用失败：" + e.getMessage()));
      } finally {
        int inTok = tokens[0] > 0 ? tokens[0] : estimate(messages.toString());
        int outTok = tokens[1] > 0 ? tokens[1] : estimate(answer.toString());
        BigDecimal standard = BigDecimal.valueOf(inTok).divide(BigDecimal.valueOf(1_000_000))
            .multiply(inputPrice)
            .add(BigDecimal.valueOf(outTok).divide(BigDecimal.valueOf(1_000_000))
                .multiply(outputPrice))
            .setScale(6, RoundingMode.HALF_UP);
        BigDecimal cost = standard.multiply(ratio).multiply(pricing.factor(userId))
            .setScale(6, RoundingMode.HALF_UP);
        if ("error".equals(status) && answer.isEmpty()) {
          cost = BigDecimal.ZERO;
        }
        try {
          repo.addMessage(conversationId, "assistant", answer.toString(), model, inTok, outTok,
              cost, status);
          repo.touch(conversationId, model, cost, false);
          if (cost.signum() > 0) {
            users.addBalance(userId, cost.negate());
            users.insertLedger(userId, "consume", cost.negate(), users.balanceOf(userId),
                requestId, "对话 " + model);
          }
          usage.insertLog(new UsageRepo.LogInsert(requestId, userId, tokenId, model, 0,
              "/api/chat/messages", inTok, outTok, 0, cost, standard,
              (int) (System.currentTimeMillis() - start), 0, status, errorCode, "console", false));
        } catch (Exception e) {
          log.error("对话结算失败 requestId={}，需人工核对", requestId, e);
        }
        long msgId = 0;
        try {
          List<ChatRepo.Message> after = repo.messages(conversationId);
          msgId = after.isEmpty() ? 0 : after.get(after.size() - 1).id();
        } catch (Exception ignored) {
          // 只是回填 id，失败不影响
        }
        Map<String, Object> done = new java.util.LinkedHashMap<>();
        done.put("done", true);
        done.put("messageId", msgId);
        done.put("inputTokens", inTok);
        done.put("outputTokens", outTok);
        done.put("cost", cost);
        done.put("balance", users.balanceOf(userId));
        done.put("status", status);
        try {
          writeFrame(out, done);
          out.flush();
        } catch (Exception ignored) {
          // 客户端已断开
        }
      }
    };
  }

  private ArrayNode buildMessages(List<ChatRepo.Message> history, String content, String model) {
    ArrayNode arr = mapper.createArrayNode();
    ObjectNode sys = arr.addObject();
    sys.put("role", "system");
    sys.put("content", "你是 Token 平台的 AI 助手，回答准确、简洁，代码使用 Markdown 代码块。");
    for (ChatRepo.Message m : history) {
      if (!"user".equals(m.role()) && !"assistant".equals(m.role())) {
        continue;
      }
      if ("assistant".equals(m.role()) && "error".equals(m.status()) && m.content().isEmpty()) {
        continue;
      }
      ObjectNode n = arr.addObject();
      n.put("role", m.role());
      n.put("content", m.content());
    }
    ObjectNode last = arr.addObject();
    last.put("role", "user");
    last.put("content", content);
    return arr;
  }

  /** 单条渠道流式调用：把 delta 逐帧写给浏览器，同时累计全文与 token。 */
  private void streamOnce(UpstreamRouter.Target t, ArrayNode messages, String model,
                          OutputStream out, StringBuilder answer, int[] tokens) throws Exception {
    ObjectNode body = mapper.createObjectNode();
    body.put("model", t.model() == null || t.model().isBlank() ? model : t.model());
    body.set("messages", messages);
    body.put("stream", true);
    ObjectNode opts = body.putObject("stream_options");
    opts.put("include_usage", true);

    String url = t.baseUrl().replaceAll("/+$", "") + (t.path() == null ? "/chat/completions" : t.path());
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofMinutes(5))
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + t.apiKey())
        .header(HttpHeaders.CONTENT_TYPE, "application/json")
        .header(HttpHeaders.ACCEPT, "text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body),
            StandardCharsets.UTF_8))
        .build();

    String proxy = t.proxyUrl();
    HttpResponse<InputStream> resp = (proxy == null || proxy.isBlank() ? http
        : OutboundClients.of(proxy, 20_000)).send(request,
        HttpResponse.BodyHandlers.ofInputStream());
    if (resp.statusCode() / 100 != 2) {
      String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
      throw new BizException("上游 " + resp.statusCode() + "：" + trim(err), 502);
    }
    try (BufferedReader reader = new BufferedReader(
        new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!line.startsWith("data:")) {
          continue;
        }
        String data = line.substring(5).trim();
        if (data.isEmpty() || "[DONE]".equals(data)) {
          if ("[DONE]".equals(data)) {
            break;
          }
          continue;
        }
        JsonNode node = mapper.readTree(data);
        JsonNode usage = node.get("usage");
        if (usage != null && !usage.isNull()) {
          tokens[0] = usage.path("prompt_tokens").asInt(tokens[0]);
          tokens[1] = usage.path("completion_tokens").asInt(tokens[1]);
        }
        JsonNode choices = node.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
          continue;
        }
        JsonNode delta = choices.get(0).path("delta");
        JsonNode text = delta.get("content");
        JsonNode reasoning = delta.get("reasoning_content");
        if (reasoning != null && !reasoning.isNull() && !reasoning.asText().isEmpty()) {
          writeFrame(out, Map.of("reasoning", reasoning.asText()));
          out.flush();
        }
        if (text != null && !text.isNull() && !text.asText().isEmpty()) {
          answer.append(text.asText());
          writeFrame(out, Map.of("delta", text.asText()));
          out.flush();
        }
      }
    }
  }

  private void writeFrame(OutputStream out, Map<String, ?> payload) {
    try {
      out.write(("data: " + mapper.writeValueAsString(payload) + "\n\n")
          .getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private String trim(String s) {
    return s == null ? "" : (s.length() > 300 ? s.substring(0, 300) : s);
  }

  private int estimate(String text) {
    return Math.max(1, (int) Math.ceil(text.length() / 4.0));
  }
}
