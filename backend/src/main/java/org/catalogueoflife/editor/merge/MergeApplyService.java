package org.catalogueoflife.editor.merge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import life.catalogue.api.model.CslName;
import life.catalogue.api.vocab.Environment;
import org.catalogueoflife.editor.child.DistributionMapper;
import org.catalogueoflife.editor.child.EstimateMapper;
import org.catalogueoflife.editor.child.MediaMapper;
import org.catalogueoflife.editor.child.NameRelationMapper;
import org.catalogueoflife.editor.child.PropertyMapper;
import org.catalogueoflife.editor.child.TaxonChildMapper;
import org.catalogueoflife.editor.child.TypeMaterialMapper;
import org.catalogueoflife.editor.child.VernacularMapper;
import org.catalogueoflife.editor.child.dto.DistributionRequest;
import org.catalogueoflife.editor.child.dto.DistributionResponse;
import org.catalogueoflife.editor.child.dto.EstimateRequest;
import org.catalogueoflife.editor.child.dto.EstimateResponse;
import org.catalogueoflife.editor.child.dto.MediaRequest;
import org.catalogueoflife.editor.child.dto.MediaResponse;
import org.catalogueoflife.editor.child.dto.NameRelationRequest;
import org.catalogueoflife.editor.child.dto.NameRelationResponse;
import org.catalogueoflife.editor.child.dto.PropertyRequest;
import org.catalogueoflife.editor.child.dto.PropertyResponse;
import org.catalogueoflife.editor.child.dto.TypeMaterialRequest;
import org.catalogueoflife.editor.child.dto.TypeMaterialResponse;
import org.catalogueoflife.editor.child.dto.VernacularRequest;
import org.catalogueoflife.editor.child.dto.VernacularResponse;
import org.catalogueoflife.editor.merge.dto.Candidate;
import org.catalogueoflife.editor.merge.dto.Category;
import org.catalogueoflife.editor.merge.dto.MergePlan;
import org.catalogueoflife.editor.merge.dto.MergeRunResponse;
import org.catalogueoflife.editor.merge.dto.MergeRunResponse.MergeIssue;
import org.catalogueoflife.editor.merge.dto.Mode;
import org.catalogueoflife.editor.name.IdBlocks;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.NameUsageService;
import org.catalogueoflife.editor.name.PdfService;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceCitationService;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.SynAccLink;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;
import org.catalogueoflife.editor.name.TaxonInfoMapper;
import org.catalogueoflife.editor.parse.NameParserService;
import org.catalogueoflife.editor.project.ProjectMapper;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.Role;
import org.catalogueoflife.editor.validation.ValidationService;
import org.gbif.nameparser.api.NomCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

// The second half of a project merge: writes the reviewed plan of a merge_run into the target project.
//
// Every source record is either MATCHED to a target record, or added to the target as new. The mode
// says what happens to a matched record: NEW_ONLY leaves it alone, FILL_GAPS fills its empty fields and
// adds records it lacks, OVERWRITE replaces its values and records with those the source has. Neither
// ever blanks a field. An added or changed record gets the identifier src:<source id>.
//
// The status of a matched name is never changed, as that would mean a demote or promote. A different
// one is reported, and what attaches to the name follows the target's status, see MergePlacement.
//
// A merge runs in one transaction or, if so chosen, commits every batch of coldp.merge.apply-batch
// records. Each batch is complete in itself: references first, then the names from the root down, each
// with its parent, accepted names and records. So if a batched merge fails, what it added is in place,
// and merging again finds it through its src: identifier and goes on with the rest. Only genus links and
// relations between names come last, since they can point to any name.
@Service
public class MergeApplyService {

  private static final Logger log = LoggerFactory.getLogger(MergeApplyService.class);

  // The names of the id counters, which every writer of these records shares (see id_seq).
  private static final String REFERENCE_ENTITY = "reference";
  private static final String NAME_USAGE_ENTITY = "name_usage";
  private static final String TYPE_MATERIAL_ENTITY = "type_material";
  private static final String DISTRIBUTION_ENTITY = "distribution";
  private static final String VERNACULAR_ENTITY = "vernacular";
  private static final String MEDIA_ENTITY = "media";
  private static final String ESTIMATE_ENTITY = "estimate";
  private static final String NAME_RELATION_ENTITY = "name_relation";
  private static final String PROPERTY_ENTITY = "property";

  // Scope of the identifier an added or changed record gets: src:<source id>.
  static final String PROVENANCE_SCOPE = "src";

  private final MergeRunMapper runs;
  private final ProjectService projectService;
  private final ProjectMapper projects;
  private final IdBlocks idBlocks;
  private final ReferenceMapper references;
  private final ReferenceCitationService citations;
  private final PdfService pdfs;
  private final NameUsageMapper usages;
  private final SynonymAcceptedMapper synonymAccepted;
  private final TaxonInfoMapper taxonInfo;
  private final NameParserService parser;
  private final ObjectMapper json;
  private final List<ChildKind<?, ?>> usageRecords;
  private final ChildKind<?, ?> relations;
  private final ValidationService validationService;
  private final TransactionTemplate txTemplate;
  private final int batchSize;

  // run() has to be called through the Spring proxy for @Async to work; @Lazy breaks the cycle.
  @Autowired
  @Lazy
  private MergeApplyService self;

