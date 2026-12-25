package org.catalogueoflife.editor.merge;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;

// Finds where the source's new names attach in the target's classification. A source parent or
// accepted name can be matched to a target name of a different status, and the target's status
// always wins. So the match itself is not always a place to attach to:
//
//   - a synonym stands for its accepted name, if it has exactly one;
//   - a misapplied name stands for nothing: its accepted name is a different taxon;
//   - an unassessed taxon can hold unassessed children and synonyms, but no accepted child (the
//     backbone rule of NameUsageService.requireValidParent), so its nearest accepted ancestor does.
//
// One instance serves one apply run.
final class MergePlacement {

  // What placing needs to know of a target name.
  record Node(int id, Integer parentId, Status status, String name) {

    static Node of(NameUsage u) {
      return new Node(u.getId(), u.getParentId(), u.getStatus(), u.getScientificName());
    }
  }

  private final int targetId;
  private final NameUsageMapper usages;
  private final SynonymAcceptedMapper synonymAccepted;
  private final Map<Integer, NameUsage> source;
  private final Map<Integer, Integer> usageIdMap;
  private final Map<Integer, Node> target = new HashMap<>();

  // `usageIdMap` (source id -> target id) is the run's own map, still being filled at this point.
  MergePlacement(int targetId, NameUsageMapper usages, SynonymAcceptedMapper synonymAccepted,
      List<NameUsage> sourceUsages, Map<Integer, Integer> usageIdMap) {
    this.targetId = targetId;
    this.usages = usages;
    this.synonymAccepted = synonymAccepted;
    this.source = sourceUsages.stream().collect(Collectors.toMap(NameUsage::getId, Function.identity()));
    this.usageIdMap = usageIdMap;
  }

  // Tells about a target name the run has read or added, which saves reading it here.
  void know(NameUsage u) {
    target.put(u.getId(), Node.of(u));
  }

  // The target usage a source usage was matched to or inserted as, or null if it was skipped.
  Node counterpart(Integer sourceId) {
    Integer id = sourceId == null ? null : usageIdMap.get(sourceId);
    return id == null ? null : target(id);
  }

  // The target parent for a new taxon: the taxon its source parent stands for or, failing that, the
  // one of the nearest source ancestor that has any. Null if there is none.
  Node parentFor(NameUsage src) {
    Set<Integer> seen = new HashSet<>();
    Integer ancestor = src.getParentId();
    while (ancestor != null && seen.add(ancestor)) {
      Node parent = taxonFor(ancestor, src.getStatus());
      if (parent != null) {
        return parent;
      }
      NameUsage a = source.get(ancestor);
      ancestor = a == null ? null : a.getParentId();
    }
    return null;
  }

  // The target taxon that the source usage `sourceId` stands for as the parent or accepted name of a
  // usage with status `child`, or null if it stands for none.
  Node taxonFor(Integer sourceId, Status child) {
    Set<Integer> seen = new HashSet<>();
    Node u = counterpart(sourceId);
    while (u != null && seen.add(u.id())) {
      switch (u.status()) {
        case ACCEPTED -> {
          return u;
        }
        case UNASSESSED -> {
          if (child != Status.ACCEPTED) {
            return u;
          }
          u = u.parentId() == null ? null : target(u.parentId());
        }
        case SYNONYM -> {
          List<Integer> accepted = synonymAccepted.findAcceptedFor(targetId, u.id());
          u = accepted.size() == 1 ? target(accepted.get(0)) : null;
        }
        case MISAPPLIED -> {
          return null;
        }
      }
    }
    return null;
  }

  // Why a new name is not attached to the source usage `sourceId` itself, for the run's issues.
  String reason(Integer sourceId) {
    NameUsage src = source.get(sourceId);
    String name = src == null ? "usage " + sourceId : src.getScientificName();
    Node tgt = counterpart(sourceId);
    return tgt == null ? name + " was not merged"
        : name + " is " + describe(tgt.status()) + " in the target";
  }

  static String describe(Status s) {
    return switch (s) {
      case ACCEPTED -> "accepted";
      case SYNONYM -> "a synonym";
      case MISAPPLIED -> "a misapplied name";
      case UNASSESSED -> "unassessed";
    };
  }

  private Node target(int id) {
    return target.computeIfAbsent(id, i -> {
      NameUsage u = usages.findByIdInProject(targetId, i);
      return u == null ? null : Node.of(u);
    });
  }
}
