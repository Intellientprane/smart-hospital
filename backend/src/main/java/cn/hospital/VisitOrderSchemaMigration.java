package cn.hospital;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 旧库升级：一期 H2 文件库的 visit_order 只有 BOOKED/CANCELLED 的匿名 CHECK，
 * CREATE TABLE IF NOT EXISTS 不会更新旧约束，这里补齐新列并把状态约束替换为九状态。
 */
@Component
@Order(-100)
public class VisitOrderSchemaMigration implements ApplicationRunner {
    private final JdbcClient db;

    public VisitOrderSchemaMigration(JdbcClient db) {
        this.db = db;
    }

    @Override
    public void run(ApplicationArguments args) {
        db.sql("ALTER TABLE visit_order ADD COLUMN IF NOT EXISTS version INT NOT NULL DEFAULT 0").update();
        db.sql("ALTER TABLE visit_order ADD COLUMN IF NOT EXISTS queue_no INT").update();
        db.sql("ALTER TABLE visit_order ADD COLUMN IF NOT EXISTS created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL").update();
        db.sql("ALTER TABLE visit_order ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL").update();
        var checks = db.sql("""
                SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
                WHERE TABLE_NAME = 'VISIT_ORDER' AND CONSTRAINT_TYPE = 'CHECK'
                """).query(String.class).list();
        for (String name : checks) {
            db.sql("ALTER TABLE visit_order DROP CONSTRAINT \"" + name.replace("\"", "\"\"") + "\"").update();
        }
        db.sql("""
                ALTER TABLE visit_order ADD CONSTRAINT ck_visit_order_status CHECK
                    (status IN ('BOOKED', 'CHECKED_IN', 'WAITING', 'IN_CONSULT', 'PENDING_EXAM',
                                'PENDING_MED', 'COMPLETED', 'CANCELLED', 'SKIPPED'))
                """).update();
    }
}