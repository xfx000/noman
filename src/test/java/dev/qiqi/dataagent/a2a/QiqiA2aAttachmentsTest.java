package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.files.CsvFiles;
import dev.qiqi.dataagent.storage.*;
import io.agentscope.core.message.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aAttachmentsTest {
    @TempDir Path directory;
    CsvFiles files() { return new CsvFiles(new LocalWorkspace(new StorageProperties(directory), new ObjectMapper())); }
    DataBlock csv(String name, byte[] bytes) {
        return DataBlock.builder().name(name).source(new Base64Source("text/csv", Base64.getEncoder().encodeToString(bytes))).build();
    }
    @Test void csvBecomesPermissionScopedFileReferenceInsteadOfModelBinary() {
        var files = files();
        var adapter = new QiqiA2aAttachments(files);
        var message = new UserMessage(TextBlock.builder().text("分析这个文件").build(), csv("收入.csv", "地区,收入\n华东,42\n".getBytes(StandardCharsets.UTF_8)));
        var result = adapter.prepare(List.of(message), "2", "session");
        var stored = files.list("2", "session").getFirst();
        assertThat(result.getFirst().getTextContent()).contains("分析这个文件", stored.fileId(), "收入.csv", "地区", "收入");
        assertThat(result.getFirst().getContent()).allMatch(block -> block instanceof TextBlock);
        assertThat(files.require("2", "session", stored.fileId()).rows()).containsExactly(List.of("华东", "42"));
        assertThat(files.list("3", "session")).isEmpty();
        assertThat(files.list("2", "another-session")).isEmpty();
    }
    @Test void excelUsesExistingWorkbookParser() throws Exception {
        byte[] bytes;
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var output = new java.io.ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("amount");
            sheet.createRow(1).createCell(0).setCellValue(42);
            workbook.write(output); bytes = output.toByteArray();
        }
        var files = files();
        new QiqiA2aAttachments(files).prepare(List.of(new UserMessage(DataBlock.builder().name("data.xlsx")
                .source(new Base64Source("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", Base64.getEncoder().encodeToString(bytes))).build())), "2", "session");
        var stored = files.list("2", "session").getFirst();
        assertThat(files.require("2", "session", stored.fileId()).rows()).containsExactly(List.of("42"));
    }
    @Test void urlAndUnsupportedFilesAreRejectedWithoutFetching() {
        var adapter = new QiqiA2aAttachments(files());
        var remote = DataBlock.builder().name("a.csv").source(new URLSource("http://169.254.169.254/latest/meta-data")).build();
        assertThatThrownBy(() -> adapter.prepare(List.of(new UserMessage(remote)), "2", "session")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter.prepare(List.of(new UserMessage(csv("a.exe", new byte[]{1}))), "2", "session")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void oversizedAndInvalidUtf8AreRejected() {
        var adapter = new QiqiA2aAttachments(files());
        assertThatThrownBy(() -> adapter.prepare(List.of(new UserMessage(csv("a.csv", new byte[2 * 1024 * 1024 + 1]))), "2", "session")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter.prepare(List.of(new UserMessage(csv("a.csv", new byte[]{(byte) 0xff}))), "2", "session")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void wholeBatchLimitsAreCheckedBeforeWriting() {
        var files = files(); var adapter = new QiqiA2aAttachments(files);
        var part = csv("a.csv", "x\n1\n".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> adapter.prepare(List.of(new UserMessage(part, part, part)), "2", "session")).isInstanceOf(IllegalArgumentException.class);
        assertThat(files.list("2", "session")).isEmpty();
    }
}
