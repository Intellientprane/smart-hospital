package cn.hospital;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.springframework.http.HttpStatus.*;

@Service
public class BookingService {
    record Department(int id, String name, String location) {}
    record Slot(int doctorId, String name, String title, String specialty,
                LocalDate date, Period period, int remaining, int capacity, boolean suspended) {}
    record Booking(int doctorId, LocalDate date, Period period) {}
    record Appointment(long id, int departmentId, int doctorId, String department, String location, String doctor,
                       LocalDate date, Period period, boolean cancelled, boolean suspended,
                       boolean canCancel, boolean canReschedule) {}

    private record ShiftRow(int capacity, String status) {}
    private record AppointmentRow(int doctorId, int departmentId, LocalDate date, Period period, boolean cancelled) {}

    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;
    private final ScheduleService schedules;
    private final VisitOrderStateService states;

    public BookingService(JdbcClient db, Clock clock, OperationLog log, ScheduleService schedules,
                          VisitOrderStateService states) {
        this.db = db;
        this.clock = clock;
        this.log = log;
        this.schedules = schedules;
        this.states = states;
    }

    public List<Department> departments() {
        return db.sql("SELECT id, name, location FROM department ORDER BY id")
                .query(Department.class).list();
    }

    /** 患者端号源：只展示已发布与已停诊班次，待发布班次对患者不可见；余量全部来自 schedule 表。 */
    public List<Slot> schedule(int departmentId) {
        LocalDate start = schedules.firstDay();
        LocalDate end = schedules.lastDay();
        return db.sql("""
                SELECT d.id, d.name, d.title, d.specialty, s.visit_date, s.period, s.capacity, s.status,
                       COUNT(a.id) AS booked
                FROM schedule s
                JOIN doctor d ON d.id = s.doctor_id
                LEFT JOIN appointment a ON a.doctor_id = s.doctor_id AND a.visit_date = s.visit_date
                    AND a.period = s.period AND a.cancelled_at IS NULL
                WHERE d.department_id = ? AND s.status IN ('OPEN', 'SUSPENDED')
                  AND s.visit_date BETWEEN ? AND ?
                GROUP BY s.id, d.id, d.name, d.title, d.specialty, s.visit_date, s.period, s.capacity, s.status
                ORDER BY s.visit_date, CASE WHEN s.period = 'AM' THEN 0 ELSE 1 END, d.id
                """).params(departmentId, start, end).query((rs, row) -> {
            int capacity = rs.getInt("capacity");
            int booked = rs.getInt("booked");
            boolean suspended = "SUSPENDED".equals(rs.getString("status"));
            int remaining = suspended ? 0 : Math.max(0, capacity - booked);
            return new Slot(rs.getInt("id"), rs.getString("name"), rs.getString("title"),
                    rs.getString("specialty"), rs.getObject("visit_date", LocalDate.class),
                    Period.valueOf(rs.getString("period")), remaining, capacity, suspended);
        }).list();
    }

