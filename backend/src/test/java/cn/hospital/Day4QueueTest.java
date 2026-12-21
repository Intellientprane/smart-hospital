package cn.hospital;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** 第 4 天 UC-05：签到、叫号、过号、重新排队与数据源中断。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day4queue;DB_CLOSE_DELAY=-1")
class Day4QueueTest {
    @Autowired QueueService queue;
    @Autowired PaymentService payments;
    @Autowired JdbcClient db;

    @BeforeEach
    void resetQueue() {
        db.sql("DELETE FROM queue_ticket").update();
        db.sql("DELETE FROM queue_state").update();
        db.sql("DELETE FROM exam_request").update();
        db.sql("DELETE FROM payment_callback").update();
        db.sql("DELETE FROM payment_order").update();
        db.sql("DELETE FROM payment_item").update();
        db.sql("DELETE FROM visit_order").update();
        db.sql("DELETE FROM appointment WHERE visit_date = ?").param(LocalDate.now()).update();
    }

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
    void checkInCallAndPatientSeesProgress() {
        long first = visitOrder(1, 21, "AM");
        long second = visitOrder(2, 21, "AM");
        var ticket1 = queue.checkIn(1, first);
        var ticket2 = queue.checkIn(2, second);
        assertEquals(1, ticket1.ticketNo());
        assertEquals(2, ticket2.ticketNo());
        assertEquals("WAITING", ticket1.status());

        // 重复签到被拒绝。
        assertThrows(ResponseStatusException.class, () -> queue.checkIn(1, first));

        var beforeCall = queue.myQueue(1);
        assertTrue(beforeCall.checkedIn());
        assertTrue(beforeCall.available());
        assertEquals(0, beforeCall.currentNo());
        assertEquals(1, beforeCall.myNo());
        var waitingBefore = queue.myQueue(2);
        assertEquals(1, waitingBefore.ahead(), "叫号前患者 2 前面应有 1 人候诊");
        assertEquals(5, waitingBefore.estimatedMinutes());

        var staff = queue.callNext(21);
        assertEquals(1, staff.currentNo());
        assertEquals("CALLED", staff.tickets().stream().filter(t -> t.id() == ticket1.id()).findFirst().orElseThrow().status());

        var afterCall = queue.myQueue(1);
        assertEquals(1, afterCall.currentNo());
        assertEquals(1, afterCall.myNo());
        assertEquals("CALLED", afterCall.ticket().status());
        assertTrue(afterCall.message().contains("诊室"));
        assertEquals(0, queue.myQueue(2).ahead(), "叫号后患者 2 前面已无候诊者");
    }

    @Test
    void threeNoShowsMarkSkippedAndStaffCanRequeue() {
        long visit = visitOrder(1, 22, "PM");
        var ticket = queue.checkIn(1, visit);
        queue.callNext(22);
        var one = queue.noShow(22, ticket.id());
        assertEquals("WAITING", one.tickets().stream().filter(t -> t.id() == ticket.id()).findFirst().orElseThrow().status());
        queue.callNext(22);
        queue.noShow(22, ticket.id());
        queue.callNext(22);
        var three = queue.noShow(22, ticket.id());
        var skipped = three.tickets().stream().filter(t -> t.id() == ticket.id()).findFirst().orElseThrow();
        assertEquals("SKIPPED", skipped.status());
        assertEquals(3, skipped.noShowCount());
        assertTrue(queue.myQueue(1).message().contains("过号"));

        var requeued = queue.requeue(22, ticket.id());
        var again = requeued.tickets().stream().filter(t -> t.id() == ticket.id()).findFirst().orElseThrow();
        assertEquals("WAITING", again.status());
        assertEquals(0, again.noShowCount());
        assertEquals(2, again.ticketNo());
    }

