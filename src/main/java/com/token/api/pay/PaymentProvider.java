package com.token.api.pay;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 支付通道抽象。新增通道只需实现本接口并注册为 Spring Bean，控制台与订单表都不用改。
 *
 * <p>约定：
 * <ul>
 *   <li>{@link #create} 只负责在通道侧下单并返回可展示的支付信息，不改变本地订单状态；</li>
 *   <li>上账只发生在 {@link PayService#settle} 内部，且由 orders.status 的 CAS 保证幂等；</li>
 *   <li>通道回调不可信：必须验签 + 校验金额，再走 settle。</li>
 * </ul>
 */
public interface PaymentProvider {

  /** 通道标识：mock / aggpay / usdt */
  String channel();

  /** 展示名 */
  String displayName();

  /** 是否已配置可用（前端据此决定是否可选） */
  boolean enabled();

  /** 通道说明，展示在下单页 */
  default String note() { return ""; }

  /**
   * 在通道侧下单。
   *
   * @param req 订单上下文
   * @return 支付信息（二维码内容 / 跳转链接 / 过期时间）
   */
  PayOrder create(PayContext req);

  /**
   * 主动查单。返回 null 表示通道不支持或查询失败，Service 会保持本地状态不变。
   */
  default RemoteOrder query(String orderNo) { return null; }

  /**
   * 校验并解析异步回调。
   *
   * @return 解析结果；{@code ok=false} 时 Service 只记日志、不上账
   */
  NotifyResult verifyNotify(Map<String, String> headers, Map<String, String> params, String body);

  /**
   * 原路退款。通道不支持时返回 unsupported，Service 标记为人工处理。
   */
  default RefundResult refund(String orderNo, BigDecimal amount, String reason) {
    return RefundResult.unsupported("通道不支持自动退款，请走后台人工处理");
  }

  /** 下单上下文 */
  record PayContext(
      String orderNo,
      String subject,
      BigDecimal amountCny,
      BigDecimal amountUsdt,
      String payType,
      String notifyUrl,
      String returnUrl) {}

  /** 通道侧下单结果 */
  record PayOrder(
      String channel,
      String payUrl,
      String qrContent,
      String tradeNo,
      LocalDateTime expiredAt) {}

  /** 通道侧订单状态 */
  record RemoteOrder(String orderNo, String tradeNo, boolean paid, BigDecimal amount) {}

  /** 回调解析结果 */
  record NotifyResult(
      boolean ok,
      String orderNo,
      String tradeNo,
      BigDecimal amount,
      String message) {
    public static NotifyResult fail(String message) {
      return new NotifyResult(false, null, null, null, message);
    }
  }

  /** 退款结果 */
  record RefundResult(boolean ok, boolean unsupported, String refundNo, String message) {
    public static RefundResult ok(String refundNo) {
      return new RefundResult(true, false, refundNo, "退款成功");
    }

    public static RefundResult fail(String message) {
      return new RefundResult(false, false, null, message);
    }

    public static RefundResult unsupported(String message) {
      return new RefundResult(false, true, null, message);
    }
  }
}
