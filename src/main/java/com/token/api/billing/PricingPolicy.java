package com.token.api.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 挂牌价只是标价，真正扣费还要乘两个公开折扣：分时与月度阶梯。
 *
 * <p>规则与模型矩阵页的「分时价格 / 月累计阶梯」一一对应，改这里必须同步改页面：
 * <ul>
 *   <li>谷时：UTC+8 的 00:00–08:00 以及周六、周日全天，按 0.8 结算</li>
 *   <li>阶梯：本月已消费满 500 / 2000 / 5000 美元后，分别按 0.98 / 0.95 / 0.9</li>
 * </ul>
 */
@Component
public class PricingPolicy {

  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

  private static final BigDecimal OFFPEAK = new BigDecimal("0.8");

  private final JdbcTemplate jdbc;

  public PricingPolicy(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 分时因子：只在请求开始的那一刻判定，避免一笔请求跨零点后算法漂移 */
  public BigDecimal timeFactor(ZonedDateTime at) {
    ZonedDateTime local = at.withZoneSameInstant(ZONE);
    int hour = local.getHour();
    boolean weekend = switch (local.getDayOfWeek()) {
      case SATURDAY, SUNDAY -> true;
      default -> false;
    };
    return weekend || hour < 8 ? OFFPEAK : BigDecimal.ONE;
  }

  /** 月度阶梯因子：按自然月已消费额取档，达到下一档从下一笔开始生效 */
  public BigDecimal tierFactor(long userId) {
    LocalDateTime monthStart = ZonedDateTime.now(ZONE).toLocalDate().withDayOfMonth(1).atStartOfDay();
    BigDecimal spent = jdbc.queryForObject(
        "SELECT COALESCE(SUM(cost), 0) FROM request_logs WHERE user_id = ? AND status = 'success' AND created_at >= ?",
        BigDecimal.class, userId, monthStart);
    double v = spent == null ? 0 : spent.doubleValue();
    if (v >= 5000) {
      return new BigDecimal("0.90");
    }
    if (v >= 2000) {
      return new BigDecimal("0.95");
    }
    if (v >= 500) {
      return new BigDecimal("0.98");
    }
    return BigDecimal.ONE;
  }

  /** 合计因子，保留 4 位，避免 6 位小数在金额上叠加误差 */
  public BigDecimal factor(long userId) {
    return timeFactor(ZonedDateTime.now(ZONE)).multiply(tierFactor(userId))
        .setScale(4, RoundingMode.HALF_UP);
  }
}
