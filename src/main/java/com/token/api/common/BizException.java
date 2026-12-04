package com.token.api.common;

public class BizException extends RuntimeException {
  private final int status;

  public BizException(String message) {
    this(message, 400);
  }

  public BizException(String message, int status) {
    super(message);
    this.status = status;
  }

  public int getStatus() { return status; }

  public static BizException unauthorized(String message) {
    return new BizException(message, 401);
  }

  public static BizException forbidden(String message) {
    return new BizException(message, 403);
  }

  public static BizException notFound(String message) {
    return new BizException(message, 404);
  }

  public static BizException paymentRequired(String message) {
    return new BizException(message, 402);
  }
}
