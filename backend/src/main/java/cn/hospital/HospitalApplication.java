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
    Clock clock() {
        return Clock.system(ZoneId.of("Asia/Shanghai"));
    }
}
