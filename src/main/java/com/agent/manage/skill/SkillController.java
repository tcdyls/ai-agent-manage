package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static com.agent.manage.skill.SkillValidator.*;

/** 公共与专属管理共用协议。空间、角色和资源主键同时核对，禁止从正文选择当前归属。 */
@RestController
@RequestMapping("/api/skills")
public class SkillController {
    private static final String SPACE = "/{space:private|public}";
    private static final String ITEM = SPACE + "/items/{id}";
    private static final String VERSION = ITEM + "/versions/{v}";
    // JSON 转义与 Base64 编码可能大于原始文件，解码后仍以真实文件字节数执行产品上限。
    private static final int MAX_BODY = 160 * 1024 * 1024;
    private static final ObjectMapper REQUEST = new ObjectMapper(JsonFactory.builder()
        .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(70 * 1024 * 1024)
            .maxDocumentLength(MAX_BODY).maxNestingDepth(10).build())
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final SkillService skills;

    public SkillController(SkillService skills) {
        this.skills = skills;
    }

    private static String owner(String space, HttpServletRequest request) {
        var headers = request.getHeaders("X-Agent-Id");
        String agent = headers.hasMoreElements() ? headers.nextElement() : null;
        if ("public".equals(space) && agent == null) {
            return null;
        }
        if ("private".equals(space) && agent != null && !agent.isBlank() && !headers.hasMoreElements()) {
            return agent;
        }
        throw invalid("X-Agent-Id", "请核对空间与角色头");
    }

