package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.sun.jna.Platform;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinioctlUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.agent.manage.skill.SkillValidator.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** 目录从卷根逐层验证。Windows 持有不共享删除的句柄直至操作结束，禁止目录被调包。 */
public final class SkillFiles implements AutoCloseable {
    private final ArrayDeque<WinNT.HANDLE> handles = new ArrayDeque<>();

    private static String identity(Path path, WinNT.HANDLE handle) throws IOException {
        if (Platform.isWindows()) {
            var id = new WinBase.FILE_ID_INFO();
            info(handle, WinBase.FileIdInfo, id);
            return HexFormat.of().formatHex(id.getPointer().getByteArray(0, id.size()));
        }
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        return attributes.fileKey() + ":" + attributes.creationTime();
    }

    private static void info(WinNT.HANDLE handle, int type, Structure value) throws IOException {
        if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, type, value.getPointer(),
            new WinDef.DWORD(value.size()))) {
            throw new IOException("无法核对文件身份");
        }
        value.read();
    }

    static void local(Path root) {
        if (!root.isAbsolute() || root.getParent() == null || !root.normalize().equals(root)
            || root.toString().replace('\\', '/').startsWith("//")) {
            throw badPath();
        }
        if (Platform.isWindows()) {
            int type = Kernel32.INSTANCE.GetDriveType(root.getRoot().toString());
            if (type != WinBase.DRIVE_FIXED && type != WinBase.DRIVE_REMOVABLE) {
                throw denied("非本机目录");
            }
        }
    }

    static boolean redirected(Path path) {
        return Platform.isWindows()
            ? (Kernel32.INSTANCE.GetFileAttributes(path.toString()) & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0
            : Files.isSymbolicLink(path);
    }

    WinNT.HANDLE pin(Path path, boolean directory) throws IOException {
        return pin(path, directory, false);
    }

    private WinNT.HANDLE open(Path path, boolean delete) throws IOException {
        WinNT.HANDLE handle = null;
        if (Platform.isWindows()) {
            // 仅查询属性的句柄不参与 Windows 文件共享检查。请求读取文件或列目录权限以真正阻止删除调包。
            int access = WinNT.FILE_READ_ATTRIBUTES | WinNT.FILE_READ_DATA | (delete ? WinNT.DELETE : 0);
            handle = Kernel32.INSTANCE.CreateFile(path.toString(), access,
                WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE, null, WinNT.OPEN_EXISTING,
                WinNT.FILE_FLAG_BACKUP_SEMANTICS | WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
            if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
                throw new IOException("无法锁定文件路径");
            }
            handles.push(handle);
        }
        return handle;
    }

    /** 入口可用目录别名。先读取重解析记录本身，确认是本地目标后再打开，不能先跟随到 UNC。 */
    Path realDirectory(Path path) throws IOException {
        if (!Platform.isWindows()) {
            return path.toRealPath();
        }
        for (int depth = 0; depth < 32; depth++) {
            local(path);
            Path part = path.getRoot();
            boolean alias = false;
            for (Path segment : path) {
                part = part.resolve(segment);
                if (Files.notExists(part, NOFOLLOW_LINKS)) {
                    throw new java.nio.file.NoSuchFileException("来源不存在");
                }
                var handle = open(part, false);
                if (redirected(part)) {
                    Path destination = destination(handle);
                    if (destination.getRoot() != null && !destination.isAbsolute()) {
                        throw badPath();
                    }
                    path = part.getParent().resolve(destination).resolve(part.relativize(path)).normalize();
                    alias = true;
                    break;
                }
            }
            if (!alias) {
                return path.toRealPath();
            }
        }
        throw denied("循环链接");
    }

    private static Path destination(WinNT.HANDLE handle) throws IOException {
        try (var buffer = new com.sun.jna.Memory(16384)) {
            var read = new com.sun.jna.ptr.IntByReference();
            // Winioctl 只定义功能号 42，DeviceIoControl 需要 WinioctlUtil 编码后的完整控制码。
            if (!Kernel32.INSTANCE.DeviceIoControl(handle, WinioctlUtil.FSCTL_GET_REPARSE_POINT,
                null, 0, buffer, (int) buffer.size(), read, null) || read.getValue() < 16) {
                throw new IOException("无法解析链接");
            }
            int start = switch (buffer.getInt(0)) {
                case WinNT.IO_REPARSE_TAG_MOUNT_POINT -> 16;
                case WinNT.IO_REPARSE_TAG_SYMLINK -> 20;
                default -> throw denied("特殊重解析点");
            };
            int offset = start + Short.toUnsignedInt(buffer.getShort(8));
            int size = Short.toUnsignedInt(buffer.getShort(10));
            if (size <= 0 || offset + size > read.getValue()) {
                throw denied("无效目录链接");
            }
            String path = new String(buffer.getByteArray(offset, size), java.nio.charset.StandardCharsets.UTF_16LE);
            if (path.startsWith("\\??\\")) {
                path = path.substring(4);
                if (!path.matches("(?i)^[a-z]:\\\\.*")) {
                    throw denied("非本机目录");
                }
            }
            if (path.replace('\\', '/').startsWith("//")) {
                throw denied("非本机目录");
            }
            return Path.of(path);
        }
    }

    private WinNT.HANDLE pin(Path path, boolean directory, boolean delete) throws IOException {
        var handle = open(path, delete);
        if (redirected(path) || !path.toRealPath().equals(path)
            || !(directory ? Files.isDirectory(path, NOFOLLOW_LINKS) : Files.isRegularFile(path, NOFOLLOW_LINKS))) {
            throw denied("链接或特殊文件");
        }
        if (!directory) {
            if (Platform.isWindows()) {
                var info = new WinBase.FILE_STANDARD_INFO();
                info(handle, WinBase.FileStandardInfo, info);
                if (info.NumberOfLinks != 1) {
                    throw denied("硬链接");
                }
            } else if (!Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS))) {
                throw denied("硬链接");
            }
        }
        return handle;
    }

    String directory(Path path, boolean create) throws IOException {
        return directory(path, create, false);
    }

    private String directory(Path path, boolean create, boolean delete) throws IOException {
        local(path);
        var current = path.getRoot();
        WinNT.HANDLE last = null;
        for (Path segment : path) {
            current = current.resolve(segment);
            if (create && Files.notExists(current, NOFOLLOW_LINKS)) {
                Files.createDirectory(current);
            }
            last = pin(current, true, delete && current.equals(path));
        }
        return identity(path, last);
    }

    public static String directoryKey(Path dir) throws IOException {
        try (var guard = new SkillFiles()) {
            return guard.directory(dir, false);
        }
    }

    public static void directories(Path dir) throws IOException {
        try (var guard = new SkillFiles()) {
            guard.directory(dir, true);
        }
    }

    public static byte[] read(Path root, String relative) throws IOException {
        path(relative);
        Path target = root.resolve(relative);
        try (var guard = new SkillFiles()) {
            guard.directory(target.getParent(), false);
            return guard.bytes(target, MAX_BYTES);
        }
    }

    private byte[] bytes(Path file, int remaining) throws IOException {
        pin(file, false);
        return pinnedBytes(file, remaining);
    }

    private byte[] pinnedBytes(Path file, int remaining) throws IOException {
        try (var stream = Files.newInputStream(file, READ, NOFOLLOW_LINKS)) {
            long size = Files.size(file);
            limit("技能字节数", MAX_BYTES - remaining + size, MAX_BYTES);
            byte[] bytes = stream.readNBytes((int) size + 1);
            if (bytes.length != size) {
                throw changed();
            }
            return bytes;
        }
    }

    static ApiException changed() {
        return new ApiException(409, "SKILL_SOURCE_CHANGED", "来源身份或内容已变化，请重新预览");
    }

    /** 读入一个有界整包，任一文件失败则整项失败，不导入部分内容。 */
    Bundle load(Path root, String key) throws IOException {
        String actual = directory(root, false);
        if (key != null && !actual.equals(key)) {
            throw changed();
        }
        if (Files.notExists(root.resolve(ENTRY), NOFOLLOW_LINKS)) {
            // 父目录扫描只探测直接子项的入口，禁止遍历没有入口的普通子树。
            throw invalid(ENTRY, "根目录必须包含入口");
        }
        var files = new TreeMap<String, byte[]>();
        walk(root, files);
        return validate(files);
    }

    private void walk(Path root, Map<String, byte[]> files) throws IOException {
        var pending = new ArrayDeque<Path>();
        pending.add(root);
        int total = 0;
        while (!pending.isEmpty()) {
            Path dir = pending.remove();
            try (var children = Files.newDirectoryStream(dir)) {
                for (Path child : children) {
                    String name = root.relativize(child).toString().replace('\\', '/');
                    path(name);
                    if (redirected(child)) {
                        throw denied(name);
                    }
                    if (Files.isDirectory(child, NOFOLLOW_LINKS)) {
                        pin(child, true);
                        pending.add(child);
                    } else {
                        limit("文件数", files.size() + 1L, MAX_FILES);
                        byte[] bytes = bytes(child, MAX_BYTES - total);
                        total += bytes.length;
                        files.put(name, bytes);
                    }
                }
            }
        }
    }

    /** 新版存入服务端随机目录。可见版本仅由 SQLite 指针决定，读取前重验整包。 */
    static void publish(Path target, String expectedKey, Bundle bundle) throws IOException {
        try (var guard = new SkillFiles()) {
            if (!guard.directory(target, false).equals(expectedKey)) {
                throw changed();
            }
            for (var item : bundle.bytes().entrySet()) {
                Path path = target.resolve(item.getKey());
                try (var parent = new SkillFiles()) {
                    parent.directory(path.getParent(), true);
                    create(path, item.getValue());
                }
            }
            if (!guard.load(target, expectedKey).digest().equals(bundle.digest())) {
                throw new IOException("托管版本核验失败");
            }
        }
    }

    static void create(Path file, byte[] content) throws IOException {
        try (FileChannel channel = FileChannel.open(file, CREATE_NEW, WRITE, NOFOLLOW_LINKS)) {
            write(channel, content);
        }
    }

    private static void write(FileChannel channel, byte[] content) throws IOException {
        ByteBuffer value = ByteBuffer.wrap(content);
        channel.position(0);
        while (value.hasRemaining()) {
            channel.write(value);
        }
        channel.truncate(content.length);
        channel.force(true);
    }

    /** 回写前重读同一已锁定句柄的旧字节，缺失、外部修改和并发改写均不覆盖。 */
    static void replace(Path root, String name, byte[] before, byte[] after) throws IOException {
        path(name);
        Path target = root.resolve(name);
        try (var guard = new SkillFiles()) {
            guard.directory(target.getParent(), before == null);
            if (before == null) {
                create(target, after);
                return;
            }
            guard.pin(target, false, after == null);
            try (var file = FileChannel.open(target, READ, WRITE, NOFOLLOW_LINKS); var lock = file.tryLock()) {
                if (lock == null || file.size() != before.length) {
                    throw changed();
                }
                var data = ByteBuffer.allocate(before.length);
                while (data.hasRemaining() && file.read(data) >= 0) {
                    // 大附件可能需要分段读取，必须核对完整前镜像。
                }
                if (data.hasRemaining() || !java.util.Arrays.equals(before, data.array())) {
                    throw changed();
                }
                if (after != null) {
                    try {
                        write(file, after);
                    } catch (IOException error) {
                        try {
                            write(file, before);
                        } catch (IOException rollback) {
                            error.addSuppressed(rollback);
                        }
                        throw error;
                    }
                    return;
                }
            }
            guard.deletePinned(target);
        }
    }

    /** 先为整批对象持有可删除句柄，再按同一批路径和摘要核验，避免中途才发现锁占用。 */
    public static void eraseVersion(Path dir, String expectedKey, String sha256) throws IOException {
        if (sha256 == null) {
            throw changed();
        }
        eraseChecked(dir, expectedKey, sha256, Set.of(), Set.of());
    }

    /** 执行目录可已部分缺失；任何额外文件、目录或重定向都会中止本次清理。 */
    public static void eraseChecked(Path dir, String expectedKey, Set<String> files, Set<String> folders) throws IOException {
        eraseChecked(dir, expectedKey, null, files, folders);
    }

    private static void eraseChecked(Path dir, String expectedKey, String digest,
                                     Set<String> files, Set<String> folders) throws IOException {
        try (var guard = new SkillFiles()) {
            if (!guard.directory(dir, false, true).equals(expectedKey)) {
                throw changed();
            }
            var locked = new ArrayDeque<Path>();
            var pending = new ArrayDeque<Path>();
            var contents = new TreeMap<String, byte[]>();
            int total = 0;
            locked.push(dir);
            pending.add(dir);
            while (!pending.isEmpty()) {
                Path current = pending.remove();
                try (var stream = Files.newDirectoryStream(current)) {
                    boolean empty = true;
                    for (Path child : stream) {
                        empty = false;
                        String name = dir.relativize(child).toString().replace('\\', '/');
                        boolean nested = Files.isDirectory(child, NOFOLLOW_LINKS);
                        if (digest == null && !(nested ? folders : files).contains(name)) {
                            throw changed();
                        }
                        guard.pin(child, nested, true);
                        locked.push(child);
                        if (nested) {
                            pending.add(child);
                        } else if (digest != null) {
                            limit("文件数", contents.size() + 1L, MAX_FILES);
                            byte[] data = guard.pinnedBytes(child, MAX_BYTES - total);
                            total += data.length;
                            contents.put(name, data);
                        }
                    }
                    // 托管版本仅根据文件清单建目录，空目录不是已确认的对象。
                    if (empty && digest != null) {
                        throw changed();
                    }
                }
            }
            if (digest != null && !digest.equals(validate(contents).digest())) {
                throw changed();
            }
            // 只按已锁定顺序逆序释放，绝不重新枚举并删除刚刚出现的新条目。
            while (!locked.isEmpty()) {
                guard.deletePinned(locked.pop());
            }
        }
    }

    public static void removeEmpty(Path dir) throws IOException {
        if (Files.notExists(dir, NOFOLLOW_LINKS)) {
            return;
        }
        try (var guard = new SkillFiles()) {
            guard.directory(dir, false, true);
            try (var children = Files.newDirectoryStream(dir)) {
                if (children.iterator().hasNext()) {
                    throw changed();
                }
            }
            guard.deletePinned(dir);
        }
    }

    /** 仅用于本次创建的临时工作区。遇到未知链接即停止，不跟随或递归清除外部对象。 */
    public static void erase(Path dir, String expectedKey) throws IOException {
        try (var guard = new SkillFiles()) {
            if (!guard.directory(dir, false, true).equals(expectedKey)) {
                throw changed();
            }
            guard.empty(dir);
            guard.deletePinned(dir);
        }
    }

    private void empty(Path dir) throws IOException {
        try (var children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                boolean nested = Files.isDirectory(child, NOFOLLOW_LINKS);
                pin(child, nested, true);
                if (nested) {
                    empty(child);
                }
                deletePinned(child);
            }
        }
    }

    /** 直接标记已核验的对象，避免关闭句柄之后按路径删除新文件。 */
    private void deletePinned(Path path) throws IOException {
        if (!Platform.isWindows()) {
            Files.delete(path);
            return;
        }
        var value = new WinBase.FILE_DISPOSITION_INFO(true);
        value.write();
        if (!Kernel32.INSTANCE.SetFileInformationByHandle(handles.peek(), WinBase.FileDispositionInfo,
                value.getPointer(), new WinDef.DWORD(value.size()))) {
            throw new IOException("受管对象未能清除");
        }
        release();
    }

    private void release() {
        if (!handles.isEmpty()) {
            Kernel32.INSTANCE.CloseHandle(handles.pop());
        }
    }

    @Override
    public void close() {
        while (!handles.isEmpty()) {
            release();
        }
    }
}
