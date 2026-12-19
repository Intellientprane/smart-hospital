package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.springframework.http.HttpStatus.*;

/**
 * 第 4 天 UC-05：当日签到、医护逐号叫号、患者候诊进度、连续三次未到过号、
 * 数据源中断时保留上次更新时间且不伪造进度。
 */
@Service
public class QueueService {
    public record Ticket(long id, long visitOrderId, int doctorId, String department, String doctor,
                         String patientName, LocalDate date, Period period, int ticketNo, String status,
                         int noShowCount, LocalDateTime checkedInAt, LocalDateTime calledAt) {}
    public record PatientQueue(boolean checkedIn, Long visitOrderId, String department, String doctor,
                               LocalDate date, Period period, Ticket ticket, boolean available,
                               Integer currentNo, Integer myNo, Integer ahead, Integer estimatedMinutes,
                               LocalDateTime lastUpdate, String message) {}
    public record StaffQueue(int currentNo, boolean sourceAvailable, LocalDateTime lastUpdate,
                             List<Ticket> tickets, int waiting) {}

    private record VisitRow(long visitOrderId, int doctorId, String department, String doctor,
                            LocalDate date, Period period) {}

    private static final int NO_SHOW_LIMIT = 3;
    private static final int MINUTES_PER_PATIENT = 5;

    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;

    public QueueService(JdbcClient db, Clock clock, OperationLog log) {
        this.db = db;
        this.clock = clock;
        this.log = log;
    }

