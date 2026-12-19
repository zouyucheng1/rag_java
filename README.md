# 基于 Spring Boot 与 RAG 的开源技术文档智能问答系统

## 前言

本项目为毕业设计项目，基于 Spring AI + Ollama + pgvector 搭建本地 RAG 文档问答系统。RAG 检索增强生成是当前大模型落地的主流方案，针对大语言模型知识时效性不足、容易产生幻觉、无法读取私有文档等痛点，先从本地文档中检索相关片段，再把检索内容作为上下文放进提示词，交由大模型基于资料回答。整体流程分为两个阶段：

1. **数据准备**：文档文本经过 Embedding 模型转为向量，存入向量数据库；
2. **用户提问**：问题向量化，在向量库做相似度检索，拿到匹配段落，组装提示词交给大模型生成答案。

预览

查看代码

```
graph LR  
    
    user[用户] --> question[问题]
    doc[文档文本] --> embedding[Embedding Model]  
    embedding --> docVector[文档向量]
    docVector --> VectorDatabase[向量数据库]
    question[问题] --> embedding[Embedding Model] 
    embedding --> questionVector[问题向量]
    questionVector --> VectorDatabase[向量数据库]
    VectorDatabase --> docParagraph[匹配文本段落]
    docParagraph --> prompt[提示词组装]
    prompt --> llm[大模型]
    llm --> answer[答案]
    answer --> user[用户]
    
    style doc fill:#98FB98;
    style docVector fill:#98FB98;
    style user fill:#FF8C00;
    style question fill:#FF8C00;
    style questionVector fill:#FF8C00;
    style docParagraph fill:#FF8C00;
    style prompt fill:#FF8C00;
    style answer fill:#FF8C00;
```

项目业务逻辑依托 Spring AI 实现，Spring AI 支持对接 Ollama 完成对话与向量化，同时支持 pgvector 作为向量存储。本项目选用组件如下：

模型运行工具：Ollama

embedding 模型： mofanke/dmeta-embedding-zh（中文文档适配效果较好）

大模型：qwen:7b（中文问答能力优秀）

向量数据库：pgvector（PostgreSQL 扩展）

## 环境准备

### Ollama 和模型

本地先安装 Ollama。

拉取对话大模型：

```
ollama run qwen:7b
```

拉取中文 Embedding 模型：

```
ollama pull mofanke/dmeta-embedding-zh
```

### pgvector

pgvector 是 PostgreSQL 的扩展，支持向量存储与相似度检索。提供两种常用 ANN 索引：IVFFlat、HNSW，用来加速向量检索。

相似度运算符：

- `<->`：欧几里得距离
- `<#>`：负内积
- `<=>`：余弦距离

使用 Docker 快速部署 pgvector：

```
docker run --name pgvector \
    -e POSTGRES_PASSWORD=postgres \
    -p 5432:5432 \
    -d pgvector/pgvector:pg16
```

## 业务实现

### 数据准备

Spring AI 自带 `TextReader` 直接读取全部文本，没有分段逻辑，对检索效果影响较大。本项目自定义 `ParagraphTextReader`，按换行分割段落，采用滑动窗口方式切块，提升上下文连贯性。

```
/**
 * 默认窗口大小，为1
 */
private static final int DEFAULT_WINDOW_SIZE = 1;

/**
 * 窗口大小，为段落的数量，用于滚动读取
 */
private int windowSize = DEFAULT_WINDOW_SIZE;

public static final String START_PARAGRAPH_NUMBER = "startParagraphNumber";
public static final String END_PARAGRAPH_NUMBER = "endParagraphNumber";

/**
 * 读取文本内容,并根据换行进行分段,采用窗口模式,窗口为段落的数量
 *
 * @return 文档信息列表
 */
@Override
public List<Document> get() {
    try {
        List<Document> readDocuments = new ArrayList<>();
        String document = StreamUtils.copyToString(this.resource.getInputStream(), this.charset);

        this.customMetadata.put(CHARSET_METADATA, this.charset.name());
        this.customMetadata.put(SOURCE_METADATA, this.resource.getFilename());

        List<String> paragraphs = Arrays.asList(document.split("\n"));

        int startIndex = 0;
        int endIndex = startIndex + this.windowSize;
        if (endIndex > paragraphs.size()) {
            readDocuments.add(this.toDocument(paragraphs, startIndex + 1, paragraphs.size()));
        } else {
            for (; endIndex <= paragraphs.size(); startIndex++, endIndex++) {
                readDocuments.add(this.toDocument(ListUtil.sub(paragraphs, startIndex, endIndex), startIndex + 1, endIndex));
            }
        }
        return readDocuments;
    } catch (IOException e) {
        throw new RuntimeException(e);
    }
}

/**
 * 封装段落成文档
 * @param paragraphList 段落内容列表
 * @param startParagraphNum 开始段落编码
 * @param endParagraphNum 结束段落编码
 * @return 文档信息
 */
private Document toDocument(List<String> paragraphList, int startParagraphNum, int endParagraphNum) {
    Document doc = new Document(String.join("\n", paragraphList));
    doc.getMetadata().putAll(this.customMetadata);
    doc.getMetadata().put(START_PARAGRAPH_NUMBER, startParagraphNum);
    doc.getMetadata().put(END_PARAGRAPH_NUMBER, endParagraphNum);
    return doc;
}
```

文件上传接口接收 TXT 文档：

```
@PostMapping("/upload")
public ResponseEntity upload(MultipartFile file) {
    documentService.uploadDocument(file);
    return ResponseEntity.ok("success");
}
```

