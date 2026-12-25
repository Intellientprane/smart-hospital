package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

import static org.springframework.http.HttpStatus.NOT_FOUND;

/** 缴费与候诊共用当日有效就诊单范围。 */
@Repository
class TodayVisits {
    record Visit(long visitOrderId, long appointmentId, int doctorId, String department,
                 String doctor, LocalDate date, Period period) {}

    private final JdbcClient db;
    private final Clock clock;

    TodayVisits(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    List<Visit> forPatient(int patientId) {
        return db.sql("""
                SELECT vo.id AS visit_order_id, vo.appointment_id, a.doctor_id,
                       p.name AS department, d.name AS doctor, a.visit_date AS date, a.period
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE a.patient_id = ? AND vo.status <> 'CANCELLED' AND a.visit_date = ?
                  AND a.cancelled_at IS NULL
                ORDER BY vo.id DESC
                """).params(patientId, LocalDate.now(clock)).query(Visit.class).list();
    }

    Visit require(int patientId, long visitOrderId) {
        return forPatient(patientId).stream().filter(v -> v.visitOrderId() == visitOrderId)
                .findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "当日就诊单不存在或已取消"));
    }
}