  public MergeApplyService(MergeRunMapper runs, ProjectService projectService, ProjectMapper projects,
      IdBlocks idBlocks, ReferenceMapper references, ReferenceCitationService citations, PdfService pdfs,
      NameUsageMapper usages, SynonymAcceptedMapper synonymAccepted, TaxonInfoMapper taxonInfo,
      NameParserService parser, ObjectMapper json, DistributionMapper distributions, EstimateMapper estimates,
      MediaMapper media, PropertyMapper properties, VernacularMapper vernaculars,
      TypeMaterialMapper typeMaterials, NameRelationMapper nameRelations, TaxonChildMapper taxonChild,
      ValidationService validationService, PlatformTransactionManager txManager,
      @Value("${coldp.merge.apply-batch:500}") int batchSize) {
    this.runs = runs;
    this.projectService = projectService;
    this.projects = projects;
    this.idBlocks = idBlocks;
    this.references = references;
    this.citations = citations;
    this.pdfs = pdfs;
    this.usages = usages;
    this.synonymAccepted = synonymAccepted;
    this.taxonInfo = taxonInfo;
    this.parser = parser;
    this.json = json;
    this.validationService = validationService;
    this.txTemplate = new TransactionTemplate(txManager);
    this.batchSize = batchSize;

    ChildKind<DistributionRequest, DistributionResponse> distribution = new ChildKind<>(
        DISTRIBUTION_ENTITY, true, distributions::findByUsages, distributions::insert, DistributionResponse::usageId,
        (row, run) -> new DistributionRequest(row.area(), row.areaId(),
            row.gazetteer(), row.establishmentMeans(), row.threatStatus(),
            run.reference(DISTRIBUTION_ENTITY, row.usageId(), row.referenceId()), row.remarks(), null),
        req -> key(req.area(), req.areaId(), req.gazetteer(), req.establishmentMeans(), req.threatStatus(),
            req.referenceId(), req.remarks()),
        res -> key(res.area(), res.areaId(), res.gazetteer(), res.establishmentMeans(), res.threatStatus(),
            res.referenceId(), res.remarks()),
        taxonChild::deleteDistributions);

    ChildKind<EstimateRequest, EstimateResponse> estimate = new ChildKind<>(
        ESTIMATE_ENTITY, true, estimates::findByUsages, estimates::insert, EstimateResponse::usageId,
        (row, run) -> new EstimateRequest(row.estimate(), row.type(),
            run.reference(ESTIMATE_ENTITY, row.usageId(), row.referenceId()), row.remarks(), null),
        req -> key(req.estimate(), req.type(), req.referenceId(), req.remarks()),
        res -> key(res.estimate(), res.type(), res.referenceId(), res.remarks()),
        taxonChild::deleteEstimates);

    ChildKind<MediaRequest, MediaResponse> mediaKind = new ChildKind<>(
        MEDIA_ENTITY, true, media::findByUsages, media::insert, MediaResponse::usageId,
        (row, run) -> new MediaRequest(row.url(), row.type(), row.title(),
            row.creator(), row.license(), row.link(), row.remarks(), null),
        req -> key(req.url(), req.type(), req.title(), req.creator(), req.license(), req.link(), req.remarks()),
        res -> key(res.url(), res.type(), res.title(), res.creator(), res.license(), res.link(), res.remarks()),
        taxonChild::deleteMedia);

    ChildKind<PropertyRequest, PropertyResponse> property = new ChildKind<>(
        PROPERTY_ENTITY, true, properties::findByUsages, properties::insert, PropertyResponse::usageId,
        (row, run) -> new PropertyRequest(row.property(), row.value(),
            row.page(), run.reference(PROPERTY_ENTITY, row.usageId(), row.referenceId()),
            row.remarks(), null),
        req -> key(req.property(), req.value(), req.page(), req.referenceId(), req.remarks()),
        res -> key(res.property(), res.value(), res.page(), res.referenceId(), res.remarks()),
        taxonChild::deleteProperties);

    ChildKind<VernacularRequest, VernacularResponse> vernacular = new ChildKind<>(
        VERNACULAR_ENTITY, true, vernaculars::findByUsages, vernaculars::insert, VernacularResponse::usageId,
        (row, run) -> new VernacularRequest(row.name(), row.language(),
            row.country(), row.sex(), row.preferred(),
            run.reference(VERNACULAR_ENTITY, row.usageId(), row.referenceId()), row.remarks(), null),
        req -> key(req.name(), req.language(), req.country(), req.sex(), req.preferred(), req.referenceId(),
            req.remarks()),
        res -> key(res.name(), res.language(), res.country(), res.sex(), res.preferred(), res.referenceId(),
            res.remarks()),
        taxonChild::deleteVernaculars);

    ChildKind<TypeMaterialRequest, TypeMaterialResponse> typeMaterial = new ChildKind<>(
        TYPE_MATERIAL_ENTITY, false, typeMaterials::findByUsages, typeMaterials::insert, TypeMaterialResponse::usageId,
        (row, run) -> new TypeMaterialRequest(row.citation(), row.status(),
            row.institutionCode(), row.catalogNumber(), row.occurrenceId(), row.locality(), row.country(),
            row.collector(), row.date(), row.sex(),
            run.reference(TYPE_MATERIAL_ENTITY, row.usageId(), row.referenceId()), row.link(),
            row.remarks(), row.latitude(), row.longitude(), null),
        req -> key(req.citation(), req.status(), req.institutionCode(), req.catalogNumber(), req.occurrenceId(),
            req.locality(), req.country(), req.collector(), req.date(), req.sex(), req.referenceId(), req.link(),
            req.remarks(), req.latitude(), req.longitude()),
        res -> key(res.citation(), res.status(), res.institutionCode(), res.catalogNumber(), res.occurrenceId(),
            res.locality(), res.country(), res.collector(), res.date(), res.sex(), res.referenceId(), res.link(),
            res.remarks(), res.latitude(), res.longitude()),
        (projectId, usageId) -> typeMaterials.findByUsage(projectId, usageId)
            .forEach(r -> typeMaterials.delete(projectId, r.id())));

    ChildKind<NameRelationRequest, NameRelationResponse> relation = new ChildKind<>(
        NAME_RELATION_ENTITY, false, nameRelations::findByUsages, nameRelations::insert, NameRelationResponse::usageId,
        (row, run) -> {
          Integer relatedTarget = run.usageIds.get(row.relatedUsageId());
          if (relatedTarget == null) {
            run.issue(NAME_RELATION_ENTITY, row.usageId(), "relatedNameID " + row.relatedUsageId() + " not resolved");
            return null;
          }
          return new NameRelationRequest(relatedTarget, row.type(),
              run.reference(NAME_RELATION_ENTITY, row.usageId(), row.referenceId()), row.page(),
              row.remarks(), null);
        },
        req -> key(req.relatedUsageId(), req.type(), req.referenceId(), req.page(), req.remarks()),
        res -> key(res.relatedUsageId(), res.type(), res.referenceId(), res.page(), res.remarks()),
        (projectId, usageId) -> nameRelations.findByUsage(projectId, usageId)
            .forEach(r -> nameRelations.delete(projectId, r.id())));

    this.usageRecords = List.of(distribution, estimate, mediaKind, property, vernacular, typeMaterial);
    this.relations = relation;
  }

