package com.agent.manage.skill;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 验证整份目录，平台保存、外部同步和历史恢复使用同一套规则。 */
final class SkillValidator {
    static final int MAX_FILES = 200;
    static final int MAX_BYTES = 50 * 1024 * 1024;
    static final int MAX_TEXT = 128 * 1024;
    static final String ENTRY = "SKILL.md";
    private static final Pattern NAME = Pattern.compile("[\\p{IsHan}a-zA-Z0-9](?:[\\p{IsHan}a-zA-Z0-9_-]*[\\p{IsHan}a-zA-Z0-9])?");
    private static final Pattern HEADER = Pattern.compile("\\A(?:\\uFEFF)?---\\r?\\n(.*?)^---\\r?\\n(.+)\\z",
        Pattern.MULTILINE | Pattern.DOTALL);
    private static final Pattern RESERVED = Pattern.compile(
        "(?:con|prn|aux|nul|conin\\$|conout\\$|(?:com|lpt)[0-9¹²³]) *(?:\\..*)?");
    private static final Pattern BAD_NAME = Pattern.compile("[\\\\:*?\"<>|\\p{Cc}]|~[0-9]");
    private static final Pattern PRIVATE = Pattern.compile(
        "(?:^|[._-])(?:env|secrets?|credentials?|passwords?|tokens?|private[_-]?key|api[_-]?key)(?:$|[._-])"
        + "|\\.(?:pem|key|p12|pfx|kdbx|keystore|jks|ppk|gpg|db|sqlite|exe|dll|com|msi|lnk|url)$");
    private static final Set<String> PRIVATE_NAMES = Set.of(".git", ".ssh", ".aws", ".azure", ".gnupg", ".kube",
        ".docker", ".codex", ".agents", ".m2", ".gradle", ".npmrc", ".pypirc", ".netrc", "_netrc",
        ".git-credentials", ".gitconfig", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "auth.json", "settings.xml");
    private static final Pattern SECRET = Pattern.compile(
        "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|\\b(?:sk-|ghp_|github_pat_)[\\w-]{16,}"
        + "|(?i:bearer\\s+[\\w.~-]{12,}|(?:password|passwd|secret|access[_-]?token|api[_-]?key)[\"']?"
        + "\\s*[:=]\\s*[\"']?[^\\s$#\"'{};,]+)");
    private static final Pattern MARKDOWN = Pattern.compile("!?\\[[^\\]\\r\\n]*]\\(([^)\\r\\n]+)\\)");
    private static final Pattern REFERENCES = Pattern.compile(
        "(?<![\\w./:-])((?:references|assets|scripts|templates)/[\\p{L}\\p{N}_./-]+)");
    private static final Pattern OUTSIDE = Pattern.compile(
        "(?<![\\w.])\\.\\.[\\\\/]|(?i:file://)|(?<![a-zA-Z0-9])[A-Za-z]:[\\\\/]|\\\\\\\\[\\w.-]+\\\\");
    private static final Pattern SENSITIVE_SHARE = Pattern.compile(
        "(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b|(?:(?<![a-z0-9])[a-z]:[\\\\/]|\\\\\\\\[\\w.-]+\\\\)");
    private static final Set<String> TEXT = Set.of("md", "txt", "json", "yaml", "yml", "csv", "tsv", "toml",
        "xml", "html", "htm", "css", "js", "ts", "java", "sql", "py", "ps1", "sh", "bash", "psm1", "svg");
    private static final Map<String, String> IMAGES = Map.of("png", "image/png", "jpeg", "image/jpeg",
        "jpg", "image/jpeg", "gif", "image/gif", "webp", "image/webp");

    record FileInfo(String path, String kind, long sizeBytes, String sha256, boolean editable, String mediaType) {}
    record Bundle(String name, String description, Map<String, byte[]> bytes, List<FileInfo> files,
                  List<String> scripts, String digest) {}

    private SkillValidator() {}

