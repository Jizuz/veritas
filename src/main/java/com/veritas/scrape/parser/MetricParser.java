package com.veritas.scrape.parser;

import com.veritas.config.VeritasProperties;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Prometheus 文本协议解析器（design「抓取管道」）：
 * 逐行状态机 + label 转义解码 + 白名单过滤 + histogram/summary _count/_sum 拆分 + labels_hash。
 *
 * <p>注：官方 client_java 1.x 发布版仅提供 write 方向 API（无 parse），按 design 备选 A 落地自研，
 * 转义/畸形风险由测试矩阵对冲（design「单元测试覆盖」）。
 */
public class MetricParser {

  private static final Logger log = LoggerFactory.getLogger(MetricParser.class);

  private static final String BUCKET = "_bucket";
  private static final String COUNT = "_count";
  private static final String SUM = "_sum";
  private static final String TOTAL = "_total";

  private static final String TYPE_COUNTER = "counter";
  private static final String TYPE_GAUGE = "gauge";
  private static final String TYPE_HISTOGRAM = "histogram";
  private static final String TYPE_SUMMARY = "summary";

  private final VeritasProperties properties;

  public MetricParser(VeritasProperties properties) {
    this.properties = properties;
  }

  /**
   * 解析 /metrics 文本。
   *
   * @throws ParseException 畸形文本（调用方丢弃整轮并告警，spec「解析失败」）
   */
  public ParseResult parse(String app, String instance, long ts, String text)
      throws ParseException {
    Map<String, FamilyInfo> families = new LinkedHashMap<>();
    List<ParsedSample> samples = new ArrayList<>();
    Set<String> droppedFamilyNames = new HashSet<>();
    int droppedLabels = 0;

    for (String rawLine : text.split("\n", -1)) {
      String line = strip(rawLine);
      if (line.isEmpty()) {
        continue;
      }
      if (line.startsWith("#")) {
        parseDirective(line, families);
        continue;
      }
      SampleLine sample = tokenizeSample(line);
      double value = parseValue(sample.valueToken());
      Resolution resolution = resolve(families, sample.name(), droppedFamilyNames);
      if (resolution == Resolution.DROPPED_FAMILY || resolution == Resolution.DROPPED_SAMPLE) {
        continue; // _bucket/quantile 样本与缺声明的 family
      }
      Map<String, String> filtered = new LinkedHashMap<>();
      for (Map.Entry<String, String> entry : parseLabels(sample.labelsPart()).entrySet()) {
        if (properties.getLabels().getWhitelist().contains(entry.getKey())) {
          filtered.put(entry.getKey(), entry.getValue());
        } else if (properties.getLabels().getBlacklist().contains(entry.getKey())) {
          droppedLabels++;
          log.debug("黑名单 label 丢弃（计数）: {} = {}", entry.getKey(), entry.getValue());
        }
        // 白名单外且非黑名单：静默丢弃（白名单准入制，基数安全）
      }
      samples.add(new ParsedSample(app, instance, ts, sample.name(), filtered, value,
          resolution.kind(), labelsHashOf(filtered)));
    }
    return new ParseResult(samples, droppedFamilyNames.size(), droppedLabels);
  }

  /** label 有序拼接哈希（委托 {@link com.veritas.common.LabelsHash} 单一实现，防采集/查询两侧漂移）。 */
  public static String labelsHashOf(Map<String, String> labels) {
    return com.veritas.common.LabelsHash.of(labels);
  }

  // ---- 内部结构 ----

  /** HELP/TYPE 声明（family 级）。 */
  private static final class FamilyInfo {
    String type;
    boolean hasHelp;

    boolean valid() {
      return hasHelp && type != null;
    }
  }

  private record SampleLine(String name, String labelsPart, String valueToken) {}

  private record Resolution(SampleKind kind, Status status) {
    static final Resolution DROPPED_FAMILY = new Resolution(null, Status.FAMILY_DROPPED);
    static final Resolution DROPPED_SAMPLE = new Resolution(null, Status.SAMPLE_DROPPED);
  }

  private enum Status {
    OK,
    FAMILY_DROPPED,
    SAMPLE_DROPPED
  }

