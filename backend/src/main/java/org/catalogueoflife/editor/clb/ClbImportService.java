package org.catalogueoflife.editor.clb;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.IntConsumer;
import java.util.function.UnaryOperator;
import org.catalogueoflife.editor.audit.AuditService;
import org.catalogueoflife.editor.audit.Operation;
import org.catalogueoflife.editor.child.DistributionMapper;
import org.catalogueoflife.editor.child.EstimateMapper;
import org.catalogueoflife.editor.child.MediaMapper;
import org.catalogueoflife.editor.child.NameRelationMapper;
import org.catalogueoflife.editor.child.PropertyMapper;
import org.catalogueoflife.editor.child.TypeMaterialMapper;
import org.catalogueoflife.editor.child.VernacularMapper;
import org.catalogueoflife.editor.child.dto.DistributionRequest;
import org.catalogueoflife.editor.child.dto.EstimateRequest;
import org.catalogueoflife.editor.child.dto.NameRelationRequest;
import org.catalogueoflife.editor.child.dto.PropertyRequest;
import org.catalogueoflife.editor.child.dto.TypeMaterialRequest;
import org.catalogueoflife.editor.child.dto.VernacularRequest;
import org.catalogueoflife.editor.clb.ClbUsageMapper.MappedImport;
import org.catalogueoflife.editor.clb.ClbUsageMapper.MappedNameRelation;
import org.catalogueoflife.editor.clb.ClbUsageMapper.MappedTypeMaterial;
import org.catalogueoflife.editor.clb.ClbUsageMapper.MappedUsage;
import org.catalogueoflife.editor.clb.dto.ClbCopyRequest;
import org.catalogueoflife.editor.clb.dto.ClbCopyResult;
import org.catalogueoflife.editor.clb.dto.ClbImportRequest;
import org.catalogueoflife.editor.clb.dto.ClbImportSummary;
import org.catalogueoflife.editor.clb.dto.ClbImportSummary.ClbImportIssue;
import org.catalogueoflife.editor.name.IdSeqMapper;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.SynAccLink;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;
import org.catalogueoflife.editor.name.TaxonInfoMapper;
import org.catalogueoflife.editor.name.UsageLinks;
import org.catalogueoflife.editor.parse.NameParserService;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectMapper;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.Role;
import org.catalogueoflife.editor.tree.TreeMapper;
import org.catalogueoflife.editor.validation.BulkValidationEvent;
import org.gbif.nameparser.api.NomCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

// Imports a taxon of ChecklistBank straight into a project, below an accepted name or, with
// UPDATE_FOCAL, its records onto that name. See ImportMode.
//
// Everything is fetched before the first record is written, and all is written in one transaction
// under the tree lock: a failed import leaves nothing behind. Repeating an import adds nothing twice.
// A name already at the place it would go to, a synonym already linked, a reference already in the
// project (all recognised by their CLB identifier) and equal records of a name are left as they are.
// There is no other matching: a name that sits elsewhere in the project is added again.
@Service
public class ClbImportService {

  // The names of the id counters and of the history's entity types.
  private static final String NAME_USAGE_ENTITY = "name_usage";
  private static final String REFERENCE_ENTITY = "reference";
  private static final String NAME_RELATION_ENTITY = "name_relation";
  private static final String TYPE_MATERIAL_ENTITY = "type_material";

  // What ClbImportRequest.entityTypes can hold, see there.
  private static final String T_SYNONYMS = "synonyms";
  private static final String T_VERNACULAR = "vernacular";
  private static final String T_DISTRIBUTION = "distribution";
  private static final String T_TYPE_MATERIAL = "typeMaterial";
  private static final String T_MEDIA = "media";
  private static final String T_ESTIMATE = "estimate";
  private static final String T_PROPERTY = "property";
  private static final String T_NAME_RELATION = "nameRelation";

  private static final List<String> CHILD_TYPES =
      List.of(T_VERNACULAR, T_DISTRIBUTION, T_TYPE_MATERIAL, T_MEDIA, T_ESTIMATE, T_PROPERTY, T_NAME_RELATION);

