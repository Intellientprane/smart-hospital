package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

@Service
class Inbox {
    record Preferences(List<String> topics, String channel) {}
    private final JdbcClient db;
    private final Clock clock;

    Inbox(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    Preferences preferences(int id) {
        return db.sql("SELECT topics, channel FROM subscription WHERE patient_id=?").param(id)
                .query((rs,i) -> new Preferences(AccessPolicy.split(rs.getString(1)),rs.getString(2)))
                .optional().orElse(new Preferences(List.of(), "OFF"));
    }

    // 与业务事件同一事务。唯一键以患者、事件类别、源单号去重。
    void send(int patient, String topic, long source) {
        var prefs = preferences(patient);
        String delivery = switch (prefs.topics().contains(topic) ? prefs.channel() : "OFF") {
            case "OK" -> "模拟订阅送达";
            case "FAIL" -> "推送失败，转站内";
            case "PENDING" -> "模板未审核，转站内";
            default -> "仅站内";
        };
        db.sql("""
                INSERT INTO inbox(patient_id,topic,source_id,delivery,sent)
                SELECT ?,?,?,?,? WHERE NOT EXISTS
                (SELECT 1 FROM inbox WHERE patient_id=? AND topic=? AND source_id=?)
                """).params(patient,topic,source,delivery,LocalDateTime.now(clock),patient,topic,source).update();
    }

    void skipped(long visit) {
        int patient = db.sql("""
                SELECT a.patient_id FROM appointment a JOIN visit_order v ON v.appointment_id=a.id WHERE v.id=?
                """).param(visit).query(Integer.class).single();
        send(patient, "SKIP", visit);
    }
}
