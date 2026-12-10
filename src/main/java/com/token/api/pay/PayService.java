package com.token.api.pay;

import com.token.api.common.BizException;
import com.token.api.common.Crypto;
import com.token.api.model.Dtos.PackageRow;
import com.token.api.repo.BillingRepo;
import com.token.api.repo.UserRepo;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 支付编排：下单 → 出码 → 轮询/回调 → 上账 → 退款。
 *
 * <p>三条硬规则：
 * <ol>
 *   <li>金额永远以本地订单为准，通道回调里的金额只用于核对，不参与计算；</li>
 *   <li>上账只走 {@link PaySettleService}，由 orders.status CAS 保证幂等；</li>
 *   <li>回调必须验签成功才落库，失败也记日志，方便对方排查。</li>
 * </ol>
 */
@Service
public class PayService {

  private static final Logger log = LoggerFactory.getLogger(PayService.class);

  private final PayProperties props;
  private final PayRepo repo;
  private final BillingRepo billingRepo;
  private final UserRepo users;
  private final PaySettleService settleService;
  private final Map<String, PaymentProvider> providers = new LinkedHashMap<>();

  public PayService(PayProperties props, PayRepo repo, BillingRepo billingRepo,
                    UserRepo users, PaySettleService settleService,
                    List<PaymentProvider> providerList) {
    this.props = props;
    this.repo = repo;
    this.billingRepo = billingRepo;
    this.users = users;
    this.settleService = settleService;
    for (PaymentProvider p : providerList) {
      providers.put(p.channel(), p);
    }
  }

  /* ───────── 通道与套餐 ───────── */

