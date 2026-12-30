package org.example.app;

import java.util.Map;

import org.example.app.services.PdfOcrService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.WebApplicationType;

@SpringBootApplication
public class pdf_ocr {
    @Autowired
    public PdfOcrService ocrService;
    
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(pdf_ocr.class);
        boolean cliMode = args.length > 0 && !args[0].startsWith("--");
        if (cliMode) {
            application.setWebApplicationType(WebApplicationType.NONE);
            application.setDefaultProperties(Map.of("pdfocr.api.enabled", "false"));
        }
        application.run(args);
    }

    @Bean
    CommandLineRunner run() {
        return args -> {
            if (args.length == 0 || args[0].startsWith("--")) {
                return;
            }
            if (args.length < 2 || args.length > 3) {
                throw new IllegalArgumentException("Usage: <source_file_path> <destination_directory> [m|n]");
            }
            if (args.length == 3 && (args[2].length() != 1
                    || (Character.toLowerCase(args[2].charAt(0)) != 'm'
                    && Character.toLowerCase(args[2].charAt(0)) != 'n'))) {
                throw new IllegalArgumentException("Invalid flag. Please use 'm' for multithreading or 'n' for no multithreading.");
            }
            boolean parallel = args.length == 3 && Character.toLowerCase(args[2].charAt(0)) == 'm';
            ocrService.convertFile(args[0], args[1], parallel);
        };
    }
}
