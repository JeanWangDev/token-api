package com.token.api.dashboard;

import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import com.token.api.model.Dtos.LogRow;
import com.token.api.model.Dtos.ModelUsage;
import com.token.api.model.Dtos.Stats;
import com.token.api.model.Dtos.UserRow;
import com.token.api.repo.KeyRepo;
import com.token.api.repo.UsageRepo;
import com.token.api.repo.UserRepo;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

  private final UserRepo users;
  private final KeyRepo keys;
  private final UsageRepo usage;

  public DashboardController(UserRepo users, KeyRepo keys, UsageRepo usage) {
    this.users = users;
    this.keys = keys;
    this.usage = usage;
  }

  @GetMapping
  public ApiResponse<Map<String, Object>> overview(@AuthenticationPrincipal LoginUser user) {
    if (user == null) {
      throw BizException.unauthorized("请先登录");
    }
    UserRow row = users.findById(user.id()).orElseThrow();
    LocalDateTime todayStart = LocalDateTime.now().toLocalDate().atStartOfDay();
    Stats today = usage.stats(row.id(), todayStart);
    Stats month = usage.stats(row.id(), todayStart.minusDays(30));
    List<ModelUsage> distribution = usage.modelUsage(row.id(), todayStart.minusDays(30));
    List<LogRow> recent = usage.recent(row.id(), 5);

    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("balance", row.balance());
    payload.put("concurrency", row.concurrency());
    payload.put("keyCount", keys.countByUser(row.id()));
    payload.put("keyActiveCount", keys.countActive(row.id()));
    payload.put("totalTokens", usage.totalTokens(row.id()));
    payload.put("todayCacheRate", usage.cacheRate(row.id(), todayStart));
    payload.put("historyCacheRate", usage.cacheRate(row.id(), todayStart.minusYears(5)));
    long[] rpmTpm = usage.rpmTpm(row.id());
    payload.put("rpm", rpmTpm[0]);
    payload.put("tpm", rpmTpm[1]);
    payload.put("series", usage.daily(row.id(), todayStart.minusDays(6)));
    payload.put("today", today);
    payload.put("month", month);
    payload.put("models", distribution);
    payload.put("recent", recent);
    payload.put("user", row);
    return ApiResponse.ok(payload);
  }
}
