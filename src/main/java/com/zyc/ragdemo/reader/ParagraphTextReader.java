package com.zyc.ragdemo.reader;

import cn.hutool.core.collection.ListUtil;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentReader;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class ParagraphTextReader implements DocumentReader {

	public static final String CHARSET_METADATA = "charset";
	public static final String SOURCE_METADATA = "source";
	public static final String START_PARAGRAPH_NUMBER = "startParagraphNumber";
	public static final String END_PARAGRAPH_NUMBER = "endParagraphNumber";

	private static final int DEFAULT_WINDOW_SIZE = 1;

	private final Resource resource;
	private Charset charset = StandardCharsets.UTF_8;
	private int windowSize = DEFAULT_WINDOW_SIZE;
	private final Map<String, Object> customMetadata = new HashMap<>();

	public ParagraphTextReader(String resourceUrl) {
		this(new DefaultResourceLoader().getResource(resourceUrl));
	}

	public ParagraphTextReader(Resource resource) {
		Objects.requireNonNull(resource, "The Spring Resource must not be null");
		this.resource = resource;
	}

	public ParagraphTextReader(String resourceUrl, int windowSize) {
		this(new DefaultResourceLoader().getResource(resourceUrl), windowSize);
	}

	public ParagraphTextReader(Resource resource, int windowSize) {
		Objects.requireNonNull(resource, "The Spring Resource must not be null");
		this.resource = resource;
		this.windowSize = windowSize;
	}

	public void setCharset(Charset charset) {
		Objects.requireNonNull(charset, "The charset must not be null");
		this.charset = charset;
	}

	public Charset getCharset() {
		return this.charset;
	}

	public Map<String, Object> getCustomMetadata() {
		return this.customMetadata;
	}

	@Override
	public List<Document> get() {
		try {
			List<Document> readDocuments = new ArrayList<>();
			String document = StreamUtils.copyToString(this.resource.getInputStream(), this.charset);

			this.customMetadata.put(CHARSET_METADATA, this.charset.name());
			// 修改点1：对 filename 做判空，避免 metadata 中出现 null
			String filename = this.resource.getFilename();
			this.customMetadata.put(SOURCE_METADATA, filename != null && !filename.isBlank() ? filename : "unknown");

			List<String> paragraphs = Arrays.asList(document.split("\n"));
			int startIndex = 0;
			int endIndex = startIndex + this.windowSize;

			if (endIndex > paragraphs.size()) {
				readDocuments.add(this.toDocument(paragraphs, startIndex + 1, paragraphs.size()));
			} else {
				for (; endIndex <= paragraphs.size(); startIndex++, endIndex++) {
					readDocuments.add(this.toDocument(
							ListUtil.sub(paragraphs, startIndex, endIndex),
							startIndex + 1,
							endIndex
					));
				}
			}
			return readDocuments;
		} catch (IOException e) {
			throw new RuntimeException("文件读取失败", e);
		}
	}

	private Document toDocument(List<String> paragraphList, int startParagraphNum, int endParagraphNum) {
		Document doc = new Document(String.join("\n", paragraphList));
		doc.getMetadata().putAll(this.customMetadata);
		doc.getMetadata().put(START_PARAGRAPH_NUMBER, startParagraphNum);
		doc.getMetadata().put(END_PARAGRAPH_NUMBER, endParagraphNum);
		return doc;
	}
}