package com.token.api.repo;

import com.token.api.model.Dtos.LedgerRow;
import com.token.api.model.Dtos.UserRow;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class UserRepo {

  private final JdbcTemplate jdbc;

  public UserRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  static final RowMapper<UserRow> MAPPER = (ResultSet rs, int i) -> new UserRow(
      rs.getLong("id"),
      rs.getString("email"),
      rs.getString("nickname"),
      rs.getString("role"),
      rs.getString("status"),
      rs.getBigDecimal("balance"),
      rs.getInt("concurrency"),
      rs.getString("referral_code"),
      toTime(rs.getTimestamp("created_at")));

  public static LocalDateTime toTime(java.sql.Timestamp ts) {
    return ts == null ? null : ts.toLocalDateTime();
  }

  public Optional<UserRow> findById(long id) {
    List<UserRow> list = jdbc.query("SELECT * FROM users WHERE id = ?", MAPPER, id);
    return list.stream().findFirst();
  }

  public Optional<UserRow> findByEmail(String email) {
    List<UserRow> list = jdbc.query("SELECT * FROM users WHERE email = ?", MAPPER, email);
    return list.stream().findFirst();
  }

  public Optional<UserRow> findByReferralCode(String code) {
    List<UserRow> list = jdbc.query("SELECT * FROM users WHERE referral_code = ?", MAPPER, code);
    return list.stream().findFirst();
  }

  public Optional<String> findPasswordHash(long id) {
    List<String> list = jdbc.queryForList(
        "SELECT password_hash FROM users WHERE id = ?", String.class, id);
    return list.stream().findFirst();
  }

  public long insert(String email, String passwordHash, String nickname, String referralCode, long invitedBy) {
    jdbc.update("""
        INSERT INTO users (email, password_hash, nickname, referral_code, invited_by, balance, concurrency)
        VALUES (?, ?, ?, ?, ?, 0, 10)
        """, email, passwordHash, nickname, referralCode, invitedBy == 0 ? null : invitedBy);
    return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
  }

  /** 按第三方身份查找（provider + subject） */
  public Optional<UserRow> findByOAuth(String provider, String subject) {
    List<UserRow> list = jdbc.query(
        "SELECT * FROM users WHERE oauth_provider = ? AND oauth_subject = ?", MAPPER, provider, subject);
    return list.stream().findFirst();
  }

  /** 创建纯 OAuth 用户（无本地密码） */
  public long insertOAuth(String email, String nickname, String provider, String subject,
                          String avatarUrl, String referralCode) {
    jdbc.update("""
        INSERT INTO users (email, password_hash, nickname, referral_code, balance, concurrency,
                           oauth_provider, oauth_subject, avatar_url, last_login_at)
        VALUES (?, '', ?, ?, 0, 10, ?, ?, ?, CURRENT_TIMESTAMP)
        """, email, nickname, referralCode, provider, subject, avatarUrl);
    return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
  }

  /** 把已有邮箱账号绑定到第三方身份 */
  public void bindOAuth(long id, String provider, String subject, String avatarUrl) {
    jdbc.update("""
        UPDATE users SET oauth_provider = ?, oauth_subject = ?, avatar_url = ? WHERE id = ?
        """, provider, subject, avatarUrl, id);
  }

  public void touchLogin(long id) {
    jdbc.update("UPDATE users SET last_login_at = CURRENT_TIMESTAMP WHERE id = ?", id);
  }

  /** 社交注册赠送额度（走账本，与邀请奖励同口径） */
  public void creditSignupBonus(long userId, java.math.BigDecimal amount, String note) {
    addBalance(userId, amount);
    java.math.BigDecimal after = balanceOf(userId);
    insertLedger(userId, "signup_bonus", amount, after, null, note);
  }

  public void updateNickname(long id, String nickname) {
    jdbc.update("UPDATE users SET nickname = ? WHERE id = ?", nickname, id);
  }

  public void updatePassword(long id, String passwordHash) {
    jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?", passwordHash, id);
  }

  public void addConcurrency(long id, int delta) {
    jdbc.update("UPDATE users SET concurrency = concurrency + ? WHERE id = ?", delta, id);
  }

  /** 余额只能通过账本驱动，此方法内部必须与 insertLedger 同事务 */
  public void addBalance(long id, BigDecimal delta) {
    jdbc.update("UPDATE users SET balance = balance + ? WHERE id = ?", delta, id);
  }

  public BigDecimal balanceOf(long id) {
    BigDecimal value = jdbc.queryForObject("SELECT balance FROM users WHERE id = ?", BigDecimal.class, id);
    return value == null ? BigDecimal.ZERO : value;
  }

  public void insertLedger(long userId, String type, BigDecimal amount, BigDecimal balanceAfter,
                           String refId, String note) {
    jdbc.update("""
        INSERT INTO ledger (user_id, type, amount, balance_after, ref_id, note)
        VALUES (?, ?, ?, ?, ?, ?)
        """, userId, type, amount, balanceAfter, refId, note);
  }

  public List<LedgerRow> listLedger(long userId, int limit) {
    return jdbc.query("""
        SELECT * FROM ledger WHERE user_id = ? ORDER BY id DESC LIMIT ?
        """, (rs, i) -> new LedgerRow(
        rs.getLong("id"),
        rs.getString("type"),
        rs.getBigDecimal("amount"),
        rs.getBigDecimal("balance_after"),
        rs.getString("note"),
        toTime(rs.getTimestamp("created_at"))), userId, limit);
  }

  public long countUsers() {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM users", Long.class);
    return n == null ? 0 : n;
  }
}
