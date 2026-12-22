package com.naura.rfq.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.config.properties.OfficeProperties;
import jakarta.annotation.PostConstruct;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Optional;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@Slf4j
@NoArgsConstructor
public class OfficeFileStore {
    public record Document(String id, String name, String fileType, String projectId, String fileId,
                           String sourceVersion, String accessHash, String key, long revision,
                           String savedAt, String lastError, String digest, String lastCallback, java.util.List<String> processedCallbacks) {
        public Document { processedCallbacks = processedCallbacks == null ? java.util.List.of() : java.util.List.copyOf(processedCallbacks); }
    }
    private Path root;
    @Autowired
    private OfficeProperties properties;
    @Autowired
    private ObjectMapper json;

    public OfficeFileStore(OfficeProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
        initialize();
    }

    @PostConstruct
    private void initialize() {
        root = properties.storageDir().toAbsolutePath().normalize();
    }

    public Document read(String id) {
        try { return json.readValue(directory(id).resolve("metadata.json").toFile(), Document.class); }
        catch (java.io.IOException e) {
            log.error("读取 Office 文件元数据失败 errorType={}", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原文件尚未上传或已经移除");
        }
    }
    public Document authorize(String id, String access) {
        Document doc = read(id);
        if (access == null || !MessageDigest.isEqual(doc.accessHash().getBytes(java.nio.charset.StandardCharsets.UTF_8), hash(access.getBytes(java.nio.charset.StandardCharsets.UTF_8)).getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问此文档，请从原上传浏览器打开");
        }
        return doc;
    }
    public Path directory(String id) {
        if (id == null || !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文档不存在");
        }
        return root.resolve(id);
    }
    public Path file(Document doc, boolean original) { return directory(doc.id()).resolve(original ? "original" : "review-" + doc.revision()); }

    /**
     * 按来源文件（CustomerDocument.id）定位该项目、该文件、该来源版本下最新的 Craft 批阅稿。
     * 扫描根目录下所有合法 UUID 子目录的 metadata.json，按 savedAt / revision 降序取最新一条。
     * 元数据损坏的目录直接跳过，避免单个脏目录影响整次快照提交。
     */
    public Optional<Document> findLatestBySource(String projectId, String fileId, String sourceVersion) {
        if (projectId == null || fileId == null) { return Optional.empty(); }
        try (var stream = Files.list(root)) {
            return stream.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                    .map(name -> {
                        try { return json.readValue(directory(name).resolve("metadata.json").toFile(), Document.class); }
                        catch (Exception e) { return null; }
                    })
                    .filter(java.util.Objects::nonNull)
                    .filter(doc -> projectId.equals(doc.projectId()) && fileId.equals(doc.fileId()))
                    .filter(doc -> sourceVersion == null || sameSourceVersion(sourceVersion, doc.sourceVersion()))
                    // savedAt 为 ISO-8601 字符串，字典序即时间序；同一来源重开会生成新 UUID，需按保存时间再按修订号取最新。
                    .max(Comparator.comparing(Document::savedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                            .thenComparingLong(Document::revision));
        } catch (java.io.IOException e) {
            log.error("扫描 Craft 批阅稿目录失败 errorType={}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 兼容 "1" / "V1" / "v1.0" / "V1.0" 等常见版本字符串写法。 */
    private static boolean sameSourceVersion(String expected, String actual) {
        if (expected.equals(actual)) { return true; }
        if (actual == null) { return false; }
        return normalizeVersion(expected).equals(normalizeVersion(actual));
    }

    private static String normalizeVersion(String value) {
        String trimmed = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (trimmed.startsWith("V")) { trimmed = trimmed.substring(1); }
        if (trimmed.endsWith(".0")) { trimmed = trimmed.substring(0, trimmed.length() - 2); }
        return trimmed;
    }

    /** 返回指定文档、指定修订号的不可变批阅稿文件路径 review-{revision}。 */
    public Path reviewFile(String id, long revision) { return directory(id).resolve("review-" + revision); }

    /** 读取锁定批阅稿字节；expectedDigest 非空时校验 SHA-256，缺失或校验失败抛 409。 */
    public byte[] readReviewBytes(String id, long revision, String expectedDigest) {
        Path target = reviewFile(id, revision);
        byte[] bytes;
        try { bytes = Files.readAllBytes(target); }
        catch (java.io.IOException e) {
            throw new BusinessException(409, "已锁定的 Word 批阅稿缺失或已损坏，请重新提交审批");
        }
        if (expectedDigest != null && !expectedDigest.isBlank() && !expectedDigest.equals(hash(bytes))) {
            throw new BusinessException(409, "已锁定的 Word 批阅稿缺失或已损坏，请重新提交审批");
        }
        return bytes;
    }
    public void create(Document doc, byte[] content) throws java.io.IOException {
        create(doc, content, content);
    }
    public void create(Document doc, byte[] original, byte[] review) throws java.io.IOException {
        Files.createDirectories(directory(doc.id()));
        atomic(directory(doc.id()).resolve("original"), original);
        atomic(file(doc, false), review);
        write(doc);
    }
    public void write(Document doc) throws java.io.IOException { atomic(directory(doc.id()).resolve("metadata.json"), json.writeValueAsBytes(doc)); }
    public void save(Document doc, byte[] content) throws java.io.IOException { atomic(file(doc, false), content); write(doc); }
    private void atomic(Path target, byte[] content) throws java.io.IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".writing-", ".tmp");
        try {
            Files.write(temporary, content);
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) {
                log.error("原子替换 Office 文件失败，改用普通替换", e);
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }
    public static String hash(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (Exception e) {
            log.error("计算 Office 文件的 SHA-256 摘要失败", e);
            throw new IllegalStateException(e);
        }
    }
}
