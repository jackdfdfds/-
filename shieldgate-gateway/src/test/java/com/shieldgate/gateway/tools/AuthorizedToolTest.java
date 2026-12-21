package com.shieldgate.gateway.tools;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.shieldgate.gateway.chat.Failure;
import com.shieldgate.gateway.security.Caller;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import static org.junit.jupiter.api.Assertions.*;

class AuthorizedToolTest {
    private final AtomicInteger calls = new AtomicInteger();
    private final Caller reader = new Caller("r", "demo", "support", "reader", false);
    private final Caller manager = new Caller("m", "demo", "support", "manager", false);

    private AuthorizedTool tool(ToolDefinition definition) {
        return new AuthorizedTool(new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return definition; }
            @Override public String call(String input) {
                calls.incrementAndGet();
                return "phone 13800138000";
            }
        });
    }

    private ToolContext as(Caller caller) {
        return new ToolContext(Map.of("caller", caller));
    }

    @Test
    void missingTrustedContextCannotUseEitherOverload() {
        var tool = tool(ToolPolicy.READ);
        String valid = "{\"id\":\"SG-1001\"}";
        assertThrows(Failure.class, () -> tool.call(valid));
        assertThrows(Failure.class, () -> tool.call(valid, null));
        assertThrows(Failure.class, () -> tool.call(valid, new ToolContext(Map.of("caller", "manager"))));
        assertEquals(0, calls.get());
    }

    @Test
    void trimsPerIdentityAndChecksOwnershipBeforeInvokingDelegate() {
        var tool = tool(ToolPolicy.READ);
        assertEquals(List.of(ToolPolicy.READ), ToolPolicy.visible(reader));
        assertEquals(List.of(ToolPolicy.READ, ToolPolicy.EXPORT), ToolPolicy.visible(manager));
        for (String invalid : List.of("{}", "not json", "{\"id\":\"SG-2001\"}", "{\"id\":\"SG-1001\"}{}",
                "{\"id\":\"SG-2001\",\"id\":\"SG-1001\"}", "{\"id\":\"SG-1001\",\"dept\":\"finance\"}")) {
            assertThrows(Failure.class, () -> tool.call(invalid, as(reader)));
        }
        assertThrows(Failure.class, () -> tool.call("{\"id\":\"SG-1001\"}",
                as(new Caller("s", "another", "support", "reader", false))));
        assertEquals(0, calls.get());
        assertEquals("phone [REDACTED]", tool.call("{\"id\":\"SG-1001\"}", as(reader)));
        assertEquals(1, calls.get());
    }

    @Test
    void validatesManagerAndStrictIntegerLimit() {
        var tool = tool(ToolPolicy.EXPORT);
        String allowed = "{\"department\":\"support\",\"limit\":20}";
        assertThrows(Failure.class, () -> tool.call(allowed, as(reader)));
        assertThrows(Failure.class, () -> tool.call(allowed.replace("support", "finance"), as(manager)));
        for (String illegal : List.of("0", "-1", "21", "1.0", "true", "\"1\"", "999999999999999999")) {
            assertThrows(Failure.class, () -> tool.call(allowed.replace("20", illegal), as(manager)));
        }
        assertEquals(0, calls.get());
        assertEquals("phone [REDACTED]", tool.call(allowed, as(manager)));
        assertEquals(1, calls.get());
    }
}
