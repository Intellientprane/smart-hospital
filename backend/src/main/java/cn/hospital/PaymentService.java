package cn.hospital;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

/**
 * 第 4 天 UC-03：当日就诊单生成模拟费用、支付回调幂等入账、超时定时核对、缴费后检查入队。
 * 金额一律用整数分（amount = insurance + self），支付结果以服务端收到的回调为准。
 */
@Service
public class PaymentService {
    public record FeeItem(long id, String name, int amount, int insurance, int self,
                          String status, String examCode) {}
    public record Bill(long visitOrderId, long appointmentId, String department, String doctor,
                       LocalDate date, Period period, List<FeeItem> items,
                       int total, int insurance, int self, List<String> queuedExams,
                       String orderStatus, String idemKey, long orderId) {}
    public record PayResult(String status, boolean duplicate, int enqueued, String message) {}
    public record ReconcileResult(int scanned, int timedOut) {}

    private record MockFee(String name, int amount, int insurance, int self, String examCode) {}
    private record VisitRow(long visitOrderId, long appointmentId, String department, String doctor,
                            LocalDate date, Period period) {}
    private record OrderRow(long id, long visitOrderId, int patientId, String idemKey, String status,
                            LocalDateTime timeoutAt) {}

    private static final List<MockFee> FEES = List.of(
            new MockFee("挂号诊查费", 2000, 1200, 800, null),
            new MockFee("血常规检查", 4500, 2700, 1800, "CBC"),
            new MockFee("胸部 X 线检查", 6000, 3600, 2400, "CXR")
    );

    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;
    private final ReportService reports;

    public PaymentService(JdbcClient db, Clock clock, OperationLog log, ReportService reports) {
        this.db = db;
        this.clock = clock;
        this.log = log;
        this.reports = reports;
    }

    /** 启动与查询时补齐当日就诊单的模拟费用；只在对应就诊单没有明细时写入，重启不重复生成。 */
    @Transactional
    public int ensureFeesForToday() {
        LocalDate today = LocalDate.now(clock);
        var orders = db.sql("""
                SELECT vo.id AS visit_order_id, vo.appointment_id
                FROM visit_order vo JOIN appointment a ON a.id = vo.appointment_id
                WHERE vo.status = 'BOOKED' AND a.visit_date = ? AND a.cancelled_at IS NULL
                """).param(today).query((rs, row) -> rs.getLong("visit_order_id")).list();
        int created = 0;
        for (long visitOrderId : orders) created += ensureFees(visitOrderId);
        return created;
    }

