package com.agent.manage.approval;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** 只对审批版本禁用字符串和小数到整数的隐式转换，避免将 1.5 当成已确认的版本 1。 */
final class ApprovalVersionDeserializer extends ValueDeserializer<Integer> {
    @Override
    public Integer deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
            return context.reportInputMismatch(this, "审批版本号必须为正整数");
        }
        return parser.getIntValue();
    }
}
