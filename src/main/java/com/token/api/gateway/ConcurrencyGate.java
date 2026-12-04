package com.token.api.gateway;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 单实例并发闸门。
 * 多实例部署时替换为 Redis 原子计数（INCR/DECR + TTL），接口保持不变。
 */
@Component
public class ConcurrencyGate {

  private final ConcurrentHashMap<Long, AtomicInteger> counters = new ConcurrentHashMap<>();

  public boolean tryAcquire(long tokenId, int limit) {
    if (limit <= 0) {
      return true;
    }
    AtomicInteger counter = counters.computeIfAbsent(tokenId, k -> new AtomicInteger());
    int now = counter.incrementAndGet();
    if (now > limit) {
      counter.decrementAndGet();
      return false;
    }
    return true;
  }

  public void release(long tokenId, int limit) {
    if (limit <= 0) {
      return;
    }
    AtomicInteger counter = counters.get(tokenId);
    if (counter != null) {
      counter.updateAndGet(v -> Math.max(0, v - 1));
    }
  }

  public int current(long tokenId) {
    AtomicInteger counter = counters.get(tokenId);
    return counter == null ? 0 : counter.get();
  }

  /** 清理长期为零的计数器，避免 map 无限增长 */
  @Scheduled(fixedDelay = 600_000)
  public void evictIdle() {
    counters.entrySet().removeIf(e -> e.getValue().get() <= 0);
  }
}
