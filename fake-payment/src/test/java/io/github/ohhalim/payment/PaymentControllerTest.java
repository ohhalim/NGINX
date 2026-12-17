package io.github.ohhalim.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohhalim.payment.PaymentController.PaymentRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class PaymentControllerTest {

    @Test
    void 실패하지_않으면_결제하고_기록한다() throws InterruptedException {
        PaymentController controller = new PaymentController(new PaymentProperties(0, 0, 0.0, 0.0, 0));

        var response = controller.pay(new PaymentRequest(1L, 10_000L));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.findByOrder(1L)).hasSize(1);
    }

    @Test
    void 실패하면_503이고_결제는_기록되지_않는다() throws InterruptedException {
        PaymentController controller = new PaymentController(new PaymentProperties(0, 0, 1.0, 0.0, 0));

        var response = controller.pay(new PaymentRequest(1L, 10_000L));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(controller.findByOrder(1L)).isEmpty();
    }

    @Test
    void 같은_주문을_두_번_요청하면_두_번_결제된다() throws InterruptedException {
        PaymentController controller = new PaymentController(new PaymentProperties(0, 0, 0.0, 0.0, 0));

        controller.pay(new PaymentRequest(1L, 10_000L));
        controller.pay(new PaymentRequest(1L, 10_000L));

        assertThat(controller.findByOrder(1L)).hasSize(2);
    }

    @Test
    void 잘못된_설정은_시작할_때_거부한다() {
        assertThatThrownBy(() -> new PaymentProperties(500, 100, 0.0, 0.0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentProperties(0, 0, 1.5, 0.0, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
