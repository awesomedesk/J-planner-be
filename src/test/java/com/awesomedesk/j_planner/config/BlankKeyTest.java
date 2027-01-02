package com.awesomedesk.j_planner.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.awesomedesk.j_planner.common.auth.AccountTickets;
import com.awesomedesk.j_planner.common.ratelimit.RateLimitKeys;
import java.io.IOException;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.FileSystemResource;

/**
 * 비밀 키가 빈 값이면 서버 환경은 켜지지 않는다 (#539 댓글 8298272447). 빠뜨린 것은 {@code ${…}}가 막지만 빈 값은 통과하므로
 * 무작위 키로 조용히 켜지는 일을 코드에서 막는다. 실제 설정 파일을 읽는다.
 */
class BlankKeyTest {

    private static final String KEY = Base64.getEncoder().encodeToString("synthetic-key-for-blank-test-32b".getBytes());

    private static ApplicationContextRunner server(String profile, String ticketKey, String rateLimitKey) {
        return new ApplicationContextRunner()
            .withPropertyValues("JP_ACCOUNT_TICKET_KEY=" + ticketKey, "JP_RATELIMIT_KEY=" + rateLimitKey)
            .withInitializer(context -> {
                MutablePropertySources sources = context.getEnvironment().getPropertySources();
                try { // 앱과 같은 순서: 프로필 파일이 먼저, 그다음 application.yml
                    YamlPropertySourceLoader yaml = new YamlPropertySourceLoader();
                    yaml.load(profile, new FileSystemResource("src/main/resources/profile/application-" + profile + ".yml")).forEach(sources::addLast);
                    yaml.load("common", new FileSystemResource("src/main/resources/application.yml")).forEach(sources::addLast);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            })
            .withBean(AccountTickets.class)
            .withBean(RateLimitKeys.class);
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @CsvSource({"tst,''", "tst,'   '", "prd,''", "prd,'   '"})
    @DisplayName("tst·prd: 확인표 키나 요청 제한 키가 비었거나 공백이면 켜지지 않는다 — 오류에 설정 이름은 있고 다른 키의 값은 없다")
    void blankStopsStartup(String profile, String blank) {
        server(profile, blank, KEY).run(context -> {
            assertThat(context).hasFailed().getFailure().rootCause().hasMessageContainingAll("JP_ACCOUNT_TICKET_KEY", "비어 있습니다");
            assertThat(context.getStartupFailure().toString()).doesNotContain(KEY);
        });
        server(profile, KEY, blank).run(context -> {
            assertThat(context).hasFailed().getFailure().rootCause().hasMessageContainingAll("JP_RATELIMIT_KEY", "비어 있습니다");
            assertThat(context.getStartupFailure().toString()).doesNotContain(KEY);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"tst", "prd"})
    @DisplayName("tst·prd: 두 키가 있으면 켜진다")
    void withKeys(String profile) {
        server(profile, KEY, KEY).run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"", "   "})
    @DisplayName("로컬: 비우면 무작위 키로 켜진다 (그대로)")
    void localRandom(String blank) {
        server("local", blank, blank).run(context -> assertThat(context).hasNotFailed());
    }
}