  private final ClbImportClient client;
  private final ProjectService projects;
  private final ProjectMapper projectMapper;
  private final IdSeqMapper idSeq;
  private final NameUsageMapper usages;
  private final SynonymAcceptedMapper synonymAccepted;
  private final TaxonInfoMapper taxonInfo;
  private final ReferenceMapper references;
  private final NameParserService parser;
  private final DistributionMapper distributions;
  private final VernacularMapper vernaculars;
  private final MediaMapper media;
  private final EstimateMapper estimates;
  private final PropertyMapper properties;
  private final TypeMaterialMapper typeMaterials;
  private final NameRelationMapper nameRelations;
  private final TreeMapper tree;
  private final AuditService audit;
  private final UsageLinks usageLinks;
  private final ApplicationEventPublisher events;
  private final ObjectMapper json;
  private final TransactionTemplate txTemplate;
  private final int maxUsages;
  private final String colDataset;

  public ClbImportService(ClbImportClient client, ProjectService projects, ProjectMapper projectMapper,
      IdSeqMapper idSeq, NameUsageMapper usages, SynonymAcceptedMapper synonymAccepted,
      TaxonInfoMapper taxonInfo, ReferenceMapper references, NameParserService parser,
      DistributionMapper distributions, VernacularMapper vernaculars, MediaMapper media,
      EstimateMapper estimates, PropertyMapper properties, TypeMaterialMapper typeMaterials,
      NameRelationMapper nameRelations, TreeMapper tree, AuditService audit, UsageLinks usageLinks,
      ApplicationEventPublisher events, ObjectMapper json, PlatformTransactionManager txManager,
      @Value("${coldp.clb-import.max-usages:500}") int maxUsages,
      @Value("${coldp.col.match-dataset:3LXR}") String colDataset) {
    this.client = client;
    this.projects = projects;
    this.projectMapper = projectMapper;
    this.idSeq = idSeq;
    this.usages = usages;
    this.synonymAccepted = synonymAccepted;
    this.taxonInfo = taxonInfo;
    this.references = references;
    this.parser = parser;
    this.distributions = distributions;
    this.vernaculars = vernaculars;
    this.media = media;
    this.estimates = estimates;
    this.properties = properties;
    this.typeMaterials = typeMaterials;
    this.nameRelations = nameRelations;
    this.tree = tree;
    this.audit = audit;
    this.usageLinks = usageLinks;
    this.events = events;
    this.json = json;
    this.txTemplate = new TransactionTemplate(txManager);
    this.maxUsages = maxUsages;
    this.colDataset = colDataset;
  }

  public ClbImportSummary importFromClb(int userId, int projectId, int focalUsageId, ClbImportRequest req) {
    return importFromClb(userId, projectId, focalUsageId, req, UnaryOperator.identity(), null, Map.of());
  }

