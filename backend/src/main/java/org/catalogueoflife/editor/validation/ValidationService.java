package org.catalogueoflife.editor.validation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

// Runs every rule on names and brings the stored issues in line with what they find. Always works on a
// chunk of names at a time (one, after a single edit), each in a transaction of its own: with a handful
// of queries for the whole chunk, a project of a million names takes minutes instead of an hour.
//
// `rules` holds every @Component implementing ValidationRule (see the `rules` sub-package), so a new
// rule needs no change here. The transitions of an issue follow
// docs/superpowers/plans/2026-07-08-phase1-validation-engine.md, Task 1 Step 3.
@Service
public class ValidationService {

  private static final Logger log = LoggerFactory.getLogger(ValidationService.class);

  static final int CHUNK = 500;

  private final List<ValidationRule> rules;
  private final Set<String> ruleKeys;
  private final RuleContextLoader contexts;
  private final IssueMapper issues;
  private final NameUsageMapper nameUsages;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate tx;

  public ValidationService(List<ValidationRule> rules, RuleContextLoader contexts, IssueMapper issues,
      NameUsageMapper nameUsages, ObjectMapper objectMapper, PlatformTransactionManager txManager) {
    this.rules = rules;
    this.ruleKeys = rules.stream().map(ValidationRule::key).collect(Collectors.toUnmodifiableSet());
    this.contexts = contexts;
    this.issues = issues;
    this.nameUsages = nameUsages;
    this.objectMapper = objectMapper;
    this.tx = new TransactionTemplate(txManager);
  }

  public void revalidateUsage(int projectId, int usageId) {
    revalidateUsages(projectId, List.of(usageId));
  }

  /**
   * Re-runs every rule for the given names. Names that no longer exist are skipped. Should a chunk
   * fail, its names are tried one by one, so that one name can't keep the others from being checked;
   * what still fails is thrown at the end. Not to be called within a transaction: each chunk commits on
   * its own, and holds up other validations of the project only for that long.
   */
  public void revalidateUsages(int projectId, Collection<Integer> usageIds) {
    List<Integer> ids = List.copyOf(usageIds);
    RuntimeException failure = null;
    for (int from = 0; from < ids.size(); from += CHUNK) {
      List<Integer> chunk = ids.subList(from, Math.min(from + CHUNK, ids.size()));
      try {
        tx.executeWithoutResult(s -> revalidateChunk(projectId, chunk));
      } catch (RuntimeException e) {
        if (chunk.size() == 1) {
          failure = failed(failure, projectId, chunk.getFirst(), e);
          continue;
        }
        log.warn("validating {} names of project {} failed, trying each: {}", chunk.size(), projectId,
            e.getMessage());
        for (Integer id : chunk) {
          try {
            tx.executeWithoutResult(s -> revalidateChunk(projectId, List.of(id)));
          } catch (RuntimeException single) {
            failure = failed(failure, projectId, id, single);
          }
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private static RuntimeException failed(RuntimeException first, int projectId, int id,
      RuntimeException e) {
    log.warn("validating name {} of project {} failed", id, projectId, e);
    return first == null ? e : first;
  }

  public void revalidateProject(int projectId) {
    issues.deleteOrphans(projectId);
    revalidateUsages(projectId, nameUsages.findIdsByProject(projectId));
  }

  /**
   * Re-validates the name and everything below it. Unlike the check after an edit this includes the
   * neighbours, so rules that compare names (genus_year_after_species, duplicate_name) settle across the
   * group. Returns the ids it covered, none if the name doesn't exist.
   */
  public List<Integer> revalidateSubtree(int projectId, int rootUsageId) {
    List<Integer> ids = nameUsages.findSubtreeIds(projectId, rootUsageId);
    revalidateUsages(projectId, ids);
    return ids;
  }

  private void revalidateChunk(int projectId, List<Integer> ids) {
    // Must come first: everything read below has to be newer than what another validation wrote.
    issues.lockValidation(projectId);
    List<NameUsage> usages = nameUsages.findByIds(projectId, ids);

    Map<Integer, Map<String, Issue>> stored = new HashMap<>();
    issues.findByUsages(projectId, ids).forEach(i ->
        stored.computeIfAbsent(i.getEntityId(), k -> new HashMap<>()).put(i.getRule(), i));

    List<Issue> added = new ArrayList<>();
    List<Issue> changed = new ArrayList<>();
    List<Integer> done = new ArrayList<>();
    List<Integer> gone = new ArrayList<>();
    for (RuleContext ctx : contexts.load(projectId, usages)) {
      int usageId = ctx.usage().getId();
      Map<String, Issue> existing = stored.getOrDefault(usageId, Map.of());
      Set<String> settled = new HashSet<>(); // rules whose issue, if any, stays
      for (ValidationRule rule : rules) {
        Optional<Finding> finding;
        try {
          finding = rule.evaluate(ctx);
        } catch (RuntimeException e) {
          log.warn("rule {} failed for name {} of project {}", rule.key(), usageId, projectId, e);
          settled.add(rule.key()); // unknown: leave its issue as it is
          continue;
        }
        if (finding.isEmpty()) {
          continue;
        }
        settled.add(finding.get().rule());
        Issue issue = issue(projectId, usageId, finding.get());
        Issue before = existing.get(issue.getRule());
        if (before == null) {
          added.add(issue);
        } else if (differs(before, issue)) {
          issue.setId(before.getId());
          changed.add(issue);
        }
      }
      for (Issue issue : existing.values()) {
        // Flags of others, such as the matching's col_id_missing, are no business of this one.
        if (settled.contains(issue.getRule()) || !ruleKeys.contains(issue.getRule())) {
          continue;
        }
        switch (IssueStatus.valueOf(issue.getStatus())) {
          case ACCEPTED -> done.add(issue.getId()); // the work is done: kept as a record of it
          case OPEN, REJECTED -> gone.add(issue.getId());
          case DONE -> { }
        }
      }
    }
    if (!added.isEmpty()) {
      issues.insertAll(projectId, IssueMapper.Columns.of(added));
    }
    if (!changed.isEmpty()) {
      issues.updateFindings(IssueMapper.Columns.of(changed));
    }
    if (!done.isEmpty()) {
      issues.markDone(done);
    }
    if (!gone.isEmpty()) {
      issues.deleteByIds(gone);
    }
  }

  // A repeated run finds mostly what is stored already; the rest is compared by the database, which
  // stores the context in a form of its own.
  private static boolean differs(Issue before, Issue now) {
    return IssueStatus.DONE.name().equals(before.getStatus()) || now.getContext() != null
        || before.getContext() != null || !now.getMessage().equals(before.getMessage())
        || !now.getSeverity().equals(before.getSeverity());
  }

  private Issue issue(int projectId, int usageId, Finding finding) {
    Issue issue = new Issue();
    issue.setProjectId(projectId);
    issue.setEntityType(IssueMapper.NAME_USAGE);
    issue.setEntityId(usageId);
    issue.setRule(finding.rule());
    issue.setSeverity(finding.severity().name());
    issue.setMessage(finding.message());
    issue.setContext(finding.context() == null ? null : objectMapper.writeValueAsString(finding.context()));
    return issue;
  }
}
