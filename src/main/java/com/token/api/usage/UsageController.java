package com.token.api.usage;

import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import com.token.api.model.Dtos.LogRow;
import com.token.api.model.Dtos.ModelUsage;
import com.token.api.model.Dtos.Stats;
import com.token.api.repo.UsageRepo;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/usage")
public class UsageController {

  private final UsageRepo usage;

  public UsageController(UsageRepo usage) {
    this.usage = usage;
  }

  @GetMapping("/summary")
  public ApiResponse<Map<String, Object>> summary(@AuthenticationPrincipal LoginUser user,
                                                  @RequestParam(defaultValue = "7") int days) {
    long userId = require(user).id();
    LocalDateTime from = LocalDateTime.now().minusDays(Math.max(days, 1));
    Stats stats = usage.stats(userId, from);
    List<ModelUsage> distribution = usage.modelUsage(userId, from);
    List<LogRow> recent = usage.recent(userId, 10);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("days", days);
    payload.put("series", usage.daily(userId, from));
    payload.put("stats", stats);
    payload.put("models", distribution);
    payload.put("recent", recent);
    return ApiResponse.ok(payload);
  }

  @GetMapping("/logs")
  public ApiResponse<Map<String, Object>> logs(@AuthenticationPrincipal LoginUser user,
                                               @RequestParam(required = false) String model,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(defaultValue = "50") int limit,
                                               @RequestParam(defaultValue = "0") int offset) {
    long userId = require(user).id();
    int size = Math.min(Math.max(limit, 1), 200);
    List<LogRow> rows = usage.list(userId, model, status, size, Math.max(offset, 0));
    return ApiResponse.ok(Map.of("items", rows, "total", usage.count(userId)));
  }

  @GetMapping("/export")
  public ResponseEntity<byte[]> export(@AuthenticationPrincipal LoginUser user) {
    long userId = require(user).id();
    List<LogRow> rows = usage.allForExport(userId, 5000);
    StringBuilder csv = new StringBuilder("request_id,model,endpoint,input_tokens,output_tokens,cached_tokens,cost,standard_cost,latency_ms,status,created_at\n");
    for (LogRow r : rows) {
      csv.append(csvCell(r.requestId())).append(',')
          .append(csvCell(r.model())).append(',')
          .append(csvCell(r.endpoint())).append(',')
          .append(r.inputTokens()).append(',')
          .append(r.outputTokens()).append(',')
          .append(r.cachedTokens()).append(',')
          .append(money(r.cost())).append(',')
          .append(money(r.standardCost())).append(',')
          .append(r.latencyMs()).append(',')
          .append(csvCell(r.status())).append(',')
          .append(r.createdAt()).append('\n');
    }
    byte[] body = csv.toString().getBytes(StandardCharsets.UTF_8);
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"usage.csv\"")
        .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
        .body(body);
  }

  private String csvCell(String value) {
    if (value == null) {
      return "";
    }
    return value.contains(",") ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
  }

  private String money(BigDecimal value) {
    return value == null ? "0" : value.stripTrailingZeros().toPlainString();
  }

  private LoginUser require(LoginUser user) {
    if (user == null) {
      throw BizException.unauthorized("请先登录");
    }
    return user;
  }
}
