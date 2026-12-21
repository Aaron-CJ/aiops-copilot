package com.aiops.aiopscopilot.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.jspecify.annotations.NullMarked;
import org.springframework.stereotype.Service;

import com.aiops.aiopscopilot.common.exception.BusinessException;

/**
 * 知识库资料上传解析：把 PDF / Word / TXT / Markdown 统一转成可切片的纯文本。
 * <p>
 * 纯本地解析，不依赖 OCR；扫描版 PDF 没有文本层时会给出明确提示，让用户转成文字版或直接粘贴。
 * 二进制格式先检查扩展名与文件头，再交给 PDFBox / POI，避免把任意文件塞给解析器。
 */
@Service
@NullMarked
public class KnowledgeTextExtractor {

    public static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;
    public static final long MAX_TEXT_UPLOAD_BYTES = 2L * 1024 * 1024;
    public static final int MAX_PDF_PAGES = 80;

    public String extract(String filename, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(400, "文件为空");
        }
        if (bytes.length > MAX_UPLOAD_BYTES) {
            throw new BusinessException(400, "单个文件不能超过 10MB");
        }
        String name = filename == null ? "" : filename.strip();
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) {
            return extractPdf(bytes);
        }
        if (lower.endsWith(".docx")) {
            requireZipHeader(bytes);
            return extractDocx(bytes);
        }
        if (lower.endsWith(".doc")) {
            requireOleHeader(bytes);
            return extractDoc(bytes);
        }
        if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")) {
            return extractText(bytes);
        }
        throw new BusinessException(400, "目前支持 PDF、Word（.docx / .doc）、TXT、Markdown 文件");
    }

    private static String extractPdf(byte[] bytes) {
        requirePdfHeader(bytes);
        try (PDDocument document = Loader.loadPDF(bytes)) {
            int pageCount = document.getNumberOfPages();
            if (pageCount <= 0) {
                throw new BusinessException(400, "PDF 没有可用页面");
            }
            if (pageCount > MAX_PDF_PAGES) {
                throw new BusinessException(400, "PDF 最多支持 " + MAX_PDF_PAGES + " 页，当前 " + pageCount + " 页");
            }
            List<String> pages = new ArrayList<>(pageCount);
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            for (int page = 1; page <= pageCount; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                pages.add(cleanText(stripper.getText(document)));
            }
            String text = joinPages(pages);
            if (text.isBlank()) {
                throw new BusinessException(400,
                        "PDF 中没有可提取的文字；如果是扫描件，请先转成文字版 PDF，或把文字粘贴到文本框添加");
            }
            return text;
        } catch (InvalidPasswordException e) {
            throw new BusinessException(400, "PDF 已加密，请先解除密码后再上传");
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new BusinessException(400, "PDF 解析失败：" + rootMessage(e));
        }
    }

    private static String extractDocx(byte[] bytes) {
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes));
             XWPFWordExtractor extractor = new XWPFWordExtractor(document)) {
            String text = cleanText(extractor.getText());
            if (text.isBlank()) {
                throw new BusinessException(400, "Word 文档中没有可提取的文字");
            }
            return text;
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new BusinessException(400, "Word（.docx）解析失败：" + rootMessage(e));
        }
    }

    private static String extractDoc(byte[] bytes) {
        try (HWPFDocument document = new HWPFDocument(new ByteArrayInputStream(bytes));
             WordExtractor extractor = new WordExtractor(document)) {
            String text = cleanText(extractor.getText());
            if (text.isBlank()) {
                throw new BusinessException(400, "Word 文档中没有可提取的文字");
            }
            return text;
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new BusinessException(400, "Word（.doc）解析失败：" + rootMessage(e));
        }
    }

    private static String extractText(byte[] bytes) {
        if (bytes.length > MAX_TEXT_UPLOAD_BYTES) {
            throw new BusinessException(400, "TXT / Markdown 文件不能超过 2MB");
        }
        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new BusinessException(400, "文件不是 UTF-8 文本，请另存为 UTF-8 后重试");
        }
        String text = cleanText(decoded);
        if (text.isBlank()) {
            throw new BusinessException(400, "文档内容不能为空");
        }
        return text;
    }

    private static void requirePdfHeader(byte[] bytes) {
        if (bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F') {
            throw new BusinessException(400, "文件内容不是有效的 PDF");
        }
    }

    private static void requireZipHeader(byte[] bytes) {
        // .docx 是 ZIP 容器；只校验前 4 字节，真正的 OOXML 结构由 POI 继续校验。
        if (bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') {
            throw new BusinessException(400, "文件内容不是有效的 .docx");
        }
    }

    private static void requireOleHeader(byte[] bytes) {
        // 旧版 .doc 是 OLE2 复合文档，头 8 字节为 D0 CF 11 E0 A1 B1 1A E1。
        if (bytes.length < 8 || (bytes[0] & 0xFF) != 0xD0 || (bytes[1] & 0xFF) != 0xCF
                || (bytes[2] & 0xFF) != 0x11 || (bytes[3] & 0xFF) != 0xE0) {
            throw new BusinessException(400, "文件内容不是有效的 .doc");
        }
    }

    private static String joinPages(List<String> pages) {
        StringBuilder joined = new StringBuilder();
        for (String page : pages) {
            if (page.isBlank()) {
                continue;
            }
            if (!joined.isEmpty()) {
                joined.append("\n\n");
            }
            joined.append(page);
        }
        return joined.toString().strip();
    }

    private static String cleanText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n').replace('\u00A0', ' ');
        normalized = normalized.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        normalized = normalized.replaceAll("[\\t\\x0B\\f]+", " ");
        normalized = normalized.replaceAll(" *\\n *", "\n");
        normalized = normalized.replaceAll("\\n{3,}", "\n\n");
        return normalized.strip();
    }

    private static String rootMessage(Throwable error) {
        Throwable cursor = error;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        String message = cursor.getMessage();
        return message == null || message.isBlank() ? cursor.getClass().getSimpleName() : message;
    }
}