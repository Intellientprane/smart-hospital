package cn.hospital;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时补齐演示数据：空库生成未来班次并准备当日就诊样例，为当日有效就诊单生成模拟费用单，
 * 并在报告表为空时写入第 5 天审核/查询样例。各步只在缺失时写入，重启不覆盖管理员修改。
 */
@Component
@org.springframework.core.annotation.Order(0)
public class DataInitializer implements ApplicationRunner {
    private final DemoDateService demoDates;
    private final ScheduleService schedules;
    private final PaymentService payments;
    private final ReportService reports;

    public DataInitializer(DemoDateService demoDates, ScheduleService schedules, PaymentService payments,
                           ReportService reports) {
        this.demoDates = demoDates;
        this.schedules = schedules;
        this.payments = payments;
        this.reports = reports;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 第 6 天：先恢复演示业务日期偏移，后续种子与当日判断统一使用该业务日期。
        demoDates.load();
        schedules.seedIfEmpty();
        schedules.ensureTodaySample();
        payments.ensureFeesForToday();
        reports.seedReports();
    }
}
