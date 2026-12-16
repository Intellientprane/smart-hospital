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
        record(role, actorId, type, objectId, action, result, null, null);
    }

    public void record(String role, int actorId, String type, long objectId, String action, String result,
                       String before, String after) {
        db.sql("""
                INSERT INTO operation_log(actor_role, actor_id, object_type, object_id, action, result, operated_at,
                                          before_value, after_value)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(role, actorId, type, objectId, action, result, LocalDateTime.now(clock), before, after)
                .update();
    }
}
