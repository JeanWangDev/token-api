package com.token.api.repo;

import com.token.api.model.Dtos.OrderRow;
import com.token.api.model.Dtos.PackageRow;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class BillingRepo {

  private final JdbcTemplate jdbc;

  public BillingRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record RedeemRow(
      long id, String code, BigDecimal creditUsd, int concurrency, String status,
      LocalDateTime expiresAt) {}

  private static final RowMapper<PackageRow> PKG_MAPPER = (rs, i) -> new PackageRow(
      rs.getLong("id"), rs.getString("name"), rs.getBigDecimal("price_cny"),
      rs.getBigDecimal("credit_usd"), rs.getString("tag"));

  private static final RowMapper<OrderRow> ORDER_MAPPER = (rs, i) -> new OrderRow(
      rs.getLong("id"),
      rs.getString("order_no"),
      rs.getString("package_name"),
      rs.getBigDecimal("amount_cny"),
      rs.getBigDecimal("credit_usd"),
      rs.getString("pay_method"),
      rs.getString("status"),
      rs.getString("trade_no"),
      UserRepo.toTime(rs.getTimestamp("paid_at")),
      UserRepo.toTime(rs.getTimestamp("created_at")));

  private static final RowMapper<RedeemRow> REDEEM_MAPPER = (rs, i) -> new RedeemRow(
      rs.getLong("id"),
      rs.getString("code"),
      rs.getBigDecimal("credit_usd"),
      rs.getInt("concurrency"),
      rs.getString("status"),
      UserRepo.toTime(rs.getTimestamp("expires_at")));

  public List<PackageRow> listPackages() {
    return jdbc.query(
        "SELECT * FROM recharge_packages WHERE enabled = 1 ORDER BY sort_no, id", PKG_MAPPER);
  }

  public Optional<PackageRow> findPackage(long id) {
    return jdbc.query("SELECT * FROM recharge_packages WHERE id = ? AND enabled = 1", PKG_MAPPER, id)
        .stream().findFirst();
  }

  public void createOrder(String orderNo, long userId, PackageRow pkg, String payMethod) {
    jdbc.update("""
        INSERT INTO orders (order_no, user_id, package_id, amount_cny, credit_usd, pay_method, status)
        VALUES (?, ?, ?, ?, ?, ?, 'pending')
        """, orderNo, userId, pkg.id(), pkg.priceCny(), pkg.creditUsd(), payMethod);
  }

  public List<OrderRow> listOrders(long userId) {
    return jdbc.query("""
        SELECT o.*, p.name AS package_name
        FROM orders o JOIN recharge_packages p ON p.id = o.package_id
        WHERE o.user_id = ? ORDER BY o.id DESC LIMIT 100
        """, ORDER_MAPPER, userId);
  }

  public Optional<OrderRow> findOrder(long userId, String orderNo) {
    return jdbc.query("""
        SELECT o.*, p.name AS package_name
        FROM orders o JOIN recharge_packages p ON p.id = o.package_id
        WHERE o.user_id = ? AND o.order_no = ?
        """, ORDER_MAPPER, userId, orderNo).stream().findFirst();
  }

  public Optional<OrderRow> findOrderAny(String orderNo) {
    return jdbc.query("""
        SELECT o.*, p.name AS package_name
        FROM orders o JOIN recharge_packages p ON p.id = o.package_id
        WHERE o.order_no = ?
        """, ORDER_MAPPER, orderNo).stream().findFirst();
  }

  /** CAS：只有 pending 才能变 paid，天然幂等 */
  public int markPaid(String orderNo, String tradeNo) {
    return jdbc.update("""
        UPDATE orders SET status = 'paid', trade_no = ?, paid_at = CURRENT_TIMESTAMP
        WHERE order_no = ? AND status = 'pending'
        """, tradeNo, orderNo);
  }

  public Optional<RedeemRow> findRedeem(String code) {
    return jdbc.query("SELECT * FROM redeem_codes WHERE code = ?", REDEEM_MAPPER, code)
        .stream().findFirst();
  }

  public int markRedeemUsed(long id, long userId) {
    return jdbc.update("""
        UPDATE redeem_codes SET status = 'used', used_by = ?, used_at = CURRENT_TIMESTAMP
        WHERE id = ? AND status = 'unused'
        """, userId, id);
  }
}