    static String key(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    static String name(String value) {
        if (value == null || value.length() > 64 || !NAME.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)).matches()) {
            throw invalid("name", "名称须为 1–64 位中文、英文字母、数字、下划线或短横线，并以文字或数字开头和结尾");
        }
        return value;
    }

    /** 不接受平台外路径、Windows 同义文件名、设备或 NTFS 备用数据流。 */
    static void path(String value) {
        if (value == null || value.isBlank() || value.startsWith("/") || value.contains("\\")) {
            throw badPath();
        }
        for (String part : value.split("/", -1)) {
            String normalized = key(part);
            if (part.isBlank() || part.length() > 255 || !part.equals(part.strip()) || normalized.endsWith(".")
                || normalized.endsWith(" ") || normalized.contains("/") || BAD_NAME.matcher(normalized).find()
                || RESERVED.matcher(normalized).matches() || !StandardCharsets.UTF_8.newEncoder().canEncode(part)) {
                throw badPath();
            }
            if (forbiddenName(normalized)) {
                throw denied(value);
            }
        }
    }

    static boolean forbiddenName(String name) {
        return PRIVATE_NAMES.contains(name) || PRIVATE.matcher(name).find();
    }

    static ApiException invalid(String field, String reason) {
        return new ApiException(400, "INVALID_SKILL", field + "：" + reason,
            Map.of(field.contains(".") || field.contains("/") ? "path" : "field", field));
    }

    static ApiException denied(String path) {
        return new ApiException(403, "SKILL_PATH_DENIED", "文件或目录超出安全范围，请检查 " + path, Map.of("path", path));
    }

    static ApiException badPath() {
        return new ApiException(400, "INVALID_SKILL_PATH", "请使用安全的技能内相对路径");
    }

    static void limit(String field, long value, long max) {
        if (value > max) {
            throw new ApiException(413, "SKILL_LIMIT_EXCEEDED", field + " 超限，当前 " + value + "，上限 " + max,
                Map.of("field", field, "actual", value, "limit", max));
        }
    }

    static void fields(JsonNode node, String... allowed) {
        if (node == null || !node.isObject()) {
            throw invalid("body", "请求体应为对象");
        }
        Set<String> names = Set.of(allowed);
        node.fieldNames().forEachRemaining(field -> {
            if (!names.contains(field)) {
                throw invalid("body", "包含不支持的字段");
            }
        });
    }

    static String text(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (!node.isTextual() || node.textValue().isBlank()) {
            throw invalid(field, "请提供非空文本");
        }
        return node.textValue();
    }

    static int number(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() <= 0) {
            throw invalid(field, "请提供正整数");
        }
        return node.intValue();
    }

    static boolean bool(JsonNode body, String field) {
        if (!body.path(field).isBoolean()) {
            throw invalid(field, "请提供布尔值");
        }
        return body.get(field).booleanValue();
    }

    /** 编辑清单是完整目标，keepPath 只能解引用本次基准版本。 */
    static Bundle request(JsonNode list, Bundle base, boolean proposal) {
        if (!list.isArray()) {
            throw invalid("files", "请提供完整文件清单");
        }
        limit("文件数", list.size(), MAX_FILES);
        Map<String, byte[]> files = new TreeMap<>();
        Set<String> textFiles = new HashSet<>();
        long size = 0;
        for (JsonNode file : list) {
            fields(file, "path", "text", "keepPath", "base64");
            String path = text(file, "path");
            path(path);
            if (proposal ? file.has("base64") || file.hasNonNull("text") == file.hasNonNull("keepPath") : file.size() != 2) {
                throw invalid(path, "text、base64 和 keepPath 必须且只能选择一项");
            }
            byte[] data;
            if (file.path("text").isTextual()) {
                String value = file.get("text").textValue();
                if (!StandardCharsets.UTF_8.newEncoder().canEncode(value) || value.indexOf(0) >= 0) {
                    throw invalid(path, "不是合法 UTF-8 文本");
                }
                data = value.getBytes(StandardCharsets.UTF_8);
                limit(path, data.length, MAX_TEXT);
                textFiles.add(path);
            } else if (!proposal && file.path("base64").isTextual()) {
                try {
                    data = Base64.getDecoder().decode(file.get("base64").textValue());
                } catch (IllegalArgumentException ex) {
                    throw invalid(path, "附件应为标准 Base64");
                }
            } else if (base != null && file.path("keepPath").isTextual()) {
                data = base.bytes().get(file.get("keepPath").textValue());
                if (data == null) {
                    throw invalid(path, "基准版本没有该文件");
                }
            } else {
                throw invalid(path, "内容来源无效");
            }
            size += data.length;
            limit("技能字节数", size, MAX_BYTES);
            if (files.put(path, data) != null) {
                throw invalid(path, "文件名重复");
            }
        }
        Bundle bundle = validate(files);
        if (bundle.files().stream().anyMatch(f -> textFiles.contains(f.path()) && !f.editable())) {
            throw invalid("text", "请以文本格式保存或改用附件");
        }
        return bundle;
    }

    /** 路径排序和逐文件摘要构成内容身份，文件名大小写变化也必须形成变更。 */
    static Bundle validate(Map<String, byte[]> input) {
        limit("文件数", input.size(), MAX_FILES);
        var files = new TreeMap<>(input);
        if (!files.containsKey(ENTRY)) {
            throw invalid(ENTRY, "根目录必须包含唯一入口");
        }
        var metadata = new ArrayList<FileInfo>();
        var scripts = new ArrayList<String>();
        var names = new LinkedHashMap<String, String>();
        var manifest = new StringBuilder();
        long size = 0;
        for (var item : files.entrySet()) {
            String path = item.getKey();
            path(path);
            // 父级目录也要按 Windows 语义去重，例如 A/x 与 a/y。
            for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
                String part = path.substring(0, i);
                String prior = names.putIfAbsent(key(part), part + "/");
                if (prior != null && !prior.equals(part + "/")) {
                    throw invalid(path, "父目录存在大小写或类型冲突");
                }
            }
            if (names.putIfAbsent(key(path), path) != null) {
                throw invalid(path, "文件或目录重名");
            }
            byte[] data = item.getValue();
            size += data.length;
            limit("技能字节数", size, MAX_BYTES);
            String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            boolean script = path.startsWith("scripts/") && Set.of("py", "ps1", "sh", "bash").contains(ext);
            String kind = path.equals(ENTRY) ? "ENTRY" : script ? "SCRIPT"
                : path.startsWith("references/") ? "REFERENCE" : path.startsWith("assets/") ? "ASSET" : "OTHER";
            if (script) {
                scripts.add(path);
            }
            if (TEXT.contains(ext)) {
                limit(path, data.length, MAX_TEXT);
            }
            String value = data.length <= MAX_TEXT && !IMAGES.containsKey(ext) ? decode(data) : null;
            if (value == null && TEXT.contains(ext)) {
                throw invalid(path, "文件须为 UTF-8 文本");
            }
            if (SECRET.matcher(value == null ? new String(data, StandardCharsets.ISO_8859_1) : value).find()) {
                throw denied(path);
            }
            String type = value != null ? "text/plain;charset=UTF-8" : IMAGES.getOrDefault(ext, "application/octet-stream");
            String digest = ArtifactService.digest(data);
            metadata.add(new FileInfo(path, kind, data.length, digest, value != null, type));
            manifest.append(path).append('\0').append(digest).append('\n');
        }
        String entry = new String(files.get(ENTRY), StandardCharsets.UTF_8);
        Header header = header(entry);
        references(header.body(), files);
        return new Bundle(header.name(), header.description(), Collections.unmodifiableMap(files),
            List.copyOf(metadata), List.copyOf(scripts), ArtifactService.digest(manifest.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private static String decode(byte[] data) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
            return text.indexOf(0) >= 0 ? null : text;
        } catch (CharacterCodingException invalid) {
            return null;
        }
    }

    record Header(String name, String description, String body, int start, int end) {}

    /** 只读 YAML 标量节点，不实例化模板指定的对象。复制改名时只改 name 的原始区间。 */
    private static Header header(String entry) {
        var match = HEADER.matcher(entry);
        if (!match.matches() || match.group(2).isBlank()) {
            throw invalid(ENTRY, "第 1 行起应为 --- 包围的 YAML，且正文不能为空");
        }
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(30);
        String front = match.group(1);
        try {
            var yaml = new Yaml(new SafeConstructor(options));
            if (!(yaml.compose(new StringReader(front)) instanceof MappingNode map)) {
                throw invalid(ENTRY, "文件头应为 YAML 对象");
            }
            // 安全构造器补充校验重复键和未知对象标签。
            yaml.load(front);
            ScalarNode n = null;
            String description = null;
            for (var tuple : map.getValue()) {
                String key = ((ScalarNode) tuple.getKeyNode()).getValue();
                if ("name".equals(key) && tuple.getValueNode() instanceof ScalarNode scalar) {
                    n = scalar;
                }
                if ("description".equals(key) && tuple.getValueNode() instanceof ScalarNode scalar
                    && !Tag.NULL.equals(scalar.getTag())) {
                    description = scalar.getValue();
                }
            }
            if (description == null || description.isBlank() || description.length() > 1024) {
                throw invalid("description", "说明须为 1–1024 个字符");
            }
            if (n == null || Tag.NULL.equals(n.getTag())) {
                throw invalid("name", "缺少名称");
            }
            return new Header(name(n.getValue()), description, match.group(2),
                match.start(1) + front.offsetByCodePoints(0, n.getStartMark().getIndex()),
                match.start(1) + front.offsetByCodePoints(0, n.getEndMark().getIndex()));
        } catch (MarkedYAMLException error) {
            int line = error.getProblemMark() == null ? 1 : error.getProblemMark().getLine() + 2;
            throw new ApiException(400, "INVALID_SKILL", "YAML 格式错误，请检查第 " + line + " 行",
                Map.of("path", ENTRY, "line", line));
        } catch (ApiException error) {
            throw error;
        } catch (RuntimeException error) {
            throw invalid(ENTRY, "文件头格式错误");
        }
    }

    static Bundle rename(Bundle source, String newName) {
        name(newName);
        if (newName.equals(source.name())) {
            return source;
        }
        var files = new TreeMap<>(source.bytes());
        String entry = new String(files.get(ENTRY), StandardCharsets.UTF_8);
        Header header = header(entry);
        String renamed = entry.substring(0, header.start()) + "\"" + newName + "\"" + entry.substring(header.end());
        files.put(ENTRY, renamed.getBytes(StandardCharsets.UTF_8));
        var bundle = validate(files);
        if (!newName.equals(bundle.name())) {
            throw invalid("targetName", "当前名称无法自动改写，请先在编辑器调整");
        }
        return bundle;
    }

    /** 不解析远程链接或执行 HTML，仅核对本地文件引用。 */
    private static void references(String body, Map<String, byte[]> files) {
        var links = MARKDOWN.matcher(body);
        while (links.find()) {
            String url = links.group(1).strip();
            if (url.startsWith("https://") || url.startsWith("http://") || url.startsWith("mailto:") || url.startsWith("#")) {
                continue;
            }
            String value = url.split("[?#]", 2)[0].replaceAll("^<|>$", "");
            if (value.startsWith("./")) {
                value = value.substring(2);
            }
            checkReference(value, files);
        }
        // 已核对的 Markdown 链接可能包含空格，不能再次把其前半段当作裸路径。
        String plain = links.replaceAll("");
        if (OUTSIDE.matcher(plain).find()) {
            throw invalid(ENTRY, "正文不得引用上级目录、绝对路径或网络共享文件");
        }
        var references = REFERENCES.matcher(plain);
        while (references.find()) {
            String path = references.group(1).replaceFirst("\\.+$", "");
            if (!path.endsWith("/")) {
                checkReference(path, files);
            }
        }
    }

    private static void checkReference(String path, Map<String, byte[]> files) {
        path(path);
        if (!files.containsKey(path)) {
            throw invalid(path, "引用的本地文件不存在");
        }
    }

    static void checkSharing(Bundle bundle) {
        for (FileInfo file : bundle.files()) {
            if (file.editable() && SENSITIVE_SHARE.matcher(new String(bundle.bytes().get(file.path()),
                    StandardCharsets.UTF_8)).find()) {
                throw denied(file.path());
            }
        }
    }
}
