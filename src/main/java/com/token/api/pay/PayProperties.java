package com.token.api.pay;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 支付通道配置。全部通过 TOKEN_PAY_* 环境变量注入，仓库里不出现任何商户密钥。
 *
 * <pre>
 * TOKEN_PAY_CHANNEL            默认通道：mock | aggpay | usdt（mock 仅在本地联调时使用）
 * TOKEN_PAY_NOTIFY_BASE        回调根地址，例如 https://api.your-domain.com
 * TOKEN_PAY_AGGPAY_BASE_URL    聚合支付接口地址
 * TOKEN_PAY_AGGPAY_APP_ID      商户号
 * TOKEN_PAY_AGGPAY_APP_SECRET  商户密钥
 * TOKEN_PAY_USDT_ADDRESS       收款地址（TRC20 / ERC20）
 * TOKEN_PAY_USDT_NETWORK       网络标识
 * TOKEN_PAY_USDT_RATE          CNY/USD 汇率，用于套餐折算与自定义金额换算
 * </pre>
 */
@ConfigurationProperties(prefix = "token.pay")
public class PayProperties {

  /** 默认通道，下单未指定时使用 */
  private String channel = "mock";
  /** 回调根地址，回调 URL = notifyBase + /api/pay/notify/{channel} */
  private String notifyBase = "http://127.0.0.1:8080";
  /** 订单有效期（分钟） */
  private int orderTtlMinutes = 30;
  /** 单笔最小 / 最大充值金额（元） */
  private BigDecimal minAmountCny = new BigDecimal("1");
  private BigDecimal maxAmountCny = new BigDecimal("50000");

  private final Aggpay aggpay = new Aggpay();
  private final Usdt usdt = new Usdt();

  public String getChannel() { return channel; }
  public void setChannel(String channel) { this.channel = channel; }

  public String getNotifyBase() { return notifyBase; }
  public void setNotifyBase(String notifyBase) { this.notifyBase = notifyBase; }

  public int getOrderTtlMinutes() { return orderTtlMinutes; }
  public void setOrderTtlMinutes(int orderTtlMinutes) { this.orderTtlMinutes = orderTtlMinutes; }

  public BigDecimal getMinAmountCny() { return minAmountCny; }
  public void setMinAmountCny(BigDecimal minAmountCny) { this.minAmountCny = minAmountCny; }

  public BigDecimal getMaxAmountCny() { return maxAmountCny; }
  public void setMaxAmountCny(BigDecimal maxAmountCny) { this.maxAmountCny = maxAmountCny; }

  public Aggpay getAggpay() { return aggpay; }
  public Usdt getUsdt() { return usdt; }

  /** 聚合支付（快米兔 / 类似通道） */
  public static class Aggpay {
    private String baseUrl = "";
    private String appId = "";
    private String appSecret = "";
    /** 下单 / 查单 / 退款路径，按对方文档改这三处即可，不用动代码 */
    private String createPath = "/mapi.php";
    private String queryPath = "/api.php";
    private String refundPath = "";
    /** 收银台页面模式：部分网关（含 52pay 测试端点）没有 mapi.php，下单走这个页面接口，我们从页面里取二维码 */
    private String submitPath = "/submit.php";
    /** HMAC-SHA256 | MD5 | SHA256 */
    private String signType = "HMAC-SHA256";
    /** 下单金额单位：yuan | fen */
    private String amountUnit = "yuan";
    private int connectTimeoutMs = 5000;
    private int readTimeoutMs = 10000;

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public String getAppId() { return appId; }
    public void setAppId(String appId) { this.appId = appId; }

    public String getAppSecret() { return appSecret; }
    public void setAppSecret(String appSecret) { this.appSecret = appSecret; }

    public String getCreatePath() { return createPath; }
    public void setCreatePath(String createPath) { this.createPath = createPath; }

    public String getQueryPath() { return queryPath; }
    public void setQueryPath(String queryPath) { this.queryPath = queryPath; }

    public String getSubmitPath() { return submitPath; }
    public void setSubmitPath(String submitPath) { this.submitPath = submitPath; }

    public String getRefundPath() { return refundPath; }
    public void setRefundPath(String refundPath) { this.refundPath = refundPath; }

    public String getSignType() { return signType; }
    public void setSignType(String signType) { this.signType = signType; }

    public String getAmountUnit() { return amountUnit; }
    public void setAmountUnit(String amountUnit) { this.amountUnit = amountUnit; }

    public int getConnectTimeoutMs() { return connectTimeoutMs; }
    public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }

    public int getReadTimeoutMs() { return readTimeoutMs; }
    public void setReadTimeoutMs(int readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }

    public boolean configured() {
      return baseUrl != null && !baseUrl.isBlank()
          && appId != null && !appId.isBlank()
          && appSecret != null && !appSecret.isBlank();
    }
  }

  /** USDT 收款（链上确认 + 人工/自动核销） */
  public static class Usdt {
    private String address = "";
    private String network = "TRC20";
    private BigDecimal rate = new BigDecimal("7.1");

    public String getAddress() { return address; }
    public void setAddress(String address) { this.address = address; }

    public String getNetwork() { return network; }
    public void setNetwork(String network) { this.network = network; }

    public BigDecimal getRate() { return rate; }
    public void setRate(BigDecimal rate) { this.rate = rate; }

    public boolean configured() {
      return address != null && !address.isBlank();
    }
  }
}
