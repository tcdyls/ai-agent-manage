package com.agent.manage.project;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Ole32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.platform.win32.WinNT.HANDLEByReference;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 每次执行使用一次性低权限 AppContainer SID。没有网络能力或管理员授权，不能回落到普通进程。 */
public final class WindowsSandbox implements AutoCloseable {
    private static final Kernel32 KERNEL = Kernel32.INSTANCE;
    private static final NativeProcess PROCESS = Native.load("kernel32", NativeProcess.class);
    private static final Tokens TOKENS = Native.load("advapi32", Tokens.class);
    private static final int SUSPENDED_NO_WINDOW_EXTENDED_UNICODE = 0x08080404;
    private static final int SUSPENDED_DETACHED_EXTENDED_UNICODE = 0x0008040c;
    private final Deque<HANDLE> handles = new ArrayDeque<>();
    private final Pointer sid;
    private final boolean script;
    private final Container container = Native.load("userenv", Container.class);
    private final WString name = new WString("AgentManage.Build." + UUID.randomUUID());

    /** Windows x64 进程属性列表和 Job Object 扩展接口，使用系统 SDK 的 SIZE_T 布局。 */
    interface NativeProcess extends StdCallLibrary {
        boolean InitializeProcThreadAttributeList(Pointer list, int count, int flags, Pointer bytes);
        boolean UpdateProcThreadAttribute(Pointer list, int flags, long key, Pointer value, long size,
                                          Pointer previous, Pointer returned);
        void DeleteProcThreadAttributeList(Pointer list);
        HANDLE CreateJobObjectW(Pointer attributes, Pointer name);
        boolean SetInformationJobObject(HANDLE job, int type, Pointer info, int size);
        boolean QueryInformationJobObject(HANDLE job, int type, Pointer info, int size, Pointer returned);
        boolean AssignProcessToJobObject(HANDLE job, HANDLE process);
        boolean TerminateJobObject(HANDLE job, int exit);
        boolean GetProcessMitigationPolicy(HANDLE process, int policy, Pointer flags, long size);
        boolean CreateProcessW(WString app, char[] cmd, Pointer processAttributes, Pointer threadAttributes,
                               boolean inherit, int flags, Pointer env, WString cwd, Pointer startup,
                               WinBase.PROCESS_INFORMATION result);
        int ResumeThread(HANDLE thread);
        boolean PeekNamedPipe(HANDLE pipe, Pointer memory, int size, Pointer read, IntByReference remaining, Pointer left);
    }

    interface Tokens extends StdCallLibrary {
        boolean GetTokenInformation(HANDLE token, int type, Pointer value, int length, IntByReference size);
        Pointer FreeSid(Pointer sid);
        boolean ConvertStringSecurityDescriptorToSecurityDescriptorW(WString value, int version,
                                                                      PointerByReference descriptor, Pointer length);
        boolean AccessCheck(Pointer descriptor, HANDLE client, int access, Pointer mapping, Pointer privileges,
                            IntByReference length, IntByReference granted, IntByReference allowed);
        int GetNamedSecurityInfoW(WString path, int type, int info, Pointer owner, Pointer group,
                                  PointerByReference acl, Pointer audit, PointerByReference descriptor);
        int SetEntriesInAclW(int count, Pointer entries, Pointer previous, PointerByReference acl);
        int SetNamedSecurityInfoW(WString path, int type, int info, Pointer owner, Pointer group,
                                  Pointer acl, Pointer audit);
    }

    interface Container extends StdCallLibrary {
        int CreateAppContainerProfile(WString name, WString displayName, WString description,
                                      Pointer capabilities, int count, PointerByReference sid);
        int DeleteAppContainerProfile(WString name);
        int GetAppContainerFolderPath(WString sid, PointerByReference path);
    }

    WindowsSandbox() throws IOException {
        this(false);
    }

    /** 一次性 SID 仅用于本次只读副本和输出目录。 */
    public static WindowsSandbox forScript() throws IOException {
        return new WindowsSandbox(true);
    }

