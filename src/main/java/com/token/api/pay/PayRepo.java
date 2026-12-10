package com.token.api.pay;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** 支付订单仓储。所有状态流转都用条件更新，避免并发下重复上账。 */
@Repository
public class PayRepo {

  private final JdbcTemplate jdbc;

  public PayRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record PayOrder(
      long id,
      String orderNo,
      long userId,
      Long packageId,
      String packageName,
      BigDecimal amountCny,
      BigDecimal creditUsd,
      String payMethod,
      String channel,
      String status,
      String tradeNo,
      String payUrl,
      String qrContent,
      LocalDateTime expiredAt,
      String refundStatus,
      BigDecimal refundAmount,
      String refundReason,
      LocalDateTime paidAt,
      LocalDateTime createdAt) {}

  private static final RowMapper<PayOrder> MAPPER = (rs, i) -> new PayOrder(
      rs.getLong("id"),
      rs.getString("order_no"),
      rs.getLong("user_id"),
      rs.getObject("package_id") == null ? null : rs.getLong("package_id"),
      rs.getString("package_name"),
      rs.getBigDecimal("amount_cny"),
      rs.getBigDecimal("credit_usd"),
      rs.getString("pay_method"),
      rs.getString("channel"),
      rs.getString("status"),
      rs.getString("trade_no"),
      rs.getString("pay_url"),
      rs.getString("qr_content"),
      rs.getTimestamp("expired_at") == null ? null : rs.getTimestamp("expired_at").toLocalDateTime(),
      rs.getString("refund_status"),
      rs.getBigDecimal("refund_amount"),
      rs.getString("refund_reason"),
      rs.getTimestamp("paid_at") == null ? null : rs.getTimestamp("paid_at").toLocalDateTime(),
      rs.getTimestamp("created_at").toLocalDateTime());

  private static final String SELECT = """
      SELECT o.*, COALESCE(p.name, '自定义充值') AS package_name
      FROM orders o LEFT JOIN recharge_packages p ON p.id = o.package_id
      """;

  /**
   * 剩余有效秒数。用数据库时钟计算（NOW() 与 expired_at 同源），
   * 避免 JVM 与 MySQL 时区不一致时把刚下的单判成已过期。
   */
  public int remainingSeconds(String orderNo) {
    Integer s = jdbc.queryForObject(
        "SELECT TIMESTAMPDIFF(SECOND, NOW(), expired_at) FROM orders WHERE order_no = ?",
        Integer.class, orderNo);
    return s == null ? 0 : Math.max(0, s);
  }

  public Optional<PayOrder> find(String orderNo) {
    return jdbc.query(SELECT + " WHERE o.order_no = ?", MAPPER, orderNo).stream().findFirst();
  }

  public Optional<PayOrder> find(long userId, String orderNo) {
    return jdbc.query(SELECT + " WHERE o.user_id = ? AND o.order_no = ?", MAPPER, userId, orderNo)
        .stream().findFirst();
  }

  public List<PayOrder> list(long userId, int limit) {
    return jdbc.query(SELECT + " WHERE o.user_id = ? ORDER BY o.id DESC LIMIT ?",
        MAPPER, userId, limit);
  }

  /** 管理员全站订单：按状态过滤 + 订单号/用户邮箱关键字 */
  private static final String SELECT_ADMIN = """
      SELECT o.*, COALESCE(p.name, '自定义充值') AS package_name
      FROM orders o
      LEFT JOIN recharge_packages p ON p.id = o.package_id
      JOIN users u ON u.id = o.user_id
      """;

  public List<PayOrder> adminList(String status, String q, int offset, int limit) {
    List<Object> args = new ArrayList<>();
    String where = adminWhere(status, q, args);
    args.add(limit);
    args.add(offset);
    return jdbc.query(SELECT_ADMIN + where + " ORDER BY o.id DESC LIMIT ? OFFSET ?",
        MAPPER, args.toArray());
  }

  public long adminCount(String status, String q) {
    List<Object> args = new ArrayList<>();
    String where = adminWhere(status, q, args);
    Long n = jdbc.queryForObject(
        "SELECT COUNT(*) FROM orders o JOIN users u ON u.id = o.user_id " + where,
        Long.class, args.toArray());
    return n == null ? 0 : n;
  }

