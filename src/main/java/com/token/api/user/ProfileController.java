package com.token.api.user;

import com.token.api.auth.AuthService;
import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import com.token.api.model.Dtos.LedgerRow;
import com.token.api.repo.UserRepo;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/profile")
public class ProfileController {

  private final AuthService authService;
  private final UserRepo users;

  public ProfileController(AuthService authService, UserRepo users) {
    this.authService = authService;
    this.users = users;
  }

  public record NicknameRequest(@NotBlank(message = "请输入昵称") String nickname) {}

  public record PasswordRequest(
      @NotBlank(message = "请输入当前密码") String oldPassword,
      @NotBlank(message = "请输入新密码") String newPassword) {}

  @PutMapping("/nickname")
  public ApiResponse<Void> nickname(@AuthenticationPrincipal LoginUser user,
                                    @Valid @RequestBody NicknameRequest req) {
    requireLogin(user);
    authService.updateNickname(user.id(), req.nickname());
    return ApiResponse.ok();
  }

  @PutMapping("/password")
  public ApiResponse<Void> password(@AuthenticationPrincipal LoginUser user,
                                    @Valid @RequestBody PasswordRequest req) {
    requireLogin(user);
    authService.changePassword(user.id(), req.oldPassword(), req.newPassword());
    return ApiResponse.ok();
  }

  @GetMapping("/ledger")
  public ApiResponse<Map<String, Object>> ledger(@AuthenticationPrincipal LoginUser user,
                                                 @RequestParam(defaultValue = "50") int limit) {
    requireLogin(user);
    List<LedgerRow> rows = users.listLedger(user.id(), Math.min(Math.max(limit, 1), 200));
    return ApiResponse.ok(Map.of("items", rows, "balance", users.balanceOf(user.id())));
  }

  private void requireLogin(LoginUser user) {
    if (user == null) {
      throw BizException.unauthorized("请先登录");
    }
  }
}
