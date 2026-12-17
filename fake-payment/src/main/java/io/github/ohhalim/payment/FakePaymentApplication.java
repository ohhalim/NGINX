package io.github.ohhalim.payment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class FakePaymentApplication {

    public static void main(String[] args) {
        SpringApplication.run(FakePaymentApplication.class, args);
    }
}
