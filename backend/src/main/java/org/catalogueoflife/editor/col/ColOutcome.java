package org.catalogueoflife.editor.col;

// What came of looking up one name in one identifier scope (ColMatchJobService.matchOneScope); col_match_run
// has a count of each. FAILED means there was no answer, which says nothing about the name.
public enum ColOutcome {
  VERIFIED, ADDED, UPDATED, UNMATCHED, FAILED
}
