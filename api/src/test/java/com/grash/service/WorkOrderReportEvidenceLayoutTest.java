package com.grash.service;

import com.grash.configuration.EmailConfiguration;
import com.grash.model.Comment;
import com.grash.model.Company;
import com.grash.model.File;
import com.grash.model.User;
import com.grash.model.WorkOrder;
import com.grash.model.enums.FileType;
import com.grash.model.enums.Language;
import com.grash.model.enums.Status;
import com.grash.repository.CommentRepository;
import com.grash.utils.Utils;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.thymeleaf.context.Context;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkOrderReportEvidenceLayoutTest {
    @Test
    void executionReportsAppearOnceAndNeverAsPhotoCaptionsInIndividualAndBulkPdfs() throws Exception {
        var tasks = mock(TaskService.class);
        var comments = mock(CommentRepository.class);
        var storage = mock(StorageService.class);
        var messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        var reports = new WorkOrderReportService(tasks, comments, messages, new Utils(), new PdfImageOptimizer());
        var configuration = new EmailConfiguration();
        var engine = configuration.thymeleafTemplateEngine(configuration.emailTemplateResolver());
        var user = new User();
        user.setCompany(new Company());
        user.getCompany().getCompanySettings().getGeneralPreferences().setLanguage(Language.PT_BR);
        var bodies = new ArrayList<Map<String, Object>>();
        for (int orderIndex = 0; orderIndex < 2; orderIndex++) {
            long id = 1357L + orderIndex;
            var order = new WorkOrder();
            order.setId(id);
            order.setCustomId("QA-RELATO-" + id);
            order.setTitle("QA - evidence layout");
            order.setStatus(Status.COMPLETE);
            var photos = new ArrayList<File>();
            for (int photoIndex = 0; photoIndex < 4; photoIndex++) {
                var photo = new File("photo-" + id + "-" + photoIndex + ".jpg",
                        "qa/" + id + "/" + photoIndex + ".jpg", FileType.IMAGE, null, false);
                photo.setId(id * 10 + photoIndex);
                photos.add(photo);
                when(storage.download(photo.getPath())).thenReturn(jpeg(orderIndex * 4 + photoIndex));
            }
            if (orderIndex == 0) {
                order.setSignature("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg(8)));
                order.setSignerName("QA SIGNER");
            }
            var comment = new Comment();
            comment.setContent("[Relato em campo] RELATO-EXCLUSIVO-" + id + " Implantacao do poste e passagem dos cabos.");
            comment.setFiles(photos);
            when(tasks.findByWorkOrder(id)).thenReturn(List.of());
            when(comments.findByWorkOrder_IdInAndContentStartingWithOrderByCreatedAtDesc(
                    List.of(id), "[Relato em campo]")).thenReturn(List.of(comment));
            var body = reports.buildWorkOrderReportVariables(order, storage);
            assertEquals(4, body.get("fieldEvidenceCount"));
            bodies.add(body);
        }

        for (String template : List.of("work-order-report", "work-orders-bulk-report")) {
            var variables = new HashMap<>(reports.buildCompanyReportVariables(user));
            variables.putAll(bodies.get(0));
            variables.put("workOrderReports", bodies);
            variables.put("customerLabel", "QA CUSTOMER");
            variables.put("periodStart", "01/10/2026");
            variables.put("periodEnd", "01/11/2026");
            var context = new Context(Locale.forLanguageTag("pt-BR"));
            context.setVariables(variables);
            String html = engine.process(template, context);
            int orderCount = template.equals("work-order-report") ? 1 : 2;
            for (int i = 0; i < orderCount; i++) {
                assertEquals(1, occurrences(html, "RELATO-EXCLUSIVO-" + (1357 + i)),
                        "Execution report must appear only in its section: " + template);
            }
            assertFalse(html.contains("class=\"evidence-caption\""), template);
            assertEquals(orderCount * 4, occurrences(html, "class=\"evidence-img\""));
            assertTrue(html.contains("QA SIGNER"));
            byte[] bytes = reports.renderPdf(html);
            try (var pdf = new com.itextpdf.kernel.pdf.PdfDocument(new com.itextpdf.kernel.pdf.PdfReader(
                    new ByteArrayInputStream(bytes)))) {
                var text = new StringBuilder();
                for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
                    text.append(com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor.getTextFromPage(pdf.getPage(page)));
                }
                for (int i = 0; i < orderCount; i++) {
                    assertEquals(1, occurrences(text.toString(), "RELATO-EXCLUSIVO-" + (1357 + i)), template);
                }
                assertEquals(orderCount, occurrences(text.toString(), "Relato de execucao"));
                assertTrue(text.toString().contains("QA SIGNER"));
            }
            String output = System.getProperty("erione.pdf.qaOutput");
            if (output != null) {
                Files.createDirectories(Path.of(output));
                Files.write(Path.of(output, template + ".pdf"), bytes);
            }
        }
    }

    private static int occurrences(String text, String needle) {
        return text.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }

    private static byte[] jpeg(int index) throws Exception {
        var image = new BufferedImage(241, 137, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(new Color(30 + index * 20, 60, 140));
        graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
        graphics.setColor(Color.WHITE);
        graphics.drawString("QA PHOTO " + index, 35, 65);
        graphics.dispose();
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "jpeg", bytes);
        image.flush();
        return bytes.toByteArray();
    }
}
