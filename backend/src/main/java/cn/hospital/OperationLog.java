package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;

@Component
public class OperationLog {
    private final JdbcClient db;
    private final Clock clock;

    public OperationLog(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public void record(String role, int actorId, String type, long objectId, String action, String result) {
        db.sql("""
                INSERT INTO operation_log(actor_role, actor_id, object_type, object_id, action, result, operated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(role, actorId, type, objectId, action, result, LocalDateTime.now(clock)).update();
    }
}
