package com.token.api;

import org.springframework.boot.SpringApplication;
import com.token.api.pay.PayProperties;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@EnableConfigurationProperties(PayProperties.class)
@SpringBootApplication
public class TokenApiApplication {

  public static void main(String[] args) {
    SpringApplication.run(TokenApiApplication.class, args);
  }
}
