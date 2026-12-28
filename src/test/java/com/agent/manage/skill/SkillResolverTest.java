package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.skill.SkillResolver.Expected;
import com.agent.manage.skill.SkillResolver.Selection;
import com.agent.manage.skill.SkillService.Item;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class SkillResolverTest {
    private final List<Item> visible = List.of(item("a", "周报"), item("b", "Tool_1"), item("c", "周报风格"));

    private static Item item(String id, String name) {
        return new Item(id, "PRIVATE", "writer", "CREATED", name, "适用条件", 2, 2, true, "READY", false, 0L);
    }

    @Test
    void mergesInPickerOrderAndUsesOriginalUtf16Offsets() {
        String input = "😊，$周报风格。$ＴＯＯＬ＿１ $周报 $周报 $没找到";
        var parsed = SkillResolver.resolve(input, List.of("a", "a"), "AUTO", visible);
        assertEquals("EXPLICIT", parsed.mode());
        assertEquals(List.of("a", "c", "b"), parsed.resolved().stream().map(SkillResolver.Resolved::skillId).toList());
        assertEquals("BOTH", parsed.resolved().getFirst().trigger());
        var unresolved = parsed.unresolved().getFirst();
        assertEquals("$没找到", input.substring(unresolved.start(), unresolved.end()));
        assertEquals("没找到", unresolved.name());
        assertTrue(parsed.errors().isEmpty());
    }

    @Test
    void skipsAmountsCodeEscapesAndNonBoundaries() {
        String input = "\\$周报 a$周报 ,$周报 $１２３.90 " + "\u0060 $周报 \u0060\n"
            + "\u0060\u0060\u0060json\n$周报\n\u0060\u0060\u0060\n~~~\n$周报\n~~~\n$Tool_1";
        var parsed = SkillResolver.submit(input, null, visible);
        assertEquals(List.of(new SkillResolver.Resolved("b", "Tool_1", 2, "MENTION")), parsed.resolved());
        assertEquals("OFF", SkillResolver.submit("$陌生", new Selection("OFF", null, null), visible).mode());
        assertEquals("AUTO", SkillResolver.submit("普通消息", null, visible).mode());
    }

    @Test
    void rejectsCrossRoleSubstitutionStaleExpectedAndTooManySkills() {
        var expected = List.of(new Expected("a", "周报", 2));
        var ok = new Selection("EXPLICIT", List.of(), expected);
        assertEquals("MENTION", SkillResolver.submit("$周报", ok, visible).resolved().getFirst().trigger());
        assertEquals("SKILL_SELECTION_CHANGED", failure("$周报", new Selection("EXPLICIT",
            List.of("elsewhere"), expected)));
        assertEquals("SKILL_SELECTION_CHANGED", failure("$周报", new Selection("EXPLICIT",
            List.of(), List.of(new Expected("a", "周报", 1)))));
        assertEquals("SKILL_SELECTION_CHANGED", failure("$周报 $Tool_1", ok));
        assertEquals("INVALID_SKILL_SELECTION", failure("$未知", null));
        var position = assertThrows(ApiException.class, () -> SkillResolver.submit("😊 $未知", null, visible));
        assertEquals(3, position.details().get("start"));
        assertEquals(6, position.details().get("end"));
        assertEquals("INVALID_SKILL_SELECTION", failure("普通", new Selection("OFF", List.of("a"), null)));
        assertEquals("INVALID_SKILL_SELECTION", failure("普通", new Selection("AUTO", null, expected)));
        var many = IntStream.range(0, 6).mapToObj(i -> item("s" + i, "技能" + i)).toList();
        assertEquals("SKILL_LIMIT_EXCEEDED", assertThrows(ApiException.class,
            () -> SkillResolver.submit("$技能0 $技能1 $技能2 $技能3 $技能4 $技能5", null, many)).code());
    }

    @Test
    void rejectsArbitraryMatcherOutput() {
        Set<String> ids = Set.of("a", "b");
        assertEquals(List.of("b"), TaskSkills.parseMatch("{\"skillIds\":[\"b\"]}", ids));
        assertTrue(TaskSkills.parseMatch("{\"skillIds\":[]}", ids).isEmpty());
        for (String bad : List.of("", "null", "[]", "extra", "{\"skillIds\":[\"private\"]}",
            "{\"skillIds\":[\"a\",\"a\"]}", "{\"skillIds\":[],\"command\":\"run\"}",
            "{\"skillIds\":[],\"skillIds\":[]}", "{\"skillIds\":[]} {}")) {
            assertEquals("SKILL_MATCH_FAILED",
                assertThrows(ApiException.class, () -> TaskSkills.parseMatch(bad, ids)).code());
        }
    }

    private String failure(String input, Selection selection) {
        return assertThrows(ApiException.class, () -> SkillResolver.submit(input, selection, visible)).code();
    }
}
