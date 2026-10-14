package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.chart.ChartArtifact;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Deterministic Markdown from the complete, query-validated chart artifact, never model-authored values. */
final class QiqiA2aChartMarkdown {
    private static final ObjectMapper JSON = new ObjectMapper();

    static String render(ChartArtifact chart) {
        if (chart.option() == null) throw new IllegalArgumentException("Chart has no structured data");
        JsonNode option = JSON.valueToTree(chart.option());
        List<String> categories = new ArrayList<>();
        List<Series> series = new ArrayList<>();
        JsonNode entries = option.path("series");
        if (!entries.isArray() || entries.isEmpty() || entries.size() > 100)
            throw new IllegalArgumentException("Invalid chart series");
        if ("pie".equals(chart.type())) {
            if (entries.size() != 1) throw new IllegalArgumentException("Invalid pie series");
            List<BigDecimal> values = new ArrayList<>();
            for (JsonNode point : entries.get(0).path("data")) {
                categories.add(category(point.path("name")));
                BigDecimal value = number(point.path("value"));
                if (value == null || value.signum() < 0) throw new IllegalArgumentException("Invalid pie value");
                values.add(value);
            }
            if (values.stream().noneMatch(n -> n.signum() > 0)) throw new IllegalArgumentException("Empty pie");
            series.add(new Series("数值", values));
        } else {
            if (!Set.of("bar", "horizontal_bar", "line").contains(chart.type()))
                throw new IllegalArgumentException("Unsupported chart type");
            String axis = "horizontal_bar".equals(chart.type()) ? "yAxis" : "xAxis";
            for (JsonNode label : option.path(axis).path("data")) categories.add(category(label));
            for (JsonNode entry : entries) {
                List<BigDecimal> values = new ArrayList<>();
                if (!entry.path("data").isArray()) throw new IllegalArgumentException("Invalid chart data");
                for (JsonNode value : entry.path("data")) values.add(number(value));
                if (values.size() != categories.size()) throw new IllegalArgumentException("Chart axes do not match");
                series.add(new Series(entry.path("name").asText("数值"), values));
            }
        }
        if (categories.isEmpty() || categories.size() > 100 || series.size() * categories.size() > 10000)
            throw new IllegalArgumentException("Chart exceeds display limits");

        // Restricted labels cannot break a Mermaid string/fence/directive. The exact public labels remain in the table.
        boolean numbered = categories.stream().anyMatch(label -> !safeDiagramLabel(label));
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < categories.size(); i++) labels.add(numbered ? Integer.toString(i + 1) : categories.get(i));
        String title = QiqiA2aMarkdown.plain(chart.title());
        String diagramTitle = safeDiagramLabel(title) ? title : "数据图表";
        StringBuilder out = new StringBuilder("\n\n### ").append(QiqiA2aMarkdown.inline(title))
                .append("\n\n查询证据：").append(QiqiA2aMarkdown.inline(chart.queryId())).append("\n");
        if (numbered) out.append("\n图中的编号对应下方数据表的分类。\n");
        for (Series item : series) {
            if (series.size() > 1) out.append("\n**").append(QiqiA2aMarkdown.inline(item.name())).append("**\n");
            if (item.values().contains(null)) {
                out.append("\n该系列存在缺失点，保留下方数据表，不补零或跨缺失点连线。\n");
                continue;
            }
            out.append("\n```mermaid\n");
            if ("pie".equals(chart.type())) {
                out.append("pie showData\n  title ").append(diagramTitle).append('\n');
                for (int i = 0; i < labels.size(); i++) out.append("  \"").append(labels.get(i)).append("\" : ")
                        .append(decimal(item.values().get(i))).append('\n');
            } else {
                // Mermaid otherwise truncates the numeric axis to the data range, distorting bar lengths.
                BigDecimal minimum = item.values().stream().reduce(BigDecimal.ZERO, BigDecimal::min);
                BigDecimal maximum = item.values().stream().reduce(BigDecimal.ZERO, BigDecimal::max);
                if (minimum.compareTo(maximum) == 0) maximum = BigDecimal.ONE;
                out.append("xychart-beta").append("horizontal_bar".equals(chart.type()) ? " horizontal" : "")
                        .append("\n  title \"").append(diagramTitle).append("\"\n  x-axis [")
                        .append(String.join(", ", labels.stream().map(label -> "\"" + label + "\"").toList()))
                        .append("]\n  y-axis ").append(decimal(minimum)).append(" --> ").append(decimal(maximum))
                        .append("\n  ").append("line".equals(chart.type()) ? "line" : "bar").append(" [")
                        .append(String.join(", ", item.values().stream().map(QiqiA2aChartMarkdown::decimal).toList()))
                        .append("]\n");
            }
            out.append("```\n");
        }
        out.append("\n|").append(numbered ? " 图中编号 |" : "").append(" 分类 |");
        for (Series item : series) out.append(' ').append(QiqiA2aMarkdown.inline(item.name())).append(" |");
        out.append("\n|").append(numbered ? " --- |" : "").append(" --- |").append(" ---: |".repeat(series.size())).append('\n');
        for (int i = 0; i < categories.size(); i++) {
            out.append('|');
            if (numbered) out.append(' ').append(i + 1).append(" |");
            out.append(' ').append(QiqiA2aMarkdown.inline(categories.get(i))).append(" |");
            for (Series item : series) out.append(' ').append(item.values().get(i) == null ? "缺失" : decimal(item.values().get(i))).append(" |");
            out.append('\n');
        }
        return out.toString();
    }

    private static String category(JsonNode value) {
        if (!value.isTextual()) throw new IllegalArgumentException("Invalid category");
        return QiqiA2aMarkdown.plain(value.asText());
    }
    private static BigDecimal number(JsonNode value) {
        if (value.isNull()) return null;
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) throw new IllegalArgumentException("Invalid value");
        return value.decimalValue();
    }
    private static String decimal(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
    private static boolean safeDiagramLabel(String label) {
        return !label.isBlank() && label.length() <= 40 && label.matches("[\\p{L}\\p{N} ._：:·（）()/-]+");
    }
    private record Series(String name, List<BigDecimal> values) {}
}
