package com.token.api.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 全站数据载体集合。字段与 SQL 列一一对应，避免实体层与 DTO 层来回转换。
 */
public final class Dtos {

  private Dtos() {}

  public record UserRow(
      Long id, String email, String nickname, String role, String status,
      BigDecimal balance, Integer concurrency, String referralCode, LocalDateTime createdAt) {}

  public record GroupRow(Long id, String name, BigDecimal ratio, Integer concurrency, String description) {}

  public record TokenRow(
      Long id, Long userId, String name, String keyPrefix, Long groupId, String groupName,
      BigDecimal ratio, BigDecimal quotaLimit, BigDecimal quotaUsed, Integer concurrency,
      LocalDateTime expiresAt, String status, LocalDateTime createdAt,
      BigDecimal todayCost, BigDecimal monthCost) {}

  public record ModelRow(
      Long id, String name, String vendor, Long groupId, String groupName, BigDecimal ratio,
      BigDecimal inputPrice, BigDecimal outputPrice, BigDecimal cachePrice,
      Integer contextLimit, String endpoints, String description) {}

  public record ChannelRow(
      Long id, String name, String type, String baseUrl, String region, String models,
      Integer weight, Integer priority, String status) {}

  public record PackageRow(
      Long id, String name, BigDecimal priceCny, BigDecimal creditUsd, String tag) {}

  public record OrderRow(
      Long id, String orderNo, String packageName, BigDecimal amountCny, BigDecimal creditUsd,
      String payMethod, String status, String tradeNo, LocalDateTime paidAt, LocalDateTime createdAt) {}

  public record LedgerRow(
      Long id, String type, BigDecimal amount, BigDecimal balanceAfter, String note,
      LocalDateTime createdAt) {}

  public record LogRow(
      Long id, String requestId, String model, String endpoint, Integer inputTokens,
      Integer outputTokens, Integer cachedTokens, BigDecimal cost, BigDecimal standardCost,
      Integer latencyMs, Integer ttfbMs, String status, String errorCode, String ip,
      Boolean estimated, LocalDateTime createdAt) {}

  public record Stats(
      long requests, long inputTokens, long outputTokens, long cachedTokens,
      BigDecimal cost, BigDecimal standardCost, long avgLatencyMs) {}

  public record ModelUsage(String model, long requests, long tokens, BigDecimal cost) {}

  /** 网关鉴权后的上下文 */
  public record KeyContext(
      Long tokenId, Long userId, String tokenName, Long groupId, String groupName,
      BigDecimal ratio, BigDecimal quotaLimit, BigDecimal quotaUsed,
      BigDecimal balance, Integer concurrency, LocalDateTime expiresAt) {}
}