    private WindowsSandbox(boolean script) throws IOException {
        this.script = script;
        if (Native.POINTER_SIZE != 8) {
            throw new IOException("Windows 沙箱需要 64 位运行时");
        }
        var result = new PointerByReference();
        int hr = container.CreateAppContainerProfile(name, name, name, null, 0, result);
        if (hr != 0 || result.getValue() == null) {
            throw new IOException("无法取得隔离进程身份 HRESULT=" + hr);
        }
        sid = result.getValue();
        if (script) {
            try {
                restrictProfile();
            } catch (IOException | RuntimeException | LinkageError failure) {
                try {
                    close();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }
    }

    /** Windows 启动时要求已登记的配置文件。收紧本次空配置目录，避免它成为额外可写区。 */
    private void restrictProfile() throws IOException {
        var path = new PointerByReference();
        String packageId = Advapi32Util.convertSidToStringSid(new WinNT.PSID(sid));
        check(container.GetAppContainerFolderPath(new WString(packageId), path) == 0, "profile");
        try {
            Path folder = Path.of(path.getValue().getWideString(0));
            Path root = folder.getParent();
            if (!folder.getFileName().toString().equalsIgnoreCase("AC")
                || !root.getFileName().toString().equalsIgnoreCase(name.toString()) || !root.toRealPath().equals(root)) {
                throw new IOException("无法确认本次隔离身份的配置目录");
            }
            try (var files = Files.walk(root)) {
                var iterator = files.iterator();
                while (iterator.hasNext()) {
                    grantScriptDirectory(iterator.next(), false, false);
                }
            }
        } finally {
            Ole32.INSTANCE.CoTaskMemFree(path.getValue());
        }
    }

    private Pointer descriptor(String sddl) throws IOException {
        var result = new PointerByReference();
        check(TOKENS.ConvertStringSecurityDescriptorToSecurityDescriptorW(new WString(sddl), 1, result, null),
            "security descriptor");
        return result.getValue();
    }

    /** 脚本暂存区不继承父级 ACL。数据目录仅可读，运行时才允许映射可执行文件。 */
    public void grantScriptDirectory(Path dir, boolean output, boolean runtime) throws IOException {
        if (!script || output && runtime || !dir.isAbsolute() || !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !dir.toRealPath().equals(dir)) {
            throw new IOException("无效的脚本运行目录");
        }
        String user = new com.sun.security.auth.module.NTSystem().getUserSID();
        String containerId = Advapi32Util.convertSidToStringSid(new WinNT.PSID(sid));
        // 输出目录本身不能被改名、移除或建立子目录。文件继承读写权限，不继承执行权。
        String access = output
            ? "(A;;0x1200ab;;;" + containerId + ")(A;OIIO;0x13019f;;;" + containerId + ")"
            : "(A;CI;0x1200a9;;;" + containerId + ")(A;OIIO;" + (runtime ? "0x1200a9" : "0x120089")
                + ";;;" + containerId + ")";
        Pointer dacl = descriptor("D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;" + user + ")" + access);
        try {
            check(Advapi32.INSTANCE.SetFileSecurity(dir.toString(), 0x80000004, dacl), "private directory");
        } finally {
            KERNEL.LocalFree(dacl);
        }
    }

    /** 只给新建的受控目录授权。必须先设置 ACL 再复制文件，绝不遍历项目设置权限。 */
    void grant(Path dir, boolean writable) throws IOException {
        if (!dir.toAbsolutePath().equals(dir.toRealPath())) {
            throw new IOException("沙箱目录不能重定向");
        }
        var path = new WString(dir.toString());
        var descriptor = new PointerByReference();
        var previous = new PointerByReference();
        var acl = new PointerByReference();
        // 只在继承的 DACL 上追加本次容器 SID，保持原有权限。EXPLICIT_ACCESS_W 使用 64 位布局。
        access(TOKENS.GetNamedSecurityInfoW(path, 1, 4, null, null, previous, null, descriptor));
        try (Memory entry = new Memory(48)) {
            if (previous.getValue() == null) {
                throw new IOException("临时目录没有可验证的访问控制列表");
            }
            entry.clear();
            entry.setInt(0, writable ? 0x1301BF : 0x1200A9); // Modify / Read and Execute
            entry.setInt(4, 1); // GRANT_ACCESS
            entry.setInt(8, 3); // OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE
            entry.setPointer(40, sid); // TRUSTEE_IS_SID
            access(TOKENS.SetEntriesInAclW(1, entry, previous.getValue(), acl));
            access(TOKENS.SetNamedSecurityInfoW(path, 1, 4, null, null, acl.getValue(), null));
        } finally {
            if (acl.getValue() != null) {
                KERNEL.LocalFree(acl.getValue());
            }
            KERNEL.LocalFree(descriptor.getValue());
        }
    }

    private static void access(int error) throws IOException {
        if (error != 0) {
            throw new IOException("无法授予临时构建目录访问权限 Win32=" + error);
        }
    }

    public record Exit(int code, boolean timedOut, boolean cancelled) {
    }

    /** 子进程在挂起状态下核对令牌并加入作业，任何检查失败都不得启动第一条用户指令。 */
    public Exit execute(Path cwd, List<String> argv, Map<String, String> env, Duration timeout,
                 BooleanSupplier cancelled, Consumer<byte[]> output) throws IOException {
        HANDLE job = own(PROCESS.CreateJobObjectW(null, null));
        try (Memory limits = new Memory(144)) {
            // JOBOBJECT_EXTENDED_LIMIT_INFORMATION，最后一个 Job 句柄关闭后结束整个进程树。
            limits.clear();
            limits.setInt(16, 0x2000 | 0x8 | (script ? 0x200 : 0));
            limits.setInt(40, script ? 1 : 48);
            if (script) {
                limits.setLong(120, 512L * 1024 * 1024); // JobMemoryLimit
            }
            check(PROCESS.SetInformationJobObject(job, 9, limits, (int) limits.size()), "job limits");
        }
        var pipe = new WinBase.SECURITY_ATTRIBUTES();
        pipe.bInheritHandle = true;
        var read = new HANDLEByReference();
        var write = new HANDLEByReference();
        check(KERNEL.CreatePipe(read, write, pipe, 0), "output");
        HANDLE stdout = own(write.getValue());
        HANDLE capture = own(read.getValue());
        check(KERNEL.SetHandleInformation(capture, 1, 0), "inheritance");
        check(KERNEL.CreatePipe(read, write, pipe, 0), "input");
        HANDLE stdin = own(read.getValue());
        KERNEL.CloseHandle(write.getValue());
        WinBase.PROCESS_INFORMATION process = launch(cwd, argv, env, stdin, stdout);
        boolean assigned = false;
        try {
            check(PROCESS.AssignProcessToJobObject(job, process.hProcess), "job membership");
            assigned = true;
            verifyToken(process.hProcess, cwd, argv);
            if (cancelled.getAsBoolean()) {
                return new Exit(-1, false, true);
            }
            check(PROCESS.ResumeThread(process.hThread) != -1, "resume");
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                drain(capture, output);
                int wait = KERNEL.WaitForSingleObject(process.hProcess, 25);
                if (wait == 0) {
                    var code = new IntByReference();
                    check(KERNEL.GetExitCodeProcess(process.hProcess, code), "exit");
                    drain(capture, output);
                    return new Exit(code.getValue(), false, false);
                }
                check(wait == 258, "wait");
                boolean stop = cancelled.getAsBoolean();
                if (stop || System.nanoTime() >= deadline) {
                    return new Exit(-1, !stop, stop);
                }
            }
        } finally {
            if (assigned) {
                check(PROCESS.TerminateJobObject(job, 1), "job termination");
                awaitEmpty(job);
            } else {
                check(KERNEL.TerminateProcess(process.hProcess, 1), "process termination");
            }
            check(KERNEL.WaitForSingleObject(process.hProcess, 5000) == 0, "process stopped");
        }
    }

    /** 根进程退出时插件或测试进程可能仍在运行，等待整个 Job 归零后才释放沙箱资源。 */
    private static void awaitEmpty(HANDLE job) throws IOException {
        try (Memory stats = new Memory(48)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                check(PROCESS.QueryInformationJobObject(job, 1, stats, 48, null), "job accounting");
                if (stats.getInt(40) == 0) {
                    return;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            } while (System.nanoTime() < deadline);
            throw new IOException("无法确认隔离进程树已全部退出");
        }
    }

    private void verifyToken(HANDLE process, Path cwd, List<String> argv) throws IOException {
        var tokenOut = new HANDLEByReference();
        check(Advapi32.INSTANCE.OpenProcessToken(process, WinNT.TOKEN_QUERY | (script ? WinNT.TOKEN_DUPLICATE : 0),
            tokenOut), "token");
        HANDLE token = own(tokenOut.getValue());
        try (Memory data = new Memory(64)) {
            var size = new IntByReference();
            check(TOKENS.GetTokenInformation(token, 29, data, 64, size) && data.getInt(0) == 1, "AppContainer");
            check(TOKENS.GetTokenInformation(token, 30, data, 64, size) && data.getInt(0) == 0, "capabilities");
            check(TOKENS.GetTokenInformation(token, 31, data, 64, size)
                && data.getPointer(0) != null
                && Advapi32Util.convertSidToStringSid(new WinNT.PSID(data.getPointer(0)))
                    .equals(Advapi32Util.convertSidToStringSid(new WinNT.PSID(sid))), "container identity");
            if (script) {
                var duplicate = new HANDLEByReference();
                check(Advapi32.INSTANCE.DuplicateToken(token, 2, duplicate), "access token");
                HANDLE client = own(duplicate.getValue());
                // 直接用挂起进程的令牌验证 LPAC 的访问语义，避免依赖部分版本不可用的令牌查询项。
                check(allows(client, Advapi32Util.convertSidToStringSid(new WinNT.PSID(sid)))
                        && !allows(client, "S-1-15-2-1"), "LPAC");
                check(PROCESS.GetProcessMitigationPolicy(process, 13, data, 4)
                    && (data.getInt(0) & 1) != 0, "child process policy");
                verifyScriptAccess(client, cwd, argv);
            }
        }
    }

    /** 用将要运行脚本的令牌核实实际 ACL。文件系统不支持权限继承、额外授予写权时均拒绝启动。 */
    private static void verifyScriptAccess(HANDLE client, Path cwd, List<String> argv) throws IOException {
        Path work = cwd.getParent();
        Path entry = argv.stream().filter(arg -> arg.startsWith("../skill/")).findFirst()
            .map(arg -> cwd.resolve(arg).normalize()).orElseThrow(() -> new IOException("缺少受控脚本入口"));
        if (!entry.startsWith(work.resolve("skill")) || rights(client, work.getParent()) != 0
            || rights(client, cwd) != 0x1200ab || rights(client, entry) != 0x120089
            || rights(client, Path.of(argv.getFirst())) != 0x1200a9) {
            throw new IOException("无法确认脚本执行边界");
        }
        for (Path readOnly : List.of(work, work.resolve("runtime"), work.resolve("skill"), work.resolve("inputs"))) {
            if (rights(client, readOnly) != 0x1200a9) {
                throw new IOException("无法确认只读目录权限");
            }
        }
    }

    private static int rights(HANDLE client, Path file) throws IOException {
        var descriptor = new PointerByReference();
        access(TOKENS.GetNamedSecurityInfoW(new WString(file.toString()), 1, 7, null, null, null, null, descriptor));
        try (Memory mapping = new Memory(16); Memory privileges = new Memory(1024)) {
            // GENERIC_MAPPING 按 FILE_GENERIC_READ、WRITE、EXECUTE、ALL_ACCESS 顺序映射。
            mapping.setInt(0, 0x120089);
            mapping.setInt(4, 0x120116);
            mapping.setInt(8, 0x1200a0);
            mapping.setInt(12, 0x1f01ff);
            var granted = new IntByReference();
            var allowed = new IntByReference();
            check(TOKENS.AccessCheck(descriptor.getValue(), client, 0x02000000, mapping, privileges,
                new IntByReference(1024), granted, allowed), "file access check");
            return allowed.getValue() == 0 ? 0 : granted.getValue();
        } finally {
            KERNEL.LocalFree(descriptor.getValue());
        }
    }

    private boolean allows(HANDLE client, String packageId) throws IOException {
        Pointer acl = descriptor("O:SYG:SYD:(A;;0x1;;;WD)(A;;0x1;;;" + packageId + ")");
        try (Memory mapping = new Memory(16); Memory privileges = new Memory(1024)) {
            mapping.clear();
            var granted = new IntByReference();
            var allowed = new IntByReference();
            check(TOKENS.AccessCheck(acl, client, 1, mapping, privileges, new IntByReference(1024), granted, allowed),
                "access check");
            return allowed.getValue() != 0 && granted.getValue() == 1;
        } finally {
            KERNEL.LocalFree(acl);
        }
    }

    /** 只继承标准输入输出，显式设置空能力列表，不授予网络能力。 */
    private WinBase.PROCESS_INFORMATION launch(Path cwd, List<String> argv, Map<String, String> env,
                                               HANDLE stdin, HANDLE stdout) throws IOException {
        var info = new WinBase.STARTUPINFO();
        info.cb = new DWORD(info.size() + 8);
        info.dwFlags = 0x100;
        info.hStdInput = stdin;
        info.hStdOutput = stdout;
        info.hStdError = stdout;
        info.write();
        var process = new WinBase.PROCESS_INFORMATION();
        String cmd = argv.stream().map(WindowsSandbox::quote).collect(Collectors.joining(" "));
        if (cmd.indexOf('\0') >= 0 || cmd.length() >= 32767) {
            throw new IOException("无效的进程参数");
        }
        String block = env.entrySet().stream().sorted(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER))
            .map(entry -> entry.getKey() + "=" + entry.getValue()).collect(Collectors.joining("\0")) + "\0";
        try (Memory size = new Memory(8);
             Memory startup = new Memory(info.size() + 8L);
             Memory caps = new Memory(24);
             Memory pipes = new Memory(16);
             Memory environment = new Memory((block.length() + 1L) * 2)) {
            byte[] encoded = (block + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
            environment.write(0, encoded, 0, encoded.length);
            caps.clear();
            caps.setPointer(0, sid);
            pipes.setPointer(0, stdin.getPointer());
            pipes.setPointer(8, stdout.getPointer());
            size.clear();
            int count = script ? 4 : 2;
            PROCESS.InitializeProcThreadAttributeList(null, count, 0, size);
            try (Memory attributes = new Memory(size.getLong(0)); Memory enabled = new Memory(4)) {
                check(PROCESS.InitializeProcThreadAttributeList(attributes, count, 0, size), "attributes");
                try {
                    update(attributes, 0x20009, caps);
                    update(attributes, 0x20002, pipes);
                    if (script) {
                        enabled.setInt(0, 1);
                        update(attributes, 0x2000f, enabled); // ALL_APPLICATION_PACKAGES_POLICY_OPT_OUT
                        update(attributes, 0x2000e, enabled); // PROCESS_CREATION_CHILD_PROCESS_RESTRICTED
                    }
                    startup.write(0, info.getPointer().getByteArray(0, info.size()), 0, info.size());
                    startup.setPointer(info.size(), attributes);
                    // LPAC 禁止创建额外进程，脚本不初始化宿主控制台。输入和输出仅用明确继承的管道。
                    int flags = script ? SUSPENDED_DETACHED_EXTENDED_UNICODE : SUSPENDED_NO_WINDOW_EXTENDED_UNICODE;
                    check(PROCESS.CreateProcessW(new WString(argv.getFirst()), Native.toCharArray(cmd), null, null,
                        true, flags, environment, new WString(cwd.toString()), startup,
                        process), "container launch");
                    own(process.hProcess);
                    own(process.hThread);
                    return process;
                } finally {
                    PROCESS.DeleteProcThreadAttributeList(attributes);
                }
            }
        }
    }

    /** CreateProcessW 使用单个命令行。转义引号前、参数结尾的反斜杠，保留空参数。 */
    static String quote(String arg) {
        StringBuilder result = new StringBuilder("\"");
        int slashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') {
                slashes++;
                continue;
            }
            result.append("\\".repeat(c == '"' ? 2 * slashes + 1 : slashes)).append(c);
            slashes = 0;
        }
        return result.append("\\".repeat(2 * slashes)).append('"').toString();
    }

    private static void update(Pointer attributes, int key, Memory value) throws IOException {
        check(PROCESS.UpdateProcThreadAttribute(attributes, 0, key, value, value.size(), null, null), "attribute " + key);
    }

    /** 限制每轮读取量，使持续输出也不会阻止取消和超时检查。 */
    private static void drain(HANDLE pipe, Consumer<byte[]> out) throws IOException {
        var size = new IntByReference();
        for (int i = 0; i < 32; i++) {
            check(PROCESS.PeekNamedPipe(pipe, null, 0, null, size, null), "peek");
            if (size.getValue() == 0) {
                return;
            }
            byte[] bytes = new byte[Math.min(size.getValue(), 16384)];
            check(KERNEL.ReadFile(pipe, bytes, bytes.length, size, null), "capture");
            out.accept(java.util.Arrays.copyOf(bytes, size.getValue()));
        }
    }

    private HANDLE own(HANDLE handle) throws IOException {
        check(handle != null && handle.getPointer() != null, "handle");
        handles.push(handle);
        return handle;
    }

    private static void check(boolean ok, String operation) throws IOException {
        if (!ok) {
            throw new IOException("Windows sandbox " + operation + " failed, Win32=" + Native.getLastError());
        }
    }

    @Override
    public void close() throws IOException {
        while (!handles.isEmpty()) {
            KERNEL.CloseHandle(handles.pop());
        }
        TOKENS.FreeSid(sid);
        int hr = container.DeleteAppContainerProfile(name);
        if (hr != 0) {
            throw new IOException("无法清理 Windows 临时隔离身份 HRESULT=" + hr);
        }
    }
}