  private static String adminWhere(String status, String q, List<Object> args) {
    StringBuilder sb = new StringBuilder(
        " WHERE 1=1");
    if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
      sb.append(" AND o.status = ?");
      args.add(status);
    }
    if (q != null && !q.isBlank()) {
      sb.append(" AND (o.order_no LIKE ? OR u.email LIKE ? OR o.trade_no LIKE ?)");
      String like = "%" + q.trim() + "%";
      args.add(like);
      args.add(like);
      args.add(like);
    }
    return sb.toString();
  }

  public void insert(String orderNo, long userId, Long packageId, BigDecimal amountCny,
                     BigDecimal creditUsd, String payMethod, String channel,
                     LocalDateTime expiredAt) {
    jdbc.update("""
        INSERT INTO orders (order_no, user_id, package_id, amount_cny, credit_usd,
                            pay_method, channel, status, expired_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, 'pending', ?)
        """, orderNo, userId, packageId == null ? 0L : packageId, amountCny, creditUsd,
        payMethod, channel, expiredAt);
  }

  /** 通道下单成功后回填支付信息 */
  public int attachPayInfo(String orderNo, String channel, String payUrl, String qrContent,
                           LocalDateTime expiredAt) {
    return jdbc.update("""
        UPDATE orders SET channel = ?, pay_url = ?, qr_content = ?, expired_at = ?,
                          updated_at = CURRENT_TIMESTAMP
        WHERE order_no = ? AND status = 'pending'
        """, channel, payUrl, qrContent, expiredAt, orderNo);
  }

  /** CAS：只有 pending / reviewing 才能变 paid，天然幂等 */
  public int markPaid(String orderNo, String tradeNo) {
    return jdbc.update("""
        UPDATE orders SET status = 'paid', trade_no = ?, paid_at = CURRENT_TIMESTAMP,
                          expired_at = NULL, updated_at = CURRENT_TIMESTAMP
        WHERE order_no = ? AND status IN ('pending', 'reviewing')
        """, tradeNo, orderNo);
  }

  /** USDT 手工核销：用户提交交易哈希后进入复核队列 */
  public int markReviewing(String orderNo, String txHash) {
    return jdbc.update("""
        UPDATE orders SET status = 'reviewing', notify_raw = ?, updated_at = CURRENT_TIMESTAMP
        WHERE order_no = ? AND status = 'pending'
        """, txHash, orderNo);
  }

  public int closePending(String orderNo) {
    return jdbc.update("""
        UPDATE orders SET status = 'closed', closed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
        WHERE order_no = ? AND status = 'pending'
        """, orderNo);
  }

  public List<PayOrder> pendingOlderThan(LocalDateTime before, int limit) {
    return jdbc.query(SELECT + " WHERE o.status = 'pending' AND o.created_at < ? ORDER BY o.id LIMIT ?",
        MAPPER, before, limit);
  }

  public int expiredPending(int limit) {
    return jdbc.update("""
        UPDATE orders SET status = 'closed', closed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
        WHERE status = 'pending' AND expired_at IS NOT NULL AND expired_at < CURRENT_TIMESTAMP
          AND order_no IN (SELECT order_no FROM (SELECT order_no FROM orders
            WHERE status = 'pending' AND expired_at IS NOT NULL AND expired_at < CURRENT_TIMESTAMP
            ORDER BY id LIMIT ?) t)
        """, limit);
  }

  public int updateRefund(String orderNo, String refundStatus, BigDecimal refundAmount,
                          String reason) {
    return jdbc.update("""
        UPDATE orders SET refund_status = ?, refund_amount = ?, refund_reason = ?,
                          refund_at = CURRENT_TIMESTAMP, status = ?, updated_at = CURRENT_TIMESTAMP
        WHERE order_no = ? AND status = 'paid'
        """, refundStatus, refundAmount, reason,
        "refunded".equals(refundStatus) ? "refunded" : "refund_reviewing", orderNo);
  }

  public int markRefundFailed(String orderNo, String reason) {
    return jdbc.update("""
        UPDATE orders SET refund_status = 'failed', refund_reason = ?, updated_at = CURRENT_TIMESTAMP
        WHERE order_no = ?
        """, reason, orderNo);
  }

  public void logNotify(String channel, String orderNo, String tradeNo, boolean signOk,
                        boolean handled, String body, String clientIp, String message) {
    jdbc.update("""
        INSERT INTO pay_notify_logs (channel, order_no, trade_no, sign_ok, handled, body, client_ip, message)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """, channel, orderNo, tradeNo, signOk, handled, body, clientIp, message);
  }
}
