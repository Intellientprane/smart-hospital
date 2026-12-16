package cn.hospital;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时补齐第 3 天演示数据：空库生成未来班次并准备一笔当日就诊样例。
 * 两步都只在缺失时写入，重启不会覆盖管理员对科室、医生、模板、规则和班次的修改。
 */
@Component
public class DataInitializer implements ApplicationRunner {
    private final ScheduleService schedules;

    public DataInitializer(ScheduleService schedules) {
        this.schedules = schedules;
    }

    @Override
    public void run(ApplicationArguments args) {
        schedules.seedIfEmpty();
        schedules.ensureTodaySample();
    }
}
