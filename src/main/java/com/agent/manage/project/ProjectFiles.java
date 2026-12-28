package com.agent.manage.project;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.project.ProjectService.Change;
import com.agent.manage.project.ProjectService.Edit;
import com.sun.jna.Platform;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinNT;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static com.agent.manage.project.ProjectService.error;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** 一次受控文件操作。文件工具不启用 shell，外部路径只允许相对于已登记的项目根目录。 */
final class ProjectFiles implements AutoCloseable {
    private static final int MAX_BYTES = 128 * 1024;
    private static final int MAX_RESULTS = 200;
    private static final int MAX_SEARCH_BYTES = 1024 * 1024;
    private static final int MAX_MATCHES = 50;
    private static final int MAX_SCANNED = 5000;
    private static final Set<String> PRIVATE_NAMES = Set.of(".git", ".ssh", ".aws", ".azure", ".gnupg",
        ".kube", ".docker", ".codex", ".m2", ".gradle", ".npmrc", ".pypirc", ".netrc", "_netrc",
        ".git-credentials", ".gitconfig", ".idea", ".vscode", ".svn", ".hg", "node_modules", "target",
        "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "auth.json", "settings.xml", "local.properties");
    private static final Pattern INVALID = Pattern.compile("[\\\\/:*?\"<>|\\p{Cc}]|~[0-9]");
    private static final Pattern DEVICE = Pattern.compile(
        "(?:con|prn|aux|nul|conin\\$|conout\\$|(?:com|lpt)[0-9¹²³]) *(?:\\..*)?");
    private static final Pattern PRIVATE_FILE = Pattern.compile(
        "(?:^|[._-])(?:env|secrets?|credentials?|passwords?|tokens?|private[_-]?key|api[_-]?key)(?:$|[._-])"
        + "|\\.(?:pem|key|p12|pfx|kdbx|keystore|jks|der|crt|cer|ppk|asc|gpg|db|sqlite|log|exe|dll|jar|class|zip)$");
    // 即使文件名看起来像源码，也不回传明显的私钥、令牌和带有真实值的凭据配置。
    private static final Pattern CREDENTIAL = Pattern.compile(
        "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|\\b(?:sk-|ghp_|github_pat_)[\\w-]{16,}"
        + "|(?i:bearer\\s+[\\w.~-]{12,}|(?:password|passwd|secret|access[_-]?token|api[_-]?key)[\"']?"
        + "\\s*[:=]\\s*[\"']?[^\\s$#\"'{};,]+)");
    private final Path root;
    // Windows 下保持目录和目标的句柄，验证到读写结束之间禁止重命名、删除或替换路径。
    private final Deque<WinNT.HANDLE> handles = new ArrayDeque<>();

    private ProjectFiles(Path root) {
        this.root = root;
    }

    ProjectFiles(Path root, String expectedKey, Path dataDir) {
        this(root);
        try {
            if (!checkRoot(dataDir).equals(expectedKey)) {
                throw denied();
            }
        } catch (IOException | SecurityException | ApiException ex) {
            close();
            throw error(409, "PROJECT_UNAVAILABLE", "项目目录不可访问或已被替换", ex);
        }
    }

    static Path parseRoot(String text) {
        try {
            if (text != null && !text.replace('\\', '/').startsWith("//")) {
                Path path = Path.of(text);
                if (path.isAbsolute() && path.getParent() != null && path.equals(path.normalize())) {
                    return path;
                }
            }
        } catch (InvalidPathException ex) {
            throw error(400, "INVALID_PROJECT_PATH", "项目目录格式无效", ex);
        }
        throw new ApiException(400, "INVALID_PROJECT_PATH", "请选择本机绝对目录，不能使用盘符根目录或网络路径");
    }

    static String rootKey(Path root, Path dataDir) throws IOException {
        try (var files = new ProjectFiles(root)) {
            return files.checkRoot(dataDir);
        }
    }

    /** Windows 目录身份用卷序列号和目录 ID 固定，目录被移走后原路径出现的新目录不会接管会话。 */
    private String checkRoot(Path dataDir) throws IOException {
        parseRoot(root.toString());
        if (Platform.isWindows()) {
            int drive = Kernel32.INSTANCE.GetDriveType(root.getRoot().toString());
            if (drive != WinBase.DRIVE_FIXED && drive != WinBase.DRIVE_REMOVABLE) {
                throw denied();
            }
        }
        if (root.startsWith(dataDir) || dataDir.startsWith(root)
            || Path.of(System.getProperty("user.home")).toAbsolutePath().startsWith(root)) {
            throw denied();
        }
        directory(root.getRoot(), root);
        if (!Files.isReadable(root)) {
            throw denied();
        }
        if (Platform.isWindows()) {
            var identity = new WinBase.FILE_ID_INFO();
            info(WinBase.FileIdInfo, identity);
            return HexFormat.of().formatHex(identity.getPointer().getByteArray(0, identity.size()));
        }
        var attrs = Files.readAttributes(root, BasicFileAttributes.class, NOFOLLOW_LINKS);
        return attrs.fileKey() + ":" + attrs.creationTime();
    }

    /** 路径段逐项检查，拒绝 ADS、设备、DOS 短名、隐藏凭据目录以及可被 Windows 折叠的尾部字符。 */
    static boolean allowed(String path) {
        if (path == null || path.isBlank() || path.length() > 1024) {
            return false;
        }
        for (String part : path.replace('\\', '/').split("/", -1)) {
            String name = part.toLowerCase(Locale.ROOT);
            if (name.isBlank() || name.endsWith(".") || !part.equals(part.strip()) || name.length() > 255
                || INVALID.matcher(name).find() || DEVICE.matcher(name).matches() || PRIVATE_NAMES.contains(name)
                || PRIVATE_FILE.matcher(name).find() || !StandardCharsets.UTF_8.newEncoder().canEncode(part)) {
                return false;
            }
        }
        return true;
    }

    private static ApiException denied() {
        return new ApiException(403, "PROJECT_PATH_DENIED", "项目路径或内容超出允许访问的范围");
    }

    private Path resolve(String path) {
        if (!allowed(path)) {
            throw denied();
        }
        return root.resolve(path.replace('\\', '/'));
    }

    private String relative(Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    /** 不跟随中间目录链接，尤其要拒绝仅检查 isSymbolicLink 无法识别的 Windows 联接点。 */
    private void directory(Path base, Path dir) throws IOException {
        if (dir.equals(base)) {
            return;
        }
        for (Path part : base.relativize(dir)) {
            if (!allowed(part.toString())) {
                throw denied();
            }
            base = base.resolve(part);
            guard(base);
            if (!Files.isDirectory(base, NOFOLLOW_LINKS)) {
                throw denied();
            }
        }
    }

    private void guard(Path path) throws IOException {
        if (Platform.isWindows()) {
            var handle = Kernel32.INSTANCE.CreateFile(path.toString(), WinNT.FILE_READ_ATTRIBUTES,
                WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE, null, WinNT.OPEN_EXISTING,
                WinNT.FILE_FLAG_BACKUP_SEMANTICS | WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
            if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
                throw new IOException("无法核对项目路径");
            }
            handles.push(handle);
        }
        if (linked(path) || !path.toRealPath().equals(path)) {
            throw denied();
        }
    }

    private static boolean linked(Path path) {
        return Platform.isWindows()
            ? (Kernel32.INSTANCE.GetFileAttributes(path.toString()) & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0
            : Files.isSymbolicLink(path);
    }

    private void info(int kind, Structure result) throws IOException {
        if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handles.getFirst(), kind,
                result.getPointer(), new WinDef.DWORD(result.size()))) {
            throw new IOException("无法核对目录或文件身份");
        }
        result.read();
    }

    /** 硬链接在规范化路径后仍能指向项目外数据，读和写均须检查。 */
    private void regular(Path file) throws IOException {
        guard(file);
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            throw denied();
        }
        if (Platform.isWindows()) {
            var info = new WinBase.FILE_STANDARD_INFO();
            info(WinBase.FileStandardInfo, info);
            if (info.NumberOfLinks != 1) {
                throw denied();
            }
        } else if (!Integer.valueOf(1).equals(Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS))) {
            throw denied();
        }
    }

    private void releaseTo(int retained) {
        while (handles.size() > retained) {
            Kernel32.INSTANCE.CloseHandle(handles.pop());
        }
    }

    @Override
    public void close() {
        releaseTo(0);
    }

    record Entry(String path, boolean directory, long sizeBytes) {
    }

    record Listing(List<Entry> items, boolean truncated) {
    }

    Listing list(String path) throws IOException {
        return scan(path == null || path.isEmpty() || ".".equals(path) ? root : resolve(path), null, null);
    }

    Listing search(String query) throws IOException {
        validateQuery(query);
        return scan(root, query.toLowerCase(Locale.ROOT), null);
    }

    private void validateQuery(String query) {
        if (query == null || query.isBlank() || query.length() > 120 || query.contains("\n") || query.contains("\r")) {
            throw new ApiException(400, "INVALID_SEARCH", "请输入 1 至 120 字符的单行关键字");
        }
    }

    record Match(String path, int line, String before, String match, String after) {
    }

    record Matches(List<Match> items, boolean truncated) {
    }

    record Lines(int startLine, int endLine, int totalLines, List<String> lines) {
    }

    /** 内容查找与列目录走同一条路径检查，按字面量匹配，不接受正则表达式。 */
    Matches searchContent(String query) throws IOException {
        validateQuery(query);
        List<Match> matches = new ArrayList<>();
        Listing summary = scan(root, query, matches);
        return new Matches(matches, summary.truncated());
    }

    /** 先扫描整个文件的敏感信息，再返回指定行，避免利用行号截断凭据检查。 */
    Lines readLines(String path, int startLine, int endLine) throws IOException {
        if (startLine < 1 || endLine < startLine || endLine - startLine >= 200) {
            throw new ApiException(400, "INVALID_LINE_RANGE", "请按从 1 开始的行号指定不超过 200 行的连续区间");
        }
        Path file = resolve(path);
        directory(root, file.getParent());
        String value = read(file, MAX_SEARCH_BYTES);
        List<String> lines = value.lines().skip(startLine - 1L).limit(endLine - startLine + 1L).toList();
        int count = (int) value.lines().count();
        if (startLine > Math.max(count, 1)) {
            throw new ApiException(400, "INVALID_LINE_RANGE", "起始行超出文件行数");
        }
        if (lines.stream().mapToInt(line -> line.getBytes(StandardCharsets.UTF_8).length).sum() > MAX_BYTES) {
            throw new ApiException(400, "INVALID_LINE_RANGE", "返回的文字超过 128 KiB，请减小行号范围");
        }
        return new Lines(startLine, startLine + lines.size() - 1, count, lines);
    }

    /** 每行只返回一次命中，长行取匹配附近的文字，避免单行吞掉全部上下文。 */
    private void collect(Path file, String path, String query, List<Match> matches) throws IOException {
        int retained = handles.size();
        try {
            var lines = read(file, MAX_SEARCH_BYTES).lines().iterator();
            String before = null;
            String current = lines.hasNext() ? lines.next() : null;
            int number = 1;
            while (current != null && matches.size() < MAX_MATCHES) {
                String after = lines.hasNext() ? lines.next() : null;
                int index = current.indexOf(query);
                if (index >= 0) {
                    matches.add(new Match(path, number, excerpt(before, 0), excerpt(current, index), excerpt(after, 0)));
                }
                before = current;
                current = after;
                number++;
            }
        } catch (ApiException ex) {
            // 仅跳过不允许向模型返回的文件，不把命中或文件路径泄露给调用方。
            if (!"PROJECT_PATH_DENIED".equals(ex.code()) && !"UNSUPPORTED_PROJECT_FILE".equals(ex.code())) {
                throw ex;
            }
        } finally {
            releaseTo(retained);
        }
    }

    private static String excerpt(String text, int hit) {
        if (text == null || text.length() <= 320) {
            return text;
        }
        int from = Math.max(0, hit - 100);
        int end = Math.min(text.length(), from + 320);
        if (Character.isLowSurrogate(text.charAt(from))) {
            from--;
        }
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end++;
        }
        return (from > 0 ? "…" : "") + text.substring(from, end) + (end < text.length() ? "…" : "");
    }

    /** 单轮搜索限制条目及实际扫描文件总量，避免把大型仓库全部读入内存。 */
    private Listing scan(Path start, String keyword, List<Match> matches) throws IOException {
        var dirs = new ArrayDeque<Path>();
        dirs.add(start);
        List<Entry> entries = new ArrayList<>();
        int scanned = 0;
        long bytes = 0;
        int retained = handles.size();
        boolean truncated = false;
        scan: while (!dirs.isEmpty()) {
            Path dir = dirs.remove();
            directory(root, dir);
            try (var stream = Files.newDirectoryStream(dir)) {
                for (Path child : stream) {
                    if (++scanned > MAX_SCANNED || entries.size() == MAX_RESULTS) {
                        truncated = true;
                        break scan;
                    }
                    String path = relative(child);
                    if (!allowed(path) || linked(child)) {
                        continue;
                    }
                    BasicFileAttributes attrs = Files.readAttributes(child, BasicFileAttributes.class, NOFOLLOW_LINKS);
                    if (keyword != null && attrs.isDirectory()) {
                        dirs.add(child);
                    }
                    if (matches != null) {
                        if (attrs.isRegularFile() && attrs.size() <= MAX_SEARCH_BYTES) {
                            bytes += attrs.size();
                            if (bytes > 16L * MAX_SEARCH_BYTES) {
                                truncated = true;
                                break scan;
                            }
                            collect(child, path, keyword, matches);
                            if (matches.size() >= MAX_MATCHES) {
                                truncated = true;
                                break scan;
                            }
                        }
                        continue;
                    }
                    if (keyword == null || child.getFileName().toString().toLowerCase(Locale.ROOT).contains(keyword)) {
                        if (attrs.isDirectory() || attrs.isRegularFile()) {
                            entries.add(new Entry(path, attrs.isDirectory(), attrs.isDirectory() ? 0 : attrs.size()));
                        }
                    }
                }
            } catch (DirectoryIteratorException ex) {
                throw ex.getCause();
            } finally {
                releaseTo(retained);
            }
        }
        entries.sort(Comparator.comparing(Entry::directory).reversed().thenComparing(Entry::path));
        return new Listing(entries, truncated);
    }

    String read(String path) throws IOException {
        Path file = resolve(path);
        directory(root, file.getParent());
        return read(file);
    }

    /** 仅支持项目内的独立索引，工作树指向项目外的 gitdir 和链接索引均不跟随。 */
    byte[] gitIndex() throws IOException {
        Path git = root.resolve(".git");
        guard(git);
        if (!Files.isDirectory(git, NOFOLLOW_LINKS)) {
            throw denied();
        }
        Path index = git.resolve("index");
        regular(index);
        int limit = 8 * 1024 * 1024;
        try (var stream = Files.newInputStream(index, READ, NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new ApiException(409, "COMMAND_UNAVAILABLE", "Git 索引超过 8 MiB，无法安全执行");
            }
            return bytes;
        }
    }

    private String read(Path file) throws IOException {
        return read(file, MAX_BYTES);
    }

    private String read(Path file, int limit) throws IOException {
        regular(file);
        try (FileChannel channel = FileChannel.open(file, READ, NOFOLLOW_LINKS)) {
            return text(channel, limit);
        }
    }

    private static ApiException unsupported() {
        return new ApiException(400, "UNSUPPORTED_PROJECT_FILE", "仅支持符合大小限制的 UTF-8 文本");
    }

    private static void validate(String text) {
        validate(text, MAX_BYTES);
    }

    private static void validate(String text, int limit) {
        if (text == null || text.length() > limit || !StandardCharsets.UTF_8.newEncoder().canEncode(text)
            || text.getBytes(StandardCharsets.UTF_8).length > limit
            || text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\t' && c != '\r' && c != '\n')) {
            throw unsupported();
        }
        if (CREDENTIAL.matcher(text).find()) {
            throw denied();
        }
    }

    /** 限长读取同一打开句柄，对编码错误直接拒绝，避免替换字符污染审批前镜像。 */
    private static String text(FileChannel channel) throws IOException {
        return text(channel, MAX_BYTES);
    }

    private static String text(FileChannel channel, int limit) throws IOException {
        long size = channel.size();
        if (size > limit) {
            throw unsupported();
        }
        ByteBuffer bytes = ByteBuffer.allocate((int) size + 1);
        channel.position(0);
        while (channel.read(bytes) > 0) {
            if (!bytes.hasRemaining()) {
                throw unsupported();
            }
        }
        try {
            String value = StandardCharsets.UTF_8.newDecoder().decode(bytes.flip()).toString();
            validate(value, limit);
            return value;
        } catch (CharacterCodingException ex) {
            throw error(400, "UNSUPPORTED_PROJECT_FILE", "文件不是有效的 UTF-8 文本", ex);
        }
    }

    /** 预览不创建目录或文件，仅对已存在的父目录生成一份精确快照。 */
    Change preview(String path, String content) throws IOException {
        validate(content);
        Path file = resolve(path);
        directory(root, file.getParent());
        String before = Files.notExists(file, NOFOLLOW_LINKS) ? null : read(file);
        if (content.equals(before)) {
            throw new ApiException(409, "PROJECT_FILE_UNCHANGED", "项目文件内容没有变化");
        }
        return new Change(relative(file), before, content, diff(before, content), digest(before));
    }

    /** 批量预览中只有 CREATE 可申请新目录。REPLACE 必须唯一命中，包括重叠匹配。 */
    Change preview(Edit edit) throws IOException {
        Path file = resolve(edit.path());
        String mode = edit.mode();
        boolean replace = "REPLACE".equals(mode);
        if (mode == null || !Set.of("CREATE", "UPDATE", "REPLACE").contains(mode) || edit.content() == null
            || edit.oldText() == null || (replace ? edit.oldText().isEmpty() : !edit.oldText().isEmpty())) {
            throw new ApiException(400, "INVALID_CHANGE_SET", "请指定新增、整体修改或局部替换及对应文本");
        }
        List<String> missing = pendingDirectories(file.getParent());
        String before = prior(file, missing);
        if ("CREATE".equals(mode) != (before == null)) {
            throw changed();
        }
        String after = edit.content();
        if (replace) {
            String old = edit.oldText();
            int index = before.indexOf(old);
            if (index < 0 || before.indexOf(old, index + 1) >= 0) {
                throw new ApiException(409, "PROJECT_REPLACE_AMBIGUOUS", "局部修改要求原文精确且仅出现一次");
            }
            after = before.substring(0, index) + after + before.substring(index + old.length());
        }
        validate(after);
        if (after.equals(before)) {
            throw new ApiException(409, "PROJECT_FILE_UNCHANGED", "项目文件内容没有变化");
        }
        return new Change(relative(file), before, after, diff(before, after), digest(before), missing, 0, 0);
    }

    /** 只检查已存在的父目录，记录第一层不存在的目录及其所有后代。 */
    private List<String> pendingDirectories(Path parent) throws IOException {
        List<String> missing = new ArrayList<>();
        Path base = root;
        if (!base.equals(parent)) {
            for (Path part : root.relativize(parent)) {
                Path next = base.resolve(part);
                if (!missing.isEmpty() || Files.notExists(next, NOFOLLOW_LINKS)) {
                    if (missing.isEmpty() && !Files.isWritable(base)) {
                        throw denied();
                    }
                    missing.add(relative(next));
                } else {
                    directory(base, next);
                }
                base = next;
            }
        }
        return missing;
    }

    private String prior(Path file, List<String> missing) throws IOException {
        if (!missing.isEmpty()) {
            return null;
        }
        if (Files.notExists(file, NOFOLLOW_LINKS)) {
            if (!Files.isWritable(file.getParent())) {
                throw denied();
            }
            return null;
        }
        if (!Files.isWritable(file)) {
            throw denied();
        }
        return read(file);
    }

    private static ApiException changed() {
        return new ApiException(409, "PROJECT_FILE_CHANGED", "原文件或待建目录已变化，请重新预览并审批");
    }

    /** 所有文件都通过检查后才允许执行第一项，写入时仍需再次加锁比对旧字节。 */
    void check(Change change) throws IOException {
        validate(change.after());
        Path file = resolve(change.path());
        List<String> missing = pendingDirectories(file.getParent());
        if (!missing.equals(change.newDirectories()) || !Objects.equals(prior(file, missing), change.before())
                || !Objects.equals(digest(change.before()), change.sha256())) {
            throw changed();
        }
        if (change.before() != null) {
            try (FileChannel channel = FileChannel.open(file, READ, WRITE, NOFOLLOW_LINKS);
                 var lock = channel.tryLock()) {
                if (lock == null) {
                    throw changed();
                }
            } catch (OverlappingFileLockException ex) {
                throw error(409, "PROJECT_FILE_CHANGED", "文件正被使用，请重新审批", ex);
            }
        }
    }

    private static String digest(String text) {
        return text == null ? null : ArtifactService.digest(text.getBytes(StandardCharsets.UTF_8));
    }

    /** 省略共同的前后缀，按一个变更块显示全部受影响行，避免大文件二次方比较。 */
    private static String diff(String before, String after) {
        String[] left = before == null || before.isEmpty() ? new String[0] : before.split("(?<=\\n)");
        String[] right = after.isEmpty() ? new String[0] : after.split("(?<=\\n)");
        int start = 0;
        int endLeft = left.length;
        int endRight = right.length;
        while (start < endLeft && start < endRight && left[start].equals(right[start])) {
            start++;
        }
        while (start < endLeft && start < endRight && left[endLeft - 1].equals(right[endRight - 1])) {
            endLeft--;
            endRight--;
        }
        StringBuilder diff = new StringBuilder("@@ -").append(start == endLeft ? start : start + 1)
            .append(',').append(endLeft - start).append(" +").append(start == endRight ? start : start + 1)
            .append(',').append(endRight - start).append(" @@\n");
        append(diff, '-', left, start, endLeft);
        append(diff, '+', right, start, endRight);
        return diff.toString();
    }

    private static void append(StringBuilder diff, char prefix, String[] lines, int start, int end) {
        for (int i = start; i < end; i++) {
            diff.append(prefix).append(lines[i]);
            if (!lines[i].endsWith("\n")) {
                diff.append("\n\\ No newline at end of file\n");
            }
        }
    }

    /** 新增时禁止覆盖。修改时先锁定原文件，再通过同一个句柄复核、写入、回读，避免先截断再校验。 */
    void apply(Change change) {
        apply(change, new java.util.HashSet<>());
    }

    /** 新目录只随已批准的新增文件逐层建立。同一批后续文件可以复用已建立的目录。 */
    void apply(Change change, Set<String> created) {
        validate(change.after());
        Path file = resolve(change.path());
        boolean create = change.before() == null;
        boolean started = false;
        try {
            if (!change.newDirectories().isEmpty()) {
                if (!create) {
                    throw changed();
                }
                for (String directory : change.newDirectories()) {
                    Path path = resolve(directory);
                    if (!file.getParent().startsWith(path)) {
                        throw denied();
                    }
                    if (!created.contains(directory)) {
                        directory(root, path.getParent());
                        Files.createDirectory(path);
                        started = true;
                        guard(path);
                        created.add(directory);
                    }
                }
            }
            directory(root, file.getParent());
            if (!create) {
                regular(file);
            }
            try (FileChannel channel = create ? FileChannel.open(file, CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS)
                     : FileChannel.open(file, READ, WRITE, NOFOLLOW_LINKS)) {
                started = create;
                try (var lock = channel.tryLock()) {
                    if (lock == null || (!create && !change.before().equals(text(channel)))
                            || !Objects.equals(change.sha256(), digest(change.before()))) {
                        throw new ApiException(409, "PROJECT_FILE_CHANGED", "项目文件已变化，请重新预览并审批");
                    }
                    ByteBuffer bytes = StandardCharsets.UTF_8.encode(change.after());
                    channel.position(0);
                    started = true;
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.truncate(channel.position());
                    channel.force(true);
                    if (!change.after().equals(text(channel))) {
                        throw new IOException("文件写入校验失败");
                    }
                }
            }
        } catch (FileAlreadyExistsException | OverlappingFileLockException ex) {
            if (started) {
                throw error(500, "WRITE_UNCERTAIN", "已创建文件或目录，请核对项目", ex);
            }
            throw error(409, "PROJECT_FILE_CHANGED", "文件已存在或正被其他操作使用，请重新预览", ex);
        } catch (ApiException ex) {
            if (started) {
                throw error(500, "WRITE_UNCERTAIN", "部分写入可能已完成，请核对项目", ex);
            }
            throw ex;
        } catch (IOException | SecurityException ex) {
            throw error(started ? 500 : 409, started ? "WRITE_UNCERTAIN" : "PROJECT_FILE_UNAVAILABLE",
                started ? "无法确认项目文件写入结果，请人工核对" : "无法写入项目文件，请检查目录和文件状态", ex);
        }
    }
}
