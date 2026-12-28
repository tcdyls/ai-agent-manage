package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.skill.SkillService.Item;
import com.fasterxml.jackson.annotation.JsonAnySetter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.agent.manage.skill.SkillValidator.key;

/** 只解析用户本次输入；偏移量使用 Java 字符串原始 UTF-16 下标，规范化仅用于名称比较。 */
public final class SkillResolver {
    public static final int MAX_SELECTED = 5;
    private static final String PUNCTUATION = "，。、“”‘’；：？！【】（）《》〈〉「」『』…—～";

    private SkillResolver() {
    }

    public record Selection(String mode, List<String> selectedIds, List<Expected> expected) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw invalid();
        }
    }

    public record Expected(String skillId, String name, Object version) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw invalid();
        }
    }

    public record Resolved(String skillId, String name, int version, String trigger) {
    }

    public record Unresolved(int start, int end, String name, String reason) {
    }

    public record Result(String mode, List<Resolved> resolved, List<Unresolved> unresolved, List<String> errors) {
    }

    /** 选择器优先，紧接原文中的点名。跨空间失效与不存在对外采用同一错误。 */
    static Result resolve(String input, List<String> selectedIds, String mode, List<Item> visible) {
        if (mode == null || !Set.of("AUTO", "EXPLICIT", "OFF").contains(mode)) {
            throw invalid();
        }
        List<String> ids = selectedIds == null ? List.of() : selectedIds;
        if ("OFF".equals(mode)) {
            if (!ids.isEmpty()) {
                throw invalid();
            }
            return new Result(mode, List.of(), List.of(), List.of());
        }

        var byId = visible.stream().collect(Collectors.toMap(Item::id, Function.identity()));
        var byName = visible.stream().collect(Collectors.toMap(i -> key(i.name()), Function.identity()));
        Map<String, Resolved> resolved = new LinkedHashMap<>();
        List<Unresolved> unknown = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (String id : ids) {
            if (id == null || id.isBlank()) {
                throw invalid();
            }
            Item item = byId.get(id);
            if (item != null) {
                resolved.put(id, new Resolved(id, item.name(), item.version(), "PICKER"));
            } else if (errors.isEmpty()) {
                errors.add("SKILL_UNAVAILABLE");
            }
        }
        for (int i = 0; i < input.length();) {
            char ch = input.charAt(i);
            if (ch == '\\' && i + 1 < input.length()) {
                i += 2;
                continue;
            }
            if (ch == '`' || ch == '~') {
                i = skipCode(input, i, ch);
                continue;
            }
            if (ch != '$' || (i != 0 && !boundary(input.charAt(i - 1)))) {
                i++;
                continue;
            }
            int start = i++;
            int end = i;
            while (end < input.length() && nameCharacter(input.codePointAt(end))) {
                end += Character.charCount(input.codePointAt(end));
            }
            String name = input.substring(i, end);
            i = end;
            if (name.isEmpty() || key(name).codePoints().allMatch(Character::isDigit)) {
                continue;
            }
            Item item = byName.get(key(name));
            if (item == null) {
                unknown.add(new Unresolved(start, end, name, "SKILL_UNAVAILABLE"));
            } else {
                Resolved previous = resolved.get(item.id());
                String trigger = previous == null || "MENTION".equals(previous.trigger()) ? "MENTION" : "BOTH";
                resolved.put(item.id(), new Resolved(item.id(), item.name(), item.version(), trigger));
            }
        }
        if (resolved.size() > MAX_SELECTED) {
            errors.add("SKILL_LIMIT_EXCEEDED");
        }
        String actual = ids.isEmpty() && resolved.isEmpty() && unknown.isEmpty() ? mode : "EXPLICIT";
        return new Result(actual, List.copyOf(resolved.values()), List.copyOf(unknown), List.copyOf(errors));
    }

    /** 旧客户端和 AUTO 原文点名由服务端确定选择，EXPLICIT 则必须与用户刚核对的集合逐项一致。 */
    static Result submit(String input, Selection selection, List<Item> visible) {
        String mode = selection == null ? "AUTO" : selection.mode();
        List<String> ids = selection == null || selection.selectedIds() == null ? List.of() : selection.selectedIds();
        List<Expected> expected = selection == null || selection.expected() == null ? List.of() : selection.expected();
        if (!"EXPLICIT".equals(mode) && (!ids.isEmpty() || !expected.isEmpty())) {
            throw invalid();
        }
        Result result = resolve(input, ids, mode, visible);
        SkillValidator.limit("skills", result.resolved().size(), MAX_SELECTED);
        if (!result.errors().isEmpty()) {
            throw changed();
        }
        if (!result.unresolved().isEmpty()) {
            Unresolved first = result.unresolved().getFirst();
            throw new ApiException(400, "INVALID_SKILL_SELECTION", "技能名称未识别，请修正、转义或选择本次不使用技能",
                Map.of("field", "input", "start", first.start(), "end", first.end()));
        }
        if ("EXPLICIT".equals(mode)) {
            if (expected.isEmpty() || expected.size() > MAX_SELECTED) {
                throw invalid();
            }
            Map<String, Expected> submitted = new LinkedHashMap<>();
            for (Expected item : expected) {
                if (item == null || item.skillId() == null || item.name() == null
                    || !(item.version() instanceof Integer v) || v < 1
                    || submitted.put(item.skillId(), item) != null) {
                    throw invalid();
                }
            }
            if (submitted.size() != result.resolved().size()) {
                throw changed();
            }
            for (Resolved item : result.resolved()) {
                Expected before = submitted.get(item.skillId());
                if (before == null || !item.name().equals(before.name()) || !before.version().equals(item.version())) {
                    throw changed();
                }
            }
        }
        return result;
    }

    static ApiException changed() {
        return new ApiException(409, "SKILL_SELECTION_CHANGED", "所选技能已变更或不可用，请重新核对");
    }

    static ApiException invalid() {
        return new ApiException(400, "INVALID_SKILL_SELECTION", "请核对技能模式、选择项和预期版本",
            Map.of("field", "skills"));
    }

    private static boolean boundary(char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch) || PUNCTUATION.indexOf(ch) >= 0;
    }

    private static boolean nameCharacter(int cp) {
        return Character.isLetterOrDigit(cp) || cp == '_' || cp == '-' || cp == '＿' || cp == '－';
    }

    /** 围栏从行首（最多三个空格）开始。未关闭的围栏延伸至末尾，行内代码按相同长度反引号闭合。 */
    private static int skipCode(String input, int index, char marker) {
        int after = runEnd(input, index, marker);
        int size = after - index;
        boolean fence = size >= 3 && startsLine(input, index);
        if (marker == '~' && !fence) {
            return after;
        }
        int pos = after;
        while ((pos = input.indexOf(marker, pos)) >= 0) {
            int next = runEnd(input, pos, marker);
            if (fence ? next - pos >= size && startsLine(input, pos) : next - pos == size) {
                return next;
            }
            pos = next;
        }
        return fence ? input.length() : after;
    }

    private static boolean startsLine(String input, int index) {
        int pos = index;
        while (pos > 0 && pos > index - 3 && input.charAt(pos - 1) == ' ') {
            pos--;
        }
        return pos == 0 || input.charAt(pos - 1) == '\n' || input.charAt(pos - 1) == '\r';
    }

    private static int runEnd(String input, int index, char marker) {
        while (index < input.length() && input.charAt(index) == marker) {
            index++;
        }
        return index;
    }
}
