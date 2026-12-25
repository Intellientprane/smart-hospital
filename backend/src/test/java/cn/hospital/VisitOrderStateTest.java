package cn.hospital;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 就诊单九状态状态机、版本号并发保护、日终未签到取消与旧库约束迁移。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:visitstate;DB_CLOSE_DELAY=-1")
class VisitOrderStateTest {
    private static final int PATIENT = 99;

    @Autowired QueueService queue;
    @Autowired ReportService reports;
    @Autowired VisitOrderStateService states;
    @Autowired DemoDateService demoDates;
    @Autowired DemoClock clock;
    @Autowired JdbcClient db;

    @BeforeEach
    void reset() {
        db.sql("DELETE FROM queue_ticket WHERE patient_id = ?").param(PATIENT).update();
        db.sql("DELETE FROM queue_state").update();
        db.sql("DELETE FROM inbox WHERE patient_id = ?").param(PATIENT).update();
        db.sql("DELETE FROM exam_report WHERE patient_id = ?").param(PATIENT).update();
        db.sql("DELETE FROM exam_request WHERE patient_id = ?").param(PATIENT).update();
        db.sql("""
                DELETE FROM payment_item WHERE visit_order_id IN (
                    SELECT vo.id FROM visit_order vo JOIN appointment a ON a.id = vo.appointment_id
                    WHERE a.patient_id = ?)
                """).param(PATIENT).update();
        db.sql("""
                DELETE FROM visit_order WHERE appointment_id IN (
                    SELECT id FROM appointment WHERE patient_id = ?)
                """).param(PATIENT).update();
        db.sql("DELETE FROM appointment WHERE patient_id = ?").param(PATIENT).update();
    }

    private long visitOrder() {
        return visitOrder(LocalDate.now());
    }

    private long visitOrder(LocalDate date) {
        db.sql("""
                INSERT INTO appointment(patient_id, department_id, doctor_id, visit_date, period)
                VALUES (?, 2, 21, ?, 'AM')
                """).params(PATIENT, date).update();
        long appointmentId = db.sql("""
                SELECT id FROM appointment WHERE patient_id = ? AND visit_date = ?
                """).params(PATIENT, date).query(Long.class).single();
        db.sql("INSERT INTO visit_order(appointment_id, status) VALUES (?, 'BOOKED')")
                .param(appointmentId).update();
        return db.sql("SELECT id FROM visit_order WHERE appointment_id = ?")
                .param(appointmentId).query(Long.class).single();
    }

    private int version(long visitId) {
        return db.sql("SELECT version FROM visit_order WHERE id = ?").param(visitId).query(Integer.class).single();
    }

    private String status(long visitId) {
        return db.sql("SELECT status FROM visit_order WHERE id = ?").param(visitId).query(String.class).single();
    }

    @Test
    void queueFlowDrivesNineStateMachineAndWritesLogs() {
        long visit = visitOrder();
        var ticket = queue.checkIn(PATIENT, visit);
        assertEquals("WAITING", status(visit));
        assertEquals(2, version(visit), "已预约->已签到->候诊中，两次迁移");
        assertEquals(ticket.ticketNo(), db.sql("SELECT queue_no FROM visit_order WHERE id = ?")
                .param(visit).query(Integer.class).single());

        var called = queue.callNext(21).tickets().stream()
                .filter(t -> t.id() == ticket.id()).findFirst().orElseThrow();
        assertEquals("IN_CONSULT", called.visitStatus());
        assertEquals("IN_CONSULT", status(visit));

        queue.noShow(21, ticket.id());
        assertEquals("WAITING", status(visit));
        queue.callNext(21);
        queue.noShow(21, ticket.id());
        assertEquals("WAITING", status(visit));
        queue.callNext(21);
        queue.noShow(21, ticket.id());
        assertEquals("SKIPPED", status(visit));
        assertEquals("SKIPPED", db.sql("SELECT after_value FROM operation_log WHERE object_type = 'visit_order' "
                + "AND object_id = ? ORDER BY id DESC LIMIT 1").param(visit).query(String.class).single());

        var requeued = queue.requeue(21, ticket.id()).tickets().stream()
                .filter(t -> t.id() == ticket.id()).findFirst().orElseThrow();
        assertEquals("WAITING", requeued.visitStatus());
        assertEquals("WAITING", status(visit));
        assertEquals(requeued.ticketNo(), db.sql("SELECT queue_no FROM visit_order WHERE id = ?")
                .param(visit).query(Integer.class).single());
        assertTrue(requeued.ticketNo() > 1, "重新排队分配新号序");

        queue.callNext(21);
        queue.done(21, ticket.id());
        assertEquals("PENDING_MED", status(visit), "未开具检查单按文档进入待取药");
        queue.dispense(21, ticket.id());
        assertEquals("COMPLETED", status(visit));
        assertEquals(12, version(visit));
        List<String> afterValues = db.sql("""
                SELECT after_value FROM operation_log
                WHERE object_type = 'visit_order' AND object_id = ? ORDER BY id
                """).param(visit).query(String.class).list();
        assertEquals(List.of("CHECKED_IN", "WAITING", "IN_CONSULT", "WAITING", "IN_CONSULT",
                "WAITING", "IN_CONSULT", "SKIPPED", "WAITING", "IN_CONSULT", "PENDING_MED", "COMPLETED"),
                afterValues);
    }

