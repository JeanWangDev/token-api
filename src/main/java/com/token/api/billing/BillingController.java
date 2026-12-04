package com.token.api.billing;

import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import com.token.api.model.Dtos.OrderRow;
import com.token.api.model.Dtos.PackageRow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/billing")
public class BillingController {

  private final BillingService billingService;

  public BillingController(BillingService billingService) {
    this.billingService = billingService;
  }

  public record CreateOrderRequest(Long packageId, String payMethod) {}

  public record RedeemRequest(@NotBlank(message = "请输入兑换码") String code) {}

  @GetMapping("/packages")
  public ApiResponse<Map<String, Object>> packages() {
    List<PackageRow> rows = billingService.packages();
    return ApiResponse.ok(Map.of("items", rows));
  }

  @PostMapping("/orders")
  public ApiResponse<Map<String, Object>> createOrder(@AuthenticationPrincipal LoginUser user,
                                                      @RequestBody CreateOrderRequest req) {
    if (req.packageId() == null) {
      throw new BizException("请选择套餐");
    }
    return ApiResponse.ok(
        billingService.createOrder(require(user).id(), req.packageId(), req.payMethod()));
  }

  @GetMapping("/orders")
  public ApiResponse<Map<String, Object>> orders(@AuthenticationPrincipal LoginUser user) {
    List<OrderRow> rows = billingService.orders(require(user).id());
    return ApiResponse.ok(Map.of("items", rows));
  }

  /** 模拟支付。真实环境由支付渠道回调触发，前端不应直接调用。 */
  @PostMapping("/orders/{orderNo}/pay")
  public ApiResponse<Map<String, Object>> pay(@AuthenticationPrincipal LoginUser user,
                                              @PathVariable String orderNo) {
    return ApiResponse.ok(billingService.confirmPaid(require(user).id(), orderNo, null));
  }

  @PostMapping("/redeem")
  public ApiResponse<Map<String, Object>> redeem(@AuthenticationPrincipal LoginUser user,
                                                 @Valid @RequestBody RedeemRequest req) {
    return ApiResponse.ok(billingService.redeem(require(user).id(), req.code()));
  }

  @GetMapping("/referral")
  public ApiResponse<Map<String, Object>> referral(@AuthenticationPrincipal LoginUser user) {
    return ApiResponse.ok(billingService.referral(require(user).id()));
  }

  private LoginUser require(LoginUser user) {
    if (user == null) {
      throw BizException.unauthorized("请先登录");
    }
    return user;
  }
}
