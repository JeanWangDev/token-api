package com.token.api.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

public final class Crypto {

  private static final String ALPHABET =
      "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
  private static final SecureRandom RANDOM = new SecureRandom();

  private Crypto() {}

  public static String sha256Hex(String raw) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder(64);
      for (byte b : digest) {
        sb.append(String.format("%02x", b));
      }
      return sb.toString();
    } catch (Exception e) {
      throw new IllegalStateException("sha256 不可用", e);
    }
  }

  /** 生成客户密钥明文，只在创建时返回一次 */
  public static String newApiKey() {
    StringBuilder sb = new StringBuilder("sk-");
    for (int i = 0; i < 44; i++) {
      sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
    }
    return sb.toString();
  }

  public static String prefixOf(String key) {
    // sk-abcd...wxyz 的展示形态，库里只留前缀
    return key.length() <= 12 ? key : key.substring(0, 10);
  }

  public static String randomReferralCode() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 8; i++) {
      sb.append(Character.toUpperCase(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length()))));
    }
    return sb.toString();
  }

  public static String randomOrderNo() {
    StringBuilder sb = new StringBuilder("T");
    sb.append(System.currentTimeMillis());
    for (int i = 0; i < 4; i++) {
      sb.append(RANDOM.nextInt(10));
    }
    return sb.toString();
  }
}
