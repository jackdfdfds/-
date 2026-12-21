package com.shieldgate.gateway.security;

/** Built exclusively from a verified JWT. */
public record Caller(String subject, String tenant, String department, String role, boolean internalRead) {
    public boolean canRead() {
        return !internalRead && ("reader".equals(role) || canExport());
    }

    public boolean canExport() {
        return !internalRead && "manager".equals(role);
    }
}
