package com.agent.manage.common;

import org.slf4j.Logger;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** OAuth、网络和 SQL 异常的消息可能包含敏感参数，仅保留异常类型和完整栈帧。 */
public final class SafeLog {
    private SafeLog() {
    }

    public static void error(Logger logger, String context, Throwable cause) {
        StringBuilder trace = new StringBuilder();
        append(trace, cause, Collections.newSetFromMap(new IdentityHashMap<>()));
        logger.error("{}{}", context, trace);
    }

    private static void append(StringBuilder trace, Throwable error, Set<Throwable> seen) {
        if (error == null || !seen.add(error)) {
            return;
        }
        trace.append('\n').append(error.getClass().getName());
        for (StackTraceElement frame : error.getStackTrace()) {
            trace.append("\n\tat ").append(frame);
        }
        for (Throwable suppressed : error.getSuppressed()) {
            trace.append("\nSuppressed: ");
            append(trace, suppressed, seen);
        }
        if (error.getCause() != null) {
            trace.append("\nCaused by: ");
            append(trace, error.getCause(), seen);
        }
    }
}
