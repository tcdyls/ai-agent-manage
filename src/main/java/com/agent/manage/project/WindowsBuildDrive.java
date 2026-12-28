package com.agent.manage.project;

import com.sun.jna.Native;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 只给受控副本提供临时路径，不放开构建进程对上层目录的枚举权限。 */
final class WindowsBuildDrive implements AutoCloseable {
    private interface Drives extends StdCallLibrary {
        int GetLogicalDrives();
        int QueryDosDeviceW(WString drive, char[] result, int size);
        boolean DefineDosDeviceW(int flags, WString drive, WString target);
    }

    private static final Drives API = Native.load("kernel32", Drives.class);
    private static final int NO_BROADCAST = 8;
    private static final int REMOVE_EXACT = 6;
    private final WString drive;
    private final WString target;

    private WindowsBuildDrive(String letter, Path path) {
        this.drive = new WString(letter);
        this.target = new WString(path.toString());
    }

    /** 使用当前非系统登录会话的空闲盘符，只映射新建的构建根，不替换已有映射。 */
    static synchronized WindowsBuildDrive open(Path root) throws IOException {
        String user = new com.sun.security.auth.module.NTSystem().getUserSID();
        if (user == null || "S-1-5-18".equals(user)) {
            throw new IOException("不能在 LocalSystem 下创建临时构建路径");
        }
        int used = API.GetLogicalDrives();
        if (used != 0) {
            for (char letter = 'Z'; letter >= 'E'; letter--) {
                if ((used & 1 << (letter - 'A')) != 0) {
                    continue;
                }
                var alias = new WindowsBuildDrive(letter + ":", root);
                if (API.QueryDosDeviceW(alias.drive, new char[2048], 2048) != 0 || Native.getLastError() != 2) {
                    continue;
                }
                if (!API.DefineDosDeviceW(NO_BROADCAST, alias.drive, alias.target)) {
                    throw new IOException("无法建立临时构建路径");
                }
                boolean verified = false;
                try {
                    verified = Files.isSameFile(root, alias.root());
                    if (verified) {
                        return alias;
                    }
                } finally {
                    if (!verified) {
                        alias.close();
                    }
                }
                throw new IOException("无法确认构建路径指向副本");
            }
        }
        throw new IOException("没有可供构建使用的临时路径");
    }

    Path root() {
        return Path.of(drive + "\\");
    }

    @Override
    public void close() throws IOException {
        // 不能按盘符盲删。即使另一个进程在上方叠加映射，也只能精确删除本次目标。
        if (!API.DefineDosDeviceW(NO_BROADCAST | REMOVE_EXACT, drive, target)) {
            throw new IOException("无法清理本次临时构建路径");
        }
        char[] values = new char[32768];
        int size = API.QueryDosDeviceW(drive, values, values.length);
        if (size == 0 && Native.getLastError() != 2) {
            throw new IOException("无法确认临时构建路径已移除");
        }
        for (String entry : new String(values, 0, size).split("\0")) {
            if (entry.equalsIgnoreCase("\\??\\" + target)) {
                throw new IOException("临时构建路径仍存在");
            }
        }
    }
}
