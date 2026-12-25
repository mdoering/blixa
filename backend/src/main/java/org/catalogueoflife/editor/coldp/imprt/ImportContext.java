package org.catalogueoflife.editor.coldp.imprt;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.catalogueoflife.editor.coldp.imprt.dto.ImportRunResponse;

// What ArchiveLoader knows about the archive while loading it, and what ImportRunService reports of it
// afterwards.
class ImportContext {

  // A whole column of ids can point nowhere. Beyond these the problems are only counted.
  private static final int MAX_ISSUES = 5000;

  final int projectId;
  // the archive's id -> ours
  final Map<String, Integer> refIds = new HashMap<>();
  final Map<String, Integer> authorIds = new HashMap<>();
  final Map<String, Integer> usageIds = new HashMap<>();
  // The archive's name id -> our id of the first use of that name, for an archive with separate Name and
  // Taxon files; null for a combined NameUsage file, where a name is its usage. Name ids and taxon ids
  // are separate id spaces that often overlap, both being plain counters, so a nameID must never be
  // looked up in usageIds, nor the other way round.
  private final Map<String, Integer> nameIds;
  // Our ids of the names that are taxa, i.e. accepted or unassessed.
  final BitSet taxa = new BitSet();
  int referenceCount;
  int authorCount;
  int nameUsageCount;
  private final List<ImportRunResponse.ImportIssue> issues = new ArrayList<>();
  private int moreIssues;

  ImportContext(int projectId, boolean separateNameIds) {
    this.projectId = projectId;
    this.nameIds = separateNameIds ? new HashMap<>() : null;
  }

  boolean hasSeparateNameIds() {
    return nameIds != null;
  }

  void putNameId(String sourceNameId, int usageId) {
    if (nameIds != null && sourceNameId != null) {
      nameIds.putIfAbsent(sourceNameId, usageId);
    }
  }

  // What a nameID, relatedNameID or basionymID points at; null if it resolves to nothing.
  Integer usageByNameId(String sourceNameId) {
    return (nameIds == null ? usageIds : nameIds).get(sourceNameId);
  }

  void issue(String entity, String sourceId, String message) {
    if (issues.size() < MAX_ISSUES) {
      issues.add(new ImportRunResponse.ImportIssue(entity, sourceId, message));
    } else {
      moreIssues++;
    }
  }

  List<ImportRunResponse.ImportIssue> issues() {
    if (moreIssues > 0) {
      List<ImportRunResponse.ImportIssue> all = new ArrayList<>(issues);
      all.add(new ImportRunResponse.ImportIssue("import", null, "… and " + moreIssues + " more problems"));
      return all;
    }
    return issues;
  }
}
