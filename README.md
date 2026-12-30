<h1 align="center">pdfocr - A Spring Boot App</h1>

This application converts image-based PDFs into text-embedded PDFs using Tesseract OCR. It leverages Tesseract for text extraction and Apache PDFBox for PDF manipulation, providing an efficient solution for making scanned documents searchable and selectable. 

## Features

• Utilizes Tesseract OCR to accurately extract text from images within PDF files.

• Ensures the output PDF retains the original layout and formatting while embedding the extracted text.

• Optional multi-threading for processing multiple pages in parallel.


## Requirements / Dependencies
• <b>JDK</b> - Java Development Kit.

• <b>Tess4j</b> library for performing ocr.

• <b>Pdfbox</b> library for pdf manipulation.

• <b>Gradle</b> - a build automation tool.


## REST API

Start the application without arguments to expose the API on port `8080`. The port and maximum upload size can be changed with `pdfocr.api.port` and `pdfocr.api.max-upload-bytes`.

• `GET /api/health` returns `{"status":"ok"}`.

• `POST /api/ocr` accepts a raw PDF body with `Content-Type: application/pdf` and returns a searchable PDF. Page OCR is parallel by default; use `?parallel=false` to process sequentially. The default upload limit is 50 MiB.

Example:

```sh
curl -X POST http://localhost:8080/api/ocr \
  -H 'Content-Type: application/pdf' \
  --data-binary @scanned.pdf \
  --output searchable.pdf
```

Invalid PDF bodies return `400`, unsupported content types return `415`, oversized uploads return `413`, and processing failures return `500`.

## CLI Usage

Provide source and destination arguments to run the existing command-line interface:

1. Clone the repository by using the command:
   ```cmd
   git clone https://github.com/darkn3to/pdfocr.git
   ```
   or simply download the zip file from the code dropdown button above.
   
2. Navigate to the cloned directory.

3. Run the command:
    ```cmd
    ./gradlew clean shadowJar
    ```

4. Run the jar file using:
    ```cmd
    java -jar app/build/libs/pdf_ocr-1.0-all.jar <source_file_path> <dest_file_path>
    ```
    
5. (Optional) One may also provide the 'm' flag as a third parameter to use the multi-threading funtionality.
    ```cmd
    java -jar app/build/libs/pdf_ocr-1.0-all.jar <source_file_path> <dest_file_path> m
    ```

## Performance notes

OCR is CPU- and memory-intensive. The previous parallel path rendered pages against a shared PDFBox document in worker threads, created a new Tesseract engine for every page, queued every page at once, reloaded the font for each page, and PNG-encoded each page before embedding it. The updated path keeps PDF rendering and PDF writes on the request thread, reuses one OCR engine per worker, caps OCR workers at four, bounds in-flight page images, loads the font once, and embeds images directly. OCR remains parallel; PDFBox operations stay serial to avoid unsafe shared-document access.

## Application structure

The application follows a layered layout inspired by the Atlas repository:

• `controller` handles API routes and request validation; `api` owns the HTTP server lifecycle.

• `services` contains conversion orchestration, page OCR, and searchable-PDF writing.

• `model`, `dto`, and `exception` hold page work, response shapes, and domain errors; `cli` keeps command-line handling separate.


## Packaged Binaries
   You may download the application from the 'Releases' tab. The pdfocr.exe is a CLI-based application that can be executed by navigating to the directory having the .exe file and running:
    ```
    pdfocr <source_file_path> <dest_file_path>
    ```
    or 
    ```
    pdfocr <source_file_path> <dest_file_path> m
    ``` .

### NOTE: 
Please ensure that you have tessdata installed on C: drive or put it in the build/libs folder if you want to use your own tessdata with other languages included. Also ensure that you have opencv wrapper for java installed if you want to use image processing using opencv.
