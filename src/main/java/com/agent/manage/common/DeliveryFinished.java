package com.agent.manage.common;

/** 文件交付事务提交后才刷新任务状态并调度该角色的下一项任务。 */
public record DeliveryFinished(String agentId, String taskId) {
}
