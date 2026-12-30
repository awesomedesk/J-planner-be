package com.awesomedesk.j_planner.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 파일 로그 보관 (#493). 실제 설정 파일을 임시 폴더에서 따로 띄운 JVM({@link LogFileProbe})으로 켠다 — 이 저장소의 ./logs는 쓰지 않는다.
 */
class LogFileRetentionTest {

    private static final String DAYS = "JP_LOG_RETENTION_DAYS";

    @TempDir
    Path dir;

    @Test
    @DisplayName("15분 전에 남긴 로그는 지우지 않는다")
    void keepsMinutesOldLog() throws Exception {
        write("old-15m", Duration.ofMinutes(15), Map.of());
        write("now", Duration.ZERO, Map.of());

        assertThat(kept()).contains("old-15m", "now");
    }

    @Test
    @DisplayName("기본은 30일: 29일 된 로그는 남고 40일 된 로그는 지워진다")
    void defaultIsThirtyDays() throws Exception {
        write("old-40d", Duration.ofDays(40), Map.of());
        write("old-29d", Duration.ofDays(29), Map.of());
        write("now", Duration.ZERO, Map.of());

        assertThat(kept()).contains("old-29d", "now").doesNotContain("old-40d");
    }

    @Test
    @DisplayName("보관 일수는 설정값으로 바꾼다")
    void daysComeFromSetting() throws Exception {
        Map<String, String> threeDays = Map.of(DAYS, "3");
        write("old-6d", Duration.ofDays(6), threeDays);
        write("old-2d", Duration.ofDays(2), threeDays);
        write("now", Duration.ZERO, threeDays);

        assertThat(kept()).contains("old-2d", "now").doesNotContain("old-6d");
    }

    @Test
    @DisplayName("합계 3GB를 넘으면 기간 안이어도 오래된 파일부터 지운다")
    void totalSizeCapStays() throws Exception {
        Path older = sparse("logFile." + LocalDate.now().minusDays(3) + ".0.log", 2);
        Path newer = sparse("logFile." + LocalDate.now().minusDays(2) + ".0.log", 2);
        write("old-1d", Duration.ofDays(1), Map.of());
        write("now", Duration.ZERO, Map.of());

        assertThat(older).doesNotExist();
        assertThat(newer).exists();
        assertThat(kept()).contains("old-1d", "now");
    }

    @Test
    @DisplayName("예전 초 단위 이름 파일은 건드리지 않는다")
    void leavesOldPerSecondFiles() throws Exception {
        Path legacy = logs().resolve("logFile." + LocalDate.now().minusDays(40) + "_10-20-30.log");
        Files.writeString(legacy, "legacy");
        write("old-1d", Duration.ofDays(1), Map.of());
        write("now", Duration.ZERO, Map.of());

        assertThat(legacy).hasContent("legacy");
    }

    @Test
    @DisplayName("운영(prd)은 보관 일수를 정하지 않으면 켜지지 않고, 정하면 그 값대로 지운다")
    void productionNeedsDecision() throws Exception {
        Result undecided = run("x", Map.of("SPRING_PROFILES_ACTIVE", "prd"));
        assertThat(undecided.exit()).isNotZero();
        assertThat(undecided.output()).contains(DAYS);

        Map<String, String> decided = Map.of("SPRING_PROFILES_ACTIVE", "prd", DAYS, "3");
        write("old-6d", Duration.ofDays(6), decided);
        write("old-2d", Duration.ofDays(2), decided);
        write("now", Duration.ZERO, decided);
        assertThat(kept()).contains("old-2d", "now").doesNotContain("old-6d");
    }

    @Test
    @DisplayName("0·음수·빈 값·숫자가 아닌 값이면 켜지지 않는다 (0은 무기한이 된다)")
    void rejectsWrongDays() throws Exception {
        for (String days : List.of("0", "-1", "", "thirty")) {
            assertThat(run("x", Map.of(DAYS, days)).exit()).as("'%s'", days).isNotZero();
        }
    }

    /** 로그 한 줄을 남기고, 그 파일이 age만큼 지난 것처럼 수정 시각을 옮긴다. 다음 실행의 첫 줄에서 그 날짜 이름으로 넘어간다 */
    private void write(String line, Duration age, Map<String, String> env) throws Exception {
        Result result = run(line, env);
        assertThat(result.exit()).as(result.output()).isZero();
        Files.setLastModifiedTime(logs().resolve("logback.log"), FileTime.from(Instant.now().minus(age)));
    }

    private Result run(String line, Map<String, String> env) throws Exception {
        // 테스트용 application.yml이 실제 설정을 가리지 않게 테스트 리소스 폴더는 뺀다
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .filter(path -> !Path.of(path).endsWith(Path.of("resources", "test")))
            .collect(Collectors.joining(File.pathSeparator));
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xshare:auto", "-XX:TieredStopAtLevel=1", "-Dprobe.line=" + line, "-cp", classpath, LogFileProbe.class.getName());
        builder.environment().keySet().removeIf(key -> key.startsWith("JP_") || key.startsWith("SPRING_"));
        builder.environment().putAll(env);
        logs();
        Path output = dir.resolve("output.txt");
        Process process = builder.directory(dir.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("로그 확인 프로그램이 끝나지 않음");
        }
        return new Result(process.exitValue(), Files.readString(output));
    }

    private Path logs() throws IOException {
        return Files.createDirectories(dir.resolve("logs"));
    }

    /** 자리만 차지하는 빈 파일 (디스크를 거의 쓰지 않는다) */
    private Path sparse(String name, long gigabytes) throws IOException {
        Path file = logs().resolve(name);
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.setLength(gigabytes << 30);
        }
        return file;
    }

    /** 남아 있는 로그에 적힌 줄 */
    private List<String> kept() throws IOException {
        List<String> lines = new ArrayList<>();
        try (Stream<Path> files = Files.list(logs())) {
            for (Path file : files.toList()) {
                if (Files.size(file) < 1 << 20) {
                    Files.readAllLines(file).forEach(line -> lines.add(line.substring(line.lastIndexOf(' ') + 1)));
                }
            }
        }
        return lines;
    }

    private record Result(int exit, String output) {
    }
}
