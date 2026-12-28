package com.agent.manage.project;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 输出管道按行脱敏后再交给任务记录，避免 UTF-8 字符或敏感字段跨块被截断。 */
public final class MavenOutput {
    private static final int LINE_LIMIT = 8192;
    private static final int LOG_LIMIT = 10 * 1024 * 1024;
    private static final int SUMMARY_LIMIT = 32 * 1024;
    private static final Pattern PRIVATE = Pattern.compile(
        "(?i)password|passwd|credential|authorization|secret|token|api[_-]?key|bearer |\\b(sk-|ghp_|github_pat_)"
            + "|-----BEGIN|-----END|@[\\w.-]+\\.[\\w-]+|[A-Z]:[\\\\/]+Users[\\\\/]");
    private final Path root;
    private final Consumer<String> sink;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder summary = new StringBuilder();
    private boolean overflow;
    private boolean cut;
    private boolean summaryCut;
    private boolean privateKey;
    private int written;

    public MavenOutput(Path root, Consumer<String> sink) {
        this.root = root;
        this.sink = sink;
    }

    public void append(byte[] bytes) {
        for (byte value : bytes) {
            if (value == '\n') {
                flush();
            } else if (line.size() < LINE_LIMIT) {
                line.write(value);
            } else {
                overflow = true;
            }
        }
    }

    public void finish() {
        if (line.size() != 0) {
            flush();
        }
    }

    private void flush() {
        String text = line.toString(UTF_8).replaceAll("\\p{Cc}", "").replace(root.toString(), "<build>/")
            .replace(root.toString().replace('\\', '/'), "<build>/");
        line.reset();
        if (text.toUpperCase(Locale.ROOT).contains("-----BEGIN")) {
            privateKey = true;
        }
        boolean hide = privateKey || PRIVATE.matcher(text).find();
        if (text.toUpperCase(Locale.ROOT).contains("-----END")) {
            privateKey = false;
        }
        String clean = (overflow ? "[超长行已省略]" : hide ? "[敏感行已隐藏]" : ProjectCommands.redact(text)) + "\n";
        cut |= overflow;
        overflow = false;
        int size = clean.getBytes(UTF_8).length;
        if (written + size <= LOG_LIMIT) {
            sink.accept(clean);
            written += size;
        } else {
            written = LOG_LIMIT;
            cut = true;
        }
        summary.append(clean);
        if (summary.length() > SUMMARY_LIMIT) {
            summary.delete(0, summary.length() - SUMMARY_LIMIT);
            summaryCut = true;
        }
    }

    String tail() {
        return ProjectCommands.safeSummary(summary.toString());
    }

    public boolean truncated() {
        return cut || summaryCut;
    }

    /** 技能日志是否截断只看实际保留的文本，不受 Maven 返回摘要长度限制。 */
    public boolean logTruncated() {
        return cut;
    }
}