  /**
   * The Compare-with-CLB per-record copy ("«"): the chosen synonym / vernacular / type-material /
   * name-relation records of one CLB taxon, attached to the accepted focal usage. Rides the
   * UPDATE_FOCAL path with the fetched bundle narrowed to exactly those CLB ids, so each copy is the
   * full record the importer would bring (parsed name, references, CLB-scoped provenance id).
   *
   * <p>A name relation needs its related name in the project: an existing usage with that scientific
   * name (a synonym of the focal name first, then same authorship, then any), else -- when the
   * related CLB usage is one of the focal taxon's synonyms, the usual basionym case -- that synonym is
   * copied along with it. Anything still unresolved is skipped and reported as an issue.
   */
  public ClbCopyResult copyFromClb(int userId, int projectId, int focalUsageId, ClbCopyRequest req) {
    Set<String> synIds = req.synonymIds() == null ? new HashSet<>() : new HashSet<>(req.synonymIds());
    Set<String> vnIds = req.vernacularIds() == null ? Set.of() : Set.copyOf(req.vernacularIds());
    Set<String> tmIds = req.typeMaterialIds() == null ? Set.of() : Set.copyOf(req.typeMaterialIds());
    Set<String> relIds = req.nameRelationIds() == null ? Set.of() : Set.copyOf(req.nameRelationIds());
    if (synIds.isEmpty() && vnIds.isEmpty() && tmIds.isEmpty() && relIds.isEmpty() && !req.wantsPublishedIn()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "nothing selected to copy");
    }
    Set<String> types = new HashSet<>();
    // synonyms too when relations are picked: a relation may bring its related synonym along
    if (!synIds.isEmpty() || !relIds.isEmpty()) types.add(T_SYNONYMS);
    if (!vnIds.isEmpty()) types.add(T_VERNACULAR);
    if (!tmIds.isEmpty()) types.add(T_TYPE_MATERIAL);
    if (!relIds.isEmpty()) types.add(T_NAME_RELATION);
    ClbImportRequest asImport =
        new ClbImportRequest(req.datasetKey(), req.taxonId(), ImportMode.UPDATE_FOCAL, types);
    Integer[] publishedIn = new Integer[1];
    Map<String, Integer> preResolved = new HashMap<>();
    ClbImportSummary summary = importFromClb(userId, projectId, focalUsageId, asImport, b -> {
      // Type material: only the focal name's own records (what the comparison lists).
      String focalNameId = b.usage().clbNameId();
      Map<String, List<MappedTypeMaterial>> ownTypes = new LinkedHashMap<>();
      List<MappedTypeMaterial> own = b.typeMaterialByNameId().get(focalNameId);
      if (own != null && focalNameId != null) {
        ownTypes.put(focalNameId, own.stream().filter(tm -> tmIds.contains(tm.clbId())).toList());
      }
      // Name relations: the focal name's own, as picked; resolve each related name (see javadoc).
      String focalClbId = b.usage().clbUsageId();
      List<MappedNameRelation> rels = b.nameRelations().stream()
          .filter(r -> focalClbId != null && focalClbId.equals(r.clbUsageId()) && relIds.contains(r.copyId()))
          .toList();
      Set<String> clbSynonymIds = new HashSet<>();
      b.synonyms().forEach(sy -> clbSynonymIds.add(sy.clbUsageId()));
      for (MappedNameRelation r : rels) {
        Integer existing = findRelatedUsage(projectId, focalUsageId, r);
        if (existing != null) {
          preResolved.put(r.clbRelatedUsageId(), existing);
        } else if (clbSynonymIds.contains(r.clbRelatedUsageId())) {
          synIds.add(r.clbRelatedUsageId());
        }
      }
      return new MappedImport(
          b.usage(),
          b.synonyms().stream().filter(sy -> synIds.contains(sy.clbUsageId())).toList(),
          b.distributions(),
          b.vernaculars().stream().filter(vn -> vnIds.contains(vn.clbId())).toList(),
          b.media(), b.estimates(), b.properties(), ownTypes, rels,
          b.references());
    }, req.wantsPublishedIn() ? id -> publishedIn[0] = id : null, preResolved);
    return new ClbCopyResult(summary, publishedIn[0]);
  }

  // An existing usage of ours for a CLB relation's related name: same scientific name, preferring a
  // synonym of the focal usage, then an exact authorship match, then the first.
  private Integer findRelatedUsage(int projectId, int focalUsageId, MappedNameRelation r) {
    if (r.relatedScientificName() == null) return null;
    List<NameUsage> candidates = usages.findByScientificName(projectId, r.relatedScientificName()).stream()
        .filter(u -> u.getId() != focalUsageId)
        .toList();
    if (candidates.isEmpty()) return null;
    for (NameUsage u : candidates) {
      if (synonymAccepted.findAcceptedFor(projectId, u.getId()).contains(focalUsageId)) return u.getId();
    }
    for (NameUsage u : candidates) {
      if (java.util.Objects.equals(u.getAuthorship(), r.relatedAuthorship())) return u.getId();
    }
    return candidates.get(0).getId();
  }

  // The last three are for copyFromClb: `focalBundleFilter` narrows what was fetched, a non-null
  // `publishedInSink` receives the id of the CLB name's published-in reference, and
  // `preResolvedUsageIds` (CLB usage id -> ours, filled by the filter) lets name relations point to
  // names already in the project.
  private ClbImportSummary importFromClb(int userId, int projectId, int focalUsageId, ClbImportRequest req,
      UnaryOperator<MappedImport> focalBundleFilter, IntConsumer publishedInSink,
      Map<String, Integer> preResolvedUsageIds) {
    Project project = requireEditorProject(userId, projectId);
    requireFocal(projectId, focalUsageId);
    if (req.mode() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mode is required");
    }
    if (req.datasetKey() == null || req.datasetKey().isBlank()
        || req.sourceTaxonId() == null || req.sourceTaxonId().isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "datasetKey and sourceTaxonId are required");
    }

    boolean update = req.mode() == ImportMode.UPDATE_FOCAL;
    Gathered gathered = update ? new Gathered(List.of(req.sourceTaxonId()), Map.of())
        : gather(req.datasetKey(), req.sourceTaxonId(), req.mode());
    Map<String, MappedImport> bundles = new LinkedHashMap<>();
    for (String id : gathered.orderedIds()) {
      bundles.put(id, ClbUsageMapper.toCreateRequest(client.usageInfo(req.datasetKey(), id)));
    }
    if (req.mode() == ImportMode.TAXON_SUBTREE) {
      NameUsage root = bundles.get(req.sourceTaxonId()).usage().usage();
      if (root != null && !root.getStatus().isTaxon()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, root.getScientificName()
            + " is a synonym in ChecklistBank: pick its accepted name to import it with its children");
      }
    }
    return txTemplate.execute(tx -> {
      tree.lockProject(projectId);
      requireFocal(projectId, focalUsageId); // it may have changed during the fetch
      Import run = new Import(projectId, userId, focalUsageId, project.getNomCode(), req,
          update ? List.of(focalBundleFilter.apply(bundles.get(req.sourceTaxonId()))) : List.copyOf(bundles.values()));
      if (update) {
        run.updateFocal(publishedInSink, preResolvedUsageIds);
      } else {
        run.addTree(gathered.parentOf());
      }
      return run.finish();
    });
  }

  private void requireFocal(int projectId, int focalUsageId) {
    NameUsage focal = usages.findByIdInProject(projectId, focalUsageId);
    if (focal == null || focal.getStatus() != Status.ACCEPTED) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "focal usage not found or not accepted");
    }
  }

  // One import, within its transaction.
  private final class Import {

    private final int projectId;
    private final int userId;
    private final int focalId;
    private final NomCode nomCode;
    private final String scope;
    private final Set<String> types;
    // Without a choice of types, a new name comes with everything and an existing one gets nothing.
    private final boolean allByDefault;
    private final List<MappedImport> bundles;

    // CLB id -> our id
    private final Map<String, Integer> refIds = new HashMap<>();
    private final Map<String, Integer> usageIds = new HashMap<>();
    private final Map<String, Integer> nameIds = new HashMap<>();
    private final Map<String, Reference> sourceRefs = new HashMap<>();
    private final Map<Integer, Status> status = new HashMap<>();
    // Names that were in the project before, whose records are checked not to be added again.
    private final Set<Integer> existing = new HashSet<>();
    private final Set<Integer> touched = new LinkedHashSet<>();
    private final List<PendingRelation> relations = new ArrayList<>();

    private final Map<String, List<AuditService.Entry>> added = new LinkedHashMap<>();
    private final List<SynAccLink> links = new ArrayList<>();
    private final Map<String, Integer> childCounts = new LinkedHashMap<>();
    private final List<ClbImportIssue> issues = new ArrayList<>();
    private int names;
    private int synonyms;
    private int newRefs;
    private int present;

    Import(int projectId, int userId, int focalId, NomCode nomCode, ClbImportRequest req,
        List<MappedImport> bundles) {
      this.projectId = projectId;
      this.userId = userId;
      this.focalId = focalId;
      this.nomCode = nomCode;
      this.scope = scopeFor(req.datasetKey());
      this.types = req.entityTypes() == null ? Set.of() : req.entityTypes();
      this.allByDefault = req.mode() != ImportMode.UPDATE_FOCAL;
      this.bundles = bundles;
      CHILD_TYPES.forEach(t -> childCounts.put(t, 0));
      existing.add(focalId);
      touched.add(focalId);
      status.put(focalId, Status.ACCEPTED);
      bundles.forEach(b -> b.references().forEach(sourceRefs::putIfAbsent));
      List<String> identifiers = sourceRefs.keySet().stream().map(this::identifier).toList();
      for (Reference r : identifiers.isEmpty() ? List.<Reference>of()
          : references.findByIdentifiers(projectId, identifiers)) {
        r.getAlternativeId().stream().filter(identifiers::contains)
            .forEach(i -> refIds.putIfAbsent(i.substring(scope.length() + 1), r.getId()));
      }
    }

    void updateFocal(IntConsumer publishedInSink, Map<String, Integer> preResolvedUsageIds) {
      MappedImport b = bundles.get(0);
      MappedUsage source = b.usage();
      if (source.usage() == null) {
        issues.add(new ClbImportIssue(NAME_USAGE_ENTITY, source.clbUsageId(), "CLB usage has no name — skipped"));
      } else {
        // The records of the CLB name go to the focal name.
        usageIds.put(source.clbUsageId(), focalId);
        nameIds.put(source.clbNameId(), focalId);
        usageIds.putAll(preResolvedUsageIds);
        if (publishedInSink != null) {
          Integer refId = reference(source.clbPublishedInReferenceId());
          if (refId != null) publishedInSink.accept(refId);
        }
      }
      addRecords(b, focalId);
    }

    void addTree(Map<String, String> parentOf) {
      for (MappedImport b : bundles) {
        MappedUsage source = b.usage();
        String clbId = source.clbUsageId();
        NameUsage u = source.usage();
        if (u == null) {
          issues.add(new ClbImportIssue(NAME_USAGE_ENTITY, clbId, "CLB usage has no name — skipped"));
          continue;
        }
        if (!u.getStatus().isTaxon()) {
          issues.add(new ClbImportIssue(NAME_USAGE_ENTITY, clbId,
              u.getScientificName() + " is a synonym in ChecklistBank — skipped"));
          continue;
        }
        int parent = parentFor(clbId, u, parentOf);
        NameUsage here = existing.contains(parent) ? usages.findChildByIdentifier(projectId, parent, identifier(clbId))
            : null;
        if (here != null) {
          // from an earlier import, together with its records
          known(source, here.getId(), here.getStatus());
          existing.add(here.getId());
          present++;
          continue;
        }
        u.setParentId(parent);
        addName(source);
        if (hasTaxonInfo(u)) {
          taxonInfo.upsert(projectId, u.getId(), u.getExtinct(), u.getEnvironment(), u.getTemporalRangeStart(),
              u.getTemporalRangeEnd());
        }
        names++;
        addRecords(b, u.getId());
      }
      if (present > 0) {
        issues.add(new ClbImportIssue(NAME_USAGE_ENTITY, bundles.get(0).usage().clbUsageId(), present == 1
            ? "1 name is already here from an earlier import and was left as it is"
            : present + " names are already here from an earlier import and were left as they are"));
      }
    }

    // The CLB parent, or the nearest ancestor that can take the name: an accepted name can't be below an
    // unassessed one, and a skipped name can't be a parent at all. Above the imported tree is the focal
    // name.
    private int parentFor(String clbId, NameUsage u, Map<String, String> parentOf) {
      String clbParent = parentOf.get(clbId);
      String reason = null;
      for (String a = clbParent; a != null; a = parentOf.get(a)) {
        Integer id = usageIds.get(a);
        if (id != null && (status.get(id) == Status.ACCEPTED
            || status.get(id) == Status.UNASSESSED && u.getStatus() == Status.UNASSESSED)) {
          if (reason != null) {
            issues.add(new ClbImportIssue(NAME_USAGE_ENTITY, clbId, u.getScientificName() + reason));
          }
          return id;
        }
        if (reason == null) {
          reason = id == null ? " was placed higher up: its parent was skipped"
              : " was placed higher up: it is accepted, but its parent is not";
        }
      }
      if (reason != null) {
        issues.add(new ClbImportIssue(NAME_USAGE_ENTITY, clbId, u.getScientificName() + reason));
      }
      return focalId;
    }

    private void known(MappedUsage source, int id, Status s) {
      usageIds.put(source.clbUsageId(), id);
      nameIds.put(source.clbNameId(), id);
      status.put(id, s);
    }

    private void addName(MappedUsage source) {
      NameUsage u = source.usage();
      u.setProjectId(projectId);
      u.setModifiedBy(userId);
      u.setId(idSeq.allocate(projectId, NAME_USAGE_ENTITY));
      u.setPublishedInReferenceId(reference(source.clbPublishedInReferenceId()));
      u.setReferenceId(referenceList(source.clbReferenceIds()));
      u.setAlternativeId(List.of(identifier(source.clbUsageId())));
      parser.parseInto(u, nomCode);
      if (u.getRank() == null || u.getRank().isBlank()) {
        u.setRank("unranked");
      }
      usages.insert(u);
      known(source, u.getId(), u.getStatus());
      touched.add(u.getId());
      log(NAME_USAGE_ENTITY, u.getId(), u);
    }

    private void addSynonyms(MappedImport b, int acceptedId) {
      Map<String, Integer> linked = new HashMap<>();
      if (existing.contains(acceptedId)) {
        List<Integer> ids = synonymAccepted.findSynonymsOf(projectId, acceptedId);
        for (NameUsage u : ids.isEmpty() ? List.<NameUsage>of() : usages.findByIds(projectId, ids)) {
          if (u.getAlternativeId() != null) {
            u.getAlternativeId().forEach(i -> linked.putIfAbsent(i, u.getId()));
          }
        }
      }
      int ordinal = linked.size();
      for (MappedUsage source : b.synonyms()) {
        if (source.usage() == null) {
          issues.add(new ClbImportIssue(NAME_USAGE_ENTITY, source.clbUsageId(), "CLB usage has no name — skipped"));
          continue;
        }
        Integer here = linked.get(identifier(source.clbUsageId()));
        if (here != null) {
          known(source, here, source.usage().getStatus());
          existing.add(here);
          continue;
        }
        addName(source); // no parent: a synonym only has its link
        int id = source.usage().getId();
        synonymAccepted.link(projectId, id, acceptedId, ordinal++);
        links.add(new SynAccLink(id, acceptedId));
        synonyms++;
      }
    }

    // The chosen kinds of records of a CLB taxon, whose name is `ownerId` here, and of its synonyms.
    private void addRecords(MappedImport b, int ownerId) {
      if (included(T_SYNONYMS)) {
        addSynonyms(b, ownerId);
      }
      if (included(T_DISTRIBUTION)) {
        add(T_DISTRIBUTION, T_DISTRIBUTION, ownerId, b.distributions().stream().map(d -> {
          DistributionRequest r = d.request();
          return new DistributionRequest(r.area(), r.areaId(), r.gazetteer(), r.establishmentMeans(),
              r.threatStatus(), reference(d.clbReferenceId()), r.remarks(), null);
        }).toList(), distributions::findByUsage, distributions::insert);
      }
      if (included(T_VERNACULAR)) {
        add(T_VERNACULAR, T_VERNACULAR, ownerId, b.vernaculars().stream().map(v -> {
          VernacularRequest r = v.request();
          return new VernacularRequest(r.name(), r.language(), r.country(), r.sex(), r.preferred(),
              reference(v.clbReferenceId()), r.remarks(), null);
        }).toList(), vernaculars::findByUsage, vernaculars::insert);
      }
      if (included(T_MEDIA)) {
        add(T_MEDIA, T_MEDIA, ownerId, b.media(), media::findByUsage, media::insert);
      }
      if (included(T_ESTIMATE)) {
        add(T_ESTIMATE, T_ESTIMATE, ownerId, b.estimates().stream().map(e -> {
          EstimateRequest r = e.request();
          return new EstimateRequest(r.estimate(), r.type(), reference(e.clbReferenceId()), r.remarks(), null);
        }).toList(), estimates::findByUsage, estimates::insert);
      }
      if (included(T_PROPERTY)) {
        add(T_PROPERTY, T_PROPERTY, ownerId, b.properties().stream().map(p -> {
          PropertyRequest r = p.request();
          return new PropertyRequest(r.property(), r.value(), r.page(), reference(p.clbReferenceId()),
              r.remarks(), null);
        }).toList(), properties::findByUsage, properties::insert);
      }
      if (included(T_TYPE_MATERIAL)) {
        b.typeMaterialByNameId().forEach((clbNameId, records) -> {
          Integer owner = nameIds.get(clbNameId);
          if (owner == null) {
            issues.add(new ClbImportIssue(TYPE_MATERIAL_ENTITY, clbNameId, "owning name not found"));
            return;
          }
          add(T_TYPE_MATERIAL, TYPE_MATERIAL_ENTITY, owner, records.stream().map(tm -> {
            TypeMaterialRequest r = tm.request();
            return new TypeMaterialRequest(r.citation(), r.status(), r.institutionCode(), r.catalogNumber(),
                r.occurrenceId(), r.locality(), r.country(), r.collector(), r.date(), r.sex(),
                reference(tm.clbReferenceId()), r.link(), r.remarks(), r.latitude(), r.longitude(), null);
          }).toList(), typeMaterials::findByUsage, typeMaterials::insert);
        });
      }
      if (included(T_NAME_RELATION)) {
        for (MappedNameRelation rel : b.nameRelations()) {
          Integer owner = usageIds.get(rel.clbUsageId());
          if (owner == null) {
            issues.add(new ClbImportIssue(NAME_RELATION_ENTITY, rel.clbUsageId(), "owning usage not found"));
          } else {
            relations.add(new PendingRelation(owner, rel));
          }
        }
      }
    }

    private boolean included(String type) {
      return types.isEmpty() ? allByDefault : types.contains(type);
    }

    // Adds records to a name, except those it already had before the import.
    private <Q> void add(String type, String entity, int ownerId, List<Q> records,
        BiFunction<Integer, Integer, List<?>> findByUsage, RecordInsert<Q> insert) {
      if (records.isEmpty()) {
        return;
      }
      List<Map<String, Object>> present = existing.contains(ownerId)
          ? findByUsage.apply(projectId, ownerId).stream().map(this::content).toList() : List.of();
      for (Q record : records) {
        Map<String, Object> content = content(record);
        if (present.stream().anyMatch(p -> p.entrySet().containsAll(content.entrySet()))) {
          continue;
        }
        int id = idSeq.allocate(projectId, entity);
        insert.insert(projectId, id, ownerId, record, userId);
        content.put("id", id);
        content.put("usageId", ownerId);
        log(entity, id, content);
        childCounts.merge(type, 1, Integer::sum);
      }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> content(Object record) {
      Map<String, Object> content = json.convertValue(record, Map.class);
      content.remove("version");
      return content;
    }

    // Our id of a CLB reference. It is only added to the project once something cites it.
    private Integer reference(String clbRefId) {
      if (clbRefId == null) {
        return null;
      }
      Integer id = refIds.get(clbRefId);
      Reference r = sourceRefs.get(clbRefId);
      if (id != null || r == null) {
        return id;
      }
      r.setProjectId(projectId);
      r.setModifiedBy(userId);
      r.setAlternativeId(List.of(identifier(clbRefId)));
      r.setId(idSeq.allocate(projectId, REFERENCE_ENTITY));
      references.insert(r);
      refIds.put(clbRefId, r.getId());
      log(REFERENCE_ENTITY, r.getId(), r);
      newRefs++;
      return r.getId();
    }

    private List<Integer> referenceList(List<String> clbRefIds) {
      List<Integer> ids = clbRefIds == null ? List.of()
          : clbRefIds.stream().map(this::reference).filter(Objects::nonNull).distinct().toList();
      return ids.isEmpty() ? null : ids;
    }

    private String identifier(String clbId) {
      return scope + ":" + clbId;
    }

    private void log(String entity, int id, Object after) {
      added.computeIfAbsent(entity, e -> new ArrayList<>()).add(new AuditService.Entry(id, null, after));
    }

    // Adds the name relations, which can point to any name of the import, then writes the history.
    ClbImportSummary finish() {
      for (PendingRelation p : relations) {
        MappedNameRelation rel = p.relation();
        Integer related = usageIds.get(rel.clbRelatedUsageId());
        if (related == null) {
          issues.add(new ClbImportIssue(NAME_RELATION_ENTITY, rel.clbUsageId(), "related usage not found"));
          continue;
        }
        NameRelationRequest r = rel.request();
        add(T_NAME_RELATION, NAME_RELATION_ENTITY, p.ownerId(), List.of(new NameRelationRequest(related, r.type(),
            reference(rel.clbReferenceId()), r.page(), r.remarks(), null)), nameRelations::findByUsage,
            nameRelations::insert);
      }
      added.forEach((entity, entries) -> audit.recordAll(projectId, userId, entity, Operation.CREATE, entries));
      usageLinks.log(userId, projectId, Operation.CREATE, links);
      events.publishEvent(new BulkValidationEvent(projectId, List.copyOf(touched)));
      return new ClbImportSummary(names, synonyms, newRefs, childCounts, issues);
    }
  }

  private record PendingRelation(int ownerId, MappedNameRelation relation) {}

  @FunctionalInterface
  private interface RecordInsert<Q> {
    void insert(int projectId, int id, int usageId, Q request, int modifiedBy);
  }

  // The CLB ids to import, every parent before its children, and each one's parent. The topmost have none:
  // they go below the focal name.
  private record Gathered(List<String> orderedIds, Map<String, String> parentOf) {}

  // Walks down from the source, level by level, and stops as soon as there are too many. `visited` keeps
  // a name that CLB lists twice, or a cycle, from being imported twice.
  private Gathered gather(String datasetKey, String sourceId, ImportMode mode) {
    List<String> ordered = new ArrayList<>();
    Map<String, String> parentOf = new HashMap<>();
    Set<String> visited = new HashSet<>();
    Deque<String> queue = new ArrayDeque<>();

    if (mode == ImportMode.TAXON_SUBTREE) {
      queue.add(sourceId);
      visited.add(sourceId);
    } else {
      // the source itself is skipped, also if it turns up again below
      visited.add(sourceId);
      for (String cid : client.childrenIds(datasetKey, sourceId)) {
        if (visited.add(cid)) {
          queue.add(cid);
        }
      }
    }

    while (!queue.isEmpty()) {
      String id = queue.poll();
      ordered.add(id);
      if (ordered.size() > maxUsages) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "subtree too large (" + ordered.size() + " usages) — pick a smaller root or use ColDP import");
      }
      for (String cid : client.childrenIds(datasetKey, id)) {
        if (visited.add(cid)) {
          parentOf.put(cid, id);
          queue.add(cid);
        }
      }
    }
    return new Gathered(ordered, parentOf);
  }

  private static boolean hasTaxonInfo(NameUsage u) {
    return u.getExtinct() != null || u.getEnvironment() != null
        || u.getTemporalRangeStart() != null || u.getTemporalRangeEnd() != null;
  }

  // The identifier scope of a dataset's records: its key or, for the Catalogue of Life, "col".
  private String scopeFor(String datasetKey) {
    return colDataset.equalsIgnoreCase(datasetKey) ? "col" : datasetKey.toLowerCase(Locale.ROOT);
  }

  private Project requireEditorProject(int userId, int projectId) {
    String role = projects.requireRole(userId, projectId);
    if (!role.equals(Role.OWNER.dbValue()) && !role.equals(Role.EDITOR.dbValue())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner or editor required");
    }
    return projectMapper.findById(projectId);
  }
}
