package com.agent.manage.project;

import com.agent.manage.project.ProjectService.Change;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** 只有一类操作会被选中，审批人看到的完整快照也就是执行时需要复核的范围。 */
public record ProjectOperation(String projectId, String action, String reason, String impact, String verification,
                               Change change, ProjectCommands.Spec command, List<Change> changes) {
    public ProjectOperation(String projectId, String action, String reason, String impact, String verification,
                            Change change, ProjectCommands.Spec command) {
        this(projectId, action, reason, impact, verification, change, command, null);
    }

    public ProjectOperation {
        boolean valid = switch (action) {
            case "PROJECT_FILE" -> change != null && command == null && changes == null;
            case "PROJECT_COMMAND" -> command != null && change == null && changes == null;
            case "PROJECT_FILE_BATCH" -> changes != null && change == null && command == null;
            default -> false;
        };
        if (projectId == null || !valid) {
            throw new IllegalArgumentException("项目操作范围不完整");
        }
        if (changes != null) {
            changes = List.copyOf(changes);
            ProjectChanges.validate(changes);
        }
    }

    /** 存量单文件申请没有 changes。统一按一项处理，命令不计入文件数。 */
    List<Change> files() {
        if (changes != null) {
            return changes;
        }
        return change == null ? List.of() : List.of(change);
    }

    @JsonProperty(value = "fileCount", access = JsonProperty.Access.READ_ONLY)
    public int fileCount() {
        return files().size();
    }
}
