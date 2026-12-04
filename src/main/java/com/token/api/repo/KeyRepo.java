package com.token.api.repo;

import com.token.api.model.Dtos.KeyContext;
import com.token.api.model.Dtos.TokenRow;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class KeyRepo {

  private final JdbcTemplate jdbc;

  public KeyRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  private static final RowMapper<TokenRow> MAPPER = (rs, i) -> new TokenRow(
      rs.getLong("id"),
      rs.getLong("user_id"),
      rs.getString("name"),
      rs.getString("key_prefix"),
      rs.getLong("group_id"),
      rs.getString("group_name"),
      rs.getBigDecimal("ratio"),
      rs.getBigDecimal("quota_limit"),
      rs.getBigDecimal("quota_used"),
      rs.getInt("concurrency"),
      UserRepo.toTime(rs.getTimestamp("expires_at")),
      rs.getString("status"),
      UserRepo.toTime(rs.getTimestamp("created_at")),
      rs.getBigDecimal("today_cost"),
      rs.getBigDecimal("month_cost"));

  public List<TokenRow> listByUser(long userId, LocalDateTime todayStart, LocalDateTime monthStart) {
    return jdbc.query("""
        SELECT t.*, g.name AS group_name, g.ratio,
               COALESCE((SELECT SUM(r.cost) FROM request_logs r
                         WHERE r.token_id = t.id AND r.created_at >= ?), 0) AS today_cost,
               COALESCE((SELECT SUM(r.cost) FROM request_logs r
                         WHERE r.token_id = t.id AND r.created_at >= ?), 0) AS month_cost
        FROM api_tokens t JOIN model_groups g ON g.id = t.group_id
        WHERE t.user_id = ?
        ORDER BY t.id DESC
        """, MAPPER, todayStart, monthStart, userId);
  }

  public Optional<TokenRow> find(long userId, long id) {
    List<TokenRow> list = jdbc.query("""
        SELECT t.*, g.name AS group_name, g.ratio, 0 AS today_cost, 0 AS month_cost
        FROM api_tokens t JOIN model_groups g ON g.id = t.group_id
        WHERE t.user_id = ? AND t.id = ?
        """, MAPPER, userId, id);
    return list.stream().findFirst();
  }

  public Optional<KeyContext> findContextByHash(String keyHash) {
    List<KeyContext> list = jdbc.query("""
        SELECT t.id, t.user_id, t.name, t.group_id, g.name AS group_name, g.ratio,
               t.quota_limit, t.quota_used, t.concurrency, t.expires_at, u.balance
        FROM api_tokens t
        JOIN model_groups g ON g.id = t.group_id
        JOIN users u ON u.id = t.user_id
        WHERE t.key_hash = ? AND t.status = 'active' AND u.status = 'active'
        """, (rs, i) -> new KeyContext(
        rs.getLong("id"),
        rs.getLong("user_id"),
        rs.getString("name"),
        rs.getLong("group_id"),
        rs.getString("group_name"),
        rs.getBigDecimal("ratio"),
        rs.getBigDecimal("quota_limit"),
        rs.getBigDecimal("quota_used"),
        rs.getBigDecimal("balance"),
        rs.getInt("concurrency"),
        UserRepo.toTime(rs.getTimestamp("expires_at"))), keyHash);
    return list.stream().findFirst();
  }

  public long insert(long userId, String name, String keyHash, String keyPrefix, long groupId,
                     BigDecimal quotaLimit, int concurrency, LocalDateTime expiresAt) {
    jdbc.update("""
        INSERT INTO api_tokens (user_id, name, key_hash, key_prefix, group_id, quota_limit, concurrency, expires_at, status)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'active')
        """, userId, name, keyHash, keyPrefix, groupId, quotaLimit, concurrency, expiresAt);
    return jdbc.queryForObject("SELECT MAX(id) FROM api_tokens WHERE user_id = ?", Long.class, userId);
  }

  public int updateStatus(long userId, long id, String status) {
    return jdbc.update("UPDATE api_tokens SET status = ? WHERE id = ? AND user_id = ?", status, id, userId);
  }

  public int updateGroup(long userId, long id, long groupId) {
    return jdbc.update("UPDATE api_tokens SET group_id = ? WHERE id = ? AND user_id = ?", groupId, id, userId);
  }

  public int delete(long userId, long id) {
    return jdbc.update("DELETE FROM api_tokens WHERE id = ? AND user_id = ?", id, userId);
  }

  public void addQuotaUsed(long id, BigDecimal amount) {
    jdbc.update("UPDATE api_tokens SET quota_used = quota_used + ? WHERE id = ?", amount, id);
  }

  public long countActive(long userId) {
    Long n = jdbc.queryForObject(
        "SELECT COUNT(*) FROM api_tokens WHERE user_id = ? AND status = 'active'", Long.class, userId);
    return n == null ? 0 : n;
  }

  public long countByUser(long userId) {
    Long n = jdbc.queryForObject(
        "SELECT COUNT(*) FROM api_tokens WHERE user_id = ?", Long.class, userId);
    return n == null ? 0 : n;
  }
}