  public List<Map<String, Object>> methods() {
    List<Map<String, Object>> items = new ArrayList<>();
    for (PaymentProvider p : providers.values()) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("channel", p.channel());
      item.put("name", p.displayName());
      item.put("note", p.note());
      item.put("enabled", p.enabled());
      items.add(item);
    }
    return items;
  }

  public Map<String, Object> meta() {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("methods", methods());
    payload.put("defaultChannel", props.getChannel());
    payload.put("rate", props.getRate());
    payload.put("minAmountCny", props.getMinAmountCny());
    payload.put("maxAmountCny", props.getMaxAmountCny());
    payload.put("orderTtlMinutes", props.getOrderTtlMinutes());
    return payload;
  }

  /* ───────── 下单 ───────── */

  @Transactional
  public Map<String, Object> create(long userId, Long packageId, BigDecimal amountCny,
                                    String payMethod) {
    BigDecimal amount;
    BigDecimal credit;
    Long pkgId = null;
    String subject;

    if (packageId != null && packageId > 0) {
      PackageRow pkg = billingRepo.findPackage(packageId)
          .orElseThrow(() -> new BizException("套餐不存在或已下架"));
      amount = pkg.priceCny();
      credit = pkg.creditUsd();
      pkgId = pkg.id();
      subject = pkg.name();
    } else {
      if (amountCny == null) {
        throw new BizException("请选择套餐或填写充值金额");
      }
      amount = amountCny.setScale(2, RoundingMode.HALF_UP);
      if (amount.compareTo(props.getMinAmountCny()) < 0) {
        throw new BizException("单笔充值不能低于 ¥" + props.getMinAmountCny().toPlainString());
      }
      if (amount.compareTo(props.getMaxAmountCny()) > 0) {
        throw new BizException("单笔充值不能超过 ¥" + props.getMaxAmountCny().toPlainString());
      }
      credit = amount.divide(props.getRate(), 2, RoundingMode.HALF_UP);
      subject = "API 余额充值";
    }

    String channel = resolveChannel(payMethod);
    PaymentProvider provider = providers.get(channel);
    if (provider == null) {
      throw new BizException("不支持的支付方式：" + payMethod);
    }
    if (!provider.enabled()) {
      throw new BizException("支付通道「" + provider.displayName() + "」未开通，请联系管理员");
    }

    String payType = resolvePayType(payMethod);
    String orderNo = Crypto.randomOrderNo();
    LocalDateTime expiredAt = LocalDateTime.now().plusMinutes(props.getOrderTtlMinutes());
    repo.insert(orderNo, userId, pkgId, amount, credit, payType, channel, expiredAt);

    BigDecimal amountUsdt = amount.divide(props.getRate(), 2, RoundingMode.HALF_UP);
    String notifyUrl = trimSlash(props.getNotifyBase()) + "/api/pay/notify/" + channel;

    PaymentProvider.PayOrder payOrder;
    try {
      payOrder = provider.create(new PaymentProvider.PayContext(
          orderNo, subject, amount, amountUsdt, payType, notifyUrl, payloadReturnUrl()));
    } catch (RuntimeException e) {
      log.warn("下单失败 order={} channel={} err={}", orderNo, channel, e.getMessage());
      throw new BizException("下单失败：" + e.getMessage());
    }

    repo.attachPayInfo(orderNo, channel, payOrder.payUrl(), payOrder.qrContent(), expiredAt);
    return orderPayload(repo.find(orderNo).orElseThrow(), amountUsdt, payOrder.tradeNo());
  }

  /** 前端回跳地址（扫码支付在手机端完成后跳回控制台） */
  private String payloadReturnUrl() {
    String base = trimSlash(props.getNotifyBase());
    return base.replace("://api.", "://") + "/billing?paid=1";
  }

  /** 支付方式归一：wechat / alipay / unionpay，其余归结为「微信 / 支付宝」 */
  private String resolvePayType(String payMethod) {
    if (payMethod == null || payMethod.isBlank()) {
      return "aggpay";
    }
    return switch (payMethod.toLowerCase()) {
      case "wechat", "wxpay", "weixin" -> "wechat";
      case "alipay", "ali" -> "alipay";
      case "unionpay" -> "unionpay";
      default -> "aggpay";
    };
  }

  private String resolveChannel(String payMethod) {
    if (payMethod == null || payMethod.isBlank()) {
      return props.getChannel();
    }
    return switch (payMethod.toLowerCase()) {
      case "alipay", "wechat", "wxpay", "aggpay", "unionpay" -> "aggpay";
      default -> payMethod.toLowerCase();
    };
  }

  /* ───────── 查询 ───────── */

  public Map<String, Object> detail(long userId, String orderNo) {
    PayRepo.PayOrder order = repo.find(userId, orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    BigDecimal rate = props.getRate();
    Map<String, Object> payload = orderPayload(order,
        order.amountCny().divide(rate, 2, RoundingMode.HALF_UP), null);
    payload.put("balance", users.balanceOf(userId));
    return payload;
  }

  public List<Map<String, Object>> orders(long userId, int limit) {
    BigDecimal rate = props.getRate();
    return repo.list(userId, limit).stream()
        .map(o -> orderPayload(o, o.amountCny().divide(rate, 2, RoundingMode.HALF_UP), null))
        .toList();
  }

  /** 主动查单：前端「我已支付」按钮与定时任务共用 */
  public Map<String, Object> check(long userId, String orderNo) {
    PayRepo.PayOrder order = repo.find(userId, orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    if ("paid".equals(order.status()) || "refunded".equals(order.status())) {
      return detail(userId, orderNo);
    }
    syncFromChannel(order);
    return detail(userId, orderNo);
  }

  /** 用通道侧状态同步本地订单，成功则上账 */
  public void syncFromChannel(PayRepo.PayOrder order) {
    PaymentProvider provider = providers.get(order.channel() == null ? "" : order.channel());
    if (provider == null) {
      return;
    }
    PaymentProvider.RemoteOrder remote = provider.query(order.orderNo());
    if (remote == null || !remote.paid()) {
      return;
    }
    settleService.settle(order.orderNo(), "PAY-" + (remote.tradeNo() == null ? order.orderNo() : remote.tradeNo()),
        remote.amount(), "查单同步");
  }

  /* ───────── 回调 ───────── */

  @Transactional
  public String handleNotify(String channel, Map<String, String> headers, Map<String, String> params,
                             String body, String clientIp) {
    PaymentProvider provider = providers.get(channel);
    if (provider == null) {
      repo.logNotify(channel, null, null, false, false, body, clientIp, "未知通道");
      return "fail";
    }
    PaymentProvider.NotifyResult result = provider.verifyNotify(headers, params, body);
    if (!result.ok()) {
      repo.logNotify(channel, result.orderNo(), result.tradeNo(), false, false, body, clientIp,
          result.message());
      log.warn("支付回调拒绝 channel={} reason={}", channel, result.message());
      return "fail";
    }

    PayRepo.PayOrder order = repo.find(result.orderNo()).orElse(null);
    if (order == null) {
      repo.logNotify(channel, result.orderNo(), result.tradeNo(), true, false, body, clientIp, "订单不存在");
      return "fail";
    }

    int updated;
    try {
      updated = settleService.settle(order.orderNo(),
          result.tradeNo() == null ? "PAY-" + order.orderNo() : result.tradeNo(),
          result.amount(), "异步回调");
    } catch (BizException e) {
      repo.logNotify(channel, order.orderNo(), result.tradeNo(), true, false, body, clientIp, e.getMessage());
      return "fail";
    }
    repo.logNotify(channel, order.orderNo(), result.tradeNo(), true, true, body, clientIp,
        updated > 0 ? "已上账" : "幂等重复回调");
    return "success";
  }

  /** 管理员人工补单：确认已收到钱，直接上账 */
  @Transactional
  public Map<String, Object> adminConfirm(String orderNo) {
    PayRepo.PayOrder order = repo.find(orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    if ("paid".equals(order.status())) {
      return Map.of("orderNo", orderNo, "status", "paid", "duplicated", true);
    }
    if (!"pending".equals(order.status()) && !"reviewing".equals(order.status())) {
      throw new BizException("当前状态不可确认：" + order.status());
    }
    String tradeNo = "MANUAL-" + orderNo;
    int updated = settleService.settle(orderNo, tradeNo, order.amountCny(), "管理员确认");
    return Map.of("orderNo", orderNo, "status", "paid", "duplicated", updated == 0);
  }

  /* ───────── 取消与订单管理 ───────── */

  /** 用户取消自己未支付的订单 */
  @Transactional
  public Map<String, Object> cancel(long userId, String orderNo) {
    PayRepo.PayOrder order = repo.find(userId, orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    if ("paid".equals(order.status())) {
      throw new BizException("订单已支付，不能取消；如需退回请走退款申请");
    }
    if ("closed".equals(order.status()) || "canceled".equals(order.status())) {
      return Map.of("orderNo", orderNo, "status", order.status(), "duplicated", true);
    }
    if (!"pending".equals(order.status())) {
      throw new BizException("当前状态不可取消：" + order.status());
    }
    int updated = repo.closePending(orderNo);
    return Map.of("orderNo", orderNo, "status", updated > 0 ? "closed" : order.status(),
        "duplicated", updated == 0);
  }

  /** 管理员：全站订单，可按状态 / 关键字筛选 */
  public Map<String, Object> adminOrders(String status, String q, int page, int size) {
    int p = Math.max(1, page);
    int s = Math.min(Math.max(1, size), 200);
    List<Map<String, Object>> items = repo.adminList(status, q, (p - 1) * s, s).stream()
        .map(o -> orderPayload(o, o.amountCny().divide(props.getRate(), 2, RoundingMode.HALF_UP), null))
        .toList();
    long total = repo.adminCount(status, q);
    return Map.of("items", items, "total", total, "page", p, "size", s);
  }

  /** 管理员关闭订单（未支付的直接关；已支付的只能走退款） */
  @Transactional
  public Map<String, Object> adminClose(String orderNo) {
    PayRepo.PayOrder order = repo.find(orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    if ("paid".equals(order.status())) {
      throw new BizException("已支付订单请走退款流程，不能直接关闭");
    }
    int updated = repo.closePending(orderNo);
    return Map.of("orderNo", orderNo, "closed", updated > 0, "status",
        updated > 0 ? "closed" : order.status());
  }

  /* ───────── 退款 ───────── */

  @Transactional
  public Map<String, Object> refund(long userId, String orderNo, String reason) {
    PayRepo.PayOrder order = repo.find(userId, orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    if (!"paid".equals(order.status())) {
      throw new BizException("只有已支付订单可以退款");
    }
    BigDecimal balance = users.balanceOf(userId);
    if (balance.compareTo(order.creditUsd()) < 0) {
      throw new BizException("余额不足以撤回本次充值（已消费部分不支持退款），请联系客服");
    }

    PaymentProvider provider = providers.get(order.channel() == null ? "" : order.channel());
    PaymentProvider.RefundResult result = provider == null
        ? PaymentProvider.RefundResult.unsupported("通道不存在")
        : provider.refund(orderNo, order.amountCny(), reason);

    // 余额先扣回，再标记状态；通道失败则进入人工处理
    users.addBalance(userId, order.creditUsd().negate());
    BigDecimal after = users.balanceOf(userId);
    users.insertLedger(userId, "refund", order.creditUsd().negate(), after, orderNo,
        "退款：" + (reason == null ? "用户申请" : reason));

    String status = result.ok() ? "refunded" : "manual";
    repo.updateRefund(orderNo, status, order.amountCny(), reason);

    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("orderNo", orderNo);
    payload.put("refundStatus", status);
    payload.put("amountCny", order.amountCny());
    payload.put("balance", after);
    payload.put("message", result.message());
    return payload;
  }

  /* ───────── 定时任务支撑 ───────── */

  public java.util.Optional<PayRepo.PayOrder> findOrder(String orderNo) {
    return repo.find(orderNo);
  }

  public int closeExpired(int limit) {
    return repo.expiredPending(limit);
  }

  public List<PayRepo.PayOrder> pendingFor(long minutes, int limit) {
    return repo.pendingOlderThan(LocalDateTime.now().minus(Duration.ofMinutes(minutes)), limit);
  }

  /* ───────── 内部 ───────── */

  private Map<String, Object> orderPayload(PayRepo.PayOrder o, BigDecimal amountUsdt,
                                           String providerTradeNo) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("orderNo", o.orderNo());
    payload.put("packageId", o.packageId());
    payload.put("packageName", o.packageName());
    payload.put("amountCny", o.amountCny());
    payload.put("creditUsd", o.creditUsd());
    payload.put("amountUsdt", amountUsdt);
    payload.put("payMethod", o.payMethod());
    payload.put("channel", o.channel());
    payload.put("status", o.status());
    payload.put("tradeNo", o.tradeNo() == null ? providerTradeNo : o.tradeNo());
    payload.put("payUrl", o.payUrl());
    payload.put("qrContent", o.qrContent());
    payload.put("expiredAt", o.expiredAt());
    payload.put("refundStatus", o.refundStatus());
    payload.put("refundAmount", o.refundAmount());
    payload.put("refundReason", o.refundReason());
    payload.put("paidAt", o.paidAt());
    payload.put("createdAt", o.createdAt());

    if (o.expiredAt() != null && "pending".equals(o.status())) {
      payload.put("expiresIn", repo.remainingSeconds(o.orderNo()));
    } else {
      payload.put("expiresIn", 0);
    }
    return payload;
  }

  private static String trimSlash(String url) {
    String u = url == null ? "" : url.trim();
    return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
  }
}
