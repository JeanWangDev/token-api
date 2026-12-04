package com.token.api.keys;

import com.token.api.common.BizException;
import com.token.api.common.Crypto;
import com.token.api.model.Dtos.GroupRow;
import com.token.api.model.Dtos.TokenRow;
import com.token.api.repo.CatalogRepo;
import com.token.api.repo.KeyRepo;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class KeyService {

  private final KeyRepo keys;
  private final CatalogRepo catalog;

  public KeyService(KeyRepo keys, CatalogRepo catalog) {
    this.keys = keys;
    this.catalog = catalog;
  }

  public List<TokenRow> list(long userId) {
    LocalDateTime todayStart = LocalDate.now().atStartOfDay();
    LocalDateTime monthStart = todayStart.minusDays(30);
    return keys.listByUser(userId, todayStart, monthStart);
  }

  @Transactional
  public Map<String, Object> create(long userId, String name, long groupId, BigDecimal quotaLimit,
                                    int concurrency, int expireDays, String customKey) {
    GroupRow group = catalog.findGroup(groupId)
        .orElseThrow(() -> new BizException("分组不存在"));

    String raw = (customKey == null || customKey.isBlank()) ? Crypto.newApiKey() : customKey.trim();
    if (raw.length() < 16) {
      throw new BizException("自定义密钥至少 16 个字符");
    }
    if (keys.findContextByHash(Crypto.sha256Hex(raw)).isPresent()) {
      throw new BizException("该密钥已存在");
    }
    String display = (name == null || name.isBlank()) ? "默认密钥" : name.trim();
    LocalDateTime expiresAt = expireDays > 0 ? LocalDateTime.now().plusDays(expireDays) : null;
    BigDecimal quota = quotaLimit == null ? BigDecimal.ZERO : quotaLimit.max(BigDecimal.ZERO);
    int limit = concurrency > 0 ? concurrency : group.concurrency();

    long id = keys.insert(userId, display, Crypto.sha256Hex(raw), Crypto.prefixOf(raw),
        groupId, quota, limit, expiresAt);

    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("id", id);
    payload.put("key", raw);              // 仅此一次返回明文
    payload.put("prefix", Crypto.prefixOf(raw));
    payload.put("groupId", groupId);
    payload.put("groupName", group.name());
    payload.put("quotaLimit", quota);
    payload.put("concurrency", limit);
    payload.put("expiresAt", expiresAt);
    return payload;
  }

  public void updateStatus(long userId, long id, String status) {
    if (!"active".equals(status) && !"disabled".equals(status)) {
      throw new BizException("状态只能是 active 或 disabled");
    }
    if (keys.updateStatus(userId, id, status) == 0) {
      throw BizException.notFound("密钥不存在");
    }
  }

  public void updateGroup(long userId, long id, long groupId) {
    catalog.findGroup(groupId).orElseThrow(() -> new BizException("分组不存在"));
    if (keys.updateGroup(userId, id, groupId) == 0) {
      throw BizException.notFound("密钥不存在");
    }
  }

  public void delete(long userId, long id) {
    if (keys.delete(userId, id) == 0) {
      throw BizException.notFound("密钥不存在");
    }
  }
}