  private void parseDirective(String line, Map<String, FamilyInfo> families) {
    String[] parts = line.split("\\s+", 4);
    if (parts.length < 3) {
      return; // 普通注释行
    }
    String keyword = parts[1];
    String name = parts[2];
    FamilyInfo info = families.computeIfAbsent(name, k -> new FamilyInfo());
    if ("HELP".equals(keyword)) {
      info.hasHelp = true;
    } else if ("TYPE".equals(keyword) && parts.length >= 4) {
      info.type = parts[3].trim().toLowerCase(Locale.ROOT);
    }
  }

  private SampleLine tokenizeSample(String line) throws ParseException {
    int braceStart = line.indexOf('{');
    if (braceStart >= 0) {
      int braceEnd = findLabelsEnd(line, braceStart + 1);
      if (braceEnd < 0) {
        throw new ParseException("label 段未闭合: " + line);
      }
      String name = line.substring(0, braceStart);
      String labelsPart = line.substring(braceStart + 1, braceEnd);
      String rest = strip(line.substring(braceEnd + 1));
      String valueToken = firstToken(rest);
      if (valueToken.isEmpty()) {
        throw new ParseException("样本行缺值: " + line);
      }
      return new SampleLine(name, labelsPart, valueToken);
    }
    int space = indexOfSpace(line);
    if (space < 0) {
      throw new ParseException("样本行缺值: " + line);
    }
    String rest = line.substring(space).trim();
    String valueToken = firstToken(rest);
    if (valueToken.isEmpty()) {
      throw new ParseException("样本行缺值: " + line);
    }
    return new SampleLine(line.substring(0, space), null, valueToken);
  }

  /** family 匹配 + kind 判定（spec「histogram _count/_sum 拆分」）。 */
  private Resolution resolve(Map<String, FamilyInfo> families, String name,
      Set<String> droppedFamilyNames) {
    // 优先精确匹配（counter/gauge family 裸名样本、summary 的 quantile 样本）
    FamilyInfo exact = families.get(name);
    if (exact != null && exact.valid()) {
      switch (exact.type) {
        case TYPE_COUNTER:
          return new Resolution(SampleKind.COUNTER, Status.OK);
        case TYPE_GAUGE:
          return new Resolution(SampleKind.GAUGE, Status.OK);
        case TYPE_HISTOGRAM:
        case TYPE_SUMMARY:
          return Resolution.DROPPED_SAMPLE; // 裸名=quantile 样本（分位数走事件明细）
        default:
          droppedFamilyNames.add(name);
          return Resolution.DROPPED_FAMILY;
      }
    }
    if (exact != null) {
      droppedFamilyNames.add(name); // family 声明不完整（缺 HELP 或 TYPE）
      return Resolution.DROPPED_FAMILY;
    }
    // 后缀拆分：_bucket / _count / _sum / counter 的 _total
    if (name.endsWith(BUCKET)) {
      FamilyInfo family = families.get(name.substring(0, name.length() - BUCKET.length()));
      return family != null && family.valid()
          ? Resolution.DROPPED_SAMPLE
          : dropped(name, droppedFamilyNames);
    }
    if (name.endsWith(COUNT)) {
      return resolveHistogramFamily(
          families.get(name.substring(0, name.length() - COUNT.length())),
          SampleKind.HISTOGRAM_COUNT, name, droppedFamilyNames);
    }
    if (name.endsWith(SUM)) {
      return resolveHistogramFamily(
          families.get(name.substring(0, name.length() - SUM.length())),
          SampleKind.HISTOGRAM_SUM, name, droppedFamilyNames);
    }
    if (name.endsWith(TOTAL)) {
      FamilyInfo family =
          families.get(name.substring(0, name.length() - TOTAL.length()));
      if (family != null && family.valid() && TYPE_COUNTER.equals(family.type)) {
        return new Resolution(SampleKind.COUNTER, Status.OK); // OpenMetrics counter 形态
      }
      return dropped(name, droppedFamilyNames);
    }
    return dropped(name, droppedFamilyNames); // 无 TYPE 声明（spec：HELP/TYPE 必填）
  }

