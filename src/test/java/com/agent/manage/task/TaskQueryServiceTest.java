package com.agent.manage.task;

import com.agent.manage.common.ApiErrors;
import com.agent.manage.approval.ApprovalService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.common.ApiException;
import com.agent.manage.task.TaskQueryService.Filter;
import com.agent.manage.task.TaskQueryService.Item;
import com.agent.manage.task.TaskQueryService.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 每个用例采用全新 SQLite 库，覆盖多角色、同毫秒入队和跨页筛选。 */
class TaskQueryServiceTest {
    private static final Filter ALL = new Filter(null, null, null, null, null, null);
    private JdbcTemplate jdbc;
    private TaskQueryService queries;
    private QueueState queue;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("tasks.db") + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        jdbc.update("""
            INSERT INTO conversation(id,agent_id,title,created_at) VALUES
            ('a','writer','小说',1), ('b','writer','评论',1), ('c','designer','插画',1)
            """);
        queue = mock(QueueState.class);
        var approvals = mock(ApprovalService.class);
        queries = new TaskQueryService(jdbc, new TaskStore(jdbc, approvals, mock(NotificationService.class)), queue,
            new TransactionTemplate(new DataSourceTransactionManager(ds)), approvals);
    }

    /** 同时过滤角色、会话、状态、目标和时间，百分号、下划线必须表示字面值。 */
    @Test
    void sharesConditionsBetweenPageAndStatistics() {
        task("one", "a", "FAILED", "100%_中文", 10);
        task("two", "a", "COMPLETED", "100%_中文", 11);
        task("three", "a", "COMPLETED", "100%_中文", 12);
        task("four", "a", "COMPLETED", "100xx中文", 11);
        task("five", "a", "CANCELLED", "100%_中文", 11);
        task("six", "b", "COMPLETED", "100%_中文", 11);
        task("seven", "c", "COMPLETED", "100%_中文", 11);
        jdbc.update("UPDATE task SET progress = '100%_中文' WHERE id = 'four'");
        Filter filter = new Filter("writer", "a", List.of("FAILED", "COMPLETED"), "%_中", 10L, 12L);
        var page = queries.list(filter, 1, 1);
        assertEquals(2, page.total());
        assertEquals("two", page.items().getFirst().taskId());
        assertEquals("one", queries.list(filter, 2, 1).items().getFirst().taskId());
        assertEquals(new Statistics(2, 0, 0, 0, 1, 1, 0, 0, 0, 0, 0), queries.statistics(filter));
        var empty = queries.list(filter, Integer.MAX_VALUE, 100);
        assertEquals(2, empty.total());
        assertTrue(empty.items().isEmpty());
    }

    /** 排位按完整角色队列计算，独立于会话、分页和前一条任务的暂停状态。 */
    @Test
    void preservesQueuePositionsWhenFilteringOrPaging() {
        task("first", "b", "QUEUED", "队首", 15);
        task("other", "c", "QUEUED", "独立队列", 15);
        task("second", "a", "QUEUED", "队尾", 15);
        jdbc.update("UPDATE task SET restart_paused = 1 WHERE id = 'first'");
        when(queue.reason("writer", false, 2, null, null)).thenReturn("AGENT_BUSY");
        when(queue.reason("writer", true, 1, null, null)).thenReturn("RESTART_PAUSED");
        List<Item> items = queries.list(ALL, 1, 3).items();
        assertEquals(List.of("second", "other", "first"), items.stream().map(Item::taskId).toList());
        assertEquals(List.of(2, 1, 1), items.stream().map(Item::agentQueuePosition).toList());
        assertEquals("RESTART_PAUSED", items.getLast().queueReason());
        Filter filtered = new Filter(null, "a", List.of("QUEUED"), null, null, null);
        Item item = queries.list(filtered, 1, 1).items().getFirst();
        assertEquals(2, item.agentQueuePosition());
        assertEquals("AGENT_BUSY", item.queueReason());
        assertEquals(item.createdAt(), item.queuedAt());
        assertTrue(item.waitingDurationMs() > 0);
        assertNull(item.durationMs());
    }

    @Test
    void showsApprovalsInStatisticsAndExcludesApprovalTimeFromModelDuration() {
        task("pending", "a", "WAITING_APPROVAL", "给出正文", 10);
        task("waiting", "b", "QUEUED", "同角色另一会话", 20);
        task("save", "c", "SAVING", "保存文件", 30);
        jdbc.update("UPDATE task SET started_at=12, model_finished_at=16, delivery_type='TEXT_FILE' WHERE id='pending'");
        when(queue.reason("writer", false, 1, "WAITING_APPROVAL", null)).thenReturn("WAITING_APPROVAL");
        var items = queries.list(ALL, 1, 10).items();
        assertEquals("WAITING_APPROVAL", items.get(1).queueReason());
        assertEquals(4L, items.getLast().durationMs());
        assertEquals("TEXT_FILE", items.getLast().deliveryType());
        assertEquals(1, queries.statistics(ALL).waitingApproval());
        assertEquals(1, queries.statistics(ALL).saving());
    }

    /** 明确区分排队等待、实际执行和从未开始的取消任务。 */
    @Test
    void separatesExecutionTimeFromWaitingTime() {
        task("done", "a", "COMPLETED", "第一章", 10);
        task("cancelled", "b", "CANCELLED", "第二章", 11);
        task("running", "c", "RUNNING", "插画", 12);
        jdbc.update("UPDATE task SET started_at=15, finished_at=23 WHERE id='done'");
        jdbc.update("UPDATE task SET finished_at=17 WHERE id='cancelled'");
        jdbc.update("UPDATE task SET started_at=20 WHERE id='running'");
        var items = queries.list(ALL, 1, 20).items();
        assertEquals(5L, items.getLast().waitingDurationMs());
        assertEquals(8L, items.getLast().durationMs());
        assertNull(items.getLast().queueReason());
        assertNull(items.getLast().agentQueuePosition());
        assertEquals(6L, items.get(1).waitingDurationMs());
        assertNull(items.get(1).durationMs());
        assertEquals(8L, items.getFirst().waitingDurationMs());
        assertTrue(items.getFirst().durationMs() > 0);
    }

    /** 停用和归档后可复查，角色删除后在任务中心所有入口均不可见。 */
    @Test
    void returnsOwnedResultIncludingRepeatedInputButExcludesDeletedRoles() {
        String goal = "星".repeat(121);
        task("target", "a", "INTERRUPTED", goal, 10);
        task("unrelated", "a", "FAILED", "无关任务", 9);
        jdbc.update("UPDATE agent SET enabled=0 WHERE id='writer'");
        jdbc.update("UPDATE conversation SET archived_at=40 WHERE id='a'");
        jdbc.update("UPDATE task SET progress='第三章', started_at=12, finished_at=20 WHERE id='target'");
        jdbc.update("""
            INSERT INTO message(conversation_id,task_id,role,content,created_at) VALUES
            ('a','target','USER',?,10), ('a','target','ASSISTANT','部分结果',12),
            ('a','unrelated','USER','无关输入',12), ('a','unrelated','ASSISTANT','无关输出',12),
            ('a','target','USER','追加',12), ('a','target','USER',?,12)
            """, goal, goal);
        assertEquals(120, queries.list(ALL, 1, 20).items().getFirst().goal().length());
        var result = queries.result("writer", "target");
        assertEquals(goal, result.task().goal());
        assertEquals("第三章", result.task().progress());
        assertEquals("小说", result.conversationTitle());
        assertEquals(8L, result.durationMs());
        assertEquals(List.of("追加", goal), result.additionalInputs());
        assertEquals("部分结果", result.output());
        assertEquals(404, assertThrows(ApiException.class, () -> queries.result("designer", "target")).status());
        jdbc.update("UPDATE agent SET deleted_at=50 WHERE id='writer'");
        assertEquals(0, queries.list(ALL, 1, 20).total());
        assertEquals(new Statistics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), queries.statistics(ALL));
        assertEquals(404, assertThrows(ApiException.class, () -> queries.result("writer", "target")).status());
    }

    /** 在内存中核对 Spring 参数绑定、默认值、无效筛选和结果所需的请求头。 */
    @Test
    void bindsOptionalFiltersAndRejectsInvalidRequests() throws Exception {
        task("A", "a", "FAILED", "测试", 10);
        task("B", "b", "COMPLETED", "测试", 10);
        task("C", "c", "PENDING_REVIEW", "测试", 20);
        var mvc = MockMvcBuilders.standaloneSetup(new TaskQueryController(queries))
            .setControllerAdvice(new ApiErrors()).build();
        mvc.perform(get("/api/tasks")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3))
            .andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.pageSize").value(20));
        mvc.perform(get("/api/tasks").param("status", "FAILED", "COMPLETED"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
        mvc.perform(get("/api/tasks/statistics").param("status", "FAILED,PENDING_REVIEW"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.pendingReview").value(1));
        mvc.perform(get("/api/tasks").param("status", "UNKNOWN")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/tasks").param("page", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/tasks").param("pageSize", "101")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/tasks/statistics").param("startTime", "2").param("endTime", "2"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/tasks/A/result")).andExpect(status().isBadRequest());
    }

    /** 由会话确定测试任务归属。 */
    private void task(String id, String conversation, String status, String goal, long createdAt) {
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at)
            SELECT ?, agent_id, id, ?, ?, ? FROM conversation WHERE id=?
            """, id, status, goal, createdAt, conversation);
    }
}
