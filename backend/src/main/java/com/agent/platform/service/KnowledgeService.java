package com.agent.platform.service;

import com.agent.platform.embedding.HttpEmbeddingModel;
import com.agent.platform.entity.AiChunk;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 知识库服务(阶段 4:RAG 全链路)
 *
 * 文档上传 → 文本切分 → 本地 embedding → 入库(SimpleVectorStore)
 * → 检索(余弦相似度 top-k)→ 智能体引用回答
 *
 * 向量库选型:SimpleVectorStore(Spring AI 内置,内存 + 本地 JSON 持久化)。
 * 文档量小(<几百份)完全够用;将来量大了换 Chroma/FAISS 只改一行。
 */
@Slf4j
@Service
public class KnowledgeService {

    /** 检索结果(前端/工具回显用) */
    public record KbHit(String filename, Integer chunkIndex, String content, Double score) {
    }

    private final HttpEmbeddingModel embeddingModel;
    private final DocumentMapper documentMapper;
    private final ChunkMapper chunkMapper;
    private SimpleVectorStore vectorStore;

    @Value("${kb.upload-dir:./data/kb/uploads}")
    private String uploadDir;

    @Value("${kb.vector-store-path:./data/kb/vector-store.json}")
    private String vectorStorePath;

    @Value("${kb.chunk-size:300}")
    private int chunkSize;

    @Value("${kb.chunk-overlap:50}")
    private int chunkOverlap;

    @Value("${kb.top-k:3}")
    private int defaultTopK;

    /** 构造器注入:本地 embedding 客户端 + 文档 Mapper + 片段 Mapper */
    public KnowledgeService(HttpEmbeddingModel embeddingModel,
                            DocumentMapper documentMapper,
                            ChunkMapper chunkMapper) {
        this.embeddingModel = embeddingModel;
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
    }

    /** 启动时加载向量库持久化文件(没有就新建空库) */
    @PostConstruct
    public void init() throws IOException {
        // 构建基于本地 embedding 模型的内存向量库(入库与检索的向量计算都委托给它)
        vectorStore = SimpleVectorStore.builder(embeddingModel).build();
        File storeFile = new File(vectorStorePath);
        if (storeFile.exists()) {
            vectorStore.load(storeFile);
            log.info("向量库已从 {} 加载", storeFile.getAbsolutePath());
        }
    }

    // ==================== 上传文档 ====================

    /**
     * 上传文档:保存文件 → 切分 → 向量化 → 入库
     */
    public AiDocument upload(MultipartFile file) throws IOException {
        String filename = file.getOriginalFilename();
        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        String lower = filename.toLowerCase();
        if (!lower.endsWith(".txt") && !lower.endsWith(".md")) {
            throw new IllegalArgumentException("仅支持 txt / md 文档");
        }

        // 1. 保存原始文件(时间戳前缀防重名)
        Files.createDirectories(Path.of(uploadDir));
        String savedName = System.currentTimeMillis() + "_" + filename;
        Path savedPath = Path.of(uploadDir, savedName);
        file.transferTo(savedPath);

        // 2. 读文本 + 切分
        String text = Files.readString(savedPath, StandardCharsets.UTF_8);
        List<String> chunks = split(text);
        log.info("文档 {} 切分为 {} 个片段", filename, chunks.size());

        // 3. 先落文档记录(拿 docId)
        AiDocument doc = new AiDocument();
        doc.setFilename(filename);
        // 先落一条 status=0(处理中)的记录,借此拿到自增 docId,后面的 chunkId 命名依赖它
        doc.setStatus(0);
        documentMapper.insert(doc);

        try {
            // 4. 构建 Spring AI Document 并向量化入库
            List<Document> aiDocs = new ArrayList<>();
            List<AiChunk> chunkRows = new ArrayList<>();
            for (int i = 0; i < chunks.size(); i++) {
                // chunkId 固定格式 doc-{docId}-{index}:删除向量、引用溯源都靠它关联
                String chunkId = "doc-" + doc.getId() + "-" + i;
                aiDocs.add(new Document(chunkId, chunks.get(i),
                        Map.of("docId", doc.getId(), "filename", filename, "chunkIndex", i)));
                AiChunk row = new AiChunk();
                row.setDocId(doc.getId());
                row.setChunkIndex(i);
                row.setChunkId(chunkId);
                row.setContent(chunks.get(i));
                chunkRows.add(row);
            }
            vectorStore.add(aiDocs);          // 这里内部会调 embedding 微服务
            chunkMapper.insert(chunkRows);     // MyBatis-Plus 支持批量插入
            // 向量库内容落盘为本地 JSON,重启后由 init() 加载
            vectorStore.save(new File(vectorStorePath));
            log.info("文档 {} 向量化入库完成: {} 个片段", filename, chunks.size());

            doc.setChunkCount(chunks.size());
            doc.setStatus(1);
            documentMapper.updateById(doc);
        } catch (Exception e) {
            // 嵌入失败(如微服务没启动):标记失败,文档记录留着便于排查
            log.error("文档 {} 入库失败: {}", filename, e.getMessage());
            doc.setStatus(2);
            documentMapper.updateById(doc);
            throw new RuntimeException("知识库入库失败(embedding 服务是否已启动?): " + e.getMessage(), e);
        }
        return doc;
    }

