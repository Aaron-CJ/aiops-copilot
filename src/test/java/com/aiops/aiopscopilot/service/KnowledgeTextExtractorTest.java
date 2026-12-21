package com.aiops.aiopscopilot.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.junit.jupiter.api.Test;

import com.aiops.aiopscopilot.common.exception.BusinessException;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgeTextExtractorTest {

    private final KnowledgeTextExtractor extractor = new KnowledgeTextExtractor();

    @Test
    void extractsUtf8TextAndMarkdown() {
        String text = extractor.extract("值班手册.md", "值班交接需要确认告警和未完成任务。".getBytes());
        assertTrue(text.contains("值班交接需要确认告警和未完成任务"));
    }

    @Test
    void extractsPdfTextLayer() throws IOException {
        byte[] pdf;
        try (PDDocument document = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(48, 700);
                content.showText("Backup before database migration");
                content.endText();
            }
            document.save(out);
            pdf = out.toByteArray();
        }

        String text = extractor.extract("migration.pdf", pdf);
        assertTrue(text.contains("Backup before database migration"));
    }

    @Test
    void extractsDocxText() throws IOException {
        byte[] docx;
        try (XWPFDocument document = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph paragraph = document.createParagraph();
            XWPFRun run = paragraph.createRun();
            run.setText("打印机卡纸时先关闭电源再取出纸张");
            document.write(out);
            docx = out.toByteArray();
        }

        String text = extractor.extract("printer.docx", docx);
        assertTrue(text.contains("打印机卡纸时先关闭电源再取出纸张"));
    }

    @Test
    void rejectsUnsupportedExtensionAndFakePdf() {
        assertThrows(BusinessException.class,
                () -> extractor.extract("notes.exe", "plain".getBytes()));
        assertThrows(BusinessException.class,
                () -> extractor.extract("fake.pdf", "not a pdf".getBytes()));
    }
}