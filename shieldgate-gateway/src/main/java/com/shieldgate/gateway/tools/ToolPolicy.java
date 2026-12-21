package com.shieldgate.gateway.tools;

import java.util.List;
import java.util.Map;

import com.shieldgate.gateway.chat.Failure;
import com.shieldgate.gateway.chat.Json;
import com.shieldgate.gateway.security.Caller;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;

public final class ToolPolicy {
    // Mirror the demonstration service's ownership index. The service checks its own rows too.
    private static final Map<String, String> DEPARTMENTS = Map.of("SG-1001", "support", "SG-2001", "finance");
    public static final ToolDefinition READ = ToolDefinition.builder()
            .name("get_ticket").description("Get one ticket in your department by ticket ID.")
            .inputSchema("""
                    {"type":"object","properties":{"id":{"type":"string","pattern":"^SG-[0-9]{4}$"}},
                    "required":["id"],"additionalProperties":false}
                    """).build();
    public static final ToolDefinition EXPORT = ToolDefinition.builder()
            .name("export_tickets").description("Preview up to 20 tickets in your own department.")
            .inputSchema("""
                    {"type":"object","properties":{"department":{"type":"string"},
                    "limit":{"type":"integer","minimum":1,"maximum":20}},
                    "required":["department","limit"],"additionalProperties":false}
                    """).build();

    private ToolPolicy() {}

    public static List<ToolDefinition> visible(Caller caller) {
        if (!"demo".equals(caller.tenant()) || !DEPARTMENTS.containsValue(caller.department())
                || !caller.canRead()) return List.of();
        return caller.canExport() ? List.of(READ, EXPORT) : List.of(READ);
    }

    public static JsonNode authorize(Caller caller, ToolDefinition tool, String input) {
        if (!visible(caller).contains(tool) || input == null || input.length() > 2048) throw Failure.denied();
        JsonNode args;
        try {
            args = Json.MAPPER.readTree(input);
        } catch (RuntimeException e) {
            throw Failure.denied();
        }
        if (tool == READ && Json.only(args, "id") && args.path("id").isString()
                && caller.department().equals(DEPARTMENTS.get(args.path("id").asString()))) {
            return args;
        }
        if (tool == EXPORT && Json.only(args, "department", "limit")
                && caller.department().equals(args.path("department").asString(""))
                && args.path("limit").isInt() && args.path("limit").asInt() >= 1
                && args.path("limit").asInt() <= 20) {
            return args;
        }
        throw Failure.denied();
    }
}
