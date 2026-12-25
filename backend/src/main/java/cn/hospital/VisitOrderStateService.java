package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 就诊单九状态状态机（SRS 3.3.3 图 3-19、SDS 3.4.5 图 3-27）。
 * 所有状态迁移必须经过本服务：先校验合法迁移，再以 version 做条件更新；
 * 非法迁移、并发冲突与成功迁移都会写入操作日志。
 */
@Service
public class VisitOrderStateService {
    public static final String BOOKED = "BOOKED";
    public static final String CHECKED_IN = "CHECKED_IN";
    public static final String WAITING = "WAITING";
    public static final String IN_CONSULT = "IN_CONSULT";
    public static final String PENDING_EXAM = "PENDING_EXAM";
    public static final String PENDING_MED = "PENDING_MED";
    public static final String COMPLETED = "COMPLETED";
    public static final String CANCELLED = "CANCELLED";
    public static final String SKIPPED = "SKIPPED";

    private static final Map<String, Set<String>> ALLOWED = Map.of(
            BOOKED, Set.of(CHECKED_IN, CANCELLED),
            CHECKED_IN, Set.of(WAITING),
            WAITING, Set.of(IN_CONSULT),
            IN_CONSULT, Set.of(WAITING, SKIPPED, PENDING_EXAM, PENDING_MED, COMPLETED),
            PENDING_EXAM, Set.of(PENDING_MED, COMPLETED),
            PENDING_MED, Set.of(COMPLETED),
            SKIPPED, Set.of(WAITING),
            COMPLETED, Set.of(),
            CANCELLED, Set.of());

    private record Row(long id, long appointmentId, String status, int version) {}

    private final JdbcClient db;
    private final OperationLog log;

    public VisitOrderStateService(JdbcClient db, OperationLog log) {
        this.db = db;
        this.log = log;
    }

    public static boolean canTransition(String from, String to) {
        return from != null && to != null && ALLOWED.getOrDefault(from, Set.of()).contains(to);
    }

    public String status(long visitOrderId) {
        return load(visitOrderId).status();
    }

    public void transition(long visitOrderId, String target, String actorRole, int actorId, String action) {
        transition(visitOrderId, target, actorRole, actorId, action, null);
    }

    /**
     * 统一迁移入口：先判定合法迁移，再以 version + status 条件更新，避免并发覆盖。
     * queueNo 仅签到/重新排队时写入，其他迁移保持原号序。
     */
    @Transactional
    public void transition(long visitOrderId, String target, String actorRole, int actorId, String action,
                           Integer queueNo) {
        transitionAt(visitOrderId, target, actorRole, actorId, action, queueNo, null);
    }

    /**
     * 指定期望版本号的迁移入口，供持有就诊单快照的调用方做并发保护；
     * 版本不一致时提示刷新重试并写冲突日志。
     */
    @Transactional
    public void transitionAt(long visitOrderId, String target, String actorRole, int actorId, String action,
                             Integer queueNo, Integer expectedVersion) {
        Row row = load(visitOrderId);
        if (expectedVersion != null && row.version() != expectedVersion) {
            log.recordIndependent(actorRole, actorId, "visit_order", visitOrderId, action, "CONFLICT",
                    row.status(), String.valueOf(target));
            throw new ResponseStatusException(CONFLICT, "就诊单状态已变化，请刷新后重试");
        }
        if (!canTransition(row.status(), target)) {
            log.recordIndependent(actorRole, actorId, "visit_order", visitOrderId, action, "REJECTED",
                    row.status(), String.valueOf(target));
            throw new ResponseStatusException(CONFLICT, "当前状态不允许该操作");
        }
        int changed = db.sql("""
                UPDATE visit_order
                SET status = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP,
                    queue_no = COALESCE(?, queue_no)
                WHERE id = ? AND version = ? AND status = ?
                """).params(target, queueNo, visitOrderId, row.version(), row.status()).update();
        if (changed == 0) {
            log.recordIndependent(actorRole, actorId, "visit_order", visitOrderId, action, "CONFLICT",
                    row.status(), target);
            throw new ResponseStatusException(CONFLICT, "就诊单状态已变化，请刷新后重试");
        }
        log.record(actorRole, actorId, "visit_order", visitOrderId, action, "OK", row.status(), target);
    }

