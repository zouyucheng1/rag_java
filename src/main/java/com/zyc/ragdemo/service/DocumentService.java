package com.zyc.ragdemo.service;

import com.zyc.ragdemo.exception.BizException;
import com.zyc.ragdemo.reader.ParagraphTextReader;
import org.springframework.ai.chat.ChatClient;
import org.springframework.ai.chat.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.zyc.ragdemo.reader.ParagraphTextReader.END_PARAGRAPH_NUMBER;
import static com.zyc.ragdemo.reader.ParagraphTextReader.START_PARAGRAPH_NUMBER;

@Service
public class DocumentService {

	@Autowired
	private VectorStore vectorStore;

	@Autowired
	private ChatClient chatClient;

	// 支持的文件后缀白名单
	private static final Set<String> ALLOW_SUFFIX = Set.of("txt", "pdf", "docx", "doc", "json");
	private static final int MAX_CONTEXT_TOKEN = 3000;

	public void uploadDocument(MultipartFile file) {
		if (file == null || file.isEmpty()) {
			throw new BizException("上传文件不能为空");
		}

		String originalName = file.getOriginalFilename();
		if (originalName == null || originalName.isBlank()) {
			throw new BizException("文件名不能为空");
		}

		int dotIndex = originalName.lastIndexOf(".");
		if (dotIndex == -1) {
			throw new BizException("文件缺少扩展名");
		}

		String suffix = originalName.substring(dotIndex + 1).toLowerCase();
		if (!ALLOW_SUFFIX.contains(suffix)) {
			throw new BizException("不支持该文件类型，仅支持：" + ALLOW_SUFFIX);
		}

		List<Document> docs;
		try {
			byte[] bytes = file.getBytes();

			// 重写 getFilename()，避免 ParagraphTextReader 读取到的 source 元数据为 null
			ByteArrayResource resource = new ByteArrayResource(bytes) {
				@Override
				public String getFilename() {
					return originalName;
				}
			};

			if ("pdf".equals(suffix)) {
				PagePdfDocumentReader reader = new PagePdfDocumentReader(
						resource,
						PdfDocumentReaderConfig.builder().withPagesPerDocument(1).build()
				);
				docs = reader.get();
			} else if ("txt".equals(suffix)) {
				ParagraphTextReader reader = new ParagraphTextReader(resource, 5);
				reader.getCustomMetadata().put("filename", originalName);
				docs = reader.get();
			} else {
				TikaDocumentReader tika = new TikaDocumentReader(resource);
				docs = tika.get();
			}
		} catch (BizException e) {
			throw e;
		} catch (Exception e) {
			throw new BizException("文档解析失败：" + e.getMessage());
		}

		if (docs == null || docs.isEmpty()) {
			throw new BizException("文档解析结果为空，请检查文件内容");
		}

		vectorStore.add(docs);
	}

	private List<Document> mergeDocuments(List<Document> documentList) {
		List<Document> mergeDocuments = new ArrayList<>();
		Map<String, List<Document>> documentMap = documentList.stream()
				.collect(Collectors.groupingBy(item ->
						String.valueOf(item.getMetadata().getOrDefault("source", "unknown"))
				));

		for (Map.Entry<String, List<Document>> entry : documentMap.entrySet()) {
			List<Document> list = entry.getValue();

			int maxParagraphNum = list.stream()
					.max(Comparator.comparingInt(d ->
							(int) d.getMetadata().getOrDefault(END_PARAGRAPH_NUMBER, 0)))
					.map(d -> (int) d.getMetadata().getOrDefault(END_PARAGRAPH_NUMBER, 0))
					.orElse(0);

			if (maxParagraphNum <= 0) {
				continue;
			}

			String[] paragraphs = new String[maxParagraphNum];
			int minParagraphNum = Integer.MAX_VALUE;

			for (Document doc : list) {
				String[] tempPs = doc.getContent().split("\n");
				int start = (int) doc.getMetadata().getOrDefault(START_PARAGRAPH_NUMBER, 1);
				if (start < minParagraphNum) {
					minParagraphNum = start;
				}
				System.arraycopy(tempPs, 0, paragraphs, start - 1, tempPs.length);
			}

			String content = String.join("\n", Arrays.stream(paragraphs).filter(Objects::nonNull).toList());
			Document mergeDoc = new Document(content);
			mergeDoc.getMetadata().putAll(list.get(0).getMetadata());
			mergeDoc.getMetadata().put(START_PARAGRAPH_NUMBER, minParagraphNum);
			mergeDoc.getMetadata().put(END_PARAGRAPH_NUMBER, maxParagraphNum);
			mergeDocuments.add(mergeDoc);
		}

		return mergeDocuments;
	}

	public List<Document> search(String keyword) {
		SearchRequest req = SearchRequest.query(keyword).withTopK(5);
		return mergeDocuments(vectorStore.similaritySearch(req));
	}

	public String chat(String message) {
		List<Document> documents = search(message);
		String rawContext = documents.stream()
				.map(Document::getContent)
				.collect(Collectors.joining("\n"));

		// 简单截断，防止超长上下文
		String context = rawContext.length() > MAX_CONTEXT_TOKEN
				? rawContext.substring(0, MAX_CONTEXT_TOKEN)
				: rawContext;

		String promptTemplate = """
                你是文档问答助手，请严格基于提供的上下文回答问题。
                如果上下文没有相关信息，请直接回答：我不知道。
                问题：%s
                上下文：%s
                """;

		Prompt prompt = new Prompt(String.format(promptTemplate, message, context));
		ChatResponse response = chatClient.call(prompt);
		return response.getResult().getOutput().getContent();
	}
}