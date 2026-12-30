package com.awesomedesk.j_planner.common.crypto;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 틀린 암호화 키로는 켜지지 않는다 (#499). 틀린 키로 켜면 예전 일기·메모는 읽히지 않고 새 글은 다른 키로 저장돼 섞이기 때문.
 * 테이블을 만든 뒤(Flyway), 요청을 받거나 {@link NotesEncryptor}가 원문을 암호화하기 전에 확인한다.
 * <ul>
 *   <li>암호문 칸마다 가장 오래된 것·가장 새것 {@value #SAMPLE}개씩 복호화해 본다 (GCM 태그라 틀린 키는 반드시 실패)</li>
 *   <li>암호문이 하나도 없음(새 DB) → 켜짐</li>
 *   <li>하나도 못 읽음 → 멈춤. 키 값·내용은 말하지 않는다</li>
 *   <li>일부만 못 읽음 → 키는 맞고 값이 손상된 것 → 켜고 오류 로그에 개수만</li>
 * </ul>
 */
@Slf4j
@Component
@DependsOnDatabaseInitialization
@RequiredArgsConstructor
public class DataKeyCheck implements InitializingBean {

    static final int SAMPLE = 10;
    private static final List<String[]> COLUMNS = List.of( // 테이블, 기본 키, 암호문 칸
        new String[] {"diaries", "diary_id", "content_enc"},
        new String[] {"memos", "memo_id", "title_enc"},
        new String[] {"memos", "memo_id", "content_enc"});

    private final JdbcTemplate jdbc;
    private final DataCipher cipher;

    @Override
    public void afterPropertiesSet() {
        int total = 0;
        int unreadable = 0;
        for (String[] column : COLUMNS) {
            for (byte[] value : samples(column[0], column[1], column[2])) {
                total++;
                unreadable += readable(value) ? 0 : 1;
            }
        }
        if (total > 0 && unreadable == total) {
            throw new IllegalStateException("시작을 멈췄습니다 — 지금 일기·메모를 app.crypto.data-key(JP_DATA_KEY)로 읽을 수 없습니다 (확인한 "
                + total + "개 모두 실패). 이 DB를 쓰던 키가 맞는지 확인하세요. 데이터는 바꾸지 않았습니다");
        }
        if (unreadable > 0) {
            log.error("일기·메모 암호문 표본 {}개 중 {}개를 읽을 수 없습니다 — 키는 맞지만 손상됐거나 다른 키로 쓴 값입니다 (확인 필요)", total, unreadable);
        }
    }

    private List<byte[]> samples(String table, String id, String column) {
        String select = "SELECT " + id + " AS id, " + column + " AS value FROM " + table + " WHERE " + column + " IS NOT NULL ORDER BY " + id;
        Map<Object, byte[]> byId = new LinkedHashMap<>(); // 20개보다 적으면 두 번 나오는 행을 한 번만
        for (String order : List.of(" ASC", " DESC")) {
            for (Map<String, Object> row : jdbc.queryForList(select + order + " LIMIT " + SAMPLE)) {
                byId.put(row.get("id"), (byte[]) row.get("value"));
            }
        }
        return List.copyOf(byId.values());
    }

    private boolean readable(byte[] value) {
        try {
            cipher.decrypt(value);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }
}