    private int ensureFees(long visitOrderId) {
        int count = db.sql("SELECT COUNT(*) FROM payment_item WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).single();
        if (count > 0) return 0;
        for (MockFee fee : FEES) {
            db.sql("""
                    INSERT INTO payment_item(visit_order_id, item_name, amount_cents, insurance_cents,
                                             self_cents, exam_code, status)
                    VALUES (?, ?, ?, ?, ?, ?, 'UNPAID')
                    """).params(visitOrderId, fee.name(), fee.amount(), fee.insurance(), fee.self(), fee.examCode())
                    .update();
        }
        log.record("system", 0, "payment_item", visitOrderId, "SEED_FEE", "UNPAID", "无",
                "就诊单 #" + visitOrderId + " 生成 " + FEES.size() + " 条模拟费用");
        return FEES.size();
    }

    /** 患者打开缴费页看到的当日账单；没有当日有效就诊单时返回 null（页面显示空态）。 */
    public Bill bill(int patientId) {
        LocalDate today = LocalDate.now(clock);
        var order = db.sql("""
                SELECT vo.id AS visit_order_id, vo.appointment_id, p.name AS department, d.name AS doctor,
                       a.visit_date, a.period
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE a.patient_id = ? AND vo.status = 'BOOKED' AND a.visit_date = ?
                  AND a.cancelled_at IS NULL
                ORDER BY vo.id DESC
                """).params(patientId, today).query((rs, row) -> new VisitRow(rs.getLong("visit_order_id"),
                rs.getLong("appointment_id"), rs.getString("department"), rs.getString("doctor"),
                rs.getObject("visit_date", LocalDate.class), Period.valueOf(rs.getString("period"))))
                .list().stream().findFirst().orElse(null);
        if (order == null) return null;
        ensureFees(order.visitOrderId());
        var items = db.sql("""
                SELECT id, item_name, amount_cents, insurance_cents, self_cents, status, exam_code
                FROM payment_item WHERE visit_order_id = ? ORDER BY id
                """).param(order.visitOrderId()).query((rs, row) -> new FeeItem(rs.getLong("id"),
                rs.getString("item_name"), rs.getInt("amount_cents"), rs.getInt("insurance_cents"),
                rs.getInt("self_cents"), rs.getString("status"), rs.getString("exam_code"))).list();
        int total = items.stream().mapToInt(FeeItem::amount).sum();
        int insurance = items.stream().mapToInt(FeeItem::insurance).sum();
        int self = items.stream().mapToInt(FeeItem::self).sum();
        var queued = db.sql("""
                SELECT exam_code FROM exam_request
                WHERE visit_order_id = ? AND status = 'QUEUED' ORDER BY id
                """).param(order.visitOrderId()).query(String.class).list();
        var current = currentOrder(order.visitOrderId());
        return new Bill(order.visitOrderId(), order.appointmentId(), order.department(), order.doctor(),
                order.date(), order.period(), items, total, insurance, self, queued,
                current == null ? null : current.status(), current == null ? null : current.idemKey(),
                current == null ? 0 : current.id());
    }

    /** 创建待支付订单：同一就诊单重复创建返回原订单，不产生第二笔交易。 */
    @Transactional
    public Bill createOrder(int patientId, long visitOrderId) {
        var visit = db.sql("""
                SELECT vo.id AS visit_order_id, vo.appointment_id, p.name AS department, d.name AS doctor,
                       a.visit_date, a.period
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE vo.id = ? AND a.patient_id = ? AND vo.status = 'BOOKED' AND a.visit_date = ?
                  AND a.cancelled_at IS NULL
                """).params(visitOrderId, patientId, LocalDate.now(clock))
                .query((rs, row) -> new VisitRow(rs.getLong("visit_order_id"), rs.getLong("appointment_id"),
                        rs.getString("department"), rs.getString("doctor"),
                        rs.getObject("visit_date", LocalDate.class), Period.valueOf(rs.getString("period"))))
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "当日就诊单不存在或已取消"));
        ensureFees(visitOrderId);
        var existing = currentOrder(visitOrderId);
        if (existing != null) return bill(patientId);
        var totals = db.sql("""
                SELECT COALESCE(SUM(amount_cents), 0) AS total, COALESCE(SUM(insurance_cents), 0) AS insurance,
                       COALESCE(SUM(self_cents), 0) AS self
                FROM payment_item WHERE visit_order_id = ?
                """).param(visitOrderId).query((rs, row) -> new int[]{rs.getInt("total"),
                rs.getInt("insurance"), rs.getInt("self")}).single();
        String idem = UUID.randomUUID().toString();
        db.sql("""
                INSERT INTO payment_order(visit_order_id, patient_id, idem_key, total_cents,
                                          insurance_cents, self_cents, status)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
                """).params(visitOrderId, patientId, idem, totals[0], totals[1], totals[2]).update();
        log.record("patient", patientId, "payment_order", visitOrderId, "CREATE_ORDER", "PENDING", "无",
                "费用合计 " + totals[0] + " 分（医保 " + totals[1] + " / 自费 " + totals[2] + "）；幂等键 " + idem);
        return bill(patientId);
    }

    /** 模拟支付发起：SUCCESS/FAIL 立即以服务端回调入账；TIMEOUT 只标记超时，等待定时任务核对，不产生成功记录。 */
    @Transactional
    public PayResult initiatePay(int patientId, long orderId, String outcome) {
        var order = loadOrder(patientId, orderId);
        if (!List.of("PENDING", "PAYING", "FAILED", "TIMEOUT").contains(order.status())) {
            return new PayResult(order.status(), true, 0, "该订单已支付，请勿重复支付");
        }
        db.sql("UPDATE payment_order SET status = 'PAYING' WHERE id = ?").param(orderId).update();
        if ("TIMEOUT".equalsIgnoreCase(outcome)) {
            db.sql("UPDATE payment_order SET timeout_at = ? WHERE id = ?")
                    .params(LocalDateTime.now(clock), orderId).update();
            log.record("patient", patientId, "payment_order", order.visitOrderId(), "PAY_INIT", "PAYING",
                    order.status(), "模拟支付超时：等待定时任务核对，未产生成功记录");
            return new PayResult("PAYING", false, 0, "已发起支付，但平台未返回成功；超时后由定时任务确认为未支付。");
        }
        String result = "FAIL".equalsIgnoreCase(outcome) ? "FAIL" : "SUCCESS";
        return applyCallback(patientId, orderId, order.idemKey() + ":" + result, result);
    }

    /** 平台回调入口：回调幂等键唯一；同一订单即使收到多次成功通知也只入账、入队一次。 */
    @Transactional
    public PayResult applyCallback(int patientId, long orderId, String callbackKey, String result) {
        if (callbackKey == null || callbackKey.isBlank()) throw bad("回调幂等键不能为空");
        if (!List.of("SUCCESS", "FAIL", "TIMEOUT").contains(result)) throw bad("支付结果无效");
        var order = loadOrder(patientId, orderId);
        // 已支付是本演示的终态：后续任何通知都不再改变入账与入队，保证状态单向流转。
        if ("PAID".equals(order.status())) {
            return new PayResult("PAID", true, 0, "重复成功通知已忽略：订单已入账，未重复入队。");
        }
        try {
            db.sql("INSERT INTO payment_callback(idem_key, order_id, result, received_at) VALUES (?, ?, ?, ?)")
                    .params(callbackKey, orderId, result, LocalDateTime.now(clock)).update();
        } catch (DuplicateKeyException duplicate) {
            return new PayResult(order.status(), true, 0, "重复回调已忽略：不重复入账、不重复入队。");
        }
        // 回调落库后重新读取订单，避免并发回调用旧状态判断。
        var fresh = loadOrder(patientId, orderId);
        if ("PAID".equals(fresh.status())) {
            return new PayResult("PAID", true, 0, "重复成功通知已忽略：订单已入账，未重复入队。");
        }
        int enqueued = 0;
        String after = result;
        if ("SUCCESS".equals(result)) {
            // 条件更新（CAS）：只有非终态订单能被置为已支付，影响行数为 0 说明已被并发通知入账。
            // 配合回调幂等键唯一索引与 exam_request 唯一约束，三重保证重复成功通知只入账、入队一次。
            int changed = db.sql("""
                    UPDATE payment_order SET status = 'PAID', paid_at = ?, timeout_at = NULL
                    WHERE id = ? AND status <> 'PAID'
                    """).params(LocalDateTime.now(clock), orderId).update();
            if (changed == 0) {
                return new PayResult("PAID", true, 0, "重复成功通知已忽略：订单已入账，未重复入队。");
            }
            db.sql("UPDATE payment_item SET status = 'PAID' WHERE order_id = ? OR visit_order_id = ?")
                    .params(orderId, fresh.visitOrderId()).update();
            var paidItems = db.sql("""
                    SELECT id, item_name, exam_code FROM payment_item
                    WHERE visit_order_id = ? AND exam_code IS NOT NULL ORDER BY id
                    """).param(fresh.visitOrderId()).query((rs, row) -> new String[]{
                    String.valueOf(rs.getLong("id")), rs.getString("item_name"), rs.getString("exam_code")}).list();
            for (String[] item : paidItems) {
                try {
                    db.sql("""
                            INSERT INTO exam_request(payment_item_id, visit_order_id, patient_id,
                                                     exam_code, exam_name, status, enqueued_at)
                            VALUES (?, ?, ?, ?, ?, 'QUEUED', ?)
                            """).params(Long.parseLong(item[0]), fresh.visitOrderId(), fresh.patientId(),
                            item[2], item[1], LocalDateTime.now(clock)).update();
                    enqueued++;
                } catch (DuplicateKeyException ignored) {
                    // 同一缴费明细只入队一次。
                }
            }
            // 第 6 天：检查已缴费入队后，为同一就诊单生成/补录待审核报告，供同科另一位医护审核发布。
            reports.onExamsPaid(fresh.visitOrderId());
            after = "PAID；检查入队 " + enqueued + " 项";
        } else {
            String dbStatus = "FAIL".equals(result) ? "FAILED" : result;
            db.sql("UPDATE payment_order SET status = ?, timeout_at = NULL WHERE id = ?")
                    .params(dbStatus, orderId).update();
            if ("FAIL".equals(result)) {
                db.sql("UPDATE payment_item SET status = 'UNPAID' WHERE visit_order_id = ? AND status = 'PAID'")
                        .param(fresh.visitOrderId()).update();
            }
        }
        log.record("patient", patientId, "payment_order", fresh.visitOrderId(),
                "PAY_" + result, after, fresh.status(), "回调幂等键 " + callbackKey);
        return new PayResult(after.startsWith("PAID") ? "PAID" : ("FAIL".equals(result) ? "FAILED" : result),
                false, enqueued,
                "SUCCESS".equals(result) ? "支付成功，已入账并完成检查入队。"
                        : "FAIL".equals(result) ? "支付失败，未入账；费用仍待支付，可重试。"
                        : "平台通知超时未付，订单保持未支付。");
    }

    /** 定时任务核对：只有 PAYING 且带超时标记的订单才被置为 TIMEOUT，绝不产生成功记录或入队。 */
    @Transactional
    public ReconcileResult reconcileTimeouts() {
        var due = db.sql("""
                SELECT id FROM payment_order WHERE status = 'PAYING' AND timeout_at IS NOT NULL
                """).query(Long.class).list();
        int changed = 0;
        for (long id : due) {
            var row = db.sql("SELECT patient_id, visit_order_id FROM payment_order WHERE id = ?")
                    .param(id).query((rs, r) -> new long[]{rs.getInt("patient_id"), rs.getLong("visit_order_id")})
                    .single();
            db.sql("UPDATE payment_order SET status = 'TIMEOUT' WHERE id = ? AND status = 'PAYING'")
                    .param(id).update();
            log.record("system", 0, "payment_order", row[1], "TIMEOUT_RECONCILE", "TIMEOUT", "PAYING",
                    "定时任务核对：平台无成功通知，确认未支付");
            changed++;
        }
        return new ReconcileResult(due.size(), changed);
    }

    /** 低频后台核对；演示也可通过接口手动触发，便于当场看到超时确认结果。 */
    @Scheduled(initialDelay = 300000, fixedDelay = 300000)
    public void scheduledReconcile() {
        reconcileTimeouts();
    }

    private OrderRow currentOrder(long visitOrderId) {
        return db.sql("""
                SELECT id, visit_order_id, patient_id, idem_key, status, timeout_at FROM payment_order
                WHERE visit_order_id = ? ORDER BY id DESC
                """).param(visitOrderId).query((rs, row) -> new OrderRow(rs.getLong("id"),
                rs.getLong("visit_order_id"), rs.getInt("patient_id"), rs.getString("idem_key"),
                rs.getString("status"), rs.getObject("timeout_at", LocalDateTime.class)))
                .optional().orElse(null);
    }

    private OrderRow loadOrder(int patientId, long orderId) {
        return db.sql("""
                SELECT id, visit_order_id, patient_id, idem_key, status, timeout_at FROM payment_order
                WHERE id = ? AND patient_id = ?
                """).params(orderId, patientId).query((rs, row) -> new OrderRow(rs.getLong("id"),
                rs.getLong("visit_order_id"), rs.getInt("patient_id"), rs.getString("idem_key"),
                rs.getString("status"), rs.getObject("timeout_at", LocalDateTime.class)))
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "缴费单不存在"));
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }
}
