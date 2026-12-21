package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** 患者缴费入口：当日账单、创建订单、模拟支付/回调与超时核对。 */
@RestController
@RequestMapping("/api/payments")
public class PaymentController {
    public record PayInput(String outcome) {}
    public record CallbackInput(Long orderId, String idemKey, String result) {}
    public record OrderInput(Long visitOrderId) {}

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    private int patient(HttpServletRequest request) {
        return SessionController.require(request, "patient").id();
    }

    @GetMapping("/bills")
    List<PaymentService.Bill> bills(HttpServletRequest request) {
        return payments.bills(patient(request));
    }

    @GetMapping("/bill")
    PaymentService.Bill bill(HttpServletRequest request) {
        return payments.bill(patient(request));
    }

    @PostMapping("/orders")
    PaymentService.Bill createOrder(@RequestBody(required = false) OrderInput input, HttpServletRequest request) {
        if (input == null || input.visitOrderId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择当日就诊单");
        }
        return payments.createOrder(patient(request), input.visitOrderId());
    }

    @PostMapping("/orders/{id}/pay")
    PaymentService.PayResult pay(@PathVariable long id, @RequestBody(required = false) PayInput input,
                                 HttpServletRequest request) {
        return payments.initiatePay(patient(request), id, input == null ? "SUCCESS" : input.outcome());
    }

    /** 手动触发服务端回调，用于演示重复成功通知的幂等处理。 */
    @PostMapping("/callbacks")
    PaymentService.PayResult callback(@RequestBody CallbackInput input, HttpServletRequest request) {
        if (input == null || input.orderId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "回调内容不能为空");
        }
        return payments.applyCallback(patient(request), input.orderId(), input.idemKey(), input.result());
    }

    /** 手动触发超时核对；演示时不必等待后台定时执行。 */
    @PostMapping("/reconcile")
    PaymentService.ReconcileResult reconcile(HttpServletRequest request) {
        SessionController.require(request, "patient");
        return payments.reconcileTimeouts();
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("message", exception.getReason()));
    }
}
