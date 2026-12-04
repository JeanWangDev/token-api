package com.token.api.repo;

import com.token.api.model.Dtos.ChannelRow;
import com.token.api.model.Dtos.GroupRow;
import com.token.api.model.Dtos.ModelRow;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class CatalogRepo {

  private final JdbcTemplate jdbc;

  public CatalogRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  private static final RowMapper<GroupRow> GROUP_MAPPER = (rs, i) -> new GroupRow(
      rs.getLong("id"), rs.getString("name"), rs.getBigDecimal("ratio"),
      rs.getInt("concurrency"), rs.getString("description"));

  private static final RowMapper<ModelRow> MODEL_MAPPER = (rs, i) -> new ModelRow(
      rs.getLong("id"),
      rs.getString("name"),
      rs.getString("vendor"),
      rs.getLong("group_id"),
      rs.getString("group_name"),
      rs.getBigDecimal("ratio"),
      rs.getBigDecimal("input_price"),
      rs.getBigDecimal("output_price"),
      rs.getBigDecimal("cache_price"),
      rs.getInt("context_limit"),
      rs.getString("endpoints"),
      rs.getString("description"));

  private static final RowMapper<ChannelRow> CHANNEL_MAPPER = (rs, i) -> new ChannelRow(
      rs.getLong("id"), rs.getString("name"), rs.getString("type"), rs.getString("base_url"),
      rs.getString("region"), rs.getString("models"), rs.getInt("weight"),
      rs.getInt("priority"), rs.getString("status"));

  public List<GroupRow> listGroups() {
    return jdbc.query("SELECT * FROM model_groups WHERE status = 'active' ORDER BY id", GROUP_MAPPER);
  }

  public Optional<GroupRow> findGroup(long id) {
    return jdbc.query("SELECT * FROM model_groups WHERE id = ?", GROUP_MAPPER, id)
        .stream().findFirst();
  }

  public List<ModelRow> listModels(Long groupId) {
    String sql = """
        SELECT m.*, g.name AS group_name, g.ratio
        FROM model_catalog m JOIN model_groups g ON g.id = m.group_id
        WHERE m.enabled = 1
        """ + (groupId == null ? " ORDER BY m.vendor, m.name" : " AND m.group_id = ? ORDER BY m.name");
    return groupId == null
        ? jdbc.query(sql, MODEL_MAPPER)
        : jdbc.query(sql, MODEL_MAPPER, groupId);
  }

  public Optional<ModelRow> findModel(String name) {
    return jdbc.query("""
        SELECT m.*, g.name AS group_name, g.ratio
        FROM model_catalog m JOIN model_groups g ON g.id = m.group_id
        WHERE m.name = ? AND m.enabled = 1
        """, MODEL_MAPPER, name).stream().findFirst();
  }

  public List<ChannelRow> listActiveChannels() {
    return jdbc.query(
        "SELECT * FROM channels WHERE status = 'active' ORDER BY priority, id", CHANNEL_MAPPER);
  }

  public List<String> vendors() {
    return jdbc.queryForList(
        "SELECT DISTINCT vendor FROM model_catalog WHERE enabled = 1 ORDER BY vendor", String.class);
  }
}
