package com.token.api.repo;

import com.token.api.model.Dtos.LogRow;
import com.token.api.model.Dtos.ModelUsage;
import com.token.api.model.Dtos.Stats;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class UsageRepo {

  private final JdbcTemplate jdbc;

  public UsageRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record LogInsert(
      String requestId, long userId, long tokenId, String model, long channelId, String endpoint,
      int inputTokens, int outputTokens, int cachedTokens, BigDecimal cost, BigDecimal standardCost,
      int latencyMs, int ttfbMs, String status, String errorCode, String ip, boolean estimated) {}

  private static final RowMapper<LogRow> MAPPER = (rs, i) -> new LogRow(
      rs.getLong("id"),
      rs.getString("request_id"),
      rs.getString("model"),
      rs.getString("endpoint"),
      rs.getInt("input_tokens"),
      rs.getInt("output_tokens"),
      rs.getInt("cached_tokens"),
      rs.getBigDecimal("cost"),
      rs.getBigDecimal("standard_cost"),
      rs.getInt("latency_ms"),
      rs.getInt("ttfb_ms"),
      rs.getString("status"),
      rs.getString("error_code"),
      rs.getString("ip"),
      rs.getInt("estimated") == 1,
      UserRepo.toTime(rs.getTimestamp("created_at")));

  public void insertLog(LogInsert log) {
    jdbc.update("""
        INSERT INTO request_logs (request_id, user_id, token_id, model, channel_id, endpoint,
          input_tokens, output_tokens, cached_tokens, cost, standard_cost,
          latency_ms, ttfb_ms, status, error_code, ip, estimated)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """, log.requestId(), log.userId(), log.tokenId(), log.model(), log.channelId(),
        log.endpoint(), log.inputTokens(), log.outputTokens(), log.cachedTokens(),
        log.cost(), log.standardCost(), log.latencyMs(), log.ttfbMs(), log.status(),
        log.errorCode(), log.ip(), log.estimated() ? 1 : 0);
  }

  public List<LogRow> list(long userId, String model, String status, int limit, int offset) {
    StringBuilder sql = new StringBuilder("SELECT * FROM request_logs WHERE user_id = ?");
    java.util.List<Object> args = new java.util.ArrayList<>();
    args.add(userId);
    if (model != null && !model.isBlank()) {
      sql.append(" AND model = ?");
      args.add(model);
    }
    if (status != null && !status.isBlank() && !"all".equals(status)) {
      sql.append(" AND status = ?");
      args.add(status);
    }
    sql.append(" ORDER BY id DESC LIMIT ? OFFSET ?");
    args.add(limit);
    args.add(offset);
    return jdbc.query(sql.toString(), MAPPER, args.toArray());
  }

  public long count(long userId) {
    Long n = jdbc.queryForObject(
        "SELECT COUNT(*) FROM request_logs WHERE user_id = ?", Long.class, userId);
    return n == null ? 0 : n;
  }

  public Stats stats(long userId, LocalDateTime from) {
    return jdbc.queryForObject("""
        SELECT COUNT(*) AS req,
               COALESCE(SUM(input_tokens), 0) AS in_tok,
               COALESCE(SUM(output_tokens), 0) AS out_tok,
               COALESCE(SUM(cached_tokens), 0) AS cache_tok,
               COALESCE(SUM(cost), 0) AS cost,
               COALESCE(SUM(standard_cost), 0) AS std_cost,
               COALESCE(AVG(latency_ms), 0) AS avg_latency
        FROM request_logs WHERE user_id = ? AND created_at >= ?
        """, (rs, i) -> new Stats(
        rs.getLong("req"),
        rs.getLong("in_tok"),
        rs.getLong("out_tok"),
        rs.getLong("cache_tok"),
        rs.getBigDecimal("cost"),
        rs.getBigDecimal("std_cost"),
        Math.round(rs.getDouble("avg_latency"))), userId, from);
  }

  public List<ModelUsage> modelUsage(long userId, LocalDateTime from) {
    return jdbc.query("""
        SELECT model,
               COUNT(*) AS req,
               COALESCE(SUM(input_tokens + output_tokens), 0) AS tok,
               COALESCE(SUM(cost), 0) AS cost
        FROM request_logs WHERE user_id = ? AND created_at >= ?
        GROUP BY model ORDER BY tok DESC LIMIT 8
        """, (rs, i) -> new ModelUsage(
        rs.getString("model"), rs.getLong("req"), rs.getLong("tok"), rs.getBigDecimal("cost")),
        userId, from);
  }

  public record DayPoint(String date, long requests, long tokens, BigDecimal cost) {}

  public List<DayPoint> daily(long userId, LocalDateTime from) {
    return jdbc.query("""
        SELECT CAST(created_at AS DATE) AS d,
               COUNT(*) AS req,
               COALESCE(SUM(input_tokens + output_tokens), 0) AS tok,
               COALESCE(SUM(cost), 0) AS cost
        FROM request_logs WHERE user_id = ? AND created_at >= ?
        GROUP BY CAST(created_at AS DATE) ORDER BY d
        """, (rs, i) -> new DayPoint(
        rs.getDate("d").toString(), rs.getLong("req"), rs.getLong("tok"), rs.getBigDecimal("cost")),
        userId, from);
  }

  /** 全量累计 token（输入 + 输出） */
  public long totalTokens(long userId) {
    Long n = jdbc.queryForObject("""
        SELECT COALESCE(SUM(input_tokens + output_tokens), 0) FROM request_logs WHERE user_id = ?
        """, Long.class, userId);
    return n == null ? 0 : n;
  }

  /** 缓存命中率：cached / (input + cached) */
  public double cacheRate(long userId, LocalDateTime from) {
    Double rate = jdbc.queryForObject("""
        SELECT CASE WHEN COALESCE(SUM(input_tokens + cached_tokens), 0) = 0 THEN 0
                    ELSE SUM(cached_tokens) * 1.0 / SUM(input_tokens + cached_tokens) END
        FROM request_logs WHERE user_id = ? AND created_at >= ?
        """, Double.class, userId, from);
    return rate == null ? 0 : rate;
  }

  /** 最近一分钟的 RPM 与 TPM */
  public long[] rpmTpm(long userId) {
    LocalDateTime from = LocalDateTime.now().minusMinutes(1);
    return jdbc.queryForObject("""
        SELECT COUNT(*) AS rpm,
               COALESCE(SUM(input_tokens + output_tokens), 0) AS tpm
        FROM request_logs WHERE user_id = ? AND created_at >= ?
        """, (rs, i) -> new long[]{rs.getLong("rpm"), rs.getLong("tpm")}, userId, from);
  }

  /** 每个模型的平均延迟与吞吐（token/s），用于模型卡片展示 */
  public List<ModelPerf> modelPerf() {
    return jdbc.query("""
        SELECT model,
               COUNT(*) AS req,
               COALESCE(AVG(latency_ms), 0) AS avg_latency,
               COALESCE(SUM(input_tokens + output_tokens), 0) AS tok,
               COALESCE(SUM(latency_ms), 0) AS total_ms
        FROM request_logs GROUP BY model
        """, (rs, i) -> {
      long totalMs = rs.getLong("total_ms");
      long tok = rs.getLong("tok");
      double tps = totalMs > 0 ? tok * 1000.0 / totalMs : 0;
      return new ModelPerf(rs.getString("model"), rs.getLong("req"),
          Math.round(rs.getDouble("avg_latency")), tps);
    });
  }

  public record ModelPerf(String model, long requests, long avgLatencyMs, double tokensPerSec) {}

  public List<LogRow> recent(long userId, int limit) {
    return jdbc.query(
        "SELECT * FROM request_logs WHERE user_id = ? ORDER BY id DESC LIMIT ?", MAPPER, userId, limit);
  }

  public List<LogRow> allForExport(long userId, int limit) {
    return jdbc.query(
        "SELECT * FROM request_logs WHERE user_id = ? ORDER BY id DESC LIMIT ?", MAPPER, userId, limit);
  }
}
