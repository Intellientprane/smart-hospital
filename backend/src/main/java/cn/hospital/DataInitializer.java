package cn.hospital;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时补齐第 4 天演示数据：空库生成未来班次并准备一笔当日就诊样例，
 * 再为当日有效就诊单生成模拟费用单。三步都只在缺失时写入，重启不覆盖管理员修改。
 */
@Component
public class DataInitializer implements ApplicationRunner {
    private final ScheduleService schedules;
    private final PaymentService payments;

    public DataInitializer(ScheduleService schedules, PaymentService payments) {
        this.schedules = schedules;
        this.payments = payments;
    }

    @Override
    public void run(ApplicationArguments args) {
        schedules.seedIfEmpty();
        schedules.ensureTodaySample();
        payments.ensureFeesForToday();
    }
}
