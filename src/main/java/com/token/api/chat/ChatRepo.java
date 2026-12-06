package com.token.api.chat;

import com.token.api.common.BizException;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/** 对话会话与消息的读写。 */
@Repository
public class ChatRepo {

  private final JdbcTemplate jdbc;

  public ChatRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Conversation(long id, long userId, String title, String model, int messageCount,
                             BigDecimal totalCost, LocalDateTime createdAt, LocalDateTime updatedAt) {}

  public record Message(long id, long conversationId, String role, String content, String model,
                        int inputTokens, int outputTokens, BigDecimal cost, String status,
                        LocalDateTime createdAt) {}

  private static final RowMapper<Conversation> CONV = (rs, i) -> new Conversation(
      rs.getLong("id"), rs.getLong("user_id"), rs.getString("title"), rs.getString("model"),
      rs.getInt("message_count"), rs.getBigDecimal("total_cost"),
      rs.getTimestamp("created_at").toLocalDateTime(),
      rs.getTimestamp("updated_at").toLocalDateTime());

  private static final RowMapper<Message> MSG = (rs, i) -> new Message(
      rs.getLong("id"), rs.getLong("conversation_id"), rs.getString("role"),
      rs.getString("content"), rs.getString("model"), rs.getInt("input_tokens"),
      rs.getInt("output_tokens"), rs.getBigDecimal("cost"), rs.getString("status"),
      rs.getTimestamp("created_at").toLocalDateTime());

  public List<Conversation> list(long userId, int limit) {
    return jdbc.query("""
        SELECT * FROM chat_conversations WHERE user_id = ? ORDER BY updated_at DESC LIMIT ?
        """, CONV, userId, limit);
  }

  public Optional<Conversation> find(long userId, long id) {
    return jdbc.query("SELECT * FROM chat_conversations WHERE id = ? AND user_id = ?",
        CONV, id, userId).stream().findFirst();
  }

  public long create(long userId, String title, String model) {
    KeyHolder keys = new GeneratedKeyHolder();
    jdbc.update(con -> {
      PreparedStatement ps = con.prepareStatement("""
          INSERT INTO chat_conversations (user_id, title, model) VALUES (?, ?, ?)
          """, Statement.RETURN_GENERATED_KEYS);
      ps.setLong(1, userId);
      ps.setString(2, title);
      ps.setString(3, model);
      return ps;
    }, keys);
    return keys.getKey() == null ? 0 : keys.getKey().longValue();
  }

  public int rename(long userId, long id, String title) {
    return jdbc.update("""
        UPDATE chat_conversations SET title = ?, updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND user_id = ?
        """, title, id, userId);
  }

  public int delete(long userId, long id) {
    jdbc.update("DELETE FROM chat_messages WHERE conversation_id = ?", id);
    return jdbc.update("DELETE FROM chat_conversations WHERE id = ? AND user_id = ?", id, userId);
  }

  public List<Message> messages(long conversationId) {
    return jdbc.query("SELECT * FROM chat_messages WHERE conversation_id = ? ORDER BY id",
        MSG, conversationId);
  }

  public void addMessage(long conversationId, String role, String content, String model,
                         int inputTokens, int outputTokens, BigDecimal cost, String status) {
    jdbc.update("""
        INSERT INTO chat_messages
          (conversation_id, role, content, model, input_tokens, output_tokens, cost, status)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """, conversationId, role, content, model, inputTokens, outputTokens, cost, status);
  }

  /** 消息落库后更新会话统计：条数、累计花费、最后活跃时间、最近使用的模型 */
  public void touch(long conversationId, String model, BigDecimal cost, boolean userTurn) {
    jdbc.update("""
        UPDATE chat_conversations
        SET message_count = message_count + 1,
            total_cost = total_cost + ?,
            model = ?,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """, cost, model, conversationId);
    if (userTurn) {
      // nothing extra: 首条用户消息后由 service 单独改写标题
    }
  }

  public void updateTitle(long conversationId, String title) {
    jdbc.update("UPDATE chat_conversations SET title = ? WHERE id = ?", title, conversationId);
  }

  public Optional<Long> firstTokenId(long userId) {
    List<Long> ids = jdbc.queryForList(
        "SELECT id FROM api_tokens WHERE user_id = ? AND status = 'active' ORDER BY id LIMIT 1",
        Long.class, userId);
    return ids.stream().findFirst();
  }

  public record Price(BigDecimal input, BigDecimal output, BigDecimal ratio) {}

  public Optional<Price> modelPrice(String name) {
    return jdbc.query("""
        SELECT m.input_price, m.output_price, g.ratio
        FROM model_catalog m JOIN model_groups g ON g.id = m.group_id
        WHERE m.name = ? AND m.enabled = 1
        """, (rs, i) -> new Price(rs.getBigDecimal("input_price"),
        rs.getBigDecimal("output_price"), rs.getBigDecimal("ratio")), name).stream().findFirst();
  }

  public void requireOwn(long userId, long id) {
    Integer n = jdbc.queryForObject(
        "SELECT COUNT(*) FROM chat_conversations WHERE id = ? AND user_id = ?",
        Integer.class, id, userId);
    if (n == null || n == 0) {
      throw BizException.notFound("会话不存在");
    }
  }
}
