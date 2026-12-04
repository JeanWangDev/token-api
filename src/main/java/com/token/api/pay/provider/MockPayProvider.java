package com.token.api.pay.provider;

import com.token.api.pay.PayProperties;
import com.token.api.pay.PaymentProvider;
import java.time.LocalDateTime;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 本地联调通道：不需要任何商户资质，下单后由前端「模拟支付」按钮触发上账。
 * 只有默认通道配成 mock 时才对外可选，生产环境请把 TOKEN_PAY_CHANNEL 改成 aggpay。
 */
@Component
public class MockPayProvider implements PaymentProvider {

  private final PayProperties props;

  public MockPayProvider(PayProperties props) {
    this.props = props;
  }

  @Override
  public String channel() {
    return "mock";
  }

  @Override
  public String displayName() {
    return "模拟支付（联调）";
  }

  @Override
  public String note() {
    return "仅用于本地联调：点击「模拟支付成功」即按真实链路走回调、上账、记账本";
  }

  @Override
  public boolean enabled() {
    return "mock".equalsIgnoreCase(props.getChannel());
  }

  @Override
  public PayOrder create(PayContext ctx) {
    String notifyBase = props.getNotifyBase();
    return new PayOrder(
        channel(),
        notifyBase + "/api/pay/mock/checkout?orderNo=" + ctx.orderNo(),
        "mockpay://" + ctx.orderNo() + "?amount=" + ctx.amountCny(),
        "MOCK-" + ctx.orderNo(),
        LocalDateTime.now().plusMinutes(props.getOrderTtlMinutes()));
  }

  @Override
  public NotifyResult verifyNotify(Map<String, String> headers, Map<String, String> params, String body) {
    return NotifyResult.fail("mock 通道不使用异步回调");
  }
}
