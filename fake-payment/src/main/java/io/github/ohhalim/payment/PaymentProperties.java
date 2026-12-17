package io.github.ohhalim.payment;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 가짜 결제 서버의 동작을 정하는 값. application.yml 또는 실행 인자로 바꾼다.
 *
 * @param minDelayMs  응답 지연 최솟값
 * @param maxDelayMs  응답 지연 최댓값
 * @param failureRate 결제하지 않고 503을 돌려줄 확률 (0.0 ~ 1.0)
 * @param hangRate    결제는 승인하고 응답만 hangMs 만큼 늦게 줄 확률 (0.0 ~ 1.0)
 * @param hangMs      hangRate에 걸렸을 때의 응답 지연
 */
@ConfigurationProperties("payment")
public record PaymentProperties(
        long minDelayMs,
        long maxDelayMs,
        double failureRate,
        double hangRate,
        long hangMs
) {

    public PaymentProperties {
        if (minDelayMs < 0 || maxDelayMs < minDelayMs) {
            throw new IllegalArgumentException("0 <= min-delay-ms <= max-delay-ms 여야 합니다");
        }
        if (failureRate < 0 || failureRate > 1 || hangRate < 0 || hangRate > 1) {
            throw new IllegalArgumentException("failure-rate, hang-rate는 0.0 ~ 1.0 이어야 합니다");
        }
    }
}
