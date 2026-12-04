package com.token.api.pay;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 对账与兜底任务：
 * <ol>
 *   <li>关掉过期未支付的订单，避免脏 pending 堆积；</li>
 *   <li>对「下单 2 分钟仍未支付」的订单主动查单——回调丢包是聚合支付的常态，
 *       不能让用户付了钱却等不到余额。</li>
 * </ol>
 * 单实例部署直接跑；多实例部署请改用分布式锁或只在一台上开启（TOKEN_PAY_RECONCILE_ENABLED）。
 */
@Component
public class PayReconcileJob {

  private static final Logger log = LoggerFactory.getLogger(PayReconcileJob.class);

  private final PayService payService;

  public PayReconcileJob(PayService payService) {
    this.payService = payService;
  }

  @Scheduled(initialDelay = 30_000, fixedDelay = 60_000)
  public void run() {
    try {
      int closed = payService.closeExpired(200);
      if (closed > 0) {
        log.info("关闭过期订单 {} 笔", closed);
      }

      List<PayRepo.PayOrder> pending = payService.pendingFor(2, 30);
      for (PayRepo.PayOrder order : pending) {
        if (order.channel() == null || "mock".equals(order.channel())) {
          continue;
        }
        try {
          payService.syncFromChannel(order);
        } catch (RuntimeException e) {
          log.debug("查单跳过 order={} err={}", order.orderNo(), e.getMessage());
        }
      }
    } catch (RuntimeException e) {
      log.warn("对账任务异常: {}", e.getMessage());
    }
  }
}