文档服务实现保存、解析、向量入库：

```
@Autowired
private VectorStore vectorStore;

private static final String PATH = "D:\\demo\\ai\\path\\";

public void uploadDocument(MultipartFile file) {
    String textResource = file.getOriginalFilename();
    if (!textResource.endsWith(".txt")) {
        throw new RuntimeException("只支持txt格式文件");
    }
    String filepath = PATH + textResource;
    File file1 = new File(filepath);
    if(file1.exists()){
        throw new RuntimeException("文件已存在");
    }
    try {
        file.transferTo(file1);
    } catch (Exception e) {
        e.printStackTrace();
    }
    List<Document> documentList = paragraphTextReader(file1);
    vectorStore.add(documentList);
}

private List<Document> paragraphTextReader(File file) {
    List<Document> docs = null;
    try {
        ParagraphTextReader reader = new ParagraphTextReader(new FileUrlResource(file.toURI().toURL()), 5);
        reader.getCustomMetadata().put("filename", file.getName());
        reader.getCustomMetadata().put("filepath", file.getAbsolutePath());
        docs = reader.get();
    } catch (Exception e) {
        e.printStackTrace();
    }
    return docs;
}
```

### 用户提问

检索得到的是滑动窗口切分后的片段，需要对同一份文档的结果合并，再组装上下文交给大模型。

```
/**
 * 合并文档列表
 * @param documentList 文档列表
 * @return 合并后的文档列表
 */
private List<Document> mergeDocuments(List<Document> documentList) {
    List<Document> mergeDocuments = new ArrayList<>();
    Map<String, List<Document>> documentMap = documentList.stream().collect(Collectors.groupingBy(item -> (String) item.getMetadata().get("source")));
    for (Entry<String, List<Document>> docListEntry : documentMap.entrySet()) {
       int maxParagraphNum = (int) docListEntry.getValue()
             .stream().max(Comparator.comparing(item -> (int) item.getMetadata().get(END_PARAGRAPH_NUMBER))).get().getMetadata().get(END_PARAGRAPH_NUMBER);
       String[] paragraphs = new String[maxParagraphNum];
       int minParagraphNum = maxParagraphNum;
       for (Document document : docListEntry.getValue()) {
          String[] tempPs = document.getContent().split("\n");
          int startParagraphNumber = (int) document.getMetadata().get(START_PARAGRAPH_NUMBER);
          if (minParagraphNum > startParagraphNumber) {
             minParagraphNum = startParagraphNumber;
          }
          System.arraycopy(tempPs, 0, paragraphs, startParagraphNumber-1, tempPs.length);
       }
       Document mergeDoc = new Document(ArrayUtil.join(ArrayUtil.removeNull(paragraphs), "\n"));
       mergeDoc.getMetadata().putAll(docListEntry.getValue().get(0).getMetadata());
       mergeDoc.getMetadata().put(START_PARAGRAPH_NUMBER, minParagraphNum);
       mergeDoc.getMetadata().put(END_PARAGRAPH_NUMBER, maxParagraphNum);
       mergeDocuments.add(mergeDoc);
    }
    return mergeDocuments;
}

public List<Document> search(String keyword) {
    return mergeDocuments(vectorStore.similaritySearch(keyword));
}
```

问答逻辑与提示词封装：

```
public String chat(String message) {
    List<Document> documents = search(message);
    String content = documents.stream()
          .map(Document::getContent)
          .collect(Collectors.joining("\n"));
    String chatResponse = ollamaChatClient.call(getChatPrompt2String(message, content));
    return chatResponse;
}

private String getChatPrompt2String(String message, String context) {
    String promptText = """
          请用仅用以下内容回答"%s":
          %s
          """;
    return String.format(promptText, message, context);
}
```

问答接口：

```
@GetMapping("/chat")
public ResponseEntity chat(@RequestParam String message) {
    return ResponseEntity.ok(documentService.chat(message));
}
```

配置文件 `application.yml`：

```
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/postgres
    username: postgres
    password: postgres
  ai:
    vectorstore:
      pgvector:
        dimensions: 768
    ollama:
      base-url: http://localhost:11434
      chat:
        model: qwen:7b
      embedding:
        model: mofanke/dmeta-embedding-zh
```

测试向量维度：

```
@Autowired
private EmbeddingClient embeddingClient;

@Test
void embeddingDimensionsTest(){
    System.out.println(embeddingClient.dimensions());
}
```

## 测试

### 上传数据

准备 TXT 文档，使用 Postman 调用 `/upload` 上传。项目启动后 Spring AI 会自动创建 `vector_store` 表；自动建表失败可以手动执行：

```
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS hstore;
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

CREATE TABLE IF NOT EXISTS vector_store (
    id uuid DEFAULT uuid_generate_v4() PRIMARY KEY,
    content text,
    metadata json,
    embedding vector(768)
);

CREATE INDEX ON vector_store USING HNSW (embedding vector_cosine_ops);
```

上传完成后，可以连接数据库查看向量数据。

### 问答测试

调用 `/chat?message=你的问题` 进行问答。CPU 本地运行大模型速度较慢，有显卡环境可以加速推理。

## 总结

Spring AI 结合 Ollama 与 pgvector 可以快速搭建一套文档问答 RAG 系统。RAG 的回答效果受文档切分策略、Embedding 模型、检索质量、提示词模板、大模型能力共同影响，后续优化可以从这些方向入手。

## 参考

- pgvector、Spring AI 官方文档
- Ollama、Qwen、dmeta-embedding-zh 官方资料