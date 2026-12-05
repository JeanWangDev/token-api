package com.token.api.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 协议桥：把客户端协议翻译成上游协议。
 *
 * <p>场景：客户用 OpenAI SDK 调我们（/v1/chat/completions），但上游是 Anthropic 官方
 * （只认 /v1/messages）。不做转换，请求体字段名不一样，上游直接 400。
 *
 * <p>当前实现方向：OpenAI 请求 → Anthropic 请求 / Anthropic 响应 → OpenAI 响应（含流式）。
 * 反向（Anthropic 客户端 → OpenAI 上游）暂不转换，调用时会得到明确报错，而不是静默出错。
 */
@Component
public class AnthropicBridge {

  private static final Logger log = LoggerFactory.getLogger(AnthropicBridge.class);

  /** OpenAI 请求里这些字段 Anthropic 不认，带上会 400，一律剥掉 */
  private static final String[] OPENAI_ONLY = {
      "stream_options", "presence_penalty", "frequency_penalty", "logprobs", "top_logprobs",
      "n", "response_format", "seed", "user", "logit_bias"
  };

  private final ObjectMapper mapper;

  public AnthropicBridge(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  /* ───────────── OpenAI 请求 → Anthropic 请求 ───────────── */

  public String openaiToAnthropicRequest(String openaiBody, int defaultMaxTokens) {
    try {
      JsonNode in = mapper.readTree(openaiBody);
      ObjectNode out = mapper.createObjectNode();

      out.put("model", in.path("model").asText("claude-haiku-4-5"));
      int maxTokens = in.path("max_tokens").asInt(in.path("max_completion_tokens").asInt(defaultMaxTokens));
      out.put("max_tokens", maxTokens > 0 ? maxTokens : defaultMaxTokens);

      StringBuilder system = new StringBuilder();
      ArrayNode messages = mapper.createArrayNode();
      JsonNode msgs = in.path("messages");
      if (msgs.isArray()) {
        for (JsonNode m : msgs) {
          String role = m.path("role").asText("user");
          if ("system".equals(role) || "developer".equals(role)) {
            String text = textOf(m.get("content"));
            if (!text.isBlank()) {
              if (system.length() > 0) {
                system.append("\n\n");
              }
              system.append(text);
            }
            continue;
          }
          ObjectNode msg = mapper.createObjectNode();
          msg.put("role", "assistant".equals(role) ? "assistant" : "user");
          msg.set("content", contentOf(m.get("content")));
          messages.add(msg);
        }
      }
      if (messages.isEmpty()) {
        messages.addObject().put("role", "user").set("content", mapper.createArrayNode());
      }
      if (system.length() > 0) {
        out.put("system", system.toString());
      }
      out.set("messages", messages);

      if (in.has("temperature")) {
        out.put("temperature", in.get("temperature").asDouble());
      }
      if (in.has("top_p")) {
        out.put("top_p", in.get("top_p").asDouble());
      }
      if (in.has("stream")) {
        out.put("stream", in.get("stream").asBoolean());
      }
      JsonNode stop = in.get("stop");
      if (stop != null && !stop.isNull()) {
        ArrayNode seq = mapper.createArrayNode();
        if (stop.isArray()) {
          stop.forEach(s -> seq.add(s.asText()));
        } else {
          seq.add(stop.asText());
        }
        out.set("stop_sequences", seq);
      }
      for (String field : OPENAI_ONLY) {
        out.remove(field);
      }
      return mapper.writeValueAsString(out);
    } catch (Exception e) {
      throw new IllegalArgumentException("OpenAI 请求转换失败：" + e.getMessage(), e);
    }
  }

  /** content 支持字符串或分段数组；图片块转成 Anthropic 的 image 块 */
  private JsonNode contentOf(JsonNode content) {
    if (content == null || content.isNull()) {
      return mapper.createArrayNode();
    }
    if (content.isTextual()) {
      ObjectNode block = mapper.createObjectNode();
      block.put("type", "text");
      block.put("text", content.asText());
      ArrayNode arr = mapper.createArrayNode();
      arr.add(block);
      return arr;
    }
    ArrayNode out = mapper.createArrayNode();
    if (content.isArray()) {
      for (JsonNode part : content) {
        String type = part.path("type").asText("");
        if ("text".equals(type)) {
          ObjectNode block = mapper.createObjectNode();
          block.put("type", "text");
          block.put("text", part.path("text").asText(""));
          out.add(block);
        } else if ("image_url".equals(type)) {
          String url = part.path("image_url").path("url").asText("");
          ObjectNode block = mapper.createObjectNode();
          block.put("type", "image");
          ObjectNode src = block.putObject("source");
          if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            String meta = comma > 0 ? url.substring(5, comma) : "image/jpeg;base64";
            src.put("type", "base64");
            src.put("media_type", meta.replace(";base64", ""));
            src.put("data", comma > 0 ? url.substring(comma + 1) : "");
          } else {
            src.put("type", "url");
            src.put("url", url);
          }
          out.add(block);
        }
      }
    }
    return out;
  }

  private String textOf(JsonNode content) {
    if (content == null || content.isNull()) {
      return "";
    }
    if (content.isTextual()) {
      return content.asText();
    }
    StringBuilder sb = new StringBuilder();
    if (content.isArray()) {
      for (JsonNode part : content) {
        if ("text".equals(part.path("type").asText(""))) {
          sb.append(part.path("text").asText(""));
        }
      }
    }
    return sb.toString();
  }

