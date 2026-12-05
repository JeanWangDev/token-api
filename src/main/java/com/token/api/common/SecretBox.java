package com.token.api.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 上游密钥的对称加解密（AES-256-GCM）。
 *
 * <p>设计约束：<b>密文进数据库，主密钥绝不进数据库</b>。主密钥取自环境变量
 * {@code TOKEN_SECRET_KEY}（缺省回落到 jwt secret），只用它派生出的 32 字节密钥加密；
 * 数据库备份单独泄露时，拿到的只是密文。
 *
 * <p>密文格式：{@code v1:<base64(iv)>:<base64(ciphertext||tag)>}，带版本号便于以后换算法。
 */
@Component
public class SecretBox {

  private static final String PREFIX = "v1:";
  private static final int IV_LEN = 12;
  private static final int TAG_BITS = 128;

  private final SecretKeySpec key;
  private final SecureRandom random = new SecureRandom();

  public SecretBox(
      @Value("${token.security.secret-key:${token.jwt.secret:token-dev-secret-change-me}}")
      String masterSecret) {
    try {
      // 主密钥长度不定（人写的字符串），统一 SHA-256 派生成 32 字节
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(masterSecret.getBytes(StandardCharsets.UTF_8));
      this.key = new SecretKeySpec(digest, "AES");
    } catch (Exception e) {
      throw new IllegalStateException("初始化密钥环境失败", e);
    }
  }

  public String encrypt(String plain) {
    if (plain == null || plain.isBlank()) {
      return null;
    }
    try {
      byte[] iv = new byte[IV_LEN];
      random.nextBytes(iv);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      byte[] enc = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
      return PREFIX + Base64.getEncoder().encodeToString(iv) + ":"
          + Base64.getEncoder().encodeToString(enc);
    } catch (Exception e) {
      throw new IllegalStateException("加密上游密钥失败", e);
    }
  }

  /** 解不开（换了主密钥 / 数据被改）时返回 null，让上层把渠道判为不可用，而不是抛 500。 */
  public String decrypt(String stored) {
    if (stored == null || stored.isBlank()) {
      return null;
    }
    if (!stored.startsWith(PREFIX)) {
      // 兼容历史明文（首次迁移前写入的值）
      return stored;
    }
    try {
      String[] parts = stored.substring(PREFIX.length()).split(":");
      if (parts.length != 2) {
        return null;
      }
      byte[] iv = Base64.getDecoder().decode(parts[0]);
      byte[] enc = Base64.getDecoder().decode(parts[1]);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      return new String(cipher.doFinal(enc), StandardCharsets.UTF_8);
    } catch (Exception e) {
      return null;
    }
  }

  /** 展示用掩码：sk-abcd****wxyz */
  public static String mask(String plain) {
    if (plain == null || plain.isBlank()) {
      return "";
    }
    String s = plain.trim();
    if (s.length() <= 12) {
      return s.substring(0, Math.min(4, s.length())) + "****";
    }
    return s.substring(0, 7) + "****" + s.substring(s.length() - 4);
  }
}
