package com.token.api.billing;

import com.token.api.common.BizException;
import com.token.api.common.Crypto;
import com.token.api.model.Dtos.OrderRow;
import com.token.api.model.Dtos.PackageRow;
import com.token.api.model.Dtos.UserRow;
import com.token.api.repo.BillingRepo;
import com.token.api.repo.UserRepo;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BillingService {

  private final BillingRepo billing;
  private final UserRepo users;
  private final JdbcTemplate jdbc;

  public BillingService(BillingRepo billing, UserRepo users, JdbcTemplate jdbc) {
    this.billing = billing;
    this.users = users;
    this.jdbc = jdbc;
  }

  public List<PackageRow> packages() {
    return billing.listPackages();
  }

  public List<OrderRow> orders(long userId) {
    return billing.listOrders(userId);
  }

  @Transactional
  public Map<String, Object> createOrder(long userId, long packageId, String payMethod) {
    PackageRow pkg = billing.findPackage(packageId)
        .orElseThrow(() -> new BizException("套餐不存在或已下架"));
    String method = (payMethod == null || payMethod.isBlank()) ? "aggpay" : payMethod;
    String orderNo = Crypto.randomOrderNo();
    billing.createOrder(orderNo, userId, pkg, method);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("orderNo", orderNo);
    payload.put("amountCny", pkg.priceCny());
    payload.put("creditUsd", pkg.creditUsd());
    payload.put("payMethod", method);
    payload.put("status", "pending");
    return payload;
  }

  /**
   * 模拟支付回调。真实接入时把这里换成「验签 + 金额核对 + 同一个 markPaid」，
   * 幂等由 orders 表的 status CAS 保证，不会重复加钱。
   */
  @Transactional
  public Map<String, Object> confirmPaid(long userId, String orderNo, String tradeNo) {
    OrderRow order = billing.findOrder(userId, orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    if ("paid".equals(order.status())) {
      return Map.of("orderNo", orderNo, "status", "paid", "duplicated", true);
    }
    if (!"pending".equals(order.status())) {
      throw new BizException("订单状态不支持支付：" + order.status());
    }
    String trade = (tradeNo == null || tradeNo.isBlank()) ? "MOCK-" + orderNo : tradeNo;

    int updated = billing.markPaid(orderNo, trade);
    if (updated == 0) {
      // 并发回调，另一个线程已经处理
      return Map.of("orderNo", orderNo, "status", "paid", "duplicated", true);
    }

    users.addBalance(userId, order.creditUsd());
    BigDecimal after = users.balanceOf(userId);
    users.insertLedger(userId, "recharge", order.creditUsd(), after, trade,
        "充值 " + order.packageName());

    return Map.of("orderNo", orderNo, "status", "paid", "balance", after, "duplicated", false);
  }

  @Transactional
  public Map<String, Object> redeem(long userId, String rawCode) {
    String code = rawCode == null ? "" : rawCode.trim();
    if (code.isEmpty()) {
      throw new BizException("请输入兑换码");
    }
    BillingRepo.RedeemRow row = billing.findRedeem(code)
        .orElseThrow(() -> new BizException("兑换码不存在"));
    if (!"unused".equals(row.status())) {
      throw new BizException("兑换码已被使用");
    }
    if (row.expiresAt() != null && row.expiresAt().isBefore(LocalDateTime.now())) {
      throw new BizException("兑换码已过期");
    }
    if (billing.markRedeemUsed(row.id(), userId) == 0) {
      throw new BizException("兑换码已被使用");
    }

    if (row.creditUsd() != null && row.creditUsd().signum() > 0) {
      users.addBalance(userId, row.creditUsd());
      BigDecimal after = users.balanceOf(userId);
      users.insertLedger(userId, "redeem", row.creditUsd(), after, code, "兑换码充值");
    }
    if (row.concurrency() > 0) {
      users.addConcurrency(userId, row.concurrency());
    }
    UserRow user = users.findById(userId).orElseThrow();
    return Map.of(
        "creditUsd", row.creditUsd() == null ? BigDecimal.ZERO : row.creditUsd(),
        "concurrency", row.concurrency(),
        "balance", user.balance(),
        "concurrencyLimit", user.concurrency());
  }

  public Map<String, Object> referral(long userId) {
    UserRow user = users.findById(userId).orElseThrow(() -> BizException.unauthorized("请先登录"));
    Long invited = jdbc.queryForObject(
        "SELECT COUNT(*) FROM users WHERE invited_by = ?", Long.class, userId);
    BigDecimal reward = jdbc.queryForObject("""
        SELECT COALESCE(SUM(amount), 0) FROM ledger
        WHERE user_id = ? AND type = 'referral' AND amount > 0
        """, BigDecimal.class, userId);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("code", user.referralCode());
    payload.put("invited", invited == null ? 0 : invited);
    payload.put("reward", reward == null ? BigDecimal.ZERO : reward);
    payload.put("perInvite", new BigDecimal("0.50"));
    return payload;
  }
}
