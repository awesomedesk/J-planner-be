package com.awesomedesk.j_planner.ops;

import com.awesomedesk.j_planner.common.log.ErrorSummary;
import java.io.PrintStream;
import java.util.List;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 서버를 켜지 않고 {@link LogoutAll}만 실행한다 (#499): {@code java -jar app.jar logout-all [--confirm=<호스트:포트/DB번호>]}.
 * 서버와 같은 설정(프로필·환경 변수)에서 Redis 접속만 쓴다 — DB·Flyway·웹 서버·매일 작업은 뜨지 않는다.
 */
public final class LogoutAllCommand {

    static final String NAME = "logout-all";

    private LogoutAllCommand() {
    }

    public static boolean requested(String[] args) {
        return List.of(args).contains(NAME);
    }

    /** @return 종료 코드 ({@link LogoutAll#run}) */
    public static int run(String[] args, PrintStream out) {
        String confirm = new SimpleCommandLinePropertySource(args).getProperty("confirm");
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(RedisOnly.class)
            .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false).run(args)) {
            LettuceConnectionFactory redis = context.getBean(LettuceConnectionFactory.class);
            String target = redis.getHostName() + ":" + redis.getPort() + "/" + redis.getDatabase();
            return new LogoutAll(context.getBean(StringRedisTemplate.class), target, out).run(confirm);
        } catch (RuntimeException e) {
            out.println("[logout-all] 실패: 설정을 읽지 못했습니다 — " + ErrorSummary.of(e));
            return LogoutAll.FAILED;
        }
    }

    /** @Configuration을 붙이지 않는다 — 서버를 켤 때 컴포넌트 스캔에 걸리지 않게 */
    @ImportAutoConfiguration(DataRedisAutoConfiguration.class)
    static class RedisOnly {
    }
}
