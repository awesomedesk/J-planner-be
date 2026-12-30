package com.awesomedesk.j_planner.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 운영·테스트 서버에서 보이는 수준(INFO 이상)의 로그에 예외를 그대로 넘기지 않는다 — {@code ErrorSummary}를 거친다 (US-44, #333).
 * 새 코드가 {@code log.error("…", e)}를 쓰면 여기서 걸린다. 소스 글자를 보는 검사라 예외를 다른 변수에 옮겨 담는 것까지는 못 잡는다.
 */
class ErrorLogRuleTest {

    private static final Path SOURCES = Path.of("src/main/java");
    /** 로컬 전용 도구: 실행한 사람에게 멈춘 이유를 알려 주는 고정 문구 (local 프로필에서만 만들어진다) */
    private static final Set<String> LOCAL_ONLY = Set.of("QaToolsRunner.java");

    private static final Pattern EXCEPTION_NAME = Pattern.compile("(?:catch \\([^)]*?|\\b\\w*(?:Exception|Throwable|Error) )(\\w+)\\)|\\b\\w*(?:Exception|Throwable) (\\w+),");
    private static final Pattern LOG = Pattern.compile("log\\.(?:info|warn|error)\\((.*?)\\);", Pattern.DOTALL);
    private static final Pattern SAFE = Pattern.compile("ErrorSummary\\.(?:of|safe)\\(\\w+\\)|\\w+\\.getClass\\(\\)");
    private static final Pattern TEXT = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"");

    @Test
    @DisplayName("INFO 이상 로그에 예외 객체·메시지를 그대로 넘기는 곳이 없다")
    void noRawExceptionInLogs() throws IOException {
        List<String> raw = new ArrayList<>();
        int checked = 0;
        for (Path file : sources()) {
            String source = Files.readString(file);
            Set<String> names = new HashSet<>();
            for (Matcher m = EXCEPTION_NAME.matcher(source); m.find(); ) {
                names.add(m.group(1) != null ? m.group(1) : m.group(2));
            }
            for (Matcher m = LOG.matcher(source); m.find(); ) {
                checked++;
                String args = SAFE.matcher(TEXT.matcher(m.group(1)).replaceAll("")).replaceAll("");
                if (names.stream().anyMatch(name -> Pattern.compile("\\b" + name + "\\b").matcher(args).find())
                    && !LOCAL_ONLY.contains(file.getFileName().toString())) {
                    raw.add(file.getFileName() + ": " + m.group());
                }
            }
        }
        assertThat(checked).as("로그 문장을 실제로 읽었는지").isGreaterThan(30);
        assertThat(raw).isEmpty();
    }

    private static List<Path> sources() throws IOException {
        try (Stream<Path> files = Files.walk(SOURCES)) {
            return files.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }
}
