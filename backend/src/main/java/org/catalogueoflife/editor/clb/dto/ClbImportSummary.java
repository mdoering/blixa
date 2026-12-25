package org.catalogueoflife.editor.clb.dto;

import java.util.List;
import java.util.Map;

/**
 * Result of {@code ClbImportService.importFromClb}: how many rows of each kind were added, and what was
 * skipped or placed elsewhere.
 *
 * <p>{@code children} is keyed by the same 7 tokens {@link ClbImportRequest#entityTypes()} uses
 * ({@code "vernacular"}, {@code "distribution"}, {@code "typeMaterial"}, {@code "media"}, {@code
 * "estimate"}, {@code "property"}, {@code "nameRelation"}), every key always present (0 when
 * nothing of that kind was inserted or selected) so a caller can render a fixed-shape summary
 * without null-checking each entry.
 */
public record ClbImportSummary(
    int nameUsages, int synonyms, int references, Map<String, Integer> children, List<ClbImportIssue> issues) {

  public record ClbImportIssue(String entity, String sourceId, String message) {}
}