    @Transactional
    public void book(int patientId, Booking booking) {
        if (booking == null) throw bad("请选择有效的就诊时段");
        LocalDate start = schedules.firstDay();
        LocalDate end = schedules.lastDay();
        if (booking.date() == null || booking.period() == null
                || booking.date().isBefore(start) || booking.date().isAfter(end)) {
            throw bad("请选择未来 " + schedules.rule().horizonDays() + " 天内的有效时段");
        }
        // 同一医生的预约串行核对班次余量，跨医生的同科重复预约由唯一约束兜底。
        int departmentId = db.sql("SELECT department_id FROM doctor WHERE id = ? FOR UPDATE")
                .param(booking.doctorId()).query(Integer.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "医生不存在"));
        ShiftRow shift = lockShift(booking.doctorId(), booking.date(), booking.period());
        if (shift == null || "DRAFT".equals(shift.status())) {
            throw conflict("该时段暂未开放预约，请选择其他时段");
        }
        if ("SUSPENDED".equals(shift.status())) {
            throw conflict("该班次已停诊，请选择其他时段");
        }
        int booked = countBooked(booking.doctorId(), booking.date(), booking.period());
        if (booked >= shift.capacity()) {
            throw conflict("号源已满，请选择其他时段");
        }
        long id;
        try {
            id = db.sql("""
                    SELECT id FROM FINAL TABLE (
                        INSERT INTO appointment(patient_id, department_id, doctor_id, visit_date, period)
                        VALUES (?, ?, ?, ?, ?)
                    )
                    """).params(patientId, departmentId, booking.doctorId(), booking.date(),
                    booking.period().name()).query(Long.class).single();
        } catch (DuplicateKeyException duplicate) {
            throw conflict("当天已预约该科室，请在我的预约中查看");
        }
        db.sql("INSERT INTO visit_order(appointment_id, status) VALUES (?, 'BOOKED')")
                .param(id).update();
        log.record("patient", patientId, "appointment", id, "BOOK", "BOOKED", "未预约",
                label(departmentId, booking.doctorId(), booking.date(), booking.period()) + " 已预约");
    }

    public List<Appointment> appointments(int patientId) {
        LocalDate firstDay = schedules.firstDay();
        return db.sql("""
                SELECT a.id, a.department_id, a.doctor_id, p.name AS department, p.location, d.name AS doctor,
                       a.visit_date, a.period, a.cancelled_at IS NOT NULL AS cancelled,
                       COALESCE(s.status, 'OPEN') AS shift_status
                FROM appointment a
                JOIN doctor d ON d.id = a.doctor_id
                JOIN department p ON p.id = a.department_id
                LEFT JOIN schedule s ON s.doctor_id = a.doctor_id AND s.visit_date = a.visit_date
                    AND s.period = a.period
                WHERE a.patient_id = ? ORDER BY a.id DESC
                """).param(patientId).query((rs, row) -> {
            LocalDate date = rs.getObject("visit_date", LocalDate.class);
            boolean cancelled = rs.getBoolean("cancelled");
            boolean suspended = !cancelled && "SUSPENDED".equals(rs.getString("shift_status"));
            boolean upcoming = !date.isBefore(firstDay);
            return new Appointment(rs.getLong("id"), rs.getInt("department_id"), rs.getInt("doctor_id"),
                    rs.getString("department"), rs.getString("location"), rs.getString("doctor"), date,
                    Period.valueOf(rs.getString("period")), cancelled, suspended,
                    !cancelled && (upcoming || suspended), !cancelled && upcoming);
        }).list();
    }

    @Transactional
    public void cancel(int patientId, long id) {
        LocalDate firstDay = schedules.firstDay();
        // 就诊日前可取消；门诊停诊时不受时限限制，可退号释放。
        int changed = db.sql("""
                UPDATE appointment a SET cancelled_at = CURRENT_TIMESTAMP
                WHERE a.id = ? AND a.patient_id = ? AND a.cancelled_at IS NULL
                  AND (a.visit_date >= ? OR EXISTS (
                        SELECT 1 FROM schedule s WHERE s.doctor_id = a.doctor_id
                          AND s.visit_date = a.visit_date AND s.period = a.period AND s.status = 'SUSPENDED'))
                """).params(id, patientId, firstDay).update();
        if (changed == 0) {
            var row = loadAppointment(id, patientId, false);
            if (row != null && !row.cancelled()) {
                throw conflict("已到就诊日，普通预约不能取消；门诊停诊时可退号");
            }
            throw conflict("预约已取消或不存在");
        }
        states.transitionByAppointment(id, VisitOrderStateService.CANCELLED, "patient", patientId, "CANCEL");
        log.record("patient", patientId, "appointment", id, "CANCEL", "CANCELLED", "BOOKED", "CANCELLED");
    }

    /** 改约：保留原预约编号与就诊单，换到同一或其他科室的有效班次；停诊记录也可改约。 */
    @Transactional
    public void reschedule(int patientId, long id, Booking target) {
        if (target == null || target.date() == null || target.period() == null) {
            throw bad("请选择有效的新就诊时段");
        }
        LocalDate start = schedules.firstDay();
        LocalDate end = schedules.lastDay();
        if (target.date().isBefore(start) || target.date().isAfter(end)) {
            throw bad("请选择未来 " + schedules.rule().horizonDays() + " 天内的有效时段");
        }
        AppointmentRow current = loadAppointment(id, patientId, false);
        if (current == null) throw new ResponseStatusException(NOT_FOUND, "预约不存在");
        if (current.cancelled()) throw conflict("预约已取消，请重新预约");
        if (current.date().isBefore(start)) throw conflict("已到就诊日，不能改约");
        if (current.doctorId() == target.doctorId() && current.date().equals(target.date())
                && current.period() == target.period()) {
            throw bad("新时段与原预约相同，请选择其他号源");
        }
        // 按医生编号升序加锁，避免两名患者互相改约时死锁。
        int low = Math.min(current.doctorId(), target.doctorId());
        int high = Math.max(current.doctorId(), target.doctorId());
        List<Integer> locked = db.sql("SELECT id FROM doctor WHERE id IN (?, ?) ORDER BY id FOR UPDATE")
                .params(low, high).query(Integer.class).list();
        if (locked.stream().noneMatch(doctorId -> doctorId == target.doctorId())) {
            throw new ResponseStatusException(NOT_FOUND, "医生不存在");
        }
        int targetDepartment = db.sql("SELECT department_id FROM doctor WHERE id = ?")
                .param(target.doctorId()).query(Integer.class).single();
        ShiftRow shift = lockShift(target.doctorId(), target.date(), target.period());
        if (shift == null || "DRAFT".equals(shift.status())) {
            throw conflict("目标时段暂未开放预约，请选择其他时段");
        }
        if ("SUSPENDED".equals(shift.status())) {
            throw conflict("目标班次已停诊，请选择其他时段");
        }
        AppointmentRow again = loadAppointment(id, patientId, true);
        if (again == null || again.cancelled() || again.doctorId() != current.doctorId()
                || !again.date().equals(current.date()) || again.period() != current.period()) {
            throw conflict("预约已变更，请刷新后重试");
        }
        if (countBooked(target.doctorId(), target.date(), target.period()) >= shift.capacity()) {
            throw conflict("目标时段号源已满，请选择其他时段");
        }
        try {
            db.sql("""
                    UPDATE appointment SET doctor_id = ?, department_id = ?, visit_date = ?, period = ?
                    WHERE id = ? AND cancelled_at IS NULL
                    """).params(target.doctorId(), targetDepartment, target.date(), target.period().name(), id)
                    .update();
        } catch (DuplicateKeyException duplicate) {
            throw conflict("当天已预约该科室，请在我的预约中查看");
        }
        log.record("patient", patientId, "appointment", id, "RESCHEDULE", "BOOKED",
                label(current.departmentId(), current.doctorId(), current.date(), current.period()),
                label(targetDepartment, target.doctorId(), target.date(), target.period()));
    }

    private ShiftRow lockShift(int doctorId, LocalDate date, Period period) {
        return db.sql("""
                SELECT capacity, status FROM schedule
                WHERE doctor_id = ? AND visit_date = ? AND period = ? FOR UPDATE
                """).params(doctorId, date, period.name())
                .query((rs, row) -> new ShiftRow(rs.getInt("capacity"), rs.getString("status")))
                .optional().orElse(null);
    }

    private AppointmentRow loadAppointment(long id, int patientId, boolean forUpdate) {
        String sql = """
                SELECT doctor_id, department_id, visit_date, period, cancelled_at IS NOT NULL AS cancelled
                FROM appointment WHERE id = ? AND patient_id = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        return db.sql(sql).params(id, patientId).query((rs, row) -> new AppointmentRow(
                rs.getInt("doctor_id"), rs.getInt("department_id"),
                rs.getObject("visit_date", LocalDate.class), Period.valueOf(rs.getString("period")),
                rs.getBoolean("cancelled"))).optional().orElse(null);
    }

    private int countBooked(int doctorId, LocalDate date, Period period) {
        return db.sql("""
                SELECT COUNT(*) FROM appointment
                WHERE doctor_id = ? AND visit_date = ? AND period = ? AND cancelled_at IS NULL
                """).params(doctorId, date, period.name()).query(Integer.class).single();
    }

    private String label(int departmentId, int doctorId, LocalDate date, Period period) {
        return "科室" + departmentId + " 医生" + doctorId + " " + date + " " + ScheduleService.periodName(period);
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(CONFLICT, message);
    }
}
