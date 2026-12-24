package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Collections;
import java.util.Map;

/** Baton 后端应用入口、Codex Runner 生命周期配置与基础健康检查接口。 */
@SpringBootApplication
@RestController
public class Main {
    public static void main(String[] args) {
        // 启动 Spring Boot 服务，Codex 调用由 CodexRunner 负责。
        SpringApplication.run(Main.class, args);
    }

    // 由 Spring 在应用关闭时调用 Runner.close()，避免遗留 Codex 子进程。
    @Bean(destroyMethod = "close")
    CodexRunner codexRunner(ObjectMapper mapper) {
        return new CodexRunner(System.getenv().getOrDefault("BATON_CODEX_BIN", "codex"),
                Duration.ofMinutes(2), mapper);
    }

    // 仅检查 HTTP 服务是否可达，不执行 Codex。
    @GetMapping("/api/health")
    public Map<String, String> health() {
        return Collections.singletonMap("status", "UP");
    }
}
