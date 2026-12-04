package com.token.api.auth;

public record LoginUser(Long id, String email, String role) {
  public boolean isAdmin() {
    return "admin".equalsIgnoreCase(role);
  }
}
