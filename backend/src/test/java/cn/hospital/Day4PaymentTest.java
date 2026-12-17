package cn.hospital;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 第 4 天 UC-03：费用生成、回调幂等、失败/超时与检查入队。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day4payment;DB_CLOSE_DELAY=-1")
class Day4PaymentTest {
    @Autowired PaymentService payments;
    @Autowired JdbcClient db;

    @BeforeEach
    void resetPayments() {
        db.sql("DELETE FROM payment_callback").update();
        db.sql("DELETE FROM exam_request").update();
        db.sql("DELETE FROM payment_order").update();
        db.sql("DELETE FROM payment_item").update();
        payments.ensureFeesForToday();
    }

    private long sampleVisitOrder() {
        return db.sql("""
                SELECT vo.id FROM visit_order vo JOIN appointment a ON a.id = vo.appointment_id
                WHERE a.patient_id = 1 AND a.visit_date = ? AND vo.status = 'BOOKED' AND a.cancelled_at IS NULL
                ORDER BY vo.id DESC
                """).param(LocalDate.now()).query(Long.class).optional()
                .orElseThrow(() -> new AssertionError("当日样例就诊单不存在"));
    }

    /** 为指定患者/医生补一条当日就诊单，便于独立验证失败、超时路径。 */
    private long visitOrder(int patientId, int doctorId, String period) {
        var existing = db.sql("""
                SELECT vo.id FROM visit_order vo JOIN appointment a ON a.id = vo.appointment_id
                WHERE a.patient_id = ? AND a.doctor_id = ? AND a.visit_date = ? AND a.period = ?
                  AND vo.status = 'BOOKED' AND a.cancelled_at IS NULL ORDER BY vo.id DESC
                """).params(patientId, doctorId, LocalDate.now(), period).query(Long.class).optional();
        if (existing.isPresent()) return existing.get();
        db.sql("""
                INSERT INTO appointment(patient_id, department_id, doctor_id, visit_date, period)
                SELECT ?, department_id, ?, ?, ? FROM doctor WHERE id = ?
                """).params(patientId, doctorId, LocalDate.now(), period, doctorId).update();
        long appointmentId = db.sql("""
                SELECT id FROM appointment WHERE patient_id = ? AND doctor_id = ? AND visit_date = ? AND period = ?
                ORDER BY id DESC
                """).params(patientId, doctorId, LocalDate.now(), period).query(Long.class).optional().orElseThrow();
        db.sql("INSERT INTO visit_order(appointment_id, status) VALUES (?, 'BOOKED')")
                .param(appointmentId).update();
        return db.sql("SELECT id FROM visit_order WHERE appointment_id = ?")
                .param(appointmentId).query(Long.class).single();
    }

    @Test
    void billHasFeeItemsAndTotalsMatchInsurancePlusSelf() {
        var bill = payments.bill(1);
        assertNotNull(bill);
        assertEquals(3, bill.items().size());
        assertEquals(12500, bill.total());
        assertEquals(7500, bill.insurance());
        assertEquals(5000, bill.self());
        for (var item : bill.items()) {
            assertEquals(item.amount(), item.insurance() + item.self());
            assertEquals("UNPAID", item.status());
        }
        payments.ensureFeesForToday();
        assertEquals(3, payments.bill(1).items().size());
        long count = db.sql("SELECT COUNT(*) FROM payment_item WHERE visit_order_id = ?")
                .param(sampleVisitOrder()).query(Integer.class).single();
        assertEquals(3, count);
    }

    @Test
    void duplicateSuccessCallbackOnlyEntersOnce() {
        long visitOrderId = sampleVisitOrder();
        var order = payments.createOrder(1, visitOrderId);
        assertTrue(order.orderId() > 0);
        assertEquals("PENDING", order.orderStatus());
        var billAgain = payments.createOrder(1, visitOrderId);
        assertEquals(order.orderId(), billAgain.orderId(), "重复创建订单应返回原订单");

        var first = payments.applyCallback(1, order.orderId(), "cb-success-1", "SUCCESS");
        assertEquals("PAID", first.status());
        assertFalse(first.duplicate());
        assertEquals(2, first.enqueued());

        var duplicate = payments.applyCallback(1, order.orderId(), "cb-success-1", "SUCCESS");
        assertTrue(duplicate.duplicate());
        assertEquals(0, duplicate.enqueued());
        var anotherKey = payments.applyCallback(1, order.orderId(), "cb-success-2", "SUCCESS");
        assertTrue(anotherKey.duplicate());
        assertEquals(0, anotherKey.enqueued());

        int callbacks = db.sql("SELECT COUNT(*) FROM payment_callback WHERE order_id = ?")
                .param(order.orderId()).query(Integer.class).single();
        assertEquals(1, callbacks);
        int enqueued = db.sql("SELECT COUNT(*) FROM exam_request WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).single();
        assertEquals(2, enqueued);
        assertEquals("PAID", payments.bill(1).orderStatus());
        assertEquals(2, payments.bill(1).queuedExams().size());
    }

    @Test
    void concurrentSuccessCallbacksOnlyEnterOnce() throws Exception {
        long visitOrderId = visitOrder(2, 31, "AM");
        var order = payments.createOrder(2, visitOrderId);
        int threads = 8;
        var latch = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var entered = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            final int n = i;
            new Thread(() -> {
                try {
                    latch.await();
                    var r = payments.applyCallback(2, order.orderId(), "ccb-key-" + n, "SUCCESS");
                    if (!r.duplicate()) entered.incrementAndGet();
                } catch (Exception e) {
                    // 并发下唯一键/锁冲突视为未入账，忽略。
                } finally {
                    done.countDown();
                }
            }).start();
        }
        latch.countDown();
        done.await();
        assertEquals(1, entered.get(), "并发成功通知只有一个能入账");
        int callbacks = db.sql("SELECT COUNT(*) FROM payment_callback WHERE order_id = ?")
                .param(order.orderId()).query(Integer.class).single();
        int enqueued = db.sql("SELECT COUNT(*) FROM exam_request WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).single();
        assertEquals("PAID", db.sql("SELECT status FROM payment_order WHERE id = ?")
                .param(order.orderId()).query(String.class).single());
        assertEquals(2, enqueued, "检查项目只入队一次（每项一条）");
        assertTrue(callbacks >= 1, "至少一个成功回调被记录");
    }

    @Test
    void failThenSuccessAndTimeoutReconciliation() {
        long visitOrderId = visitOrder(2, 21, "AM");
        var order = payments.createOrder(2, visitOrderId);
        var failed = payments.initiatePay(2, order.orderId(), "FAIL");
        assertEquals("FAILED", failed.status());
        assertEquals("FAILED", db.sql("SELECT status FROM payment_order WHERE id = ?")
                .param(order.orderId()).query(String.class).single());
        assertEquals(0, db.sql("SELECT COUNT(*) FROM exam_request WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).single());

        var paid = payments.initiatePay(2, order.orderId(), "SUCCESS");
        assertEquals("PAID", paid.status());
        assertEquals(2, paid.enqueued());

        // 医生 22 与 21 同科室，同日同科限约会冲突；改用心血管内科医生 11 验证超时路径。
        long timeoutVisit = visitOrder(2, 11, "AM");
        var timeoutOrder = payments.createOrder(2, timeoutVisit);
        var initiated = payments.initiatePay(2, timeoutOrder.orderId(), "TIMEOUT");
        assertEquals("PAYING", initiated.status());
        var reconcile = payments.reconcileTimeouts();
        assertTrue(reconcile.timedOut() >= 1);
        assertEquals("TIMEOUT", db.sql("SELECT status FROM payment_order WHERE id = ?")
                .param(timeoutOrder.orderId()).query(String.class).single());
        int successCount = db.sql("""
                SELECT COUNT(*) FROM payment_callback WHERE order_id = ? AND result = 'SUCCESS'
                """).param(timeoutOrder.orderId()).query(Integer.class).single();
        assertEquals(0, successCount);
        assertEquals(0, db.sql("SELECT COUNT(*) FROM exam_request WHERE visit_order_id = ?")
                .param(timeoutVisit).query(Integer.class).single());
    }
}
