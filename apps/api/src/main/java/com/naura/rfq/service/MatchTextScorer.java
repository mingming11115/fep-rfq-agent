package com.naura.rfq.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local hybrid score: unit-aware numerics, soft conflict penalties and explainable context bonuses. */
final class MatchTextScorer {
    static final String VERSION = "rfq-hybrid-v2";
    private static final Pattern NEGATION = Pattern.compile(
            "禁止|不得(?![高低])|不能|不可|不含|不包含|无须|无需"
            + "|\\b(?:cannot|can['’]t|must not|shall not|not allowed|without|exclude|no longer)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER = Pattern.compile(
            "(?<![A-Za-z0-9])([≤≥<>]=?|不得高于|不得低于|不低于|不高于|不少于|不多于|不超过|不小于|不大于)?\\s*"
            + "(\\d+(?:[.,]\\d+)?)\\s*(μm|μ|µm|um|mm|cm|m|pa|kpa|mpa|g|kg|s|sec|min|h|小时|分钟|秒|℃|°c|%)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+(?:[._/-][a-z0-9]+)*|[\\p{IsHan}]", Pattern.CASE_INSENSITIVE);
    /** 型号/标准号（canonical 后已小写、去标点），如 sus304、iso9001、secsgem。 */
    private static final Pattern STANDARD = Pattern.compile("[a-z]{2,}\\d+");
    private static final Map<String, Double> UNIT_SCALE = Map.ofEntries(
            Map.entry("μm", 1.0), Map.entry("μ", 1.0), Map.entry("µm", 1.0), Map.entry("um", 1.0),
            Map.entry("mm", 1000.0), Map.entry("cm", 10000.0), Map.entry("m", 1000000.0),
            Map.entry("pa", 1.0), Map.entry("kpa", 1000.0), Map.entry("mpa", 1000000.0),
            Map.entry("g", 1.0), Map.entry("kg", 1000.0),
            Map.entry("s", 1.0), Map.entry("sec", 1.0), Map.entry("秒", 1.0),
            Map.entry("min", 60.0), Map.entry("分钟", 60.0),
            Map.entry("h", 3600.0), Map.entry("小时", 3600.0),
            Map.entry("℃", 1.0), Map.entry("°c", 1.0), Map.entry("%", 1.0));

    /** 上下文：客户/机型同值加分，客户/条件冲突软惩罚并打差异标签。 */
    record ScoreContext(String customer, List<String> models, String verifiedConditions,
                        String sourceCustomer, String sourceModel, String sourceConditions) {
        static final ScoreContext EMPTY = new ScoreContext("", List.of(), "", "", "", "");
        ScoreContext {
            models = models == null ? List.of() : List.copyOf(models);
        }
    }

    record ScoreResult(double finalScore, double semanticScore, double lexicalScore, double contextBonus,
            List<String> diffFlags, String diffSummary) {}

    double score(String current, String candidate) {
        return score(current, candidate, 0).finalScore();
    }

    ScoreResult score(String current, String candidate, double semanticScore) {
        return score(current, candidate, semanticScore, ScoreContext.EMPTY);
    }

    ScoreResult score(String current, String candidate, double semanticScore, ScoreContext context) {
        String left = canonical(current), right = canonical(candidate);
        if (left.isEmpty() || right.isEmpty()) {
            return new ScoreResult(0, semanticScore, 0, 0, List.of(), "文本为空");
        }
        double lexical = dice(tokens(left), tokens(right));
        var flags = new LinkedHashSet<String>();
        var summary = new ArrayList<String>();
        var leftNumbers = numbers(current);
        var rightNumbers = numbers(candidate);
        if (!leftNumbers.equals(rightNumbers)) {
            flags.add("NUMERIC_DIFF");
            summary.add("数值差异: " + String.join(", ", leftNumbers) + " vs " + String.join(", ", rightNumbers));
        }
        if (!negations(current).equals(negations(candidate))) {
            flags.add("NEGATION_DIFF");
            summary.add("否定/禁止语义差异");
        }
        double bonus = 0;
        if (context != null) {
            if (related(context.customer(), context.sourceCustomer())) {
                bonus += 0.05;
            } else if (!context.customer().isBlank() && !context.sourceCustomer().isBlank()) {
                flags.add("CUSTOMER_DIFF");
                summary.add("客户差异: " + context.customer().strip() + " vs " + context.sourceCustomer().strip());
            }
            if (context.models().stream().anyMatch(model -> related(model, context.sourceModel()))) {
                bonus += 0.05;
            }
            if (!context.verifiedConditions().isBlank() && !context.sourceConditions().isBlank()
                    && !sameConditions(context.verifiedConditions(), context.sourceConditions())) {
                flags.add("CONDITION_DIFF");
                summary.add("适用条件差异");
            }
        }
        // 规范定义的硬冲突：数值 0.12、否定 0.20；客户/条件为软降权，取值更低且不归零。
        double penalty = (flags.contains("NUMERIC_DIFF") ? 0.12 : 0)
                + (flags.contains("NEGATION_DIFF") ? 0.20 : 0)
                + (flags.contains("CUSTOMER_DIFF") ? 0.08 : 0)
                + (flags.contains("CONDITION_DIFF") ? 0.08 : 0);
        double value = semanticScore > 0
                ? 0.65 * semanticScore + 0.25 * lexical + bonus - penalty
                : 0.85 * lexical + bonus - penalty;
        return new ScoreResult(clamp(value), semanticScore, lexical, bonus, List.copyOf(flags), String.join("；", summary));
    }