    public void transitionByAppointment(long appointmentId, String target, String actorRole, int actorId,
                                        String action) {
        Long visitOrderId = db.sql("SELECT id FROM visit_order WHERE appointment_id = ?")
                .param(appointmentId).query(Long.class).optional().orElse(null);
        if (visitOrderId == null) throw new ResponseStatusException(NOT_FOUND, "就诊单不存在");
        transition(visitOrderId, target, actorRole, actorId, action);
    }

    /**
     * 检查报告状态变化后推进就诊单：待检查且该就诊单的检查报告已全部发布时，
     * 进入待取药（SRS 3.3.3、SDS 3.4.5）。
     */
    @Transactional
    public void onExamsPublished(long visitOrderId, int staffId) {
        Row row = load(visitOrderId);
        if (!PENDING_EXAM.equals(row.status())) return;
        int queued = db.sql("""
                SELECT COUNT(*) FROM exam_request WHERE visit_order_id = ? AND status = 'QUEUED'
                """).param(visitOrderId).query(Integer.class).single();
        int totalReports = db.sql("SELECT COUNT(*) FROM exam_report WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).single();
        int unpublished = db.sql("""
                SELECT COUNT(*) FROM exam_report WHERE visit_order_id = ? AND status <> 'PUBLISHED'
                """).param(visitOrderId).query(Integer.class).single();
        if (queued > 0 && totalReports > 0 && unpublished == 0) {
            transition(visitOrderId, PENDING_MED, "staff", staffId, "EXAM_DONE");
        }
    }

    /**
     * 日终处理：把指定业务日未签到的已预约就诊单置为已取消，
     * 写就诊单与预约日志并释放预约占用（SRS 3.3.3）。
     */
    @Transactional
    public void cancelUncheckedInForDate(LocalDate day) {
        cancelUncheckedIn("a.visit_date = ?", day);
    }

    /**
     * 一次推进多天时，跨过的每一个业务日都应按日终处理：
     * 取消所有早于新业务日且仍未签到的已预约就诊单。
     */
    @Transactional
    public void cancelUncheckedInBefore(LocalDate businessDate) {
        cancelUncheckedIn("a.visit_date < ?", businessDate);
    }

    private void cancelUncheckedIn(String dateCondition, LocalDate day) {
        var rows = db.sql("""
                SELECT vo.id, vo.appointment_id
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                WHERE vo.status = 'BOOKED' AND a.cancelled_at IS NULL AND %s
                """.formatted(dateCondition)).param(day)
                .query((rs, row) -> new long[]{rs.getLong("id"), rs.getLong("appointment_id")}).list();
        for (long[] row : rows) {
            long visitOrderId = row[0];
            long appointmentId = row[1];
            transition(visitOrderId, CANCELLED, "system", 0, "AUTO_CANCEL");
            db.sql("UPDATE appointment SET cancelled_at = CURRENT_TIMESTAMP WHERE id = ? AND cancelled_at IS NULL")
                    .param(appointmentId).update();
            log.record("system", 0, "appointment", appointmentId, "AUTO_CANCEL", "CANCELLED",
                    "BOOKED", "未签到自动取消");
        }
    }

    private Row load(long visitOrderId) {
        return db.sql("""
                SELECT id, appointment_id, status, version FROM visit_order WHERE id = ?
                """).param(visitOrderId).query((rs, row) -> new Row(rs.getLong("id"),
                rs.getLong("appointment_id"), rs.getString("status"), rs.getInt("version")))
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "就诊单不存在"));
    }
}