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

  public record ClaimRequest(String txHash) {}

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

  @PostMapping("/orders/{orderNo}/claim")
  public ApiResponse<Map<String, Object>> claim(@AuthenticationPrincipal LoginUser user,
                                                @PathVariable String orderNo,
                                                @RequestBody ClaimRequest req) {
    return ApiResponse.ok(payService.claimUsdt(require(user).id(), orderNo,
        req == null ? null : req.txHash()));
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

  /* ───────── 联调：模拟支付成功（仅 mock 通道） ───────── */

  @PostMapping("/mock/{orderNo}/success")
  public ApiResponse<Map<String, Object>> mockSuccess(@AuthenticationPrincipal LoginUser user,
                                                      @PathVariable String orderNo) {
    LoginUser current = require(user);
    PayRepo.PayOrder order = payService.findOrder(orderNo)
        .orElseThrow(() -> BizException.notFound("订单不存在"));
    if (order.userId() != current.id()) {
      throw BizException.notFound("订单不存在");
    }
    if (!"mock".equals(order.channel())) {
      throw new BizException("当前订单不是模拟支付订单");
    }
    payService.adminConfirm(orderNo);
    return ApiResponse.ok(payService.detail(current.id(), orderNo));
  }

  /* ───────── 管理端：USDT 人工核销确认 ───────── */

  @PostMapping("/admin/orders/{orderNo}/confirm")
  public ApiResponse<Map<String, Object>> adminConfirm(@AuthenticationPrincipal LoginUser user,
                                                       @PathVariable String orderNo) {
    LoginUser current = require(user);
    if (!current.isAdmin()) {
      throw new BizException("需要管理员权限");
    }
    return ApiResponse.ok(payService.adminConfirm(orderNo));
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
