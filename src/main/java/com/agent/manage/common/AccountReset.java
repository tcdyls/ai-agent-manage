package com.agent.manage.common;

/** 显式退出取消排队任务。同一账号重新授权只释放旧进程，保留尚未执行的请求。 */
public record AccountReset(boolean logout) {
}
