package com.awesomedesk.j_planner.api.v1.settings;

import com.awesomedesk.j_planner.common.api.JsonMergePatch;
import com.awesomedesk.j_planner.common.api.RequestValidator;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import java.time.DayOfWeek;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * 설정 (US-20·21·26·27, 08-api-design.md 9절). 회원마다 1행 (US-32)
 * - 바뀐 항목만 PATCH로 받아 바로 저장 (SET-05). 겹친 PATCH는 설정 행을 잠가 차례로 — 뒤 요청이 앞 요청의 저장 값에 합친다 (D-149)
 * - sidebarItems는 4개 전체를 순서대로 받아 통째로 바꾼다
 * - '마지막에 본 화면'의 값은 서버에 없다 (FE localStorage, D-029)
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SettingsService {

    private final UserSettingsRepository settingsRepository;
    private final SidebarItemStore sidebarItemStore;
    private final JsonMergePatch jsonMergePatch;
    private final RequestValidator requestValidator;

    public SettingsResponse get(Long userId) {
        return SettingsResponse.of(find(userId), sidebarItemStore.find(userId));
    }

    @Transactional
    public SettingsResponse update(Long userId, JsonNode patch) {
        // 이 트랜잭션의 첫 읽기여야 한다 — 먼저 읽은 값이 있으면 잠근 뒤에도 예전 값에 합치게 된다
        UserSettings settings = found(userId, settingsRepository.findWithLockByUserId(userId));
        SettingsRequest merged = requestValidator.validate(
            jsonMergePatch.apply(get(userId).toRequest(), patch, SettingsRequest.class));
        SettingsRules.check(merged);

        settings.apply(merged);
        settingsRepository.flush();
        if (patch.has("sidebarItems")) {
            sidebarItemStore.replace(userId, merged.sidebarItems());
        }
        return get(userId);
    }

    /** 주 시작 요일 (CAL-04). 주간 Todo 날짜 검사에 쓴다 (D-041) */
    public DayOfWeek weekStartDay(Long userId) {
        return find(userId).getWeekStartDay().toDayOfWeek();
    }

    private UserSettings find(Long userId) {
        return found(userId, settingsRepository.findById(userId));
    }

    /** 로그인 확인을 지난 사이 탈퇴해 회원이 없으면 401. 회원은 있는데 설정 행만 없으면 서버 문제라 500 (#333) */
    private UserSettings found(Long userId, Optional<UserSettings> settings) {
        return settings.orElseThrow(() -> settingsRepository.countMembers(userId) == 0
            ? new ApiException(ErrorCode.UNAUTHENTICATED)
            : new IllegalStateException("회원의 설정 행이 없습니다 (UserDataInitializer): user_id " + userId));
    }
}
