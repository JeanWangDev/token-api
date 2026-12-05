package com.token.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Google OAuth 入口：/api/auth/oauth/google/start → /api/auth/oauth/google/callback */
@RestController
@RequestMapping("/api/auth/oauth/google")
public class GoogleOAuthController {

  private final GoogleOAuthService service;

  public GoogleOAuthController(GoogleOAuthService service) {
    this.service = service;
  }

  @GetMapping("/start")
  public void start(HttpServletResponse resp,
                    @RequestParam(value = "mode", required = false) String mode) {
    service.start(resp, mode);
  }

  @GetMapping("/callback")
  public void callback(HttpServletRequest req,
                       HttpServletResponse resp,
                       @RequestParam(value = "code", required = false) String code,
                       @RequestParam(value = "state", required = false) String state,
                       @RequestParam(value = "error", required = false) String error) {
    if (error != null && !error.isBlank()) {
      resp.setStatus(302);
      resp.setHeader("Location", "/login?error=" + error);
      return;
    }
    service.callback(req, resp, code, state);
  }
}
