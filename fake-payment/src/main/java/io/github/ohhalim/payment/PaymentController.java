package io.github.ohhalim.payment;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 일부러 느리고, 실패하고, 늦게 응답하는 가짜 결제 서버.
 *
 * <p>같은 주문으로 두 번 요청하면 두 번 결제된다. 중복 결제를 막는 건 주문 서비스의 몫이고,
 * 그 실패가 {@code GET /payments/{orderId}} 에서 결제 2건으로 드러나게 하려는 의도다.
 */
@RestController
class PaymentController {

    private final PaymentProperties properties;
    private final Map<Long, List<Payment>> paymentsByOrder = new ConcurrentHashMap<>();

    PaymentController(PaymentProperties properties) {
        this.properties = properties;
    }

    @PostMapping("/payments")
    ResponseEntity<Payment> pay(@RequestBody PaymentRequest request) throws InterruptedException {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Thread.sleep(random.nextLong(properties.minDelayMs(), properties.maxDelayMs() + 1));

        if (random.nextDouble() < properties.failureRate()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }

        Payment payment = new Payment(UUID.randomUUID().toString(), request.orderId(), request.amount(), Instant.now());
        paymentsByOrder.computeIfAbsent(request.orderId(), id -> new CopyOnWriteArrayList<>()).add(payment);

        // 결제는 이미 끝났다. 클라이언트가 여기서 타임아웃되면 "결제됐는데 실패로 아는" 상태가 된다.
        if (random.nextDouble() < properties.hangRate()) {
            Thread.sleep(properties.hangMs());
        }
        return ResponseEntity.ok(payment);
    }

    @GetMapping("/payments/{orderId}")
    List<Payment> findByOrder(@PathVariable long orderId) {
        return paymentsByOrder.getOrDefault(orderId, List.of());
    }

    record PaymentRequest(long orderId, long amount) {
    }

    record Payment(String paymentId, long orderId, long amount, Instant approvedAt) {
    }
}