  private Resolution resolveHistogramFamily(FamilyInfo family, SampleKind kind, String name,
      Set<String> droppedFamilyNames) {
    if (family != null && family.valid()
        && (TYPE_HISTOGRAM.equals(family.type) || TYPE_SUMMARY.equals(family.type))) {
      return new Resolution(kind, Status.OK);
    }
    return dropped(name, droppedFamilyNames);
  }

  private Resolution dropped(String name, Set<String> droppedFamilyNames) {
    droppedFamilyNames.add(name);
    return Resolution.DROPPED_FAMILY;
  }

  /** label 段解析：k="v" 逗号分隔，值内转义解码（\" \\n \\\\）。 */
  private Map<String, String> parseLabels(String labelsPart) throws ParseException {
    Map<String, String> labels = new LinkedHashMap<>();
    if (labelsPart == null) {
      return labels;
    }
    int i = 0;
    int length = labelsPart.length();
    while (i < length) {
      while (i < length && Character.isWhitespace(labelsPart.charAt(i))) {
        i++;
      }
      if (i >= length) {
        break;
      }
      int eq = labelsPart.indexOf('=', i);
      if (eq < 0) {
        throw new ParseException("label 缺 '=' 段: " + labelsPart);
      }
      String key = labelsPart.substring(i, eq).trim();
      int quoteStart = labelsPart.indexOf('"', eq + 1);
      if (quoteStart < 0) {
        throw new ParseException("label 值未以引号开始: " + labelsPart);
      }
      StringBuilder value = new StringBuilder();
      i = quoteStart + 1;
      boolean closed = false;
      while (i < length) {
        char c = labelsPart.charAt(i);
        if (c == '\\' && i + 1 < length) {
          char next = labelsPart.charAt(i + 1);
          switch (next) {
            case 'n' -> value.append('\n');
            case '"' -> value.append('"');
            case '\\' -> value.append('\\');
            default -> value.append(next);
          }
          i += 2;
        } else if (c == '"') {
          closed = true;
          i++;
          break;
        } else {
          value.append(c);
          i++;
        }
      }
      if (!closed) {
        throw new ParseException("label 值引号未闭合: " + labelsPart);
      }
      if (key.isEmpty()) {
        throw new ParseException("label 名为空: " + labelsPart);
      }
      labels.put(key, value.toString());
      while (i < length && Character.isWhitespace(labelsPart.charAt(i))) {
        i++;
      }
      if (i < length && labelsPart.charAt(i) == ',') {
        i++;
      } else if (i < length) {
        throw new ParseException("label 之间缺 ',': " + labelsPart);
      }
    }
    return labels;
  }

  private double parseValue(String token) throws ParseException {
    String lower = token.toLowerCase(Locale.ROOT);
    if ("nan".equals(lower)) {
      return Double.NaN;
    }
    if ("+inf".equals(lower) || "inf".equals(lower)) {
      return Double.POSITIVE_INFINITY;
    }
    if ("-inf".equals(lower)) {
      return Double.NEGATIVE_INFINITY;
    }
    try {
      return Double.parseDouble(token);
    } catch (NumberFormatException e) {
      throw new ParseException("数值非法: " + token);
    }
  }

  /** label 段右括号定位（引号与转义感知）。 */
  private int findLabelsEnd(String line, int from) {
    boolean inQuotes = false;
    for (int i = from; i < line.length(); i++) {
      char c = line.charAt(i);
      if (inQuotes) {
        if (c == '\\') {
          i++;
        } else if (c == '"') {
          inQuotes = false;
        }
      } else if (c == '"') {
        inQuotes = true;
      } else if (c == '}') {
        return i;
      }
    }
    return -1;
  }

  private static String firstToken(String rest) {
    int space = indexOfSpace(rest);
    return space < 0 ? rest : rest.substring(0, space);
  }

  private static int indexOfSpace(String s) {
    for (int i = 0; i < s.length(); i++) {
      if (Character.isWhitespace(s.charAt(i))) {
        return i;
      }
    }
    return -1;
  }

  private static String strip(String line) {
    String trimmed = line.trim();
    return trimmed.endsWith("\r") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
  }
}

