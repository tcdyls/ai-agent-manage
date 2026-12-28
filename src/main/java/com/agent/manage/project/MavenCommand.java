package com.agent.manage.project;

import com.agent.manage.common.ApiException;

import java.util.List;
import java.util.Set;

/** 只接受结构化生命周期参数，不将自由形式的插件目标、配置、系统属性或路径交给 Maven。 */
final class MavenCommand {
    private static final Set<String> PHASES = Set.of("validate", "compile", "test", "package", "verify");

    private MavenCommand() {
    }

    static boolean version(List<String> args) {
        return List.of("mvn", "-v").equals(args) || List.of("mvn", "--version").equals(args);
    }

    static void validate(List<String> args) {
        if (args == null || args.size() < 2 || args.size() > 7 || !"mvn".equals(args.getFirst())
            || args.stream().anyMatch(arg -> arg == null || arg.isBlank() || arg.length() > 512)) {
            throw denied();
        }
        if (version(args)) {
            return;
        }
        String goal = null;
        boolean clean = false;
        boolean modules = false;
        boolean alsoMake = false;
        boolean select = false;
        boolean skip = false;
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if (PHASES.contains(arg) && goal == null) {
                goal = arg;
            } else if ("clean".equals(arg) && !clean && goal == null) {
                clean = true;
            } else if ("-pl".equals(arg) && !modules && ++i < args.size()) {
                for (String module : args.get(i).split(",", -1)) {
                    if (!module.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*(/[A-Za-z0-9_][A-Za-z0-9_.-]*)*")
                        || !ProjectFiles.allowed(module)) {
                        throw denied();
                    }
                }
                modules = true;
            } else if ("-am".equals(arg) && !alsoMake) {
                alsoMake = true;
            } else if (arg.matches("-Dtest=[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)*(#[A-Za-z_$][\\w$]*)?")
                && !select) {
                select = true;
            } else if (("-DskipTests".equals(arg) || "-DskipTests=true".equals(arg)) && !skip) {
                skip = true;
            } else {
                throw denied();
            }
        }
        if (goal == null || (alsoMake && !modules) || (select && skip)
            || ((select || skip) && ("validate".equals(goal) || "compile".equals(goal)))) {
            throw denied();
        }
    }

    private static ApiException denied() {
        return new ApiException(400, "COMMAND_NOT_ALLOWED", "Maven 命令或参数组合不在允许范围内");
    }
}
