package cn.hospital;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

import static org.springframework.http.HttpStatus.*;

@Service
public class BookingService {
    enum Period { AM, PM }
    record Department(int id, String name, String location) {}
    record Slot(int doctorId, String name, String title, String specialty,
                LocalDate date, Period period, int remaining) {}
    record Booking(int doctorId, LocalDate date, Period period) {}
    record Appointment(long id, String department, String location, String doctor,
                       LocalDate date, Period period, boolean cancelled, boolean canCancel) {}

    private final JdbcClient db;
    private final Clock clock;

    private final OperationLog log;

    public BookingService(JdbcClient db, Clock clock, OperationLog log) {
        this.log = log;
        this.db = db;
        this.clock = clock;
    }

    public List<Department> departments() {
        return db.sql("SELECT id, name, location FROM department ORDER BY id")
                .query(Department.class).list();
    }

    // 演示排班以明天为首日。总号量固定，余量根据有效预约实时计算。
    private LocalDate firstDay() {
        return LocalDate.now(clock).plusDays(1);
    }

    private int capacity(int doctorId, LocalDate date, Period period) {
        int offset = period == Period.AM ? 0 : 3;
        return Math.floorMod(doctorId * 3 + date.toEpochDay() + offset, 9);
    }

    public List<Slot> schedule(int departmentId) {
        LocalDate start = firstDay();
        return db.sql("""
                SELECT d.id, d.name, d.title, d.specialty, dates.visit_date, periods.period,
                       COUNT(a.id) AS booked
                FROM doctor d
                CROSS JOIN (SELECT DATEADD('DAY', x, CAST(? AS DATE)) AS visit_date
                            FROM SYSTEM_RANGE(0, 6)) dates
                CROSS JOIN (VALUES ('AM'), ('PM')) periods(period)
                LEFT JOIN appointment a ON a.doctor_id = d.id AND a.visit_date = dates.visit_date
                    AND a.period = periods.period AND a.cancelled_at IS NULL
                WHERE d.department_id = ?
                GROUP BY d.id, d.name, d.title, d.specialty, dates.visit_date, periods.period
                ORDER BY dates.visit_date, d.id, periods.period
                """).params(start, departmentId).query((rs, row) -> {
            int doctorId = rs.getInt("id");
            LocalDate date = rs.getObject("visit_date", LocalDate.class);
            Period period = Period.valueOf(rs.getString("period"));
            int remaining = capacity(doctorId, date, period) - rs.getInt("booked");
            return new Slot(doctorId, rs.getString("name"), rs.getString("title"),
                    rs.getString("specialty"), date, period, remaining);
        }).list();
    }

    @Transactional
    public void book(int patientId, Booking booking) {
        LocalDate start = firstDay();
        if (booking.date() == null || booking.period() == null
                || booking.date().isBefore(start) || !booking.date().isBefore(start.plusDays(7))) {
            throw new ResponseStatusException(BAD_REQUEST, "请选择未来七天内的有效时段");
        }
        // 同一医生的预约串行核对余量，跨医生的同科重复预约由唯一约束兜底。
        int departmentId = db.sql("SELECT department_id FROM doctor WHERE id = ? FOR UPDATE")
                .param(booking.doctorId()).query(Integer.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "医生不存在"));
        int booked = db.sql("""
                SELECT COUNT(*) FROM appointment
                WHERE doctor_id = ? AND visit_date = ? AND period = ? AND cancelled_at IS NULL
                """).params(booking.doctorId(), booking.date(), booking.period().name())
                .query(Integer.class).single();
        if (booked >= capacity(booking.doctorId(), booking.date(), booking.period())) {
            throw new ResponseStatusException(CONFLICT, "号源已满，请选择其他时段");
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
            throw new ResponseStatusException(CONFLICT, "当天已预约该科室，请在我的预约中查看");
        }
        db.sql("INSERT INTO visit_order(appointment_id, status) VALUES (?, 'BOOKED')")
                .param(id).update();
        log.record("patient", patientId, "appointment", id, "BOOK", "BOOKED");
    }

    public List<Appointment> appointments(int patientId) {
        LocalDate today = LocalDate.now(clock);
        return db.sql("""
                SELECT a.id, p.name AS department, p.location, d.name AS doctor, a.visit_date,
                       a.period, a.cancelled_at IS NOT NULL AS cancelled
                FROM appointment a JOIN doctor d ON d.id = a.doctor_id
                JOIN department p ON p.id = a.department_id
                WHERE a.patient_id = ? ORDER BY a.id DESC
                """).param(patientId).query((rs, row) -> {
            LocalDate date = rs.getObject("visit_date", LocalDate.class);
            boolean cancelled = rs.getBoolean("cancelled");
            return new Appointment(rs.getLong("id"), rs.getString("department"),
                    rs.getString("location"), rs.getString("doctor"), date,
                    Period.valueOf(rs.getString("period")), cancelled, !cancelled && date.isAfter(today));
        }).list();
    }

    @Transactional
    public void cancel(int patientId, long id) {
        int changed = db.sql("""
                UPDATE appointment SET cancelled_at = CURRENT_TIMESTAMP
                WHERE id = ? AND patient_id = ? AND cancelled_at IS NULL AND visit_date >= ?
                """).params(id, patientId, firstDay()).update();
        if (changed == 0) {
            throw new ResponseStatusException(CONFLICT, "预约已取消、已过取消时限或不存在");
        }
        db.sql("UPDATE visit_order SET status = 'CANCELLED' WHERE appointment_id = ?")
                .param(id).update();
        log.record("patient", patientId, "appointment", id, "CANCEL", "CANCELLED");
    }
}