    private static JsonNode body(HttpServletRequest request) {
        limit("body", request.getContentLengthLong(), MAX_BODY);
        var type = request.getContentType();
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].strip())) {
            throw invalid("body", "请使用 application/json");
        }
        try {
            return REQUEST.readTree(request.getInputStream());
        } catch (IOException error) {
            // 原始解析异常可能含技能正文，只向调用方暴露格式错误。
            throw invalid("body", "请提供有效且字段不重复的 UTF-8 JSON");
        }
    }

    @GetMapping(SPACE + "/items")
    public Object list(@PathVariable String space, HttpServletRequest request,
                       @RequestParam(required=false) String q, @RequestParam(required=false) String source,
                       @RequestParam(required=false) Boolean enabled, @RequestParam(required=false) String health,
                       @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int pageSize) {
        return skills.list(owner(space, request), q, source, enabled, health, page, pageSize);
    }

    @GetMapping(ITEM)
    public Object detail(@PathVariable String space, @PathVariable String id, HttpServletRequest request) {
        synchronized (skills) {
            return skills.detail(owner(space, request), id);
        }
    }

    @GetMapping(ITEM + "/versions")
    public Object versions(@PathVariable String space, @PathVariable String id, HttpServletRequest request,
                           @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int pageSize) {
        return skills.versions.list(skills.item(owner(space, request), id), page, pageSize);
    }

    @GetMapping(VERSION)
    public Object version(@PathVariable String space, @PathVariable String id, @PathVariable int v, HttpServletRequest request) {
        return skills.versions.detail(skills.item(owner(space, request), id), v);
    }

    @GetMapping(VERSION + "/file")
    public ResponseEntity<byte[]> file(@PathVariable String space, @PathVariable String id, @PathVariable int v,
                                       @RequestParam String path, HttpServletRequest request) {
        synchronized (skills) {
            var item = skills.item(owner(space, request), id);
            path(path);
            byte[] data = skills.versions.load(item, v).bytes().get(path);
            if (data == null) {
                throw new ApiException(404, "SKILL_NOT_FOUND", "版本内没有该文件");
            }
            return download(path.substring(path.lastIndexOf('/') + 1), MediaType.APPLICATION_OCTET_STREAM, data);
        }
    }

    @GetMapping(ITEM + "/diff")
    public Object diff(@PathVariable String space, @PathVariable String id, HttpServletRequest request,
                       @RequestParam int from, @RequestParam int to) {
        synchronized (skills) {
            var item = skills.item(owner(space, request), id);
            return Map.of("changes", SkillVersions.diff(skills.versions.load(item, from), skills.versions.load(item, to)));
        }
    }

    @GetMapping(VERSION + "/export")
    public ResponseEntity<byte[]> export(@PathVariable String space, @PathVariable String id, @PathVariable int v,
                                         HttpServletRequest request) {
        Bundle bundle;
        synchronized (skills) {
            bundle = skills.versions.load(skills.item(owner(space, request), id), v);
        }
        return download(bundle.name() + "-v" + v + ".zip", MediaType.parseMediaType("application/zip"), SkillVersions.zip(bundle));
    }

    private static ResponseEntity<byte[]> download(String name, MediaType type, byte[] bytes) {
        return ResponseEntity.ok().contentType(type)
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
            .header("X-Content-Type-Options", "nosniff").header(HttpHeaders.CACHE_CONTROL, "no-store").body(bytes);
    }

    @PostMapping(SPACE + "/refresh")
    public Object refresh(@PathVariable String space, HttpServletRequest request) {
        String agent = owner(space, request);
        JsonNode body = request.getContentLengthLong() == 0 || (request.getContentLengthLong() < 0 && request.getContentType() == null)
            ? REQUEST.createObjectNode() : body(request);
        fields(body, "skillId");
        return skills.refresh(agent, body.has("skillId") ? text(body, "skillId") : null, false);
    }

    @GetMapping("/effective")
    public Object effective(HttpServletRequest request, @RequestParam(defaultValue="EFFECTIVE") String view,
                            @RequestParam(required=false) String q, @RequestParam(defaultValue="1") int page,
                            @RequestParam(defaultValue="20") int pageSize) {
        return skills.effective(owner("private", request), view, q, page, pageSize);
    }

    @GetMapping(SPACE + "/history")
    public Object history(@PathVariable String space, HttpServletRequest request, @RequestParam(required=false) String skillId,
                          @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int pageSize) {
        String agent = owner(space, request);
        skills.agent(agent);
        return skills.versions.history(agent, skillId, page, pageSize);
    }

    @PutMapping("/public/{id}/preference")
    public Object preference(@PathVariable String id, HttpServletRequest request) {
        return skills.preference(owner("private", request), id, body(request));
    }

    @PostMapping(SPACE + "/previews")
    public Object preview(@PathVariable String space, HttpServletRequest request) {
        String agent = owner(space, request);
        var input = body(request);
        synchronized (skills) {
            return skills.previews.preview(agent, input);
        }
    }

    @GetMapping(SPACE + "/previews/{previewId}")
    public Object getPreview(@PathVariable String space, @PathVariable String previewId, HttpServletRequest request) {
        synchronized (skills) {
            return skills.previews.get(owner(space, request), previewId, false);
        }
    }

    @PostMapping(SPACE + "/previews/{previewId}/confirm")
    public Object confirm(@PathVariable String space, @PathVariable String previewId, HttpServletRequest request) throws IOException {
        if (request.getInputStream().read() != -1) {
            throw invalid("body", "确认预览不能附带正文");
        }
        synchronized (skills) {
            return skills.previews.get(owner(space, request), previewId, true);
        }
    }

    @PostMapping(SPACE + "/scans")
    public Object scan(@PathVariable String space, HttpServletRequest request) {
        String agent = owner(space, request);
        var input = body(request);
        synchronized (skills) {
            return skills.scans.scan(agent, input);
        }
    }

    @GetMapping(SPACE + "/scans/{scanId}")
    public Object getScan(@PathVariable String space, @PathVariable String scanId, HttpServletRequest request) {
        synchronized (skills) {
            return skills.scans.get(owner(space, request), scanId);
        }
    }

    @PostMapping(SPACE + "/scans/{scanId}/confirm")
    public Object confirmScan(@PathVariable String space, @PathVariable String scanId, HttpServletRequest request) {
        String agent = owner(space, request);
        var input = body(request);
        synchronized (skills) {
            return skills.scans.confirm(agent, scanId, input);
        }
    }
}
