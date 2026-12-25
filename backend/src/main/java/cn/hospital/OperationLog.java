package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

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

    /**
     * 独立事务写日志：用于业务异常/并发冲突等随后会回滚的路径，
     * 保证失败审计记录不会随异常回滚而丢失。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordIndependent(String role, int actorId, String type, long objectId, String action,
                                  String result, String before, String after) {
        record(role, actorId, type, objectId, action, result, before, after);
    }

    public void record(String role, int actorId, String type, long objectId, String action, String result,
                       String before, String after) {
        Integer subject = null;
        if ("patient".equals(role) && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                && attrs.getRequest().getAttribute("delegate") instanceof Integer helper) {
            subject = actorId;
            actorId = helper;
        }
        db.sql("""
                INSERT INTO operation_log(actor_role, actor_id, object_type, object_id, action, result, operated_at,
                                          before_value, after_value, subject_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(role, actorId, type, objectId, action, result, LocalDateTime.now(clock), before, after, subject)
                .update();
    }
}
