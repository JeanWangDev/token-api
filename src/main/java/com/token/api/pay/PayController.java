package com.token.api.pay;

import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import com.token.api.common.BizException;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 支付接口。前端只对接这几条，通道差异全部收敛在 Provider 里。
 *
 * <ul>
 *   <li>GET  /api/pay/meta                 通道列表、汇率、限额</li>
 *   <li>POST /api/pay/orders               下单（套餐或自定义金额）</li>
 *   <li>GET  /api/pay/orders               我的订单</li>
 *   <li>GET  /api/pay/orders/{no}          订单详情（前端轮询）</li>
 *   <li>POST /api/pay/orders/{no}/check    主动查单</li>
 *   <li>POST /api/pay/orders/{no}/claim    USDT 提交交易哈希</li>
 *   <li>POST /api/pay/orders/{no}/refund   申请退款</li>
 *   <li>POST /api/pay/notify/{channel}     通道异步回调（匿名）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/pay")
public class PayController {

  private final PayService payService;

  public PayController(PayService payService) {
    this.payService = payService;
  }

  public record CreateOrderRequest(Long packageId, BigDecimal amountCny, String payMethod) {}


  public record RefundRequest(String reason) {}

  @GetMapping("/meta")
  public ApiResponse<Map<String, Object>> meta() {
    return ApiResponse.ok(payService.meta());
  }

  @PostMapping("/orders")
  public ApiResponse<Map<String, Object>> create(@AuthenticationPrincipal LoginUser user,
                                                 @RequestBody CreateOrderRequest req) {
    return ApiResponse.ok(payService.create(require(user).id(), req.packageId(),
        req.amountCny(), req.payMethod()));
  }

  @GetMapping("/orders")
  public ApiResponse<Map<String, Object>> orders(@AuthenticationPrincipal LoginUser user,
                                                 @RequestParam(defaultValue = "50") int limit) {
    List<Map<String, Object>> items = payService.orders(require(user).id(), Math.min(limit, 200));
    return ApiResponse.ok(Map.of("items", items));
  }

  @GetMapping("/orders/{orderNo}")
  public ApiResponse<Map<String, Object>> detail(@AuthenticationPrincipal LoginUser user,
                                                 @PathVariable String orderNo) {
    return ApiResponse.ok(payService.detail(require(user).id(), orderNo));
  }

  @PostMapping("/orders/{orderNo}/check")
  public ApiResponse<Map<String, Object>> check(@AuthenticationPrincipal LoginUser user,
                                                @PathVariable String orderNo) {
    return ApiResponse.ok(payService.check(require(user).id(), orderNo));
  }

  @PostMapping("/orders/{orderNo}/cancel")
  public ApiResponse<Map<String, Object>> cancel(@AuthenticationPrincipal LoginUser user,
                                                 @PathVariable String orderNo) {
    return ApiResponse.ok(payService.cancel(require(user).id(), orderNo));
  }

  @PostMapping("/orders/{orderNo}/refund")
  public ApiResponse<Map<String, Object>> refund(@AuthenticationPrincipal LoginUser user,
                                                 @PathVariable String orderNo,
                                                 @RequestBody(required = false) RefundRequest req) {
    return ApiResponse.ok(payService.refund(require(user).id(), orderNo,
        req == null ? null : req.reason()));
  }

  /* ───────── 通道回调（匿名，靠验签） ───────── */

  @PostMapping("/notify/{channel}")
  public String notify(@PathVariable String channel,
                       @RequestHeader Map<String, String> headers,
                       @RequestParam Map<String, String> params,
                       @RequestBody(required = false) String body,
                       HttpServletRequest request) {
    String ip = clientIp(request);
    try {
      return payService.handleNotify(channel, headers, params, body, ip);
    } catch (RuntimeException e) {
      return "fail";
    }
  }

  /* ───────── 管理端：订单管理 ───────── */

  @GetMapping("/admin/orders")
  public ApiResponse<Map<String, Object>> adminOrders(@AuthenticationPrincipal LoginUser user,
                                                      @RequestParam(required = false) String status,
                                                      @RequestParam(required = false) String q,
                                                      @RequestParam(defaultValue = "1") int page,
                                                      @RequestParam(defaultValue = "20") int size) {
    requireAdmin(user);
    return ApiResponse.ok(payService.adminOrders(status, q, page, size));
  }

  @PostMapping("/admin/orders/{orderNo}/close")
  public ApiResponse<Map<String, Object>> adminClose(@AuthenticationPrincipal LoginUser user,
                                                     @PathVariable String orderNo) {
    requireAdmin(user);
    return ApiResponse.ok(payService.adminClose(orderNo));
  }

  @PostMapping("/admin/orders/{orderNo}/confirm")
  public ApiResponse<Map<String, Object>> adminConfirm(@AuthenticationPrincipal LoginUser user,
                                                       @PathVariable String orderNo) {
    requireAdmin(user);
    return ApiResponse.ok(payService.adminConfirm(orderNo));
  }

  private void requireAdmin(LoginUser user) {
    if (user == null || !user.isAdmin()) {
      throw new BizException("需要管理员权限", 403);
    }
  }

  private LoginUser require(LoginUser user) {
    if (user == null) {
      throw BizException.unauthorized("请先登录");
    }
    return user;
  }

  private static String clientIp(HttpServletRequest request) {
    String forwarded = request.getHeader("X-Forwarded-For");
    if (forwarded != null && !forwarded.isBlank()) {
      return forwarded.split(",")[0].trim();
    }
    return request.getRemoteAddr();
  }
}
