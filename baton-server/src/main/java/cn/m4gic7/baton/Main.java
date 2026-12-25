package cn.m4gic7.baton;

import cn.m4gic7.baton.runner.codex.CodexRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Baton 后端应用入口、Codex Runner 生命周期配置与基础健康检查接口。 */
@SpringBootApplication
@RestController
public class Main {
    /** 启动 Spring Boot 应用，首次执行任务时再启动 Codex。 */
    public static void main(String[] args) {
        SpringApplication.run(Main.class, args);
    }

    /** 注册共享执行器，应用关闭时由 Spring 统一回收子进程。 */
    @Bean(destroyMethod = "close")
    CodexRunner codexRunner(ObjectMapper mapper) {
        return CodexRunner.fromEnvironment(mapper);
    }

    /** 只检查 HTTP 服务是否可用，避免探活触发模型请求。 */
    @GetMapping("/api/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }
}
