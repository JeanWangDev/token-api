package com.token.api.gateway;

import com.token.api.common.BizException;
import com.token.api.model.Dtos.KeyContext;
import com.token.api.model.Dtos.ModelRow;
import com.token.api.repo.CatalogRepo;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * OpenAI / Anthropic 兼容入口。
 * 这里不经过 Spring Security，用客户 sk- 密钥自行鉴权。
 */
@RestController
public class ProxyController {

  private final ProxyService proxy;
  private final CatalogRepo catalog;

  public ProxyController(ProxyService proxy, CatalogRepo catalog) {
    this.proxy = proxy;
    this.catalog = catalog;
  }

  @PostMapping({"/v1/chat/completions", "/v1/messages"})
  public StreamingResponseBody chat(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @RequestBody(required = false) String body,
      HttpServletRequest request,
      HttpServletResponse response) {
    try {
      if (body == null || body.isBlank()) {
        throw new BizException("请求体不能为空");
      }
      KeyContext ctx = proxy.authenticate(authorization);
      String endpoint = request.getRequestURI();
      return proxy.chat(endpoint, body, ctx, clientIp(request), response);
    } catch (BizException ex) {
      writeError(response, ex.getStatus(), ex.getMessage());
      return null;
    }
  }

  @GetMapping("/v1/models")
  public ResponseEntity<?> models(
      @RequestHeader(value = "Authorization", required = false) String authorization) {
    try {
      proxy.authenticate(authorization);
    } catch (BizException ex) {
      return error(ex.getStatus(), ex.getMessage());
    }
    List<Map<String, Object>> data = new ArrayList<>();
    for (ModelRow row : catalog.listModels(null)) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("id", row.name());
      item.put("object", "model");
      item.put("owned_by", row.vendor());
      data.add(item);
    }
    return ResponseEntity.ok(Map.of("object", "list", "data", data));
  }

  /** 极简健康检查，供网关健康探针与监控使用 */
  @GetMapping("/v1/health")
  public ResponseEntity<?> health() {
    return ResponseEntity.ok(Map.of("status", "ok", "service", "token-api"));
  }

  private ResponseEntity<?> error(int status, String message) {
    String type = switch (status) {
      case 401 -> "authentication_error";
      case 402 -> "insufficient_quota";
      case 403 -> "permission_error";
      case 429 -> "rate_limit_error";
      default -> "invalid_request_error";
    };
    Map<String, Object> payload = Map.of(
        "error", Map.of("message", message, "type", type, "code", status));
    return ResponseEntity.status(HttpStatus.valueOf(status)).body(payload);
  }

  /** 流式接口的错误只能自己写回，否则 Spring 会尝试用消息转换器处理 */
  private void writeError(HttpServletResponse response, int status, String message) {
    String type = switch (status) {
      case 401 -> "authentication_error";
      case 402 -> "insufficient_quota";
      case 403 -> "permission_error";
      case 429 -> "rate_limit_error";
      default -> "invalid_request_error";
    };
    try {
      response.setStatus(status);
      response.setContentType("application/json;charset=UTF-8");
      response.getWriter().write(String.format(
          "{\"error\":{\"message\":\"%s\",\"type\":\"%s\",\"code\":%d}}",
          message == null ? "请求失败" : message.replace("\"", "'"), type, status));
      response.getWriter().flush();
    } catch (IOException ignored) {
      // 客户端已断开
    }
  }

  private String clientIp(HttpServletRequest request) {
    String forwarded = request.getHeader("X-Forwarded-For");
    if (forwarded != null && !forwarded.isBlank()) {
      return forwarded.split(",")[0].trim();
    }
    return request.getRemoteAddr();
  }
}
