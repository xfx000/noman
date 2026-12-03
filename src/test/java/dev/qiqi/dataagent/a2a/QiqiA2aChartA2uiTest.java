package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.chart.ChartArtifact;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aChartA2uiTest {
    private final ObjectMapper json = new ObjectMapper();

    private JsonNode render(ChartArtifact artifact) {
        return json.valueToTree(QiqiA2aChartA2ui.payload(QiqiA2aChartA2ui.operations(artifact)));
    }
    private ChartArtifact chart(String type, int count) {
        return QiqiA2aChartMarkdownTest.chart(type, IntStream.rangeClosed(1, count)
                .mapToObj(i -> Map.<String, Object>of("department", "部门" + i, "orders", i)).toList(), null);
    }

    @ParameterizedTest @ValueSource(strings = {"bar", "horizontal_bar", "line", "pie"})
    void emitsFsbCatalogAndBoundValuesWithoutImageOrPrivateUrls(String type) {
        var payload = render(chart(type, 2));
        var operations = payload.path("a2ui_operations");
        assertThat(operations.size()).isEqualTo(3);
        assertThat(operations.get(0).path("version").asText()).isEqualTo("v0.9");
        assertThat(operations.get(0).path("createSurface").path("catalogId").asText()).isEqualTo("fsb.basic");
        var components = operations.get(1).path("updateComponents").path("components");
        assertThat(components.get(0).path("id").asText()).isEqualTo("root");
        assertThat(components.get(0).path("component").asText()).isEqualTo("Card");
        var visual = components.get(2).path("chart");
        assertThat(visual.path("type").asText()).isEqualTo(type.equals("horizontal_bar") ? "bar" : type);
        assertThat(visual.path("series").get(0).path("path").asText()).isEqualTo("/series0");
        var data = operations.get(2).path("updateDataModel");
        assertThat(data.path("path").asText()).isEqualTo("/");
        assertThat(data.path("value").path("series0").size()).isEqualTo(2);
        if (type.equals("pie")) {
            assertThat(data.path("value").path("series0").get(0).path("name").asText()).isEqualTo("部门1");
            assertThat(data.path("value").path("series0").get(1).path("value").asInt()).isEqualTo(2);
        } else {
            assertThat(data.path("value").path("categories").get(1).asText()).isEqualTo("部门2");
            assertThat(data.path("value").path("series0").get(1).asInt()).isEqualTo(2);
        }
        if (type.equals("horizontal_bar")) {
            assertThat(visual.path("option").path("xAxis").path("type").asText()).isEqualTo("value");
            assertThat(visual.path("option").path("yAxis").path("data")).isEqualTo(data.path("value").path("categories"));
        }
        assertThat(payload.toString()).contains("query-evidence").doesNotContain("/api/charts", "data:image", "```", "javascript:");
    }

    @Test void completeStoredDataAndMultipleSeriesRetainTheirOrderAndNumbers() {
        var payload = render(chart("bar", 40));
        var values = payload.path("a2ui_operations").get(2).path("updateDataModel").path("value");
        assertThat(values.path("series0").size()).isEqualTo(40);
        assertThat(values.path("series0").get(39).asInt()).isEqualTo(40);
        var multi = QiqiA2aChartMarkdownTest.chart("line", List.of(
                Map.of("department", "一月", "region", "A", "orders", 12),
                Map.of("department", "二月", "region", "A", "orders", 15),
                Map.of("department", "一月", "region", "B", "orders", 9),
                Map.of("department", "二月", "region", "B", "orders", 18)), "region");
        var model = render(multi).path("a2ui_operations").get(2).path("updateDataModel").path("value");
        assertThat(model.path("series0").toString()).isEqualTo("[12,15]");
        assertThat(model.path("series1").toString()).isEqualTo("[9,18]");
    }

    @Test void rejectsOversizedAndIncompleteChartsWithoutTruncationOrZeroFilling() {
        assertThatThrownBy(() -> render(chart("bar", 61))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> render(chart("pie", 13))).isInstanceOf(IllegalArgumentException.class);
        var missing = QiqiA2aChartMarkdownTest.chart("line", List.of(
                Map.of("department", "一月", "region", "A", "orders", 12),
                Map.of("department", "二月", "region", "B", "orders", 18)), "region");
        assertThatThrownBy(() -> render(missing)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("缺失");
        var seven = QiqiA2aChartMarkdownTest.chart("line", IntStream.range(0, 7)
                .mapToObj(i -> Map.<String, Object>of("department", "一月", "region", "系列" + i, "orders", i)).toList(), "region");
        assertThatThrownBy(() -> render(seven)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void enforcesDataModelBytesAndBatchSurfaceLimit() {
        var longLabels = QiqiA2aChartMarkdownTest.chart("bar", IntStream.range(0, 60)
                .mapToObj(i -> Map.<String, Object>of("department", "中".repeat(98) + i, "orders", i)).toList(), null);
        assertThatThrownBy(() -> render(longLabels)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("16 KiB");
        var operations = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 8; i++) {
            var source = chart("bar", 1);
            operations.addAll(QiqiA2aChartA2ui.operations(new ChartArtifact("chart-" + i, source.queryId(), source.title(), source.type(), source.source(), source.option())));
        }
        assertThat(QiqiA2aChartA2ui.payload(operations)).containsKey("a2ui_operations");
        operations.addAll(QiqiA2aChartA2ui.operations(chart("bar", 1)));
        assertThatThrownBy(() -> QiqiA2aChartA2ui.payload(operations)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void ignoresArbitraryOptionFieldsAndUsesStableSurfaceIds() {
        var source = chart("bar", 2);
        var option = new LinkedHashMap<>(source.option());
        option.put("formatter", "function(){return '<script>unsafe</script>'}");
        var modified = new ChartArtifact(source.id(), source.queryId(), source.title(), source.type(), "https://private.example/chart", option);
        assertThat(render(modified)).isEqualTo(render(source));
        assertThatThrownBy(() -> render(new ChartArtifact("old", "q", "旧图", "bar", "/api/charts/old")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
