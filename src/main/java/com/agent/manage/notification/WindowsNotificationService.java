package com.agent.manage.notification;

import com.agent.manage.common.SafeLog;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.Guid.GUID;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HICON;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.win32.StdCallLibrary;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** 仅在站内消息提交后异步尝试一次。所有窗口操作使用同一个原生线程，兼容无 AWT 的后端。 */
@Component
public class WindowsNotificationService {
    private static final Logger LOG = LoggerFactory.getLogger(WindowsNotificationService.class);
    private static final int NIM_ADD = 0;
    private static final int NIM_MODIFY = 1;
    private static final int NIM_DELETE = 2;
    private static final int NIM_SETVERSION = 4;
    private static final int NIF_ICON = 2;
    private static final int NIF_TIP = 4;
    private static final int NIF_INFO = 16;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("desktop-notification").daemon(true).factory());
    private final JdbcTemplate jdbc;
    private Icon icon;
    private ScheduledFuture<?> removal;

    public WindowsNotificationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 调用方只传消息 ID。在后台线程重新检查角色可见性，避免对已删除的角色发送提醒。 */
    void submit(String id) {
        worker.execute(() -> deliver(id));
    }

    private void deliver(String id) {
        try {
            var pending = jdbc.query("""
                SELECT title, content FROM notification WHERE id=? AND desktop_status='PENDING'
                AND (agent_id IS NULL OR agent_id IN (SELECT id FROM agent WHERE deleted_at IS NULL))
                AND (rule_id IS NULL OR rule_id IN (SELECT id FROM monitor_rule WHERE deleted_at IS NULL))
                AND (type<>'ADVICE_READY' OR EXISTS (
                    SELECT 1 FROM monitor_advice d JOIN monitor_rule r ON r.id=d.rule_id
                    JOIN monitor_state s ON s.rule_id=r.id
                    WHERE d.id=notification.advice_id AND d.status='VALID' AND r.status='ENABLED'
                    AND s.current_event_id=d.event_id AND s.valid_until>? AND (r.stop_at IS NULL OR r.stop_at>?)
                ))
                """, (row, index) -> new String[]{row.getString("title"), row.getString("content")}, id,
                System.currentTimeMillis(), System.currentTimeMillis());
            if (pending.isEmpty()) {
                jdbc.update("UPDATE notification SET desktop_status='DISABLED' WHERE id=? AND desktop_status='PENDING'", id);
                return;
            }
            String status;
            try {
                status = show(pending.getFirst()[0], pending.getFirst()[1]);
            } catch (RuntimeException | LinkageError ex) {
                SafeLog.error(LOG, "桌面通知调用异常 notificationId=" + id, ex);
                status = "FAILED";
            }
            jdbc.update("UPDATE notification SET desktop_status=? WHERE id=? AND desktop_status='PENDING'", status, id);
            LOG.info("桌面通知提交结果 notificationId={} status={}", id, status);
        } catch (RuntimeException ex) {
            // 系统调用有可能已成功。保留未确认记录，重启时不能盲目再次投递。
            SafeLog.error(LOG, "桌面通知处理异常 notificationId=" + id, ex);
        }
    }

    /** Windows 接收通知仅表示提交成功，不代表系统已展示或用户已读。 */
    String show(String title, String content) {
        if (!Platform.isWindows() || User32.INSTANCE.FindWindow("Shell_TrayWnd", null) == null) {
            return "UNAVAILABLE";
        }
        if (icon == null) {
            Icon data = new Icon();
            data.cbSize = data.size();
            data.id = 1;
            data.icon = Icons.INSTANCE.LoadIconW(null, Pointer.createConstant(WinUser.IDI_APPLICATION));
            data.flags = NIF_ICON | NIF_TIP;
            data.tip = buffer("个人多智能体管理平台", 128);
            // HWND_MESSAGE 必须按指针宽度保留 -3 的符号。JNA 的 int 常量在 64 位下会补零。
            HWND messageParent = new HWND(Pointer.createConstant(-3L));
            data.window = User32.INSTANCE.CreateWindowEx(0, "STATIC", "AiAgentManage", 0, 0, 0, 0, 0,
                messageParent, null, null, null);
            if (data.window == null) {
                LOG.warn("无法创建 Windows 通知窗口 win32Error={}", Native.getLastError());
                return "UNAVAILABLE";
            }
            icon = data;
            data.version = 4;
            if (!Shell.INSTANCE.Shell_NotifyIconW(NIM_ADD, data)
                || !Shell.INSTANCE.Shell_NotifyIconW(NIM_SETVERSION, data)) {
                LOG.warn("无法注册 Windows 通知图标 win32Error={}", Native.getLastError());
                removeIcon();
                return "UNAVAILABLE";
            }
        }
        icon.flags = NIF_INFO;
        icon.info = buffer(content, 256);
        icon.title = buffer(title, 64);
        icon.infoFlags = 0x81; // NIIF_INFO | NIIF_RESPECT_QUIET_TIME，尊重系统免打扰设置。
        if (!Shell.INSTANCE.Shell_NotifyIconW(NIM_MODIFY, icon)) {
            removeIcon();
            return "FAILED";
        }
        if (removal != null) {
            removal.cancel(false);
        }
        removal = worker.schedule(this::removeIcon, 30, TimeUnit.SECONDS);
        return "SUBMITTED";
    }

    /** 保留末尾的 UTF-16 空字符。通知文字由后端固定模板提供。 */
    private static char[] buffer(String text, int size) {
        char[] chars = new char[size];
        text.getChars(0, Math.min(size - 1, text.length()), chars, 0);
        return chars;
    }

    private void removeIcon() {
        if (icon != null) {
            try {
                Shell.INSTANCE.Shell_NotifyIconW(NIM_DELETE, icon);
            } finally {
                User32.INSTANCE.DestroyWindow(icon.window);
                icon = null;
            }
        }
    }

    @PreDestroy
    void stop() {
        worker.execute(() -> {
            // 此前入队的投递可能仍在注册延迟清理，须在最后一次投递之后关闭调度器。
            try {
                if (removal != null) {
                    removal.cancel(false);
                }
                removeIcon();
            } finally {
                worker.shutdown();
            }
        });
        try {
            if (!worker.awaitTermination(3, TimeUnit.SECONDS)) {
                worker.shutdownNow();
            }
        } catch (InterruptedException ex) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private interface Shell extends StdCallLibrary {
        Shell INSTANCE = Native.load("shell32", Shell.class);

        boolean Shell_NotifyIconW(int action, Icon data);
    }

    private interface Icons extends StdCallLibrary {
        Icons INSTANCE = Native.load("user32", Icons.class);

        HICON LoadIconW(Pointer module, Pointer name);
    }

    /** 对应 Windows SDK NOTIFYICONDATAW 的原生字段顺序。 */
    @Structure.FieldOrder({"cbSize", "window", "id", "flags", "callback", "icon", "tip", "state", "stateMask",
        "info", "version", "title", "infoFlags", "guid", "balloonIcon"})
    public static class Icon extends Structure {
        public int cbSize;
        public HWND window;
        public int id;
        public int flags;
        public int callback;
        public HICON icon;
        public char[] tip = new char[128];
        public int state;
        public int stateMask;
        public char[] info = new char[256];
        public int version;
        public char[] title = new char[64];
        public int infoFlags;
        public GUID guid = new GUID();
        public HICON balloonIcon;
    }
}