  /* ───────────── Anthropic 响应 → OpenAI 响应 ───────────── */

  public String anthropicToOpenaiResponse(String anthropicJson, String model) {
    try {
      JsonNode in = mapper.readTree(anthropicJson);
      ObjectNode out = mapper.createObjectNode();
      out.put("id", in.path("id").asText("chatcmpl-" + System.currentTimeMillis()));
      out.put("object", "chat.completion");
      out.put("created", System.currentTimeMillis() / 1000);
      out.put("model", model);

      StringBuilder text = new StringBuilder();
      JsonNode content = in.get("content");
      if (content != null && content.isArray()) {
        for (JsonNode block : content) {
          if ("text".equals(block.path("type").asText(""))) {
            text.append(block.path("text").asText(""));
          }
        }
      }

      ObjectNode choice = mapper.createObjectNode();
      choice.put("index", 0);
      ObjectNode message = choice.putObject("message");
      message.put("role", "assistant");
      message.put("content", text.toString());
      choice.put("finish_reason", finishReason(in.path("stop_reason").asText("end_turn")));
      ArrayNode choices = mapper.createArrayNode();
      choices.add(choice);
      out.set("choices", choices);

      int inTok = in.path("usage").path("input_tokens").asInt(0);
      int outTok = in.path("usage").path("output_tokens").asInt(0);
      ObjectNode usage = out.putObject("usage");
      usage.put("prompt_tokens", inTok);
      usage.put("completion_tokens", outTok);
      usage.put("total_tokens", inTok + outTok);
      return mapper.writeValueAsString(out);
    } catch (Exception e) {
      log.warn("响应转换失败：{}", e.getMessage());
      return anthropicJson;
    }
  }

  private String finishReason(String stopReason) {
    return switch (stopReason == null ? "" : stopReason) {
      case "max_tokens" -> "length";
      case "tool_use" -> "tool_calls";
      default -> "stop";
    };
  }

  /* ───────────── Anthropic 流式 → OpenAI 流式 ───────────── */

  /**
   * 读 Anthropic 的 SSE，按 OpenAI chunk 格式写给客户端。
   * 返回真实 output_tokens（从 message_delta 事件里拿）。
   */
  public int[] streamAnthropicToOpenai(InputStream in, OutputStream out, String model, long[] ttfb)
      throws IOException {
    String id = "chatcmpl-" + System.currentTimeMillis();
    long created = System.currentTimeMillis() / 1000;
    int outputTokens = 0;
    int inputTokens = 0;
    boolean started = false;

    try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!line.startsWith("data:")) {
          continue;
        }
        String data = line.substring(5).trim();
        if (data.isEmpty()) {
          continue;
        }
        JsonNode evt;
        try {
          evt = mapper.readTree(data);
        } catch (Exception e) {
          continue;
        }
        String type = evt.path("type").asText("");
        switch (type) {
          case "message_start" -> {
            inputTokens = evt.path("message").path("usage").path("input_tokens").asInt(0);
            if (!started) {
              writeChunk(out, id, created, model, "role", "assistant", null, null, ttfb);
              started = true;
            }
          }
          case "content_block_delta" -> {
            String text = evt.path("delta").path("text").asText("");
            if (!text.isEmpty()) {
              writeChunk(out, id, created, model, "content", text, null, null, ttfb);
            }
          }
          case "message_delta" -> {
            outputTokens = evt.path("usage").path("output_tokens").asInt(outputTokens);
            String reason = finishReason(evt.path("delta").path("stop_reason").asText("end_turn"));
            writeChunk(out, id, created, model, null, null, reason, null, ttfb);
          }
          case "message_stop" -> {
            writeChunk(out, id, created, model, null, null, null, outputTokens, ttfb);
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
          }
          default -> {
            // ping / content_block_start / content_block_stop 等无需下发
          }
        }
      }
    }
    return new int[] {inputTokens, outputTokens};
  }

  private void writeChunk(OutputStream out, String id, long created, String model,
                          String deltaKey, String deltaValue, String finishReason,
                          Integer outputTokens, long[] ttfb) throws IOException {
    ObjectNode chunk = mapper.createObjectNode();
    chunk.put("id", id);
    chunk.put("object", "chat.completion.chunk");
    chunk.put("created", created);
    chunk.put("model", model);
    ArrayNode choices = chunk.putArray("choices");
    if (outputTokens == null) {
      ObjectNode choice = choices.addObject();
      choice.put("index", 0);
      ObjectNode delta = choice.putObject("delta");
      if (deltaKey != null) {
        delta.put(deltaKey, deltaValue);
      }
      if (finishReason == null) {
        choice.putNull("finish_reason");
      } else {
        choice.put("finish_reason", finishReason);
      }
    } else {
      // 最后一个 chunk 只带 usage，和 OpenAI 的行为一致
      chunk.putArray("choices");
      ObjectNode usage = chunk.putObject("usage");
      usage.put("completion_tokens", outputTokens);
    }
    out.write(("data: " + mapper.writeValueAsString(chunk) + "\n\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
    if (ttfb[0] == 0) {
      ttfb[0] = 1;
    }
  }
}
