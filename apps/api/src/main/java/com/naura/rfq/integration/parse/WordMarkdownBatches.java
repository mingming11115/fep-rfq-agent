package com.naura.rfq.integration.parse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class WordMarkdownBatches {
    private static final Pattern MARKER = Pattern.compile("\\[S([0-9]{1,9})\\]");
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("\\s*\\|[-: |]+\\|\\s*");

    private final List<Part> parts = new ArrayList<>();
    private final Set<Integer> tableHeaders = new HashSet<>();
    private final int[] atomicEnd;

    WordMarkdownBatches(String markdown) {
        this(markdown, List.of());
    }

    WordMarkdownBatches(WordMarkdownReader.Content content) {
        this(content.markdown(), content.atomicSourceGroups());
    }

    private WordMarkdownBatches(String markdown, List<Set<Integer>> atomicSourceGroups) {
        List<String> lines = markdown.lines().toList();
        var text = new StringBuilder();
        int tableHeader = -1;
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            text.append(line).append('\n');
            if (!line.stripLeading().startsWith("|")) {
                tableHeader = -1;
            }
            var sources = new HashSet<Integer>();
            var markers = MARKER.matcher(line);
            while (markers.find()) {
                sources.add(Integer.parseInt(markers.group(1)));
            }
            if (sources.isEmpty()) {
                continue;
            }
            if (line.stripLeading().startsWith("|") && index + 1 < lines.size()
                    && TABLE_SEPARATOR.matcher(lines.get(index + 1)).matches()) {
                text.append(lines.get(++index)).append('\n');
                tableHeader = parts.size();
                tableHeaders.addAll(sources);
            }
            parts.add(new Part(text.toString(), sources, tableHeader, line.stripLeading().startsWith("#")));
            text.setLength(0);
        }
        if (!parts.isEmpty() && !text.isEmpty()) {
            var last = parts.remove(parts.size() - 1);
            parts.add(new Part(last.markdown() + text, last.sources(), last.tableHeader(), last.heading()));
        }
        atomicEnd = atomicEnds(atomicSourceGroups);
    }

    private int[] atomicEnds(List<Set<Integer>> groups) {
        int[] ends = new int[parts.size()];
        for (int index = 0; index < ends.length; index++) { ends[index] = index; }
        if (groups.isEmpty()) { return ends; }
        Map<Integer, Integer> sourceParts = new HashMap<>();
        for (int part = 0; part < parts.size(); part++) {
            for (int source : parts.get(part).sources()) { sourceParts.put(source, part); }
        }
        int[] parent = new int[parts.size()];
        for (int index = 0; index < parent.length; index++) { parent[index] = index; }
        for (var group : groups) {
            Integer first = null;
            for (int source : group) {
                Integer part = sourceParts.get(source);
                if (part == null) { continue; }
                if (first == null) { first = part; } else { union(parent, first, part); }
            }
        }
        Map<Integer, Integer> lastByRoot = new HashMap<>();
        for (int part = 0; part < parts.size(); part++) {
            int root = root(parent, part);
            lastByRoot.merge(root, part, Math::max);
        }
        for (int part = 0; part < parts.size(); part++) { ends[part] = lastByRoot.get(root(parent, part)); }
        return ends;
    }

    private static void union(int[] parent, int left, int right) {
        int leftRoot = root(parent, left), rightRoot = root(parent, right);
        if (leftRoot != rightRoot) { parent[rightRoot] = leftRoot; }
    }

    private static int root(int[] parent, int value) {
        while (parent[value] != value) {
            parent[value] = parent[parent[value]];
            value = parent[value];
        }
        return value;
    }

    int size() {
        return parts.size();
    }

    Set<Integer> tableHeaders() {
        return tableHeaders;
    }

    int endOfBatch(int start, int maxChars, int maxBlocks) {
        int end = start;
        int chars = 0;
        // Leave room for adjacent source blocks and the table header.
        int target = maxChars - maxChars / 4;
        do {
            int proposed = Math.max(end + 1, atomicEnd[end] + 1);
            int added = 0;
            for (int index = end; index < proposed; index++) { added += parts.get(index).markdown().length(); }
            boolean splitsLimits = end > start && (proposed - start > maxBlocks || chars + added > target);
            boolean headingBoundary = end > start && parts.get(end).heading();
            if (splitsLimits || headingBoundary) { break; }
            chars += added;
            end = proposed;
        } while (end < size() && end - start < maxBlocks && chars + parts.get(end).markdown().length() <= target
                && !(end > start && parts.get(end).heading()));
        return end;
    }

    Batch batch(int start, int end, int maxChars, boolean overlap) {
        int first = start;
        int last = end;
        int chars = parts.subList(start, end).stream().mapToInt(part -> part.markdown().length()).sum();
        var text = new StringBuilder();
        var visible = new HashSet<Integer>();
        var primary = new HashSet<Integer>();
        if (overlap) {
            int headerIndex = parts.get(start).tableHeader();
            if (headerIndex >= 0 && headerIndex < start) {
                Part header = parts.get(headerIndex);
                if (chars + header.markdown().length() <= maxChars) {
                    chars += header.markdown().length();
                    text.append(header.markdown());
                    visible.addAll(header.sources());
                }
            }
            if (end < size() && chars + parts.get(end).markdown().length() <= maxChars) {
                chars += parts.get(last++).markdown().length();
            }
            if (start > 0 && start - 1 != headerIndex && chars + parts.get(start - 1).markdown().length() <= maxChars) {
                first--;
            }
        }
        for (int index = first; index < last; index++) {
            Part part = parts.get(index);
            text.append(part.markdown());
            visible.addAll(part.sources());
            if (index >= start && index < end) {
                primary.addAll(part.sources());
            }
        }
        return new Batch(text.toString().strip(), visible, primary);
    }

    record Batch(String markdown, Set<Integer> visible, Set<Integer> primary) { }

    private record Part(String markdown, Set<Integer> sources, int tableHeader, boolean heading) { }
}
