package com.token.api.auth;

import com.token.api.common.BizException;
import com.token.api.common.Crypto;
import com.token.api.model.Dtos.UserRow;
import com.token.api.repo.UserRepo;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

  private static final BigDecimal REFERRAL_BONUS = new BigDecimal("0.50");

  private final UserRepo users;
  private final PasswordEncoder encoder;
  private final JwtService jwt;

  public AuthService(UserRepo users, PasswordEncoder encoder, JwtService jwt) {
    this.users = users;
    this.encoder = encoder;
    this.jwt = jwt;
  }

  @Transactional
  public Map<String, Object> register(String email, String password, String nickname, String inviteCode) {
    String normalized = email.trim().toLowerCase();
    if (users.findByEmail(normalized).isPresent()) {
      throw new BizException("该邮箱已注册");
    }
    if (password == null || password.length() < 8) {
      throw new BizException("密码至少需要 8 个字符");
    }
    String display = (nickname == null || nickname.isBlank())
        ? normalized.substring(0, normalized.indexOf('@'))
        : nickname.trim();

    long inviterId = 0;
    if (inviteCode != null && !inviteCode.isBlank()) {
      inviterId = users.findByReferralCode(inviteCode.trim())
          .map(UserRow::id)
          .orElseThrow(() -> new BizException("邀请码不存在"));
    }

    long userId = users.insert(normalized, encoder.encode(password), display,
        Crypto.randomReferralCode(), inviterId);

    // 邀请奖励：双方各 $0.5，走账本而不是直接改余额
    if (inviterId > 0) {
      credit(inviterId, REFERRAL_BONUS, "邀请奖励：好友注册", "referral");
      credit(userId, REFERRAL_BONUS, "被邀请注册奖励", "referral");
    }

    return session(userId);
  }

  public Map<String, Object> login(String email, String password) {
    String normalized = email.trim().toLowerCase();
    UserRow user = users.findByEmail(normalized)
        .orElseThrow(() -> BizException.unauthorized("邮箱或密码不正确"));
    if (!"active".equals(user.status())) {
      throw BizException.forbidden("账号已被停用");
    }
    String hash = users.findPasswordHash(user.id()).orElse("");
    if (!encoder.matches(password, hash)) {
      throw BizException.unauthorized("邮箱或密码不正确");
    }
    return session(user.id());
  }

  public UserRow me(long userId) {
    return users.findById(userId)
        .orElseThrow(() -> BizException.unauthorized("登录已失效"));
  }

  @Transactional
  public void changePassword(long userId, String oldPassword, String newPassword) {
    String hash = users.findPasswordHash(userId).orElse("");
    if (!encoder.matches(oldPassword, hash)) {
      throw new BizException("当前密码不正确");
    }
    if (newPassword == null || newPassword.length() < 8) {
      throw new BizException("新密码至少需要 8 个字符");
    }
    users.updatePassword(userId, encoder.encode(newPassword));
  }

  public void updateNickname(long userId, String nickname) {
    if (nickname == null || nickname.isBlank() || nickname.length() > 30) {
      throw new BizException("昵称长度需在 1-30 个字符之间");
    }
    users.updateNickname(userId, nickname.trim());
  }

  private void credit(long userId, BigDecimal amount, String note, String type) {
    users.addBalance(userId, amount);
    BigDecimal after = users.balanceOf(userId);
    users.insertLedger(userId, type, amount, after, null, note);
  }

  /** 供 OAuth 等外部登录方式复用：签发本站 JWT 会话 */
  public Map<String, Object> sessionFor(long userId) {
    return session(userId);
  }

  private Map<String, Object> session(long userId) {
    UserRow user = me(userId);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("token", jwt.issue(user.id(), user.email(), user.role()));
    payload.put("expireHours", jwt.expireHours());
    payload.put("user", user);
    return payload;
  }
}