    // ==================== 列表 / 删除 ====================

    /** 文档列表(最新上传的排前面) */
    public List<AiDocument> list() {
        return documentMapper.selectList(
                Wrappers.<AiDocument>lambdaQuery().orderByDesc(AiDocument::getId));
    }

    /** 删除文档:向量、片段记录、文件、文档记录全部清掉 */
    public void delete(Long docId) {
        // 先查出该文档的全部片段,拿到 chunkId 才能从向量库里精确删除
        List<AiChunk> rows = chunkMapper.selectList(
                Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getDocId, docId));
        if (!rows.isEmpty()) {
            vectorStore.delete(rows.stream().map(AiChunk::getChunkId).toList());
        }
        // 再删片段记录与文档记录,保证向量库/数据库两边一致
        chunkMapper.delete(Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getDocId, docId));
        documentMapper.deleteById(docId);
        try {
            vectorStore.save(new File(vectorStorePath));
        } catch (Exception e) {
            log.warn("向量库保存失败: {}", e.getMessage());
        }
        log.info("知识库文档已删除: docId={}, 片段 {} 个", docId, rows.size());
    }

    // ==================== 检索 ====================

    /** 语义检索:问题向量化 → 余弦相似度 top-k → 带来源返回 */
    public List<KbHit> search(String query, int topK) {
        // 把 query 先向量化,再与库内片段向量算余弦相似度,返回最相似的 topK 条(带相似度 score)
        List<Document> hits = vectorStore.similaritySearch(
                SearchRequest.builder().query(query).topK(topK).build());
        List<KbHit> result = new ArrayList<>();
        for (Document d : hits) {
            result.add(new KbHit(
                    String.valueOf(d.getMetadata().get("filename")),
                    (Integer) d.getMetadata().get("chunkIndex"),
                    d.getText(),
                    d.getScore()));
        }
        log.info("知识库检索: \"{}\" → {} 条", query, result.size());
        return result;
    }

    /** 当前配置的默认 top-k(知识库工具检索时使用,来自 application.yml 的 kb.top-k) */
    public int getDefaultTopK() {
        return defaultTopK;
    }

    // ==================== 文本切分 ====================

    /**
     * 简单段落切分(教学版,不引第三方切分器):
     *  1. 按空行切成段落
     *  2. 把段落到"每块约 chunkSize 字",块与块之间保留 chunkOverlap 重叠
     *     重叠的目的:落在切缝上的语义信息不丢(面试点:chunk 重叠窗口)
     */
    private List<String> split(String text) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        // 按"连续空行"切段落(正则含义:换行 + 任意空白 + 换行)
        for (String para : text.split("\\n\\s*\\n")) {
            para = para.trim();
            if (para.isEmpty()) continue;

            if (para.length() > chunkSize) {
                // 长段落:先收尾当前块,再滑窗硬切
                flush(current, chunks);
                for (int i = 0; i < para.length(); i += chunkSize - chunkOverlap) {
                    chunks.add(para.substring(i, Math.min(para.length(), i + chunkSize)));
                }
                continue;
            }
            if (current.length() + para.length() + 1 > chunkSize) {
                flush(current, chunks);
            }
            if (current.length() > 0) {
                current.append('\n');
            }
            current.append(para);
        }
        flush(current, chunks);
        return chunks;
    }

    /** 把当前累积的段落收尾成一个片段并清空缓冲区(段落装不下或段落结束时的收口动作) */
    private void flush(StringBuilder sb, List<String> chunks) {
        if (sb.length() > 0) {
            chunks.add(sb.toString());
            sb.setLength(0);
        }
    }
}
