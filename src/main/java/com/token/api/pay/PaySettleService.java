package com.token.api.pay;

import com.token.api.common.BizException;
import com.token.api.repo.UserRepo;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 上账的唯一入口。被「异步回调 / 主动查单 / 管理员确认」三处复用，
 * 幂等由 orders.status 的条件更新保证：同一订单并发回调只会成功一次。
 */
@Service
public class PaySettleService {

  private static final Logger log = LoggerFactory.getLogger(PaySettleService.class);

  private final PayRepo repo;
  private final UserRepo users;

  public PaySettleService(PayRepo repo, UserRepo users) {
    this.repo = repo;
    this.users = users;
  }

  /**
   * @param channelAmount 通道回报金额（元）。为 null 时跳过核对；与本地金额偏差超过 0.01 元视为异常
   * @return 1 表示本次真的上账，0 表示幂等重复
   */
  @Transactional
  public int settle(String orderNo, String tradeNo, BigDecimal channelAmount, String source) {
    PayRepo.PayOrder order = repo.find(orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));

    if ("paid".equals(order.status())) {
      return 0;
    }
    if (!"pending".equals(order.status()) && !"reviewing".equals(order.status())) {
      throw new BizException("订单状态不可上账：" + order.status());
    }

    if (channelAmount != null) {
      BigDecimal expected = order.amountCny();
      if (channelAmount.subtract(expected).abs().compareTo(new BigDecimal("0.01")) > 0) {
        log.error("支付金额不一致 order={} expect={} actual={} source={}",
            orderNo, expected, channelAmount, source);
        throw new BizException("支付金额与订单不一致，已拒绝上账");
      }
    }

    int updated = repo.markPaid(orderNo, tradeNo);
    if (updated == 0) {
      return 0;
    }

    users.addBalance(order.userId(), order.creditUsd());
    BigDecimal after = users.balanceOf(order.userId());
    users.insertLedger(order.userId(), "recharge", order.creditUsd(), after, orderNo,
        "充值 " + order.packageName() + "（" + source + "）");

    log.info("上账成功 order={} user={} credit={} source={}", orderNo, order.userId(),
        order.creditUsd().setScale(2, RoundingMode.HALF_UP), source);
    return 1;
  }

  public Optional<PayRepo.PayOrder> find(String orderNo) {
    return repo.find(orderNo);
  }
}
