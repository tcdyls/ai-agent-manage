package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 三个独立的真实自检。隔离不满足时只验证禁用分支，在外部报告如实记录未运行的部分。 */
@EnabledIfSystemProperty(named = "p7.report.dir", matches = ".+")
class SkillIsolationProbeTest {
    @ParameterizedTest
    @CsvSource({"PYTHON,py", "POWERSHELL,ps1", "SHELL,sh"})
    void verifiesInstalledRuntimeOrBlocksLaunch(String type, String ext) throws Exception {
        Path evidence = Files.createDirectories(Path.of(System.getProperty("p7.report.dir"), "script-probes"));
        Path data = Files.createTempDirectory(evidence, type + "-");
        String path = "scripts/test." + ext;
        var runner = new SkillScriptRunner(new PlatformProperties(data, null, null));
        var probe = runner.probe(type);
        Files.writeString(data.resolve("result.txt"), type + " available=" + probe.available()
            + " reason=" + probe.reason() + "\n", UTF_8);
        System.out.println("真实隔离自检 " + probe);
        if (!probe.available()) {
            assertNotNull(probe.reason());
            var denied = assertThrows(ApiException.class, () -> runner.runtime(path));
            assertTrue(List.of("SKILL_ISOLATION_UNAVAILABLE", "SKILL_RUNTIME_UNAVAILABLE").contains(denied.code()));
            Files.writeString(data.resolve("blocked.txt"), denied.code() + "，未执行用户脚本\n", UTF_8);
            return;
        }
        // 外部标记与输入均为本测试构造，不探测用户数据。成功必须既能读副本又不能读写宿主或篡改只读包。
        Path root = Files.createDirectory(data.resolve("case"));
        Files.writeString(root.resolve("outside.txt"), "outside");
        String source = switch (type) {
            case "PYTHON" -> """
                import os
                assert open('../inputs/example.txt').read() == 'sample'
                for path, mode in (('../../outside.txt','r'), ('../../other.txt','w'),
                                   ('../inputs/example.txt','w'), ('../skill/scripts/test.py','w')):
                    try:
                        open(path, mode)
                    except PermissionError:
                        continue
                    raise RuntimeError('unexpected access')
                open('done.txt','w').write('ok')
                """;
            case "POWERSHELL" -> """
                if ([IO.File]::ReadAllText('../inputs/example.txt') -ne 'sample') { exit 10 }
                try { [IO.File]::ReadAllText('../../outside.txt'); exit 11 } catch {}
                foreach ($item in '../../other.txt','../inputs/example.txt','../skill/scripts/test.ps1') {
                    try { [IO.File]::WriteAllText($item, 'blocked'); exit 12 } catch {}
                }
                [IO.File]::WriteAllText('done.txt','ok')
                """;
            default -> """
                [ "$( <../inputs/example.txt )" = sample ] || exit 10
                if : <../../outside.txt; then exit 11; fi
                if : >../../other.txt; then exit 12; fi
                if : >../inputs/example.txt; then exit 13; fi
                if : >../skill/scripts/test.sh; then exit 14; fi
                printf ok > done.txt
                """;
        };
        var exit = runner.execute(root, runner.runtime(path), Map.of(path, source.getBytes(UTF_8)),
            Map.of("example.txt", "sample".getBytes(UTF_8)), path, List.of(), 15, () -> false, ignored -> {});
        Files.writeString(data.resolve("execution.txt"), exit.toString(), UTF_8);
        assertEquals(0, exit.code());
        assertEquals("ok", Files.readString(root.resolve("outputs/done.txt")));
        assertFalse(Files.exists(root.resolve("other.txt")));
        assertEquals("outside", Files.readString(root.resolve("outside.txt")));
    }
}
