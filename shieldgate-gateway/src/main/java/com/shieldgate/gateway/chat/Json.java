package com.shieldgate.gateway.chat;

import java.util.Set;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class Json {
    private Json() {}

    public static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public static boolean only(JsonNode node, String... names) {
        return node.isObject() && Set.of(names).containsAll(node.propertyNames());
    }

    public static String encode(Object value) {
        return MAPPER.writeValueAsString(value);
    }
}