    static String canonical(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Z}\\p{P}\\s]+", "");
    }

    /** 词元权重：普通词元与相邻双字权重 1，型号/标准号权重 3。 */
    private static Map<String, Integer> tokens(String value) {
        var result = new HashMap<String, Integer>();
        Matcher matcher = WORD.matcher(value);
        while (matcher.find()) { result.putIfAbsent(matcher.group(), 1); }
        int[] points = value.codePoints().toArray();
        for (int index = 1; index < points.length; index++) {
            result.putIfAbsent(new String(points, index - 1, 2), 1);
        }
        Matcher standard = STANDARD.matcher(value);
        while (standard.find()) { result.put(standard.group(), 3); }
        return result;
    }

    private static double dice(Map<String, Integer> left, Map<String, Integer> right) {
        if (left.isEmpty() || right.isEmpty()) { return 0; }
        double leftWeight = 0, rightWeight = 0, shared = 0;
        for (int weight : left.values()) { leftWeight += weight; }
        for (var entry : right.entrySet()) {
            rightWeight += entry.getValue();
            int other = left.getOrDefault(entry.getKey(), 0);
            if (other > 0) { shared += Math.min(other, entry.getValue()); }
        }
        return 2.0 * shared / (leftWeight + rightWeight);
    }

    private static Set<String> numbers(String value) {
        var result = new LinkedHashSet<String>();
        Matcher matcher = NUMBER.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC));
        while (matcher.find()) {
            String rawUnit = matcher.group(3);
            double number = Double.parseDouble(matcher.group(2).replace(',', '.'));
            String unit = rawUnit == null ? "" : rawUnit.toLowerCase(Locale.ROOT);
            String family = family(unit);
            if (!family.isEmpty()) { number *= UNIT_SCALE.getOrDefault(unit, 1.0); }
            result.add(comparator(matcher.group(1)) + format(number) + family);
        }
        return result;
    }

    private static String family(String unit) {
        if (unit.isEmpty()) { return ""; }
        if (Set.of("μm", "μ", "µm", "um", "mm", "cm", "m").contains(unit)) { return "length"; }
        if (Set.of("pa", "kpa", "mpa").contains(unit)) { return "pressure"; }
        if (Set.of("g", "kg").contains(unit)) { return "mass"; }
        if (Set.of("s", "sec", "秒", "min", "分钟", "h", "小时").contains(unit)) { return "time"; }
        if (Set.of("℃", "°c").contains(unit)) { return "temperature"; }
        return unit;
    }

    private static String comparator(String value) {
        if (value == null) { return "="; }
        return switch (value) {
            case "≤", "<=", "不超过", "不大于", "不多于", "不高于", "不得高于" -> "LE";
            case "≥", ">=", "不低于", "不少于", "不小于", "不得低于" -> "GE";
            case "<" -> "LT";
            case ">" -> "GT";
            default -> "=";
        };
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.6f", value).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static Set<String> negations(String value) {
        var result = new LinkedHashSet<String>();
        Matcher matcher = NEGATION.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC));
        while (matcher.find()) { result.add(canonical(matcher.group())); }
        return result;
    }

    /** 客户/机型全称与简称互含即视为同一上下文。 */
    private static boolean related(String left, String right) {
        if (left == null || right == null || left.isBlank() || right.isBlank()) { return false; }
        String a = canonical(left), b = canonical(right);
        return !a.isEmpty() && !b.isEmpty() && (a.contains(b) || b.contains(a));
    }

    private static boolean sameConditions(String left, String right) {
        return left.strip().equalsIgnoreCase(right.strip());
    }

    private static double clamp(double value) { return Math.max(0, Math.min(1, value)); }
}
