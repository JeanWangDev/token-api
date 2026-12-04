package com.token.api.keys;

import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import com.token.api.model.Dtos.TokenRow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/keys")
public class KeyController {

  private final KeyService keyService;

  public KeyController(KeyService keyService) {
    this.keyService = keyService;
  }

  public record CreateRequest(
      @NotBlank(message = "请输入密钥名称") String name,
      Long groupId,
      BigDecimal quotaLimit,
      Integer concurrency,
      Integer expireDays,
      String customKey) {}

  public record StatusRequest(@NotBlank(message = "缺少状态") String status) {}

  public record GroupRequest(Long groupId) {}

  @GetMapping
  public ApiResponse<Map<String, Object>> list(@AuthenticationPrincipal LoginUser user) {
    List<TokenRow> rows = keyService.list(require(user).id());
    return ApiResponse.ok(Map.of("items", rows));
  }

  @PostMapping
  public ApiResponse<Map<String, Object>> create(@AuthenticationPrincipal LoginUser user,
                                                 @Valid @RequestBody CreateRequest req) {
    long userId = require(user).id();
    long groupId = req.groupId() == null ? 1L : req.groupId();
    int expireDays = req.expireDays() == null ? 90 : req.expireDays();
    int concurrency = req.concurrency() == null ? 0 : req.concurrency();
    return ApiResponse.ok(keyService.create(userId, req.name(), groupId, req.quotaLimit(),
        concurrency, expireDays, req.customKey()));
  }

  @PutMapping("/{id}/status")
  public ApiResponse<Void> status(@AuthenticationPrincipal LoginUser user, @PathVariable long id,
                                  @Valid @RequestBody StatusRequest req) {
    keyService.updateStatus(require(user).id(), id, req.status());
    return ApiResponse.ok();
  }

  @PutMapping("/{id}/group")
  public ApiResponse<Void> group(@AuthenticationPrincipal LoginUser user, @PathVariable long id,
                                 @RequestBody GroupRequest req) {
    if (req.groupId() == null) {
      throw new BizException("请选择分组");
    }
    keyService.updateGroup(require(user).id(), id, req.groupId());
    return ApiResponse.ok();
  }

  @DeleteMapping("/{id}")
  public ApiResponse<Void> delete(@AuthenticationPrincipal LoginUser user, @PathVariable long id) {
    keyService.delete(require(user).id(), id);
    return ApiResponse.ok();
  }

  private LoginUser require(LoginUser user) {
    if (user == null) {
      throw BizException.unauthorized("请先登录");
    }
    return user;
  }
}
