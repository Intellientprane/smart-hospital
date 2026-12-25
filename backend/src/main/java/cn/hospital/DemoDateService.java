package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/**
 * 第 6 天：仅限演示的业务日期控制。业务日期偏移只供课程演示跨日串联（预约次日 → 到就诊日签到、
 * 叫号、缴费、审核、查报告），不改变真实系统时间；偏移量落库，重启后仍沿用，管理员可恢复真实日期。
 */
@Service
public class DemoDateService {
    public record DemoDate(String businessDate, String realDate, int offsetDays, boolean advanced, String note) {}

    private final JdbcClient db;
    private final DemoClock clock;
    private final OperationLog log;
    private final VisitOrderStateService states;

    public DemoDateService(JdbcClient db, DemoClock clock, OperationLog log, VisitOrderStateService states) {
        this.db = db;
        this.clock = clock;
        this.log = log;
        this.states = states;
    }

    /** 启动时从 demo_clock 表恢复上次保存的业务日期偏移（在任何种子数据之前调用）。 */
    @Transactional
    public void load() {
        int offset = 0;
        try {
            offset = db.sql("SELECT offset_days FROM demo_clock WHERE id = 1")
                    .query(Integer.class).optional().orElse(0);
        } catch (Exception missingTable) {
            offset = 0;
        }
        if (offset < 0 || offset > DemoClock.MAX_OFFSET_DAYS) offset = 0;
        clock.setOffsetDays(offset);
    }

    public DemoDate status() {
        LocalDate business = LocalDate.now(clock);
        LocalDate real = clock.realToday();
        int offset = clock.offsetDays();
        return new DemoDate(business.toString(), real.toString(), offset, offset != 0, note(offset));
    }

    @Transactional
    public DemoDate advance(int adminId, Integer days) {
        int step = days == null ? 1 : days;
        if (step < 1 || step > 7) {
            throw new ResponseStatusException(BAD_REQUEST, "每次推进天数必须为 1～7 的整数");
        }
        int before = clock.offsetDays();
        int after = before + step;
        if (after > DemoClock.MAX_OFFSET_DAYS) {
            throw new ResponseStatusException(BAD_REQUEST,
                    "演示日期最多从真实日期向后推进 " + DemoClock.MAX_OFFSET_DAYS + " 天（当前已推进 " + before + " 天）");
        }
        db.sql("UPDATE demo_clock SET offset_days = ? WHERE id = 1").param(after).update();
        clock.setOffsetDays(after);
        // 日终：新业务日之前仍未签到的就诊单由系统置为已取消，写日志并释放预约占用。
        // 一次推进多天时，被跨过的日期也要逐日处理。
        states.cancelUncheckedInBefore(LocalDate.now(clock));
        log.record("admin", adminId, "demo_clock", 1, "ADVANCE", "ADVANCED", "偏移 " + before + " 天",
                "偏移 " + after + " 天，业务日期 " + LocalDate.now(clock));
        return status();
    }

    @Transactional
    public DemoDate reset(int adminId) {
        int before = clock.offsetDays();
        if (before == 0) return status();
        db.sql("UPDATE demo_clock SET offset_days = 0 WHERE id = 1").update();
        clock.setOffsetDays(0);
        log.record("admin", adminId, "demo_clock", 1, "RESET", "RESET", "偏移 " + before + " 天",
                "偏移 0 天，业务日期恢复 " + LocalDate.now(clock));
        return status();
    }

    private String note(int offset) {
        return offset == 0
                ? "当前按真实日期运行；仅可在演示时由管理员推进业务日期。"
                : "演示业务日期已推进 " + offset + " 天：放号范围、预约、缴费、签到叫号、报告审核与留痕时间统一按 "
                + LocalDate.now(clock) + " 计算，重启后保持；演示结束请恢复真实日期。";
    }
}