    @Test
    void sourceInterruptionKeepsLastUpdateWithoutFakeProgress() {
        long visit = visitOrder(1, 21, "AM");
        queue.checkIn(1, visit);
        queue.callNext(21);
        var normal = queue.myQueue(1);
        assertTrue(normal.available());
        assertEquals(1, normal.currentNo());

        var interrupted = queue.source(21, false);
        assertFalse(interrupted.sourceAvailable());
        assertNotNull(interrupted.lastUpdate());
        var view = queue.myQueue(1);
        assertFalse(view.available());
        assertNull(view.currentNo());
        assertNull(view.estimatedMinutes());
        assertTrue(view.message().contains("暂不可用"));
        assertNotNull(view.lastUpdate());
        assertTrue(view.checkedIn());

        assertThrows(ResponseStatusException.class, () -> queue.callNext(21));

        var restored = queue.source(21, true);
        assertTrue(restored.sourceAvailable());
        assertTrue(queue.myQueue(1).available());
    }

    @Test
    void staffCannotOperateAnotherDoctorsTicket() {
        long visit = visitOrder(1, 22, "AM");
        var ticket = queue.checkIn(1, visit);
        assertThrows(ResponseStatusException.class, () -> queue.noShow(21, ticket.id()));
        assertThrows(ResponseStatusException.class, () -> queue.requeue(21, ticket.id()));
    }

    @Test
    void twoDepartmentsKeepSeparateBillsAndTickets() {
        long first = visitOrder(2, 31, "PM");
        long second = visitOrder(2, 21, "AM");
        assertTrue(payments.bills(1).isEmpty());
        assertTrue(queue.myQueues(1).isEmpty());
        assertEquals(2, payments.bills(2).size());
        assertEquals(2, queue.myQueues(2).size());

        var created = payments.createOrder(2, first);
        assertEquals(first, created.visitOrderId());
        assertEquals(created.orderId(), payments.createOrder(2, first).orderId());
        payments.initiatePay(2, created.orderId(), "SUCCESS");
        var bills = payments.bills(2);
        assertEquals("PAID", bills.stream().filter(b -> b.visitOrderId() == first).findFirst().orElseThrow().orderStatus());
        assertNull(bills.stream().filter(b -> b.visitOrderId() == second).findFirst().orElseThrow().orderStatus());
        var other = payments.createOrder(2, second);
        assertNotEquals(created.orderId(), other.orderId());
        payments.initiatePay(2, other.orderId(), "SUCCESS");
        assertTrue(payments.bills(2).stream().allMatch(b -> "PAID".equals(b.orderStatus())));

        queue.checkIn(2, first);
        var queues = queue.myQueues(2);
        assertEquals(1, queues.stream().filter(QueueService.PatientQueue::checkedIn).count());
        assertEquals(first, queues.stream().filter(QueueService.PatientQueue::checkedIn)
                .findFirst().orElseThrow().visitOrderId());
        queue.checkIn(2, second);
        assertTrue(queue.myQueues(2).stream().allMatch(QueueService.PatientQueue::checkedIn));
    }

    @Test
    void morningBeforeAfternoonAndRequeueAfterAfternoonDone() {
        var pm = queue.checkIn(2, visitOrder(2, 21, "PM"));
        var am = queue.checkIn(1, visitOrder(1, 21, "AM"));
        assertEquals(1, queue.myQueue(2).ahead());
        assertEquals(0, queue.myQueue(1).ahead());
        queue.source(21, false);
        assertFalse(queue.myQueue(1).available());
        assertFalse(queue.myQueue(2).available());
        queue.source(21, true);

        for (int i = 0; i < 3; i++) {
            queue.callNext(21);
            assertEquals("CALLED", queue.myQueue(1).ticket().status());
            assertEquals("WAITING", queue.myQueue(2).ticket().status());
            queue.noShow(21, am.id());
        }
        queue.callNext(21);
        queue.done(21, pm.id());
        queue.requeue(21, am.id());
        queue.callNext(21);
        assertEquals("CALLED", queue.myQueue(1).ticket().status());
        assertEquals("DONE", queue.myQueue(2).ticket().status());
        assertEquals(2, queue.myQueue(1).currentNo());
        assertEquals(1, queue.myQueue(2).currentNo());
    }
}
