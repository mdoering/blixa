package org.catalogueoflife.editor.merge.dto;

import java.util.List;

// One page of a merge plan for the review; `total` counts all candidates that pass the filter.
public record MappingPage(List<MappingRow> items, int total) {}