    /** 签到：只接受 visit_date = 当天 的有效就诊单，每人每单只入队一次。 */
    @Transactional
    public Ticket checkIn(int patientId, long visitOrderId) {
        var visit = db.sql("""
                SELECT a.doctor_id, p.name AS department, d.name AS doctor, a.period
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE vo.id = ? AND a.patient_id = ? AND vo.status = 'BOOKED'
                  AND a.visit_date = ? AND a.cancelled_at IS NULL
                """).params(visitOrderId, patientId, LocalDate.now(clock))
                .query((rs, row) -> new VisitRow(visitOrderId, rs.getInt("doctor_id"),
                        rs.getString("department"), rs.getString("doctor"), LocalDate.now(clock),
                        Period.valueOf(rs.getString("period"))))
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "当日就诊单不存在或已取消"));
        Integer exists = db.sql("SELECT id FROM queue_ticket WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).optional().orElse(null);
        if (exists != null) throw new ResponseStatusException(CONFLICT, "该就诊单已签到，请勿重复排队");
        ensureState(visit.doctorId(), LocalDate.now(clock), visit.period());
        int ticketNo = db.sql("""
                SELECT COALESCE(MAX(ticket_no), 0) + 1 FROM queue_ticket
                WHERE doctor_id = ? AND visit_date = ? AND period = ?
                """).params(visit.doctorId(), LocalDate.now(clock), visit.period().name())
                .query(Integer.class).single();
        long id = db.sql("""
                SELECT id FROM FINAL TABLE (
                    INSERT INTO queue_ticket(visit_order_id, patient_id, doctor_id, visit_date, period,
                                             ticket_no, status, checked_in_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'WAITING', ?, ?)
                )
                """).params(visitOrderId, patientId, visit.doctorId(), LocalDate.now(clock),
                visit.period().name(), ticketNo, LocalDateTime.now(clock), LocalDateTime.now(clock))
                .query(Long.class).single();
        log.record("patient", patientId, "queue_ticket", visitOrderId, "CHECKIN", "WAITING", "未签到",
                visit.doctor() + " " + ScheduleService.periodName(visit.period()) + " 第 " + ticketNo + " 号");
        return ticket(id);
    }

    /** 患者候诊信息：数据源中断时不返回当前号与等待时间，只保留上次更新时间与就诊单。 */
    public PatientQueue myQueue(int patientId) {
        var todayVisit = db.sql("""
                SELECT vo.id AS visit_order_id, d.id AS doctor_id, p.name AS department, d.name AS doctor,
                       a.visit_date, a.period
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE a.patient_id = ? AND vo.status = 'BOOKED' AND a.visit_date = ?
                  AND a.cancelled_at IS NULL
                ORDER BY vo.id DESC
                """).params(patientId, LocalDate.now(clock))
                .query((rs, row) -> new VisitRow(rs.getLong("visit_order_id"), rs.getInt("doctor_id"),
                        rs.getString("department"), rs.getString("doctor"),
                        rs.getObject("visit_date", LocalDate.class), Period.valueOf(rs.getString("period"))))
                .list().stream().findFirst().orElse(null);
        if (todayVisit == null) {
            return new PatientQueue(false, null, null, null, null, null, null, true,
                    null, null, null, null, null, "今天没有可签到的就诊单，请先预约或到院后签到。");
        }
        var ticketId = db.sql("SELECT id FROM queue_ticket WHERE visit_order_id = ? AND status <> 'CANCELLED'")
                .param(todayVisit.visitOrderId()).query(Long.class).optional().orElse(null);
        if (ticketId == null) {
            return new PatientQueue(false, todayVisit.visitOrderId(), todayVisit.department(), todayVisit.doctor(),
                    LocalDate.now(clock), todayVisit.period(), null, true,
                    null, null, null, null, null, "请点击“当日签到”进入候诊队列。");
        }
        var row = ticket(ticketId);
        var state = stateRow(row.doctorId(), row.date(), row.period());
        if (!state.available()) {
            return new PatientQueue(true, todayVisit.visitOrderId(), row.department(), row.doctor(), row.date(),
                    row.period(), row, false, null, null, null, null, state.lastUpdate(),
                    "排队信息暂不可用，请稍后重试；就诊信息已保留。");
        }
        int ahead = db.sql("""
                SELECT COUNT(*) FROM queue_ticket
                WHERE doctor_id = ? AND visit_date = ? AND period = ? AND status = 'WAITING' AND ticket_no < ?
                """).params(row.doctorId(), row.date(), row.period().name(), row.ticketNo())
                .query(Integer.class).single();
        int current = state.currentNo();
        String message = switch (row.status()) {
            case "CALLED" -> "轮到您就诊，请前往 " + row.department() + " 诊室。";
            case "SKIPPED" -> "已过号（连续三次未到），请联系医护确认是否重新排队。";
            case "DONE" -> "本次就诊已完成。";
            default -> row.ticketNo() == current + 1 ? "下一位即将叫到您，请在候诊区等候。"
                    : "请耐心等候，叫号将以页面显示的当前号为准。";
        };
        return new PatientQueue(true, todayVisit.visitOrderId(), row.department(), row.doctor(), row.date(),
                row.period(), row, true, current, row.ticketNo(), ahead, ahead * MINUTES_PER_PATIENT,
                state.lastUpdate(), message);
    }

    /** 医护查看本人当日队列；只返回 doctor_id = 当前账号 的数据。 */
    public StaffQueue staffQueue(int staffId) {
        ensureState(staffId, LocalDate.now(clock), Period.AM);
        ensureState(staffId, LocalDate.now(clock), Period.PM);
        // 界面以当前有候诊的时段为准。
        var am = stateRow(staffId, LocalDate.now(clock), Period.AM);
        var pm = stateRow(staffId, LocalDate.now(clock), Period.PM);
        var active = db.sql("""
                SELECT COUNT(*) FROM queue_ticket WHERE doctor_id = ? AND visit_date = ? AND period = 'PM'
                """).params(staffId, LocalDate.now(clock)).query(Integer.class).single() > 0 ? pm : am;
        var tickets = db.sql("""
                SELECT qt.id, qt.visit_order_id, qt.doctor_id, qt.patient_id, p.name AS department, d.name AS doctor,
                       qt.visit_date, qt.period, qt.ticket_no, qt.status, qt.no_show_count,
                       qt.checked_in_at, qt.called_at
                FROM queue_ticket qt
                JOIN doctor d ON d.id = qt.doctor_id
                JOIN department p ON p.id = d.department_id
                WHERE qt.doctor_id = ? AND qt.visit_date = ?
                ORDER BY CASE WHEN qt.period = 'AM' THEN 0 ELSE 1 END, qt.ticket_no
                """).params(staffId, LocalDate.now(clock)).query((rs, row) -> readTicket(rs)).list();
        int waiting = (int) tickets.stream().filter(t -> "WAITING".equals(t.status())).count();
        return new StaffQueue(active.currentNo(), active.available(), active.lastUpdate(), tickets, waiting);
    }

    @Transactional
    public StaffQueue callNext(int staffId) {
        var state = ensureState(staffId, LocalDate.now(clock), activePeriod(staffId));
        if (!state.available()) throw new ResponseStatusException(CONFLICT, "排队数据源中断，无法叫号；请先恢复数据源");
        var next = db.sql("""
                SELECT id FROM queue_ticket
                WHERE doctor_id = ? AND visit_date = ? AND period = ? AND status = 'WAITING'
                ORDER BY ticket_no LIMIT 1
                """).params(staffId, LocalDate.now(clock), state.period().name())
                .query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "当前没有候诊患者，请先签到"));
        var t = ticket(next);
        db.sql("UPDATE queue_state SET current_no = ?, last_update = ? WHERE id = ?")
                .params(t.ticketNo(), LocalDateTime.now(clock), state.id()).update();
        db.sql("UPDATE queue_ticket SET status = 'CALLED', called_at = ?, updated_at = ? WHERE id = ?")
                .params(LocalDateTime.now(clock), LocalDateTime.now(clock), next).update();
        log.record("staff", staffId, "queue_ticket", t.visitOrderId(), "CALL", "CALLED",
                "当前号 " + state.currentNo(), "叫到 " + t.ticketNo() + " 号");
        return staffQueue(staffId);
    }

    @Transactional
    public StaffQueue noShow(int staffId, long ticketId) {
        var t = ownedTicket(staffId, ticketId);
        if (!"CALLED".equals(t.status())) throw new ResponseStatusException(CONFLICT, "只有已叫号的患者可以登记未到");
        int count = t.noShowCount() + 1;
        String status = count >= NO_SHOW_LIMIT ? "SKIPPED" : "WAITING";
        db.sql("UPDATE queue_ticket SET no_show_count = ?, status = ?, updated_at = ? WHERE id = ?")
                .params(count, status, LocalDateTime.now(clock), ticketId).update();
        log.record("staff", staffId, "queue_ticket", t.visitOrderId(),
                count >= NO_SHOW_LIMIT ? "SKIP" : "NO_SHOW", status,
                "未到 " + t.noShowCount() + " 次", "未到 " + count + " 次" + (count >= NO_SHOW_LIMIT ? "，标记过号" : ""));
        return staffQueue(staffId);
    }

    @Transactional
    public StaffQueue requeue(int staffId, long ticketId) {
        var t = ownedTicket(staffId, ticketId);
        if (!"SKIPPED".equals(t.status())) throw new ResponseStatusException(CONFLICT, "只有过号患者可以重新排队");
        int ticketNo = db.sql("""
                SELECT COALESCE(MAX(ticket_no), 0) + 1 FROM queue_ticket
                WHERE doctor_id = ? AND visit_date = ? AND period = ?
                """).params(t.doctorId(), t.date(), t.period().name()).query(Integer.class).single();
        db.sql("UPDATE queue_ticket SET status = 'WAITING', ticket_no = ?, no_show_count = 0, "
                + "called_at = NULL, updated_at = ? WHERE id = ?")
                .params(ticketNo, LocalDateTime.now(clock), ticketId).update();
        log.record("staff", staffId, "queue_ticket", t.visitOrderId(), "REQUEUE", "WAITING",
                "已过号", "重新排到 " + ticketNo + " 号");
        return staffQueue(staffId);
    }

    @Transactional
    public StaffQueue done(int staffId, long ticketId) {
        var t = ownedTicket(staffId, ticketId);
        if (!"CALLED".equals(t.status())) throw new ResponseStatusException(CONFLICT, "只有已叫号的患者可以完成就诊");
        db.sql("UPDATE queue_ticket SET status = 'DONE', updated_at = ? WHERE id = ?")
                .params(LocalDateTime.now(clock), ticketId).update();
        log.record("staff", staffId, "queue_ticket", t.visitOrderId(), "DONE", "DONE", "CALLED", "就诊完成");
        return staffQueue(staffId);
    }

    /** 模拟叫号数据源中断/恢复：无论是否变化都更新 last_update，患者端据此显示“上次更新”。 */
    @Transactional
    public StaffQueue source(int staffId, boolean available) {
        var period = activePeriod(staffId);
        var state = ensureState(staffId, LocalDate.now(clock), period);
        db.sql("UPDATE queue_state SET source_available = ?, last_update = ? WHERE id = ?")
                .params(available, LocalDateTime.now(clock), state.id()).update();
        log.record("staff", staffId, "queue_state", 0, "SOURCE",
                available ? "AVAILABLE" : "UNAVAILABLE",
                state.available() ? "可用" : "中断", available ? "数据源恢复" : "数据源中断");
        return staffQueue(staffId);
    }

    // ---------- 内部工具 ----------

    private record StateRow(long id, int currentNo, boolean available, LocalDateTime lastUpdate, Period period) {}

    private StateRow stateRow(int doctorId, LocalDate date, Period period) {
        return db.sql("""
                SELECT id, current_no, source_available, last_update FROM queue_state
                WHERE doctor_id = ? AND visit_date = ? AND period = ?
                """).params(doctorId, date, period.name())
                .query((rs, row) -> new StateRow(rs.getLong("id"), rs.getInt("current_no"),
                        rs.getBoolean("source_available"), rs.getObject("last_update", LocalDateTime.class), period))
                .single();
    }

    private StateRow ensureState(int doctorId, LocalDate date, Period period) {
        Integer count = db.sql("""
                SELECT COUNT(*) FROM queue_state WHERE doctor_id = ? AND visit_date = ? AND period = ?
                """).params(doctorId, date, period.name()).query(Integer.class).single();
        if (count == 0) {
            db.sql("""
                    INSERT INTO queue_state(doctor_id, visit_date, period, current_no, source_available, last_update)
                    VALUES (?, ?, ?, 0, TRUE, ?)
                    """).params(doctorId, date, period.name(), LocalDateTime.now(clock)).update();
        }
        return stateRow(doctorId, date, period);
    }

    private Period activePeriod(int doctorId) {
        Integer count = db.sql("""
                SELECT COUNT(*) FROM queue_ticket WHERE doctor_id = ? AND visit_date = ? AND period = 'PM'
                """).params(doctorId, LocalDate.now(clock)).query(Integer.class).single();
        return count > 0 ? Period.PM : Period.AM;
    }

    private Ticket ownedTicket(int staffId, long ticketId) {
        var t = db.sql("""
                SELECT qt.id, qt.visit_order_id, qt.doctor_id, qt.patient_id, p.name AS department, d.name AS doctor,
                       qt.visit_date, qt.period, qt.ticket_no, qt.status, qt.no_show_count,
                       qt.checked_in_at, qt.called_at
                FROM queue_ticket qt
                JOIN doctor d ON d.id = qt.doctor_id
                JOIN department p ON p.id = d.department_id
                WHERE qt.id = ? AND qt.doctor_id = ?
                """).params(ticketId, staffId).query((rs, row) -> readTicket(rs))
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "候诊记录不存在"));
        return t;
    }

    private Ticket ticket(long ticketId) {
        return db.sql("""
                SELECT qt.id, qt.visit_order_id, qt.doctor_id, qt.patient_id, p.name AS department, d.name AS doctor,
                       qt.visit_date, qt.period, qt.ticket_no, qt.status, qt.no_show_count,
                       qt.checked_in_at, qt.called_at
                FROM queue_ticket qt
                JOIN doctor d ON d.id = qt.doctor_id
                JOIN department p ON p.id = d.department_id
                WHERE qt.id = ?
                """).param(ticketId).query((rs, row) -> readTicket(rs)).single();
    }

    private Ticket readTicket(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Ticket(rs.getLong("id"), rs.getLong("visit_order_id"), rs.getInt("doctor_id"),
                rs.getString("department"), rs.getString("doctor"), patientName(rs.getInt("patient_id")),
                rs.getObject("visit_date", LocalDate.class), Period.valueOf(rs.getString("period")),
                rs.getInt("ticket_no"), rs.getString("status"), rs.getInt("no_show_count"),
                rs.getObject("checked_in_at", LocalDateTime.class), rs.getObject("called_at", LocalDateTime.class));
    }

    /** 与报告模块一致的模拟患者姓名，便于医护叫号界面核对就诊人。 */
    private static String patientName(int patientId) {
        return switch (patientId) {
            case 1 -> "李明";
            case 2 -> "王悦";
            default -> "患者" + patientId;
        };
    }
}
