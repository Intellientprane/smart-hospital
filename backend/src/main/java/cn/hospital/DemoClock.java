package cn.hospital;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 第 6 天：仅限演示的业务日期时钟。所有服务仍通过注入的 {@link Clock} 取当前时间，
 * 管理员在“演示日期”推进 N 天后，后端全部日期判断（放号范围、预约、缴费、签到、审核、
 * 种子数据与时间戳）统一按推进后的业务时间执行。偏移量持久化在 demo_clock 表，重启后保留。
 */
public class DemoClock extends Clock {
    public static final int MAX_OFFSET_DAYS = 14;

    private final Clock base;
    private final ZoneId zone;
    private final AtomicInteger offsetDays = new AtomicInteger(0);

    public DemoClock(ZoneId zone) {
        this.zone = zone;
        this.base = Clock.system(zone);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return zone.equals(this.zone) ? this : base.withZone(zone);
    }

    @Override
    public Instant instant() {
        return base.instant().plus(Duration.ofDays(offsetDays.get()));
    }

    public int offsetDays() {
        return offsetDays.get();
    }

    public void setOffsetDays(int days) {
        offsetDays.set(days);
    }

    /** 真实日期（不受演示偏移影响），用于界面对照。 */
    public LocalDate realToday() {
        return LocalDate.now(base);
    }

    /** 业务日期（按 Asia/Shanghai 并叠加演示偏移）。 */
    public LocalDate businessToday() {
        return LocalDate.now(this);
    }

    public LocalDate shift(int days) {
        return businessToday().plus(days, ChronoUnit.DAYS);
    }
}
