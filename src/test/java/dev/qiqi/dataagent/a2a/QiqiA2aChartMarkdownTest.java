package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.chart.ChartArtifact;
import dev.qiqi.dataagent.chart.ChartSpec;
import dev.qiqi.dataagent.query.QueryResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aChartMarkdownTest {
    static ChartArtifact chart(String type, List<Map<String, Object>> rows, String series) {
        var spec = new ChartSpec("query-evidence", type, "department", "orders", "部门订单量", series);
        var result = new QueryResult("query-evidence", List.of("department", "orders", "region"), rows, rows.size(), false, 1, "");
        return new ChartArtifact("chart-one", spec.queryId(), spec.title(), type, "/api/charts/private", spec.option(result));
    }

    @ParameterizedTest @ValueSource(strings = {"bar", "horizontal_bar", "line", "pie"})
    void supportedChartsKeepExactValuesAndEvidenceWithoutProtectedImageUrls(String type) throws Exception {
        var artifact = chart(type, List.of(Map.of("department", "研发部", "orders", 120),
                Map.of("department", "产品部", "orders", 80)), null);
        String markdown = QiqiA2aChartMarkdown.render(artifact);
        assertThat(markdown).contains("```mermaid", "query-evidence", "| 研发部 | 120 |", "| 产品部 | 80 |")
                .doesNotContain("/api/charts/", "data:image", "undefined");
        assertThat(markdown).contains(type.equals("pie") ? "pie showData" : type.equals("horizontal_bar") ? "xychart-beta horizontal" : "xychart-beta");
        if (!type.equals("pie")) assertThat(markdown).contains("y-axis 0 --> 120");
        Files.createDirectories(Path.of("target/a2a-render-fixtures"));
        Files.writeString(Path.of("target/a2a-render-fixtures/" + type + ".md"), markdown);
    }

    @Test void multiSeriesDoesNotFabricateMissingValuesOrConnectAcrossGaps() throws Exception {
        var artifact = chart("line", List.of(Map.of("department", "一月", "region", "A", "orders", 12),
                Map.of("department", "二月", "region", "A", "orders", 15),
                Map.of("department", "二月", "region", "B", "orders", 18)), "region");
        String markdown = QiqiA2aChartMarkdown.render(artifact);
        assertThat(markdown).contains("line [12, 15]", "存在缺失点", "| 一月 | 12 | 缺失 |", "| 二月 | 15 | 18 |")
                .doesNotContain("line [0", "line [18]", "null");
        assertThat(markdown.split("```mermaid", -1)).hasSize(2);
        Files.createDirectories(Path.of("target/a2a-render-fixtures"));
        Files.writeString(Path.of("target/a2a-render-fixtures/missing.md"), markdown);
    }

    @Test void unsafeLabelsUseNumberedAxisAndEscapedTableCells() throws Exception {
        var artifact = chart("bar", List.of(Map.of("department", "A\" ]\n```<script>|", "orders", -3.25),
                Map.of("department", "联系 a@b.com", "orders", 0)), null);
        String markdown = QiqiA2aChartMarkdown.render(artifact);
        assertThat(markdown).contains("x-axis [\"1\", \"2\"]", "y-axis -3.25 --> 0", "bar [-3.25, 0]", "图中编号", "&lt;script&gt;", "\\|")
                .doesNotContain("a@b.com", "<script>");
        assertThat(markdown.split("```mermaid", -1)).hasSize(2);
        Files.createDirectories(Path.of("target/a2a-render-fixtures"));
        Files.writeString(Path.of("target/a2a-render-fixtures/labels.md"), markdown);
    }

    @Test void oldArtifactsWithoutOptionsFailExplicitlyRatherThanInventingAChart() {
        assertThatThrownBy(() -> QiqiA2aChartMarkdown.render(new ChartArtifact("c", "q", "旧图", "bar", "/api/charts/c")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void allZeroValuesHaveANonDegenerateAxisWithoutInventingData() {
        String markdown = QiqiA2aChartMarkdown.render(chart("bar", List.of(
                Map.of("department", "研发部", "orders", 0), Map.of("department", "产品部", "orders", 0)), null));
        assertThat(markdown).contains("y-axis 0 --> 1", "bar [0, 0]", "| 研发部 | 0 |", "| 产品部 | 0 |");
    }
}
