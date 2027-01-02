package com.awesomedesk.j_planner.common.auth;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 확인표 = "이 화면을 연 회원" (08 13-9, D-171). {@code GET /me}로 주고, 화면이 요청마다 돌려보내면 지금 로그인한 회원과 대조한다.
 * <pre>무작위 16바이트 · 회원 표시 16바이트(HMAC(키, 무작위·회원 번호)) · 봉인 16바이트(HMAC(키, 무작위·회원 표시)) → base64url 64자</pre>
 * <ul>
 *   <li>저장하지 않는다. 받을 때마다 달라서 밖에서는 두 값이 같은 회원 것인지 알 수 없고, 이 값으로 로그인할 수 없다</li>
 *   <li>봉인이 맞아야 우리가 만든 값 — 깨진 값·바뀐 키를 '다른 회원'으로 단정하지 않는다</li>
 *   <li>키 = {@code app.account-ticket.key} (base64 32바이트 이상, tst·prd는 {@code JP_ACCOUNT_TICKET_KEY} 필수, 비어 있으면 켜지지 않음). 쉼표로 이전 키를 뒤에 적으면
 *       그 키로 만든 확인표도 인정한다. 로컬에서 비우면 켤 때마다 무작위 — 다시 켜면 열려 있던 화면은 새로고침해야 한다</li>
 * </ul>
 * 값을 로그에 남기지 않는다.
 */
@Slf4j
@Component
public class AccountTickets {

    public enum Result {
        MATCH,
        /** 다른 회원의 확인표 */
        CHANGED,
        /** 없음·깨짐·모르는 키 — 누구의 것인지 알 수 없다 */
        UNREADABLE
    }

    private static final String ALGORITHM = "HmacSHA256";
    private static final int MIN_KEY_BYTES = 32;
    private static final int PART = 16;
    private static final int TEXT_LENGTH = 64;
    private static final byte MEMBER = 1;
    private static final byte SEAL = 2;

    private final SecureRandom random = new SecureRandom();
    /** 첫 번째로 만들고 모두 인정 */
    private final List<SecretKeySpec> keys;

    /** @param randomAllowed 키가 없을 때 무작위로 대신해도 되는지 — 로컬만 (application-local.yml) */
    public AccountTickets(@Value("${app.account-ticket.key:}") String base64Keys, @Value("${app.random-keys-allowed:false}") boolean randomAllowed) {
        if (base64Keys == null || base64Keys.isBlank()) {
            if (!randomAllowed) {
                throw new IllegalStateException("app.account-ticket.key(JP_ACCOUNT_TICKET_KEY)가 비어 있습니다 — 확인표 키(base64 32바이트 이상)를 설정하세요");
            }
            byte[] bytes = new byte[MIN_KEY_BYTES];
            random.nextBytes(bytes);
            this.keys = List.of(new SecretKeySpec(bytes, ALGORITHM));
            log.warn("확인표 키(app.account-ticket.key)가 없어 무작위 키를 씁니다 — 로컬 전용");
        } else {
            this.keys = Arrays.stream(base64Keys.split(",", -1)).map(AccountTickets::key).toList();
        }
    }

    private static SecretKeySpec key(String base64) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64.strip());
        } catch (IllegalArgumentException e) { // 원인 메시지에는 키 조각이 있을 수 있어 잇지 않는다
            throw new IllegalStateException("app.account-ticket.key는 base64여야 합니다 (여러 개면 쉼표로)");
        }
        if (bytes.length < MIN_KEY_BYTES) {
            throw new IllegalStateException("app.account-ticket.key는 " + MIN_KEY_BYTES + "바이트 이상이어야 합니다");
        }
        return new SecretKeySpec(bytes, ALGORITHM);
    }

    /** 그 회원의 새 확인표 */
    public String issue(long userId) {
        byte[] nonce = new byte[PART];
        random.nextBytes(nonce);
        byte[] member = member(keys.getFirst(), nonce, userId);
        byte[] ticket = ByteBuffer.allocate(3 * PART).put(nonce).put(member).put(seal(keys.getFirst(), nonce, member)).array();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(ticket);
    }

    /** 이 확인표가 그 회원의 것인지 */
    public Result check(long userId, String ticket) {
        if (ticket == null || ticket.length() != TEXT_LENGTH) {
            return Result.UNREADABLE;
        }
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(ticket);
        } catch (IllegalArgumentException e) {
            return Result.UNREADABLE;
        }
        if (bytes.length != 3 * PART) {
            return Result.UNREADABLE;
        }
        byte[] nonce = Arrays.copyOfRange(bytes, 0, PART);
        byte[] member = Arrays.copyOfRange(bytes, PART, 2 * PART);
        byte[] seal = Arrays.copyOfRange(bytes, 2 * PART, 3 * PART);
        for (SecretKeySpec key : keys) {
            if (MessageDigest.isEqual(seal, seal(key, nonce, member))) {
                return MessageDigest.isEqual(member, member(key, nonce, userId)) ? Result.MATCH : Result.CHANGED;
            }
        }
        return Result.UNREADABLE;
    }

    private static byte[] member(SecretKeySpec key, byte[] nonce, long userId) {
        return hmac(key, ByteBuffer.allocate(1 + PART + Long.BYTES).put(MEMBER).put(nonce).putLong(userId).array());
    }

    private static byte[] seal(SecretKeySpec key, byte[] nonce, byte[] member) {
        return hmac(key, ByteBuffer.allocate(1 + 2 * PART).put(SEAL).put(nonce).put(member).array());
    }

    private static byte[] hmac(SecretKeySpec key, byte[] value) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return Arrays.copyOf(mac.doFinal(value), PART);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
