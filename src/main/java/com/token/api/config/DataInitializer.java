package com.token.api.config;

import com.token.api.common.Crypto;
import java.math.BigDecimal;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 首次启动的数据初始化。已存在数据时直接跳过，可安全地在生产多次启动。
 */
@Component
public class DataInitializer implements CommandLineRunner {

  private static final Logger log = LoggerFactory.getLogger(DataInitializer.class);

  private final JdbcTemplate jdbc;
  private final PasswordEncoder encoder;

  public DataInitializer(JdbcTemplate jdbc, PasswordEncoder encoder) {
    this.jdbc = jdbc;
    this.encoder = encoder;
  }

  @Override
  public void run(String... args) {
    Long count = jdbc.queryForObject("SELECT COUNT(*) FROM users", Long.class);
    if (count != null && count > 0) {
      return;
    }
    log.info("初始化演示数据…");

    jdbc.update("INSERT INTO model_groups (id, name, ratio, description, concurrency) VALUES (1,'官方直转',1.8000,'官方渠道，稳定性最高',10)");
    jdbc.update("INSERT INTO model_groups (id, name, ratio, description, concurrency) VALUES (2,'特价渠道',1.6000,'云厂商渠道，价格更低',20)");
    jdbc.update("INSERT INTO model_groups (id, name, ratio, description, concurrency) VALUES (3,'国产模型',1.0000,'国产模型专用通道，走量款',10)");

    seedModels();

    String[][] packages = {
        {"20 美元额度 · 首充专享", "18", "20", "首充"},
        {"50 美元额度", "50", "50", ""},
        {"100 美元额度", "100", "100", "热门"},
        {"200 美元额度", "200", "200", ""},
        {"500 美元额度", "500", "500", ""},
        {"1000 美元额度", "1000", "1000", ""},
        {"2000 美元额度", "2000", "2000", ""},
    };
    int sort = 1;
    for (String[] pkg : packages) {
      jdbc.update("""
          INSERT INTO recharge_packages (name, price_cny, credit_usd, tag, sort_no, enabled)
          VALUES (?, ?, ?, ?, ?, 1)
          """, pkg[0], new BigDecimal(pkg[1]), new BigDecimal(pkg[2]),
          pkg[3].isBlank() ? null : pkg[3], sort++);
    }

    jdbc.update("""
        INSERT INTO redeem_codes (code, credit_usd, concurrency, status, expires_at)
        VALUES ('WELCOME-1USD', 1.00, 0, 'unused', NULL)
        """);
    jdbc.update("""
        INSERT INTO redeem_codes (code, credit_usd, concurrency, status, expires_at)
        VALUES ('CONCURRENCY-5', 0.00, 5, 'unused', NULL)
        """);

    seedUser("demo@token.local", "demo123456", "Demo", "DEMO2026", new BigDecimal("1.00"), "sk-demo-0000000000000000000000000000");
    seedUser("admin@token.local", "admin123456", "Admin", "ADMIN2026", new BigDecimal("100.00"), null);

    jdbc.update("""
        INSERT INTO channels (name, type, base_url, region, models, weight, priority, status, health_score)
        VALUES ('Bedrock 东京', 'bedrock', 'https://bedrock-runtime.ap-northeast-1.amazonaws.com',
                'ap-northeast-1', 'claude-sonnet-4-5,claude-haiku-4-5', 100, 1, 'active', 98.5)
        """);
    jdbc.update("""
        INSERT INTO channels (name, type, base_url, region, models, weight, priority, status, health_score)
        VALUES ('OpenAI 官方', 'openai', 'https://api.openai.com', 'global',
                'gpt-4o-mini,gpt-4o', 100, 1, 'active', 99.2)
        """);
    jdbc.update("""
        INSERT INTO channels (name, type, base_url, region, models, weight, priority, status, health_score)
        VALUES ('DeepSeek 官方', 'openai', 'https://api.deepseek.com', 'cn',
                'deepseek-flash,deepseek-v4-pro', 80, 2, 'active', 99.9)
        """);
    jdbc.update("""
        INSERT INTO channels (name, type, base_url, region, models, weight, priority, status, health_score)
        VALUES ('阿里百炼', 'openai', 'https://ws-qvovx01pwjo151ij.cn-beijing.maas.aliyuncs.com', 'cn-beijing',
                'qwen4-max,qwen3.8-max,qwen3.8-flash', 80, 2, 'active', 99.9)
        """);

    log.info("演示数据初始化完成：demo@token.local / demo123456，密钥 sk-demo-0000000000000000000000000000");
  }