    @Test
    void examVisitMovesPendingExamToPendingMedAndDispenseCompletes() {
        long visit = visitOrder();
        var ticket = queue.checkIn(PATIENT, visit);
        queue.callNext(21);
        LocalDateTime now = LocalDateTime.now();
        db.sql("""
                INSERT INTO payment_item(visit_order_id, item_name, amount_cents, insurance_cents, self_cents,
                                         exam_code, status)
                VALUES (?, '血常规检查', 4500, 3000, 1500, 'CBC', 'PAID')
                """).param(visit).update();
        long itemId = db.sql("SELECT id FROM payment_item WHERE visit_order_id = ? AND item_name = '血常规检查'")
                .param(visit).query(Long.class).single();
        db.sql("""
                INSERT INTO exam_request(payment_item_id, visit_order_id, patient_id, exam_code, exam_name,
                                         status, enqueued_at)
                VALUES (?, ?, ?, 'CBC', '血常规检查', 'QUEUED', ?)
                """).params(itemId, visit, PATIENT, now).update();
        db.sql("""
                INSERT INTO exam_report(visit_order_id, patient_id, exam_code, exam_name, report_date, status,
                                        summary, conclusion, source, submitted_by, submitted_at, created_at, updated_at)
                VALUES (?, ?, 'CBC', '血常规检查', ?, 'PENDING_REVIEW', '待审核', '待审核', '检验科', 21, ?, ?, ?)
                """).params(visit, PATIENT, LocalDate.now(), now, now, now).update();
        long reportId = db.sql("SELECT id FROM exam_report WHERE visit_order_id = ? AND exam_code = 'CBC'")
                .param(visit).query(Long.class).single();

        queue.done(21, ticket.id());
        assertEquals("PENDING_EXAM", status(visit));

        var premature = assertThrows(ResponseStatusException.class,
                () -> queue.dispense(21, ticket.id()));
        assertEquals(org.springframework.http.HttpStatus.CONFLICT, premature.getStatusCode());
        assertEquals("PENDING_EXAM", status(visit), "待检查不能跳过待取药直接取药完成");

        reports.approveReport(22, reportId, "同意发布");
        assertEquals("PENDING_MED", status(visit), "检查报告全部发布后进入待取药");

        var finished = queue.dispense(21, ticket.id()).tickets().stream()
                .filter(t -> t.id() == ticket.id()).findFirst().orElseThrow();
        assertEquals("DONE", finished.status());
        assertEquals("COMPLETED", finished.visitStatus());
        assertEquals("COMPLETED", status(visit));
        var afterDone = db.sql("SELECT COUNT(*) FROM operation_log WHERE object_type = 'visit_order' "
                + "AND object_id = ? AND result = 'OK'").param(visit).query(Integer.class).single();
        assertTrue(afterDone >= 6);
    }

