package cn.hospital;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;
import java.time.ZoneId;

@SpringBootApplication
@EnableScheduling
public class HospitalApplication {
    public static void main(String[] args) {
        // Windows 的临时目录可能是短路径，JDK 21 在该路径上创建本地管道会失败。
        if (System.getProperty("os.name").startsWith("Windows")) {
            System.getProperties().putIfAbsent("jdk.net.unixdomain.tmpdir", ".");
        }
        SpringApplication.run(HospitalApplication.class, args);
    }

    @Bean
    DemoClock clock() {
        // 第 6 天：仅限演示的业务日期时钟，默认偏移 0 与真实时间一致。
        return new DemoClock(ZoneId.of("Asia/Shanghai"));
    }
}