  private void seedUser(String email, String password, String nickname, String referralCode,
                        BigDecimal balance, String apiKey) {
    jdbc.update("""
        INSERT INTO users (email, password_hash, nickname, role, referral_code, balance, concurrency)
        VALUES (?, ?, ?, ?, ?, ?, 20)
        """, email, encoder.encode(password), nickname,
        email.startsWith("admin") ? "admin" : "user", referralCode, balance);
    Long userId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);

    if (apiKey != null) {
      jdbc.update("""
          INSERT INTO api_tokens (user_id, name, key_hash, key_prefix, group_id, quota_limit,
            concurrency, expires_at, status)
          VALUES (?, '默认密钥', ?, ?, 1, 0, 10, NULL, 'active')
          """, userId, Crypto.sha256Hex(apiKey), Crypto.prefixOf(apiKey));
    }
  }

  private void seedModels() {
    record M(String name, String vendor, int group, double in, double out, double cache,
             int ctx, String endpoints, String desc, boolean enabled) {}
    // enabled=false 的模型在广场里标「即将上线」，点进去也不会给客户 502
    List<M> models = List.of(
        // ── 已接通上游：DeepSeek 官方（美元计价，取厂商高峰价 ×1.45 后落库，分组倍率=1）──
        new M("deepseek-flash", "DeepSeek", 3, 0.435, 1.74, 0.0087, 1048576, "openai,anthropic", "V4.1 轻量版，1M 上下文，支持图片", true),
        new M("deepseek-v4-pro", "DeepSeek", 3, 1.914, 5.742, 0.0638, 1048576, "openai,anthropic", "V4 Pro，复杂推理与长任务", true),
        new M("deepseek-chat", "DeepSeek", 3, 0.435, 1.74, 0.0087, 1048576, "openai,anthropic", "兼容别名，实际路由到 deepseek-flash", true),
        new M("deepseek-reasoner", "DeepSeek", 3, 1.914, 5.742, 0.0638, 1048576, "openai,anthropic", "兼容别名，实际路由到 deepseek-v4-pro", true),
        // ── 已接通上游：阿里百炼（人民币官方价 ÷7.1 折美元，再 ×1.45）──
        new M("qwen4-max", "Alibaba", 3, 2.042325, 6.12683, 0.10208, 1048576, "openai,anthropic", "通义旗舰，复杂推理与编程", true),
        new M("qwen3.8-max", "Alibaba", 3, 2.450645, 7.35208, 0.24505, 262144, "openai,anthropic", "通义 3.8 旗舰", true),
        new M("qwen3.8-flash", "Alibaba", 3, 0.163415, 0.551435, 0.020445, 1048576, "openai,anthropic", "快速低成本，适合高并发与批量", true),
        // ── 未接通上游：先上架占位，enabled=false ──
        new M("claude-sonnet-4-5", "Anthropic", 1, 3, 15, 0.3, 200000, "anthropic,openai", "均衡能力与成本，主力对话模型", false),
        new M("claude-haiku-4-5", "Anthropic", 1, 0.8, 4, 0.08, 200000, "anthropic,openai", "低延迟轻量模型", false),
        new M("claude-opus-4-5", "Anthropic", 1, 15, 75, 1.5, 200000, "anthropic,openai", "复杂推理与长任务", false),
        new M("gpt-4o", "OpenAI", 1, 2.5, 10, 1.25, 128000, "openai", "多模态通用模型", false),
        new M("gpt-4o-mini", "OpenAI", 1, 0.15, 0.6, 0.075, 128000, "openai", "高性价比小模型", false),
        new M("o4-mini", "OpenAI", 1, 1.1, 4.4, 0.275, 200000, "openai,openai-response", "推理模型，适合数学与代码", false),
        new M("gemini-2.5-pro", "Google", 2, 1.25, 10, 0.31, 1000000, "openai", "超长上下文理解", false),
        new M("gemini-2.5-flash", "Google", 2, 0.3, 2.5, 0.075, 1000000, "openai", "高速轻量，适合批处理", false),
        new M("kimi-k3.1-pro", "Moonshot", 3, 0.6, 2.4, 0.15, 256000, "openai", "长文本处理能力强", false));

    for (M m : models) {
      jdbc.update("""
          INSERT INTO model_catalog (name, vendor, group_id, input_price, output_price, cache_price,
            context_limit, endpoints, description, enabled)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """, m.name(), m.vendor(), m.group(), BigDecimal.valueOf(m.in()),
          BigDecimal.valueOf(m.out()), BigDecimal.valueOf(m.cache()), m.ctx(), m.endpoints(),
          m.desc(), m.enabled() ? 1 : 0);
    }
  }
}
