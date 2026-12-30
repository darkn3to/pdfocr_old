package org.example.app.services;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

@Service
public class PdfOcrService implements DisposableBean {
    private static final int OCR_THREADS =
            Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 4));

    private final ThreadLocal<Tesseract> ocrEngines = ThreadLocal.withInitial(this::createTesseract);
    private final ExecutorService ocrExecutor = new ThreadPoolExecutor(
            OCR_THREADS,
            OCR_THREADS,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(OCR_THREADS),
            namedDaemonThreads(),
            new ThreadPoolExecutor.CallerRunsPolicy());

    public void convertFile(String sourcePath, String destinationPath, boolean parallel) throws Exception {
        byte[] converted = convert(Files.readAllBytes(new File(sourcePath).toPath()), parallel);
        File directory = destinationPath.equals(".")
                ? new File(System.getProperty("user.dir"))
                : new File(destinationPath).getAbsoluteFile();
        File output = new File(directory, "modified_" + new File(sourcePath).getName());
        Files.write(output.toPath(), converted);
        System.out.println("Modified PDF saved successfully at: " + output.getAbsolutePath());
    }

    public byte[] convert(byte[] pdfBytes, boolean parallel) throws Exception {
        long startTime = System.currentTimeMillis();
        PDDocument loaded;
        try {
            loaded = Loader.loadPDF(pdfBytes);
        } catch (IOException e) {
            throw new InvalidPdfException("Unable to read PDF input", e);
        }
        try (PDDocument source = loaded;
             PDDocument output = new PDDocument()) {
            int pageCount = source.getNumberOfPages();
            for (int i = 0; i < pageCount; i++) {
                PDRectangle mediaBox = source.getPage(i).getMediaBox();
                boolean landscape = mediaBox.getWidth() > mediaBox.getHeight();
                PDPage page = new PDPage(landscape
                        ? new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth())
                        : PDRectangle.A4);
                output.addPage(page);
            }

            PDFRenderer renderer = new PDFRenderer(source);
            PDType0Font font = PDType0Font.load(output, new File("DejaVuSans.ttf"));
            if (parallel) {
                processParallel(renderer, output, font, pageCount);
            } else {
                processSequential(renderer, output, font, pageCount);
            }

            ByteArrayOutputStream result = new ByteArrayOutputStream();
            output.save(result);
            System.out.println("Time taken: " + (System.currentTimeMillis() - startTime) + "ms");
            return result.toByteArray();
        }
    }

    private void processSequential(PDFRenderer renderer, PDDocument output, PDType0Font font, int pageCount)
            throws IOException, TesseractException {
        for (int i = 0; i < pageCount; i++) {
            BufferedImage image = render(renderer, i);
            String hocr = ocrEngines.get().doOCR(image);
            addPageWithText(output, font, output.getPage(i), image, hocr);
        }
    }

    private void processParallel(PDFRenderer renderer, PDDocument output, PDType0Font font, int pageCount)
            throws Exception {
        Queue<PageWork> pending = new ArrayDeque<>();
        try {
            for (int i = 0; i < pageCount; i++) {
                BufferedImage image = render(renderer, i);
                Future<String> result = ocrExecutor.submit(() -> ocrEngines.get().doOCR(image));
                pending.add(new PageWork(i, image, result));
                if (pending.size() >= OCR_THREADS) {
                    addNextPage(output, font, pending);
                }
            }
            while (!pending.isEmpty()) {
                addNextPage(output, font, pending);
            }
        } catch (Exception e) {
            pending.forEach(page -> page.ocr().cancel(true));
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw e;
        }
    }

    private void addNextPage(PDDocument output, PDType0Font font, Queue<PageWork> pending) throws Exception {
        PageWork work = pending.remove();
        try {
            addPageWithText(output, font, output.getPage(work.pageIndex()), work.image(), work.ocr().get());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TesseractException tesseractException) {
                throw tesseractException;
            }
            throw new Exception("OCR failed on page " + (work.pageIndex() + 1), cause);
        }
    }

    private BufferedImage render(PDFRenderer renderer, int pageIndex) throws IOException {
        return renderer.renderImageWithDPI(pageIndex, 300);
    }

    private void addPageWithText(PDDocument output, PDType0Font font, PDPage page,
                                 BufferedImage image, String hocr) throws IOException {
        float scaleX = page.getMediaBox().getWidth() / image.getWidth();
        float scaleY = page.getMediaBox().getHeight() / image.getHeight();
        PDImageXObject background = LosslessFactory.createFromImage(output, image);
        Document parsedHocr = Jsoup.parse(hocr);
        Elements lines = parsedHocr.select(".ocr_line");

        try (PDPageContentStream content = new PDPageContentStream(output, page)) {
            content.drawImage(background, 0, 0, page.getMediaBox().getWidth(), page.getMediaBox().getHeight());
            content.beginText();
            content.appendRawCommands("3 Tr ");
            content.setFont(font, 12);
            for (Element line : lines) {
                float fontSize = lineFontSize(line.attr("title"), scaleY);
                if (fontSize <= 0) {
                    continue;
                }
                for (Element word : line.select(".ocrx_word")) {
                    String[] bounds = wordBounds(word.attr("title"));
                    if (bounds == null || Float.parseFloat(bounds[4]) <= 5.0f) {
                        continue;
                    }
                    float x = Integer.parseInt(bounds[0]) * scaleX;
                    float y = (image.getHeight() - Integer.parseInt(bounds[3])) * scaleY;
                    content.setFont(font, fontSize);
                    content.newLineAtOffset(x, y);
                    content.showText(word.text());
                    content.newLineAtOffset(-x, -y);
                }
            }
            content.endText();
        }
    }

    private float lineFontSize(String title, float scaleY) {
        for (String part : title.split(";")) {
            String value = part.trim();
            if (value.startsWith("x_size ")) {
                try {
                    return Float.parseFloat(value.substring(7)) * scaleY * 0.92f;
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private String[] wordBounds(String title) {
        String[] parts = title.split(";");
        if (parts.length < 2) {
            return null;
        }
        String[] box = parts[0].trim().replaceFirst("^bbox\\s+", "").split("\\s+");
        String confidence = parts[1].trim().replaceFirst("^x_wconf\\s+", "");
        if (box.length < 4) {
            return null;
        }
        try {
            Integer.parseInt(box[0]);
            Integer.parseInt(box[3]);
            Float.parseFloat(confidence);
            return new String[] { box[0], box[1], box[2], box[3], confidence };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Tesseract createTesseract() {
        Tesseract engine = new Tesseract();
        engine.setDatapath("./tessdata");
        engine.setTessVariable("tessedit_create_hocr", "1");
        return engine;
    }

    private ThreadFactory namedDaemonThreads() {
        return runnable -> {
            Thread thread = new Thread(runnable, "pdfocr-ocr-worker");
            thread.setDaemon(true);
            return thread;
        };
    }

    @Override
    public void destroy() {
        ocrExecutor.shutdown();
        try {
            if (!ocrExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
                ocrExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            ocrExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private record PageWork(int pageIndex, BufferedImage image, Future<String> ocr) {}

    public static class InvalidPdfException extends Exception {
        public InvalidPdfException(String message, IOException cause) {
            super(message, cause);
        }
    }
}
