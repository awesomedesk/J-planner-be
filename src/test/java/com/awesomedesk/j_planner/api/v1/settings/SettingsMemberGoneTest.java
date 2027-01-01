package com.awesomedesk.j_planner.api.v1.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.awesomedesk.j_planner.common.api.JsonMergePatch;
import com.awesomedesk.j_planner.common.api.RequestValidator;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import jakarta.validation.Validation;
import java.util.List;
import java.util.Optional;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.dao.CannotAcquireLockException;
import tools.jackson.databind.json.JsonMapper;

/** 설정 행을 못 찾았을 때: 회원이 탈퇴해 없어진 것과 서버 문제를 구분한다 (#333). DB 없음 — 실제 겹침은 SettingsWithdrawalOverlapAcceptanceTest */
class SettingsMemberGoneTest {

    private static final long USER = 7;
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    @DisplayName("회원도 없으면 조회·저장·주 시작 요일 모두 401 UNAUTHENTICATED")
    void memberGone() {
        for (ThrowingCallable call : calls(settingsMissing(0))) {
            assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.UNAUTHENTICATED));
        }
    }

    @Test
    @DisplayName("회원은 있는데 설정 행만 없으면 로그인 오류로 바꾸지 않는다 (500)")
    void onlySettingsMissing() {
        for (ThrowingCallable call : calls(settingsMissing(1))) {
            assertThatThrownBy(call).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("DB 오류(교착 등)도 로그인 오류로 바꾸지 않는다 (500)")
    void databaseError() {
        for (ThrowingCallable call : calls(ignored -> {
            throw new CannotAcquireLockException("synthetic");
        })) {
            assertThatThrownBy(call).isInstanceOf(CannotAcquireLockException.class);
        }
    }

    private static Answer<Object> settingsMissing(long members) {
        return call -> {
            Class<?> type = call.getMethod().getReturnType();
            return type == Optional.class ? Optional.empty() : type == long.class ? members : null;
        };
    }

    private List<ThrowingCallable> calls(Answer<Object> repository) {
        SettingsService service = new SettingsService(mock(UserSettingsRepository.class, repository), mock(SidebarItemStore.class),
            new JsonMergePatch(mapper), new RequestValidator(Validation.buildDefaultValidatorFactory().getValidator()));
        return List.of(() -> service.get(USER), () -> service.update(USER, mapper.readTree("{\"darkMode\":true}")), () -> service.weekStartDay(USER));
    }
}
