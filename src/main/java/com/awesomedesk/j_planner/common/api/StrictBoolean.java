package com.awesomedesk.j_planner.common.api;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.std.StdDeserializer;

/**
 * JSON의 true·false만 받는다. Jackson 기본은 숫자 0·1과 문자열 "true"·"false"도 boolean으로 바꿔 준다.
 * 쓰는 법: {@code @JsonDeserialize(using = StrictBoolean.class) Boolean field}. null은 null 그대로 (필수 검사는 {@code @NotNull})
 */
public class StrictBoolean extends StdDeserializer<Boolean> {

    public StrictBoolean() {
        super(Boolean.class);
    }

    @Override
    public Boolean deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_TRUE)) {
            return true;
        }
        if (parser.hasToken(JsonToken.VALUE_FALSE)) {
            return false;
        }
        return context.reportInputMismatch(this, "true 또는 false가 아닙니다.");
    }
}
