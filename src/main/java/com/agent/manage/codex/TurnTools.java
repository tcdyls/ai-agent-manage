package com.agent.manage.codex;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;

/** 仅当前已核对线程和轮次可以访问。工具结果成功写回后才记入资料使用记录。 */
public interface TurnTools {
    String call(JsonNode params) throws IOException;

    default void started() {
    }

    default void delivered() {
    }
}