    @Test
    void illegalTransitionAndStaleVersionAreRejectedAndLogged() {
        long visit = visitOrder();
        var illegal = assertThrows(ResponseStatusException.class,
                () -> states.transition(visit, "IN_CONSULT", "staff", 21, "CALL"));
        assertEquals("当前状态不允许该操作", illegal.getReason());
        assertEquals(0, version(visit));
        assertEquals("REJECTED", db.sql("""
                SELECT result FROM operation_log WHERE object_type = 'visit_order' AND object_id = ?
                  AND action = 'CALL' ORDER BY id DESC LIMIT 1
                """).param(visit).query(String.class).single());

        states.transition(visit, "CHECKED_IN", "patient", PATIENT, "CHECK_IN");
        var stale = assertThrows(ResponseStatusException.class,
                () -> states.transitionAt(visit, "WAITING", "patient", PATIENT, "CHECK_IN", null, 0));
        assertEquals("就诊单状态已变化，请刷新后重试", stale.getReason());
        assertEquals("CONFLICT", db.sql("""
                SELECT result FROM operation_log WHERE object_type = 'visit_order' AND object_id = ?
                  AND action = 'CHECK_IN' ORDER BY id DESC LIMIT 1
                """).param(visit).query(String.class).single());
        assertEquals("CHECKED_IN", status(visit), "冲突时不能覆盖已变化的状态");
        assertTrue(VisitOrderStateService.canTransition("SKIPPED", "WAITING"));
        assertFalse(VisitOrderStateService.canTransition("COMPLETED", "WAITING"));
        assertFalse(VisitOrderStateService.canTransition("CANCELLED", "BOOKED"));
    }

    @Test
    void endOfDayCancelsUncheckedInBookingsAndWritesLog() {
        LocalDate day = LocalDate.now().minusDays(1);
        long visit = visitOrder(day);
        states.cancelUncheckedInForDate(day);
        assertEquals("CANCELLED", status(visit));
        assertEquals("CANCELLED", db.sql("""
                SELECT after_value FROM operation_log WHERE object_type = 'visit_order' AND object_id = ?
                  AND action = 'AUTO_CANCEL' AND actor_role = 'system'
                """).param(visit).query(String.class).single());
        assertNotNull(db.sql("SELECT cancelled_at FROM appointment WHERE id = "
                + "(SELECT appointment_id FROM visit_order WHERE id = ?)").param(visit)
                .query(LocalDateTime.class).single());
    }

    @Test
    void advancingMultipleDaysCancelsAllOverdueBookings() {
        try {
            LocalDate start = LocalDate.now(clock);
            long firstDay = visitOrder(start);
            long skippedDay = visitOrder(start.plusDays(2));
            long newBusinessDay = visitOrder(start.plusDays(3));

            demoDates.advance(1, 3);

            assertEquals("CANCELLED", status(firstDay), "原业务日未签到应取消");
            assertEquals("CANCELLED", status(skippedDay), "一次跨多天时被跨过的日期也应日终取消");
            assertEquals("BOOKED", status(newBusinessDay), "新业务日当天仍可签到，不应取消");
        } finally {
            if (clock.offsetDays() != 0) demoDates.reset(1);
            clock.setOffsetDays(0);
        }
    }

    @Test
    void legacyVisitOrderConstraintIsUpgradedOnStartup() {
        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:legacy_visit_order;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE", "SA", "");
        var legacyDb = JdbcClient.create(ds);
        legacyDb.sql("""
                CREATE TABLE visit_order (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    appointment_id BIGINT NOT NULL UNIQUE,
                    status VARCHAR(16) NOT NULL CHECK (status IN ('BOOKED', 'CANCELLED'))
                )
                """).update();
        legacyDb.sql("INSERT INTO visit_order(appointment_id, status) VALUES (1, 'BOOKED')").update();

        new VisitOrderSchemaMigration(legacyDb).run(null);

        legacyDb.sql("INSERT INTO visit_order(appointment_id, status) VALUES (2, 'WAITING')").update();
        assertEquals(0, legacyDb.sql("SELECT version FROM visit_order WHERE appointment_id = 1")
                .query(Integer.class).single());
        assertEquals("WAITING", legacyDb.sql("SELECT status FROM visit_order WHERE appointment_id = 2")
                .query(String.class).single());
        assertThrows(Exception.class, () -> legacyDb.sql(
                "INSERT INTO visit_order(appointment_id, status) VALUES (3, 'UNKNOWN')").update());
    }
}