package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.chart.ChartArtifact;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** FSB's bounded fsb.basic catalog, derived only from complete owner-scoped chart artifacts. */
final class QiqiA2aChartA2ui {
    static final int MAX_BYTES = 64 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    static List<Map<String, Object>> operations(ChartArtifact artifact) {
        if (artifact.option() == null) throw new IllegalArgumentException("图表缺少结构化数据");
        if (!Set.of("bar", "horizontal_bar", "line", "pie").contains(artifact.type()))
            throw new IllegalArgumentException("该图表类型尚不支持内嵌展示");
        JsonNode option = JSON.valueToTree(artifact.option());
        JsonNode entries = option.path("series");
        if (!entries.isArray() || entries.isEmpty() || entries.size() > 6)
            throw new IllegalArgumentException("内嵌图表最多支持 6 个系列");
        var model = new LinkedHashMap<String, Object>();
        var chart = new LinkedHashMap<String, Object>();
        chart.put("type", artifact.type().equals("horizontal_bar") ? "bar" : artifact.type());
        chart.put("title", text(artifact.title()));
        var series = new ArrayList<Map<String, Object>>();
        if (artifact.type().equals("pie")) {
            if (entries.size() != 1 || !entries.get(0).path("data").isArray()
                    || entries.get(0).path("data").isEmpty() || entries.get(0).path("data").size() > 12)
                throw new IllegalArgumentException("内嵌饼图需要 1–12 个分类和一个系列");
            var points = new ArrayList<Map<String, Object>>();
            boolean positive = false;
            for (JsonNode point : entries.get(0).path("data")) {
                Number value = number(point.path("value"));
                if (value.doubleValue() < 0) throw new IllegalArgumentException("饼图不支持负数");
                positive |= value.doubleValue() > 0;
                points.add(Map.of("name", label(point.path("name")), "value", value));
            }
            if (!positive) throw new IllegalArgumentException("饼图至少需要一个正数");
            model.put("series0", points);
            series.add(Map.of("name", seriesName(entries.get(0)), "path", "/series0"));
            JsonNode radius = entries.get(0).path("radius");
            if (radius.isArray() && !radius.isEmpty() && !Set.of("0", "0%").contains(radius.get(0).asText()))
                chart.put("donut", true);
        } else {
            JsonNode axis = option.path(artifact.type().equals("horizontal_bar") ? "yAxis" : "xAxis").path("data");
            if (!axis.isArray() || axis.isEmpty() || axis.size() > 60)
                throw new IllegalArgumentException("内嵌图表需要 1–60 个分类，超限数据保留在报告中");
            var categories = new ArrayList<String>();
            for (JsonNode category : axis) categories.add(label(category));
            model.put("categories", categories);
            chart.put("x", Map.of("path", "/categories"));
            for (int i = 0; i < entries.size(); i++) {
                JsonNode entry = entries.get(i), values = entry.path("data");
                if (!values.isArray() || values.size() != categories.size())
                    throw new IllegalArgumentException("图表分类与数值数量不一致");
                var points = new ArrayList<Number>();
                for (JsonNode value : values) points.add(number(value));
                String field = "series" + i;
                model.put(field, points);
                series.add(Map.of("name", seriesName(entry), "path", "/" + field));
            }
            if (artifact.type().equals("horizontal_bar")) {
                // Construct the orientation override ourselves; never forward arbitrary ECharts options.
                if (categories.stream().anyMatch(label -> label.matches("(?is).*<[^>]+>.*")
                        || label.toLowerCase(java.util.Locale.ROOT).contains("javascript:")))
                    throw new IllegalArgumentException("横向图表标签包含不支持的标记，完整标签保留在报告中");
                chart.put("option", Map.of("xAxis", Map.of("type", "value", "data", List.of()),
                        "yAxis", Map.of("type", "category", "data", categories)));
            }
        }
        chart.put("series", series);
        if (encode(model).getBytes(StandardCharsets.UTF_8).length > 16 * 1024)
            throw new IllegalArgumentException("内嵌图表数据超过 16 KiB，完整数据保留在报告中");
        String surface = "qiqi_" + UUID.nameUUIDFromBytes(text(artifact.id()).getBytes(StandardCharsets.UTF_8));
        List<Map<String, Object>> components = List.of(
                Map.of("id", "root", "component", "Card", "title", text(artifact.title()), "child", "body"),
                Map.of("id", "body", "component", "Column", "children", List.of("visual", "evidence")),
                Map.of("id", "visual", "component", "Chart", "chart", chart),
                Map.of("id", "evidence", "component", "Text", "text", text("查询证据：" + text(artifact.queryId()))));
        return List.of(
                Map.of("version", "v0.9", "createSurface", Map.of("surfaceId", surface, "catalogId", "fsb.basic")),
                Map.of("version", "v0.9", "updateComponents", Map.of("surfaceId", surface, "components", components)),
                Map.of("version", "v0.9", "updateDataModel", Map.of("surfaceId", surface, "path", "/", "value", model)));
    }

    static Map<String, Object> payload(List<Map<String, Object>> operations) {
        if (operations.isEmpty() || operations.size() > 32
                || operations.stream().filter(operation -> operation.containsKey("createSurface")).count() > 8)
            throw new IllegalArgumentException("单轮内嵌图表最多支持 8 张");
        Map<String, Object> payload = Map.of("a2ui_operations", List.copyOf(operations));
        if (encode(payload).getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
            throw new IllegalArgumentException("内嵌图表总量超过 64 KiB，完整数据保留在报告中");
        return payload;
    }

    static String encode(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalArgumentException("图表数据无法编码", error); }
    }
    private static String label(JsonNode value) {
        if (!value.isTextual()) throw new IllegalArgumentException("图表分类必须是文本");
        return text(value.textValue());
    }
    private static String seriesName(JsonNode entry) {
        return entry.path("name").isTextual() ? text(entry.path("name").textValue()) : "数值";
    }
    private static String text(String value) {
        if (value == null || value.isBlank() || value.length() > 2000)
            throw new IllegalArgumentException("图表文本不能为空或超过 2000 字符");
        return value;
    }
    private static Number number(JsonNode value) {
        if (value.isNull()) throw new IllegalArgumentException("该图存在缺失点，保留报告数据表，不补零或跨缺失点连线");
        if (!value.isNumber() || !Double.isFinite(value.doubleValue()))
            throw new IllegalArgumentException("图表包含无效数值");
        return value.numberValue();
    }
}
