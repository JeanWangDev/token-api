package com.token.api.auth;

import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import com.token.api.model.Dtos.UserRow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

  private final AuthService authService;

  public AuthController(AuthService authService) {
    this.authService = authService;
  }

  public record RegisterRequest(
      @Email(message = "邮箱格式不正确") @NotBlank(message = "请输入邮箱") String email,
      @NotBlank(message = "请输入密码") String password,
      String nickname,
      String inviteCode) {}

  public record LoginRequest(
      @Email(message = "邮箱格式不正确") @NotBlank(message = "请输入邮箱") String email,
      @NotBlank(message = "请输入密码") String password) {}

  @PostMapping("/register")
  public ApiResponse<Map<String, Object>> register(@Valid @RequestBody RegisterRequest req) {
    return ApiResponse.ok(authService.register(req.email(), req.password(), req.nickname(), req.inviteCode()));
  }

  @PostMapping("/login")
  public ApiResponse<Map<String, Object>> login(@Valid @RequestBody LoginRequest req) {
    return ApiResponse.ok(authService.login(req.email(), req.password()));
  }

  @GetMapping("/me")
  public ApiResponse<Map<String, Object>> me(@AuthenticationPrincipal LoginUser user) {
    if (user == null) {
      throw BizException.unauthorized("请先登录");
    }
    UserRow row = authService.me(user.id());
    return ApiResponse.ok(Map.of("user", row));
  }
}
