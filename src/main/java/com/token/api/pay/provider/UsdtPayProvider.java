package com.token.api.pay.provider;

import com.token.api.pay.PayProperties;
import com.token.api.pay.PaymentProvider;
import java.time.LocalDateTime;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * USDT 收款：给出收款地址 + 应付金额，用户转账后提交交易哈希进入人工核销队列。
 *
 * <p>为什么不做自动核销：链上确认需要节点 / 浏览器 API 与风控规则（金额尾差、重复哈希、多笔合并），
 * 一旦判断错就是资金损失。这里做成「用户提交 txHash → 管理员一键确认 → 走同一套 settle 上账」，
 * 后续接 TronGrid / Etherscan Webhook 时只需在 Service 里调用同一个 settle，不必改表结构。
 */
@Component
public class UsdtPayProvider implements PaymentProvider {

  private final PayProperties props;

  public UsdtPayProvider(PayProperties props) {
    this.props = props;
  }

  @Override
  public String channel() {
    return "usdt";
  }

  @Override
  public String displayName() {
    return "USDT";
  }

  @Override
  public String note() {
    return "链上转账，提交交易哈希后人工/自动核销，通常 10 分钟内到账";
  }

  @Override
  public boolean enabled() {
    return props.getUsdt().configured();
  }

  @Override
  public PayOrder create(PayContext ctx) {
    PayProperties.Usdt cfg = props.getUsdt();
    if (!cfg.configured()) {
      throw new IllegalStateException("USDT 通道未配置：请设置 TOKEN_PAY_USDT_ADDRESS");
    }
    String address = cfg.getAddress().trim();
    String network = cfg.getNetwork();
    String uri = "tron".equalsIgnoreCase(network)
        ? "tron:" + address + "?amount=" + ctx.amountUsdt().toPlainString()
        : address;
    return new PayOrder(channel(), null, uri, null,
        LocalDateTime.now().plusMinutes(props.getOrderTtlMinutes()));
  }

  @Override
  public NotifyResult verifyNotify(Map<String, String> headers, Map<String, String> params, String body) {
    return NotifyResult.fail("USDT 通道走人工核销，不接收异步回调");
  }
}