  // Starts writing a PLANNED run in the background. If nothing in the plan is matched, e.g. for an empty
  // target, the merge is always batched: there is nothing in the target that it could half change.
  public MergeRunResponse apply(int userId, int targetId, long runId, Mode mode, Boolean transactionalReq) {
    if (mode == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mode is required");
    }
    requireOwnerOrEditor(projectService.requireRole(userId, targetId));
    MergeRun run = requireRunInTarget(targetId, runId);
    requirePlanned(run);
    MergePlan plan = json.readValue(run.getPlan(), MergePlan.class);
    boolean transactional = isFullImport(plan) ? false : (transactionalReq == null || transactionalReq);

    // startApply only moves a run that is still PLANNED, so that of two clicks at once one wins.
    int cas = runs.startApply(runId, mode.name(), transactional);
    if (cas == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "merge run is not in PLANNED state (already applying or applied)");
    }
    int sourceId = run.getSourceProjectId().intValue();
    try {
      self.run(runId, sourceId, targetId, mode, transactional, userId, plan);
    } catch (TaskRejectedException e) {
      runs.fail(runId, "merge apply service busy — try again later");
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
          "merge apply service busy, try again later");
    }
    return MergeRunResponse.of(runs.findById(runId), json);
  }

  // The apply job itself, off the request thread. A merge that wrote everything is DONE even if the
  // validation after it fails.
  @Async(MergeAsyncConfig.EXECUTOR_BEAN)
  public void run(long runId, int sourceId, int targetId, Mode mode, boolean transactional, int userId,
      MergePlan plan) {
    try {
      Apply apply = new Apply(sourceId, targetId, mode, userId, plan);
      if (transactional) {
        txTemplate.executeWithoutResult(tx -> apply.execute(Runnable::run));
      } else {
        apply.execute(batch -> txTemplate.executeWithoutResult(tx -> batch.run()));
      }
      runs.finish(runId, apply.issues.isEmpty() ? null : json.writeValueAsString(apply.issues));
    } catch (Exception | Error e) {
      log.warn("merge apply run {} failed (source {}, target {}): {}", runId, sourceId, targetId, e.getMessage(), e);
      runs.fail(runId, e.getMessage() == null ? e.toString() : e.getMessage());
      return;
    }
    try {
      validationService.revalidateProject(targetId);
    } catch (Exception e) {
      log.warn("post-merge revalidation failed for run {} (target {}); merge stays DONE: {}",
          runId, targetId, e.getMessage(), e);
    }
  }

  // One apply run: the plan and what has been mapped so far.
  private final class Apply {

    private final int sourceId;
    private final int targetId;
    private final Mode mode;
    private final int userId;
    private final NomCode nomCode;
    private final String cslStyle;
    private final Map<String, Candidate> refPlan;
    private final Map<String, Candidate> namePlan;

    // source id -> target id, of matched records from the start and of new ones once they are added
    private final Map<Integer, Integer> refIds = new HashMap<>();
    private final Map<Integer, Integer> usageIds = new HashMap<>();
    private final Set<Integer> matchedUsages = new HashSet<>();
    // Source records matched to a target record that an earlier one is matched to as well. They only
    // fill gaps, as overwriting would replace what the first one brought, and leave its identifier.
    private final Set<Integer> laterRefs = new HashSet<>();
    private final Set<Integer> laterUsages = new HashSet<>();
    // Source names whose genus was not in the target yet when they were added.
    private final List<Integer> genusPending = new ArrayList<>();
    private final List<MergeIssue> issues = new ArrayList<>();
    private MergePlacement placement;
    private Map<Integer, List<Integer>> acceptedOf;

    Apply(int sourceId, int targetId, Mode mode, int userId, MergePlan plan) {
      this.sourceId = sourceId;
      this.targetId = targetId;
      this.mode = mode;
      this.userId = userId;
      this.nomCode = projects.findById(targetId).getNomCode();
      this.cslStyle = projectService.getCslStyle(targetId);
      this.refPlan = indexBySourceId(plan.references());
      this.namePlan = indexBySourceId(plan.names());
    }

    // `commit` runs one batch, in a transaction of its own if the merge is batched.
    void execute(Consumer<Runnable> commit) {
      List<Integer> sourceRefs = references.findIds(sourceId);
      mapMatched(sourceRefs, refPlan, new HashSet<>(references.findIds(targetId)), refIds, laterRefs);
      inBatches(commit, sourceRefs, this::applyReferences);

      List<NameUsage> tree = fromTheRoot(usages.findNames(sourceId));
      List<Integer> names = tree.stream().map(NameUsage::getId).toList();
      Set<Integer> targetIds = new HashSet<>(usages.findAllIds(targetId));
      mapMatched(names, namePlan, targetIds, usageIds, laterUsages);
      matchedUsages.addAll(usageIds.keySet());
      placement = new MergePlacement(targetId, usages, synonymAccepted, tree, usageIds);
      acceptedOf = synonymAccepted.findAllLinks(sourceId).stream().collect(Collectors.groupingBy(
          SynAccLink::synonymId, Collectors.mapping(SynAccLink::acceptedId, Collectors.toList())));
      inBatches(commit, names, this::applyNames);
      inBatches(commit, genusPending, this::linkGenera);
      inBatches(commit, names, ids -> applyRecords(relations, ids));
    }

    private void inBatches(Consumer<Runnable> commit, List<Integer> ids, Consumer<List<Integer>> action) {
      for (int i = 0; i < ids.size(); i += batchSize) {
        List<Integer> batch = ids.subList(i, Math.min(ids.size(), i + batchSize));
        commit.accept(() -> action.accept(batch));
      }
    }

    private void mapMatched(List<Integer> sourceIds, Map<String, Candidate> plan, Set<Integer> existing,
        Map<Integer, Integer> idMap, Set<Integer> later) {
      Set<Integer> taken = new HashSet<>();
      for (Integer id : sourceIds) {
        Candidate c = plan.get(String.valueOf(id));
        Integer target = c == null || c.category() != Category.MATCHED ? null : parseTargetId(c);
        if (target != null && existing.contains(target)) {
          idMap.put(id, target);
          if (!taken.add(target)) {
            later.add(id);
          }
        }
      }
    }

    // What the plan says to do with a source record, or null if it can't be merged, which is reported.
    private Category planned(String entity, Integer id, Map<String, Candidate> plan, Map<Integer, Integer> idMap) {
      Candidate c = plan.get(String.valueOf(id));
      if (c == null) {
        issue(entity, id, "source changed since planning — not in reviewed plan, skipped");
        return null;
      }
      if (c.category() == Category.MATCHED && !idMap.containsKey(id)) {
        issue(entity, id, parseTargetId(c) == null ? "matched candidate has no valid target id — skipped"
            : "the record it was matched to no longer exists — skipped");
        return null;
      }
      // a possible match nobody confirmed is added as new
      return c.category() == Category.MATCHED ? Category.MATCHED : Category.NEW;
    }

    private void issue(String entity, Integer id, String message) {
      issues.add(new MergeIssue(entity, String.valueOf(id), message));
    }

    private Mode modeFor(boolean later) {
      return later && mode == Mode.OVERWRITE ? Mode.FILL_GAPS : mode;
    }

    private void reportLater(String entity, Integer id, String label) {
      if (mode == Mode.OVERWRITE) {
        issue(entity, id, label + " is the same record as another one of the source: it only filled gaps");
      }
    }

    // ----- references -----

    private void applyReferences(List<Integer> ids) {
      Map<Integer, Reference> source = byId(references.findByIds(sourceId, ids), Reference::getId);
      Map<Integer, Reference> target = mode == Mode.NEW_ONLY ? Map.of()
          : byId(references.findByIds(targetId, mapped(ids, refIds)), Reference::getId);
      List<Reference> added = new ArrayList<>();
      for (Integer id : ids) {
        Reference src = source.get(id);
        Category category = src == null ? null : planned(REFERENCE_ENTITY, id, refPlan, refIds);
        if (category == Category.NEW) {
          added.add(src);
        } else if (category == Category.MATCHED && target.containsKey(refIds.get(id))) {
          reconcileReference(src, target.get(refIds.get(id)), modeFor(laterRefs.contains(id)));
          if (laterRefs.contains(id)) {
            reportLater(REFERENCE_ENTITY, id, src.getCitation());
          }
        }
      }
      if (added.isEmpty()) {
        return;
      }
      int next = idBlocks.reserve(targetId, REFERENCE_ENTITY, added.size());
      for (Reference src : added) {
        Reference r = newReference(src, next++);
        references.insert(r);
        refIds.put(src.getId(), r.getId());
      }
    }

    private Reference newReference(Reference src, int id) {
      Reference r = new Reference();
      r.setId(id);
      r.setProjectId(targetId);
      r.setModifiedBy(userId);
      r.setCitation(src.getCitation());
      r.setCitationManual(src.isCitationManual());
      r.setType(src.getType());
      r.setAuthor(src.getAuthor());
      r.setEditor(src.getEditor());
      r.setTitle(src.getTitle());
      r.setTitleShort(src.getTitleShort());
      r.setContainerTitle(src.getContainerTitle());
      r.setContainerTitleShort(src.getContainerTitleShort());
      r.setIssued(src.getIssued());
      r.setVolume(src.getVolume());
      r.setIssue(src.getIssue());
      r.setPage(src.getPage());
      r.setPublisher(src.getPublisher());
      r.setDoi(src.getDoi());
      r.setIsbn(src.getIsbn());
      r.setIssn(src.getIssn());
      r.setLink(src.getLink());
      r.setAccessed(src.getAccessed());
      r.setRemarks(src.getRemarks());
      r.setBhlItemId(src.getBhlItemId());
      r.setPdf(copyPdf(src, id));
      r.setAlternativeId(withProvenance(src.getAlternativeId(), src.getId()));
      renderCitation(r);
      return r;
    }

    private void reconcileReference(Reference src, Reference tgt, Mode mode) {
      boolean changed = false;
      String v;
      boolean noCitation = isBlank(tgt.getCitation());
      if (!isBlank(src.getCitation()) && (noCitation || mode == Mode.OVERWRITE)) {
        changed = !src.getCitation().equals(tgt.getCitation()) || src.isCitationManual() != tgt.isCitationManual();
        tgt.setCitation(src.getCitation());
        tgt.setCitationManual(src.isCitationManual());
      } else if (!noCitation && !tgt.isCitationManual() && !citations.isStructured(tgt)
          && citations.isStructured(src)) {
        // its text did not come from its fields, so filling them must not replace it
        tgt.setCitationManual(true);
        changed = true;
      }
      v = mergeString(tgt.getType(), src.getType(), mode);
      if (!Objects.equals(v, tgt.getType())) { tgt.setType(v); changed = true; }
      // an empty list counts as blank, hence mergeList
      List<CslName> vNames = mergeList(tgt.getAuthor(), src.getAuthor(), mode);
      if (!Objects.equals(vNames, tgt.getAuthor())) { tgt.setAuthor(vNames); changed = true; }
      vNames = mergeList(tgt.getEditor(), src.getEditor(), mode);
      if (!Objects.equals(vNames, tgt.getEditor())) { tgt.setEditor(vNames); changed = true; }
      v = mergeString(tgt.getTitle(), src.getTitle(), mode);
      if (!Objects.equals(v, tgt.getTitle())) { tgt.setTitle(v); changed = true; }
      v = mergeString(tgt.getTitleShort(), src.getTitleShort(), mode);
      if (!Objects.equals(v, tgt.getTitleShort())) { tgt.setTitleShort(v); changed = true; }
      v = mergeString(tgt.getContainerTitle(), src.getContainerTitle(), mode);
      if (!Objects.equals(v, tgt.getContainerTitle())) { tgt.setContainerTitle(v); changed = true; }
      v = mergeString(tgt.getContainerTitleShort(), src.getContainerTitleShort(), mode);
      if (!Objects.equals(v, tgt.getContainerTitleShort())) { tgt.setContainerTitleShort(v); changed = true; }
      v = mergeString(tgt.getIssued(), src.getIssued(), mode);
      if (!Objects.equals(v, tgt.getIssued())) { tgt.setIssued(v); changed = true; }
      v = mergeString(tgt.getVolume(), src.getVolume(), mode);
      if (!Objects.equals(v, tgt.getVolume())) { tgt.setVolume(v); changed = true; }
      v = mergeString(tgt.getIssue(), src.getIssue(), mode);
      if (!Objects.equals(v, tgt.getIssue())) { tgt.setIssue(v); changed = true; }
      v = mergeString(tgt.getPage(), src.getPage(), mode);
      if (!Objects.equals(v, tgt.getPage())) { tgt.setPage(v); changed = true; }
      v = mergeString(tgt.getPublisher(), src.getPublisher(), mode);
      if (!Objects.equals(v, tgt.getPublisher())) { tgt.setPublisher(v); changed = true; }
      v = mergeString(tgt.getDoi(), src.getDoi(), mode);
      if (!Objects.equals(v, tgt.getDoi())) { tgt.setDoi(v); changed = true; }
      v = mergeString(tgt.getIsbn(), src.getIsbn(), mode);
      if (!Objects.equals(v, tgt.getIsbn())) { tgt.setIsbn(v); changed = true; }
      v = mergeString(tgt.getIssn(), src.getIssn(), mode);
      if (!Objects.equals(v, tgt.getIssn())) { tgt.setIssn(v); changed = true; }
      v = mergeString(tgt.getLink(), src.getLink(), mode);
      if (!Objects.equals(v, tgt.getLink())) { tgt.setLink(v); changed = true; }
      v = mergeString(tgt.getAccessed(), src.getAccessed(), mode);
      if (!Objects.equals(v, tgt.getAccessed())) { tgt.setAccessed(v); changed = true; }
      v = mergeString(tgt.getRemarks(), src.getRemarks(), mode);
      if (!Objects.equals(v, tgt.getRemarks())) { tgt.setRemarks(v); changed = true; }

      if (!laterRefs.contains(src.getId())) {
        List<String> altIds = withProvenance(tgt.getAlternativeId(), src.getId());
        if (!Objects.equals(altIds, tgt.getAlternativeId())) { tgt.setAlternativeId(altIds); changed = true; }
      }

      if (changed) {
        renderCitation(tgt);
        tgt.setModifiedBy(userId);
        if (references.update(tgt) == 0) {
          issue(REFERENCE_ENTITY, src.getId(), "matched target changed concurrently — reconciliation skipped");
          return;
        }
        tgt.setVersion(tgt.getVersion() + 1);
      }
      // The PDF and BHL link have their own writes. A PDF the target has is kept in any mode.
      Integer bhl = mergeScalar(tgt.getBhlItemId(), src.getBhlItemId(), mode);
      if (!Objects.equals(bhl, tgt.getBhlItemId())) {
        references.setBhlItem(targetId, tgt.getId(), bhl, userId);
        tgt.setBhlItemId(bhl);
        tgt.setVersion(tgt.getVersion() + 1);
      }
      String pdf = tgt.getPdf() == null ? copyPdf(src, tgt.getId()) : null;
      if (pdf != null) {
        references.updatePdf(targetId, tgt.getId(), pdf, userId, tgt.getVersion());
        tgt.setPdf(pdf);
        tgt.setVersion(tgt.getVersion() + 1);
      }
    }

    private void renderCitation(Reference r) {
      if (!r.isCitationManual() && citations.isStructured(r)) {
        r.setCitation(citations.render(r, cslStyle));
      }
    }

    // A copy of its own, as each reference deletes its file. Deleted again if the batch is rolled back.
    private String copyPdf(Reference src, int refId) {
      if (src.getPdf() == null) {
        return null;
      }
      String copy = pdfs.copy(src.getPdf(), targetId, refId);
      if (copy == null) {
        issue(REFERENCE_ENTITY, src.getId(), "its PDF could not be copied");
        return null;
      }
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCompletion(int status) {
          if (status != STATUS_COMMITTED) {
            pdfs.delete(copy);
          }
        }
      });
      return copy;
    }

    // The target id of a source reference that a record cites; reported and null if there is none.
    private Integer reference(String entity, Integer id, Integer sourceRefId) {
      if (sourceRefId == null) {
        return null;
      }
      Integer refId = refIds.get(sourceRefId);
      if (refId == null) {
        issue(entity, id, "referenceID " + sourceRefId + " not resolved");
      }
      return refId;
    }

    private List<Integer> citedReferences(NameUsage src) {
      if (src.getReferenceId() == null) {
        return null;
      }
      List<Integer> mapped = src.getReferenceId().stream()
          .map(r -> reference(NAME_USAGE_ENTITY, src.getId(), r)).filter(Objects::nonNull).distinct().toList();
      return mapped.isEmpty() ? null : mapped;
    }

    // ----- names -----

    private void applyNames(List<Integer> ids) {
      Map<Integer, NameUsage> source = byId(usages.findByIds(sourceId, ids), NameUsage::getId);
      Map<Integer, NameUsage> target = byId(usages.findByIds(targetId, mapped(ids, usageIds)), NameUsage::getId);
      target.values().forEach(placement::know);
      int added = (int) ids.stream().map(id -> namePlan.get(String.valueOf(id)))
          .filter(c -> c != null && c.category() != Category.MATCHED).count();
      int next = added == 0 ? 0 : idBlocks.reserve(targetId, NAME_USAGE_ENTITY, added);
      for (Integer id : ids) {
        NameUsage src = source.get(id);
        Category category = src == null ? null : planned(NAME_USAGE_ENTITY, id, namePlan, usageIds);
        if (category == Category.NEW) {
          addName(src, next++);
        } else if (category == Category.MATCHED && mode != Mode.NEW_ONLY && target.containsKey(usageIds.get(id))) {
          reconcileName(src, target.get(usageIds.get(id)), modeFor(laterUsages.contains(id)));
          linkToAccepted(src);
          if (laterUsages.contains(id)) {
            reportLater(NAME_USAGE_ENTITY, id, src.getScientificName());
          }
        }
      }
      for (ChildKind<?, ?> kind : usageRecords) {
        applyRecords(kind, ids);
      }
    }

    private void addName(NameUsage src, int id) {
      NameUsage u = newName(src, id);
      if (u.getStatus().isTaxon()) {
        u.setParentId(findParent(src));
      }
      usages.insert(u);
      if (u.getStatus().isTaxon() && hasTaxonInfo(u)) {
        saveTaxonInfo(u);
      }
      usageIds.put(src.getId(), id);
      placement.know(u);
      linkToAccepted(src);
    }

    // Where the source's own parent can't be the parent because of its status in the target,
    // MergePlacement finds the taxon that stands in for it, and an issue says so.
    private Integer findParent(NameUsage src) {
      Integer srcParentId = src.getParentId();
      if (srcParentId == null) {
        return null;
      }
      MergePlacement.Node parent = placement.parentFor(src);
      if (parent == null) {
        issue(NAME_USAGE_ENTITY, src.getId(),
            "unanchored: " + src.getScientificName() + ", " + placement.reason(srcParentId));
        return null;
      }
      if (!parent.equals(placement.counterpart(srcParentId))) {
        issue(NAME_USAGE_ENTITY, src.getId(), src.getScientificName() + " placed under " + parent.name() + ": "
            + placement.reason(srcParentId));
      }
      return parent.id();
    }

    // Links the target name of a source synonym to the taxa that the synonym's accepted names stand for.
    // A name that is a taxon in the target gets no link: it would be accepted and a synonym at once.
    private void linkToAccepted(NameUsage src) {
      List<Integer> accepted = acceptedOf.getOrDefault(src.getId(), List.of());
      MergePlacement.Node tgt = placement.counterpart(src.getId());
      if (src.getStatus().isTaxon() || accepted.isEmpty() || tgt == null || tgt.status().isTaxon()) {
        return;
      }
      int ordinal = synonymAccepted.countBySynonym(targetId, tgt.id());
      for (Integer srcAcceptedId : accepted) {
        MergePlacement.Node taxon = placement.taxonFor(srcAcceptedId, tgt.status());
        if (taxon == null) {
          issue(NAME_USAGE_ENTITY, src.getId(), tgt.name() + " not linked to an accepted name: "
              + placement.reason(srcAcceptedId));
        } else if (synonymAccepted.link(targetId, tgt.id(), taxon.id(), ordinal) > 0) { // 0: is linked already
          ordinal++;
          if (!taxon.equals(placement.counterpart(srcAcceptedId))) {
            issue(NAME_USAGE_ENTITY, src.getId(), tgt.name() + " linked to " + taxon.name() + ": "
                + placement.reason(srcAcceptedId));
          }
        }
      }
    }

    private NameUsage newName(NameUsage src, int id) {
      NameUsage u = new NameUsage();
      u.setId(id);
      u.setProjectId(targetId);
      u.setModifiedBy(userId);
      u.setStatus(src.getStatus());
      u.setOrdinal(src.getOrdinal());
      u.setNamePhrase(src.getNamePhrase());
      u.setScientificName(src.getScientificName());
      u.setAuthorship(src.getAuthorship());
      u.setRank(src.getRank());
      u.setUninomial(src.getUninomial());
      u.setGenus(src.getGenus());
      u.setInfragenericEpithet(src.getInfragenericEpithet());
      u.setSpecificEpithet(src.getSpecificEpithet());
      u.setInfraspecificEpithet(src.getInfraspecificEpithet());
      u.setCultivarEpithet(src.getCultivarEpithet());
      u.setNotho(src.getNotho());
      u.setCombinationAuthorship(src.getCombinationAuthorship());
      u.setCombinationExAuthorship(src.getCombinationExAuthorship());
      u.setCombinationAuthorshipYear(src.getCombinationAuthorshipYear());
      u.setBasionymAuthorship(src.getBasionymAuthorship());
      u.setBasionymExAuthorship(src.getBasionymExAuthorship());
      u.setBasionymAuthorshipYear(src.getBasionymAuthorshipYear());
      u.setSanctioningAuthor(src.getSanctioningAuthor());
      u.setNomStatus(src.getNomStatus());
      u.setPublishedInYear(src.getPublishedInYear());
      u.setPublishedInPage(src.getPublishedInPage());
      u.setPublishedInPageLink(src.getPublishedInPageLink());
      u.setGender(src.getGender());
      u.setGenderAgreement(src.getGenderAgreement());
      u.setEtymology(src.getEtymology());
      u.setRemarks(src.getRemarks());

      if (src.getStatus().isTaxon()) {
        u.setExtinct(src.getExtinct());
        u.setEnvironment(src.getEnvironment());
        u.setTemporalRangeStart(src.getTemporalRangeStart());
        u.setTemporalRangeEnd(src.getTemporalRangeEnd());
      }

      u.setPublishedInReferenceId(reference(NAME_USAGE_ENTITY, src.getId(), src.getPublishedInReferenceId()));
      u.setReferenceId(citedReferences(src));
      u.setGenusId(genus(src));
      u.setAlternativeId(withProvenance(src.getAlternativeId(), src.getId()));
      parse(u);
      return u;
    }

    // The atomized name always comes from the parser, never from the source.
    private void parse(NameUsage u) {
      parser.parseInto(u, nomCode);
      if (isBlank(u.getRank())) {
        u.setRank("unranked");
      }
    }

    // The target id of the source name's genus link. A genus that is added later is linked at the end.
    private Integer genus(NameUsage src) {
      Integer genus = src.getGenusId() == null ? null : usageIds.get(src.getGenusId());
      if (genus == null && src.getGenusId() != null) {
        genusPending.add(src.getId());
      }
      return genus;
    }

    private void linkGenera(List<Integer> ids) {
      Map<Integer, NameUsage> target = byId(usages.findByIds(targetId, mapped(ids, usageIds)), NameUsage::getId);
      for (NameUsage src : usages.findByIds(sourceId, ids)) {
        Integer genus = src.getGenusId() == null ? null : usageIds.get(src.getGenusId());
        NameUsage tgt = target.get(usageIds.get(src.getId()));
        if (genus != null && tgt != null && (tgt.getGenusId() == null
            || matchedUsages.contains(src.getId()) && modeFor(laterUsages.contains(src.getId())) == Mode.OVERWRITE)) {
          usages.updateGenusId(targetId, tgt.getId(), genus, userId, tgt.getVersion());
          tgt.setVersion(tgt.getVersion() + 1);
        }
      }
    }

    private void reconcileName(NameUsage src, NameUsage tgt, Mode mode) {
      boolean changed = false;
      boolean nameChanged = false;

      String newSciName = mergeString(tgt.getScientificName(), src.getScientificName(), mode);
      if (!Objects.equals(newSciName, tgt.getScientificName())) {
        tgt.setScientificName(newSciName);
        changed = true;
        nameChanged = true;
      }
      String newAuthorship = mergeString(tgt.getAuthorship(), src.getAuthorship(), mode);
      if (!Objects.equals(newAuthorship, tgt.getAuthorship())) {
        tgt.setAuthorship(newAuthorship);
        changed = true;
        nameChanged = true;
      }
      String newRank = mergeString(tgt.getRank(), src.getRank(), mode);
      if (!Objects.equals(newRank, tgt.getRank())) {
        tgt.setRank(newRank);
        changed = true;
        nameChanged = true;
      }

      String v;
      v = mergeString(tgt.getNamePhrase(), src.getNamePhrase(), mode);
      if (!Objects.equals(v, tgt.getNamePhrase())) { tgt.setNamePhrase(v); changed = true; }

      var nomStatus = mergeScalar(tgt.getNomStatus(), src.getNomStatus(), mode);
      if (!Objects.equals(nomStatus, tgt.getNomStatus())) { tgt.setNomStatus(nomStatus); changed = true; }

      Integer pubYear = mergeScalar(tgt.getPublishedInYear(), src.getPublishedInYear(), mode);
      if (!Objects.equals(pubYear, tgt.getPublishedInYear())) { tgt.setPublishedInYear(pubYear); changed = true; }

      v = mergeString(tgt.getPublishedInPage(), src.getPublishedInPage(), mode);
      if (!Objects.equals(v, tgt.getPublishedInPage())) { tgt.setPublishedInPage(v); changed = true; }

      v = mergeString(tgt.getPublishedInPageLink(), src.getPublishedInPageLink(), mode);
      if (!Objects.equals(v, tgt.getPublishedInPageLink())) { tgt.setPublishedInPageLink(v); changed = true; }

      var gender = mergeScalar(tgt.getGender(), src.getGender(), mode);
      if (!Objects.equals(gender, tgt.getGender())) { tgt.setGender(gender); changed = true; }

      Boolean agreement = mergeScalar(tgt.getGenderAgreement(), src.getGenderAgreement(), mode);
      if (!Objects.equals(agreement, tgt.getGenderAgreement())) { tgt.setGenderAgreement(agreement); changed = true; }

      v = mergeString(tgt.getEtymology(), src.getEtymology(), mode);
      if (!Objects.equals(v, tgt.getEtymology())) { tgt.setEtymology(v); changed = true; }

      v = mergeString(tgt.getRemarks(), src.getRemarks(), mode);
      if (!Objects.equals(v, tgt.getRemarks())) { tgt.setRemarks(v); changed = true; }

      Integer publishedIn = mergeScalar(tgt.getPublishedInReferenceId(),
          reference(NAME_USAGE_ENTITY, src.getId(), src.getPublishedInReferenceId()), mode);
      if (!Objects.equals(publishedIn, tgt.getPublishedInReferenceId())) {
        tgt.setPublishedInReferenceId(publishedIn);
        changed = true;
      }

      List<Integer> cited = mergeList(tgt.getReferenceId(), citedReferences(src), mode);
      if (!Objects.equals(cited, tgt.getReferenceId())) { tgt.setReferenceId(cited); changed = true; }

      Integer genus = mergeScalar(tgt.getGenusId(), genus(src), mode);
      if (!Objects.equals(genus, tgt.getGenusId())) { tgt.setGenusId(genus); changed = true; }

      // The status is never changed, see above. A different one is reported for the editor to resolve.
      if (tgt.getStatus() != src.getStatus()) {
        issue(NAME_USAGE_ENTITY, src.getId(), "status differs: " + src.getScientificName() + " is "
            + MergePlacement.describe(src.getStatus()) + " in the source but "
            + MergePlacement.describe(tgt.getStatus()) + " in the target, left unchanged"
            + skippedTaxonData(src, tgt));
      }

      boolean taxonInfoChanged = false;
      if (tgt.getStatus().isTaxon()) {
        Boolean extinct = mergeScalar(tgt.getExtinct(), src.getExtinct(), mode);
        if (!Objects.equals(extinct, tgt.getExtinct())) { tgt.setExtinct(extinct); changed = true; taxonInfoChanged = true; }
        List<Environment> env = mergeList(tgt.getEnvironment(), src.getEnvironment(), mode);
        if (!Objects.equals(env, tgt.getEnvironment())) { tgt.setEnvironment(env); changed = true; taxonInfoChanged = true; }
        v = mergeString(tgt.getTemporalRangeStart(), src.getTemporalRangeStart(), mode);
        if (!Objects.equals(v, tgt.getTemporalRangeStart())) { tgt.setTemporalRangeStart(v); changed = true; taxonInfoChanged = true; }
        v = mergeString(tgt.getTemporalRangeEnd(), src.getTemporalRangeEnd(), mode);
        if (!Objects.equals(v, tgt.getTemporalRangeEnd())) { tgt.setTemporalRangeEnd(v); changed = true; taxonInfoChanged = true; }
      }

      if (!laterUsages.contains(src.getId())) {
        List<String> altIds = withProvenance(tgt.getAlternativeId(), src.getId());
        if (!Objects.equals(altIds, tgt.getAlternativeId())) { tgt.setAlternativeId(altIds); changed = true; }
      }
      if (!changed) {
        return;
      }
      if (nameChanged) {
        parse(tgt);
      }
      tgt.setModifiedBy(userId);
      if (usages.update(tgt) == 0) {
        issue(NAME_USAGE_ENTITY, src.getId(), "matched target changed concurrently — reconciliation skipped");
        return;
      }
      tgt.setVersion(tgt.getVersion() + 1);
      if (taxonInfoChanged && hasTaxonInfo(tgt)) {
        saveTaxonInfo(tgt);
      }
    }

    private void saveTaxonInfo(NameUsage u) {
      taxonInfo.upsert(targetId, u.getId(), u.getExtinct(), u.getEnvironment(), u.getTemporalRangeStart(),
          u.getTemporalRangeEnd());
    }

    // The taxon-only records (vernacular names, distributions, ...) of a source taxon that is matched to
    // a synonym can't be copied: a synonym has none. Says how many, for the status issue.
    private String skippedTaxonData(NameUsage src, NameUsage tgt) {
      if (!src.getStatus().isTaxon() || tgt.getStatus().isTaxon()) {
        return "";
      }
      int rows = usageRecords.stream().filter(ChildKind::taxonOnly)
          .mapToInt(k -> k.findByUsages().apply(sourceId, List.of(src.getId())).size()).sum();
      return rows == 0 ? "" : "; its vernacular names, distributions etc. were not copied (" + rows + ")";
    }

    // ----- records of names -----

    // Copies the records of one kind of these source names. A new name gets all, a matched one those it
    // lacks or, with OVERWRITE, all in place of its own.
    private <Q, R> void applyRecords(ChildKind<Q, R> kind, List<Integer> ids) {
      List<Integer> owners = ids.stream().filter(id -> takesRecords(kind, id)).toList();
      if (owners.isEmpty()) {
        return;
      }
      Map<Integer, List<R>> source = kind.findByUsages().apply(sourceId, owners).stream()
          .collect(Collectors.groupingBy(kind.usageId()));
      List<Integer> matched = owners.stream()
          .filter(id -> matchedUsages.contains(id) && source.containsKey(id)).toList();
      Map<Integer, List<R>> target = matched.isEmpty() ? Map.of()
          : kind.findByUsages().apply(targetId, mapped(matched, usageIds)).stream()
              .collect(Collectors.groupingBy(kind.usageId()));
      Map<Integer, Set<Object>> present = new HashMap<>();
      record Added<Q>(int usageId, Q request) {}
      List<Added<Q>> added = new ArrayList<>();
      for (Integer id : owners) {
        int targetUsageId = usageIds.get(id);
        List<Q> requests = source.getOrDefault(id, List.of()).stream()
            .map(row -> kind.remap().apply(row, this)).filter(Objects::nonNull).toList();
        if (requests.isEmpty()) {
          continue;
        }
        boolean isMatched = matchedUsages.contains(id);
        if (isMatched && modeFor(laterUsages.contains(id)) == Mode.OVERWRITE) {
          kind.deleteByUsage().accept(targetId, targetUsageId);
          present.put(targetUsageId, new HashSet<>());
        }
        Set<Object> keys = present.computeIfAbsent(targetUsageId, t -> target.getOrDefault(t, List.of()).stream()
            .map(kind.contentOfRow()).collect(Collectors.toCollection(HashSet::new)));
        for (Q request : requests) {
          if (keys.add(kind.content().apply(request)) || !isMatched) {
            added.add(new Added<>(targetUsageId, request));
          }
        }
      }
      if (!added.isEmpty()) {
        int next = idBlocks.reserve(targetId, kind.entity(), added.size());
        for (Added<Q> a : added) {
          kind.insert().insert(targetId, next++, a.usageId(), a.request(), userId);
        }
      }
    }

    private boolean takesRecords(ChildKind<?, ?> kind, Integer id) {
      MergePlacement.Node tgt = placement.counterpart(id);
      return tgt != null && (mode != Mode.NEW_ONLY || !matchedUsages.contains(id))
          && (!kind.taxonOnly() || tgt.status().isTaxon());
    }
  }

  // The names from the root down: every taxon after its parent, then the synonyms and misapplied names.
  // Taxa that no root leads to, which only a cycle can cause, come last of the taxa.
  static List<NameUsage> fromTheRoot(List<NameUsage> names) {
    Map<Integer, List<NameUsage>> children = new HashMap<>();
    Set<Integer> taxa = names.stream().filter(u -> u.getStatus().isTaxon()).map(NameUsage::getId)
        .collect(Collectors.toSet());
    Set<NameUsage> ordered = new LinkedHashSet<>();
    Deque<NameUsage> next = new ArrayDeque<>();
    for (NameUsage u : names) {
      if (!taxa.contains(u.getId())) {
        continue;
      }
      if (taxa.contains(u.getParentId())) {
        children.computeIfAbsent(u.getParentId(), p -> new ArrayList<>()).add(u);
      } else {
        next.add(u);
      }
    }
    while (!next.isEmpty()) {
      NameUsage u = next.remove();
      ordered.add(u);
      next.addAll(children.getOrDefault(u.getId(), List.of()));
    }
    names.stream().filter(u -> u.getStatus().isTaxon()).forEach(ordered::add);
    ordered.addAll(names);
    return List.copyOf(ordered);
  }

  @FunctionalInterface
  private interface RecordInsert<Q> {
    void insert(int projectId, int id, int usageId, Q request, int modifiedBy);
  }

  // One kind of record a name can have. Q is its request, R its response. `taxonOnly` kinds are only
  // copied to taxa. `remap` turns a source row into a request for the target, or null to skip it.
  // `content` and `contentOfRow` give the fields that decide whether two records say the same.
  private record ChildKind<Q, R>(
      String entity,
      boolean taxonOnly,
      BiFunction<Integer, List<Integer>, List<R>> findByUsages,
      RecordInsert<Q> insert,
      Function<R, Integer> usageId,
      BiFunction<R, Apply, Q> remap,
      Function<Q, Object> content,
      Function<R, Object> contentOfRow,
      BiConsumer<Integer, Integer> deleteByUsage) {}

  private static Object key(Object... vals) {
    return Arrays.asList(vals);
  }

  private static <T> Map<Integer, T> byId(List<T> rows, Function<T, Integer> id) {
    return rows.stream().collect(Collectors.toMap(id, Function.identity()));
  }

  private static List<Integer> mapped(List<Integer> ids, Map<Integer, Integer> idMap) {
    return ids.stream().map(idMap::get).filter(Objects::nonNull).distinct().toList();
  }

  private static boolean isBlank(String s) {
    return s == null || s.isBlank();
  }

  // The value a matched record's field gets: OVERWRITE takes the source's unless that is blank,
  // FILL_GAPS only if the target's own is blank.
  private static String mergeString(String tgt, String src, Mode mode) {
    boolean srcBlank = src == null || src.isBlank();
    if (mode == Mode.OVERWRITE) {
      return srcBlank ? tgt : src;
    }
    boolean tgtBlank = tgt == null || tgt.isBlank();
    return tgtBlank ? src : tgt;
  }

  private static <T> T mergeScalar(T tgt, T src, Mode mode) {
    if (mode == Mode.OVERWRITE) {
      return src == null ? tgt : src;
    }
    return tgt == null ? src : tgt;
  }

  private static <T> List<T> mergeList(List<T> tgt, List<T> src, Mode mode) {
    boolean srcBlank = src == null || src.isEmpty();
    if (mode == Mode.OVERWRITE) {
      return srcBlank ? tgt : src;
    }
    boolean tgtBlank = tgt == null || tgt.isEmpty();
    return tgtBlank ? src : tgt;
  }

  // The target id of a MATCHED candidate, or null if a stored plan holds none that is valid.
  private static Integer parseTargetId(Candidate c) {
    try {
      return c.targetId() == null ? null : Integer.valueOf(c.targetId().trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static List<String> withProvenance(List<String> existing, Integer srcId) {
    return NameUsageService.mergeScopedId(existing, PROVENANCE_SCOPE, String.valueOf(srcId));
  }

  private static boolean hasTaxonInfo(NameUsage u) {
    return u.getExtinct() != null || u.getEnvironment() != null
        || u.getTemporalRangeStart() != null || u.getTemporalRangeEnd() != null;
  }

  private static Map<String, Candidate> indexBySourceId(List<Candidate> list) {
    return list.stream().collect(Collectors.toMap(Candidate::sourceId, Function.identity(), (a, b) -> b));
  }

  private static boolean isFullImport(MergePlan plan) {
    return plan.references().stream().allMatch(c -> c.category() == Category.NEW)
        && plan.names().stream().allMatch(c -> c.category() == Category.NEW);
  }

  private MergeRun requireRunInTarget(int targetId, long runId) {
    MergeRun run = runs.findById(runId);
    if (run == null || !Long.valueOf(targetId).equals(run.getTargetProjectId())) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "merge run not found");
    }
    return run;
  }

  private static void requirePlanned(MergeRun run) {
    if (!"PLANNED".equals(run.getStatus())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "merge run must be PLANNED to apply (was " + run.getStatus() + ")");
    }
  }

  private static void requireOwnerOrEditor(String role) {
    if (!Role.OWNER.dbValue().equals(role) && !Role.EDITOR.dbValue().equals(role)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner or editor required");
    }
  }
}
