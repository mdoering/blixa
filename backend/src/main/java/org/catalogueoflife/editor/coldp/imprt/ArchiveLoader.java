package org.catalogueoflife.editor.coldp.imprt;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import life.catalogue.api.model.VerbatimRecord;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.Gender;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.csv.ColdpReader;
import org.catalogueoflife.editor.child.DistributionMapper;
import org.catalogueoflife.editor.child.EstimateMapper;
import org.catalogueoflife.editor.child.MediaMapper;
import org.catalogueoflife.editor.child.NameRelationMapper;
import org.catalogueoflife.editor.child.PropertyMapper;
import org.catalogueoflife.editor.child.TypeMaterialMapper;
import org.catalogueoflife.editor.child.VernacularMapper;
import org.catalogueoflife.editor.child.dto.DistributionRequest;
import org.catalogueoflife.editor.child.dto.EstimateRequest;
import org.catalogueoflife.editor.child.dto.MediaRequest;
import org.catalogueoflife.editor.child.dto.NameRelationRequest;
import org.catalogueoflife.editor.child.dto.PropertyRequest;
import org.catalogueoflife.editor.child.dto.TypeMaterialRequest;
import org.catalogueoflife.editor.child.dto.VernacularRequest;
import org.catalogueoflife.editor.coldp.imprt.UsageRows.Row;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata.ColdpMetadataDto;
import org.catalogueoflife.editor.config.BatchSession;
import org.catalogueoflife.editor.name.Author;
import org.catalogueoflife.editor.name.AuthorMapper;
import org.catalogueoflife.editor.name.IdSeqMapper;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.RefMapping;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;
import org.catalogueoflife.editor.name.TaxonInfoMapper;
import org.catalogueoflife.editor.parse.NameParserService;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.dto.CreateProjectRequest;
import org.catalogueoflife.editor.project.dto.UpdateProjectMetadataRequest;
import org.gbif.nameparser.api.NomCode;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// Loads an extracted ColDP archive into a new project, in one transaction: a failed import leaves
// nothing behind. It has to take archives of a million names, so
// - the files are streamed, and only the ids, statuses and links of all names are kept in memory,
// - what a name links to is settled before the first one is written, so that each is written once,
// - everything goes to the database in batches.
// What it can't use it reports as an issue of the import and goes on. Nothing is validated or logged in
// the change history here; ImportRunService validates the project afterwards.
@Component
class ArchiveLoader {

  private static final int BATCH = 1000;

  // The names of the id counters, which are also what the issues call a record.
  private static final String REFERENCE = "reference";
  private static final String AUTHOR = "author";
  private static final String NAME_USAGE = "name_usage";
  private static final String TYPE_MATERIAL = "type_material";
  private static final String DISTRIBUTION = "distribution";
  private static final String VERNACULAR = "vernacular";
  private static final String MEDIA = "media";
  private static final String ESTIMATE = "estimate";
  private static final String NAME_RELATION = "name_relation";
  private static final String PROPERTY = "property";

  private final ImportRunMapper runs;
  private final ProjectService projectService;
  private final IdSeqMapper idSeq;
  private final NameParserService parser;
  private final BatchSession batch;
  private final ReferenceMapper references;
  private final AuthorMapper authors;
  private final NameUsageMapper usages;
  private final SynonymAcceptedMapper synonymAccepted;
  private final TaxonInfoMapper taxonInfo;
  private final TypeMaterialMapper typeMaterials;
  private final DistributionMapper distributions;
  private final VernacularMapper vernaculars;
  private final MediaMapper media;
  private final EstimateMapper estimates;
  private final NameRelationMapper nameRelations;
  private final PropertyMapper properties;

  ArchiveLoader(ImportRunMapper runs, ProjectService projectService, IdSeqMapper idSeq,
      NameParserService parser, BatchSession batch) {
    this.runs = runs;
    this.projectService = projectService;
    this.idSeq = idSeq;
    this.parser = parser;
    this.batch = batch;
    this.references = batch.mapper(ReferenceMapper.class);
    this.authors = batch.mapper(AuthorMapper.class);
    this.usages = batch.mapper(NameUsageMapper.class);
    this.synonymAccepted = batch.mapper(SynonymAcceptedMapper.class);
    this.taxonInfo = batch.mapper(TaxonInfoMapper.class);
    this.typeMaterials = batch.mapper(TypeMaterialMapper.class);
    this.distributions = batch.mapper(DistributionMapper.class);
    this.vernaculars = batch.mapper(VernacularMapper.class);
    this.media = batch.mapper(MediaMapper.class);
    this.estimates = batch.mapper(EstimateMapper.class);
    this.nameRelations = batch.mapper(NameRelationMapper.class);
    this.properties = batch.mapper(PropertyMapper.class);
  }

  // idScope: the prefix under which the archive's ids are kept as identifiers, null to drop them.
  @Transactional(rollbackFor = Exception.class)
  public ImportContext load(long runId, Path dir, int userId, String idScope) throws IOException {
    ColdpReader reader = ColdpReader.from(dir);
    if (!(reader.hasSchema(ColdpTerm.NameUsage)
        || (reader.hasSchema(ColdpTerm.Name) && reader.hasSchema(ColdpTerm.Taxon)))) {
      throw new IllegalStateException("archive has neither a NameUsage file nor Name+Taxon files");
    }
    ColdpMetadataDto md = ColdpMetadata.read(dir);
    String title = md.title() != null && !md.title().isBlank()
        ? md.title() : filenameStem(runs.findById(runId).getSourceName());
    Project project = projectService.create(userId, new CreateProjectRequest(title, null, null));
    runs.setProject(runId, project.getId());
    return new Load(reader, project.getId(), userId, idScope).run(title, md);
  }

  private final class Load {

    private final ColdpReader reader;
    private final ImportContext ctx;
    private final int projectId;
    private final int userId;
    private final String idScope;
    private final UsageRows rows;
    private NomCode nomCode;

    // Every name that can be imported, in the order of the archive. Its id is firstId + its position.
    private final List<Node> nodes = new ArrayList<>();
    private int firstId;
    // By our id: the parent of a taxon or the accepted name of a synonym, 0 for none.
    private int[] linkTo;

    Load(ColdpReader reader, int projectId, int userId, String idScope) {
      this.reader = reader;
      this.projectId = projectId;
      this.userId = userId;
      this.idScope = idScope;
      this.ctx = new ImportContext(projectId, !reader.hasSchema(ColdpTerm.NameUsage));
      this.rows = UsageRows.of(reader);
    }

    ImportContext run(String title, ColdpMetadataDto md) {
      readNodes();
      String code = nomCode == null ? null : nomCode.name();
      projectService.updateMetadata(userId, projectId, new UpdateProjectMetadataRequest(title,
          projectService.usableAlias(md.alias(), projectId), md.description(), code, md.license(),
          md.geographicScope(), md.taxonomicScope(), null, null, null, null));
      resolveLinks();
      loadReferences();
      loadAuthors();
      loadNames();
      loadLinks();
      loadBasionyms();
      loadRecords();
      return ctx;
    }

    // --- names: first reading ----------------------------------------------------------------------

    // What is kept of every name. The ids are those of the archive.
    private record Node(String id, List<String> otherIds, String nameId, Status status, String parentId,
        List<String> otherAccepted, String basionymId) {}

    private void readNodes() {
      Map<NomCode, Integer> codes = new EnumMap<>(NomCode.class);
      Map<String, Integer> unknownStatuses = new LinkedHashMap<>();
      rows.forEach(row -> {
        if (isBlank(row.get(ColdpTerm.scientificName))) {
          ctx.issue(NAME_USAGE, row.get(ColdpTerm.ID), "skipped: blank scientificName");
          return;
        }
        NomCode code = ColdpParse.parseEnum(NomCode.class, row.get(ColdpTerm.code));
        if (code != null) {
          codes.merge(code, 1, Integer::sum);
        }
        String status = row.get(ColdpTerm.status);
        if (!isBlank(status) && !ColdpParse.isKnownStatus(status)) {
          // such a value usually fills a whole column
          unknownStatuses.merge(status.trim(), 1, Integer::sum);
        }
        nodes.add(new Node(row.get(ColdpTerm.ID), row.otherIds(), row.get(ColdpTerm.nameID), statusOf(row),
            row.get(ColdpTerm.parentID), row.otherAccepted(), row.get(ColdpTerm.basionymID)));
      });
      rows.reportProblems(ctx);
      unknownStatuses.forEach((status, count) -> ctx.issue(NAME_USAGE, null, "status \"" + status
          + "\" can't be mapped — " + count + (count == 1 ? " name" : " names") + " imported as Unassessed"));

      // A project has one code: the one most names of the archive have.
      nomCode = codes.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
      if (codes.size() > 1) {
        ctx.issue(NAME_USAGE, null, "the names follow several nomenclatural codes ("
            + codes.entrySet().stream().map(e -> lower(e.getKey()) + ": " + e.getValue())
                .collect(Collectors.joining(", "))
            + ") — the project was set to " + lower(nomCode));
      }

      firstId = nodes.isEmpty() ? 1 : reserveIds(NAME_USAGE, nodes.size());
      for (int i = 0; i < nodes.size(); i++) {
        Node n = nodes.get(i);
        int id = firstId + i;
        if (n.status().isTaxon()) {
          ctx.taxa.set(id);
        }
        register(n.id(), id);
        n.otherIds().forEach(other -> register(other, id));
        ctx.putNameId(n.nameId(), id);
      }
      ctx.nameUsageCount = nodes.size();
    }

    private void register(String sourceId, int id) {
      if (sourceId == null) {
        return; // nothing can refer to it
      }
      Integer other = ctx.usageIds.get(sourceId);
      if (other != null) {
        // Taxon and Synonym are separate files with ids of their own, and only a taxon is ever referred to.
        if (ctx.hasSeparateNameIds() && ctx.taxa.get(other) != ctx.taxa.get(id)) {
          if (!ctx.taxa.get(id)) {
            return;
          }
        } else {
          ctx.issue(NAME_USAGE, sourceId, "duplicate ID — later row shadows earlier in cross-references");
        }
      }
      ctx.usageIds.put(sourceId, id);
    }

    private static Status statusOf(Row row) {
      Status status = ColdpParse.parseStatus(row.get(ColdpTerm.status));
      return status == null ? Status.UNASSESSED : status;
    }

    // Finds every taxon's parent and every synonym's accepted name. Whether a parent can be used depends
    // on the other names: it may be a synonym, or a descendant of the very taxon that names it.
    private void resolveLinks() {
      linkTo = new int[firstId + nodes.size()];
      forEachNode((id, n) -> {
        Integer target = resolve(ctx.usageIds::get, n.parentId(), "parent", n.id());
        if (target != null && target == id) {
          // Some databases mark a root by naming it as its own parent.
          ctx.issue(NAME_USAGE, n.id(), n.status().isTaxon()
              ? "is its own parent — imported without a parent"
              : "is its own accepted name — imported without an accepted name");
        } else if (target != null) {
          linkTo[id] = target;
        }
      });
      int[] parentOf = new int[linkTo.length];
      forEachNode((id, n) -> {
        int parent = linkTo[id];
        if (parent == 0 || !n.status().isTaxon()) {
          return;
        }
        if (!ctx.taxa.get(parent)) {
          // A taxon below a synonym would be in no tree at all: it belongs under the name that synonym
          // stands for.
          parent = acceptedTaxon(parent);
          if (parent == id) {
            parent = 0;
          }
          ctx.issue(NAME_USAGE, n.id(), "parent " + n.parentId() + " is a synonym — "
              + (parent == 0 ? "imported without a parent" : "placed under its accepted name"));
        }
        parentOf[id] = parent;
      });
      Set<Integer> cycleBreakers = cycleBreakers(parentOf);
      forEachNode((id, n) -> {
        if (n.status().isTaxon()) {
          if (cycleBreakers.contains(id)) {
            ctx.issue(NAME_USAGE, n.id(), "is its own ancestor — imported without a parent");
            parentOf[id] = 0;
          }
          linkTo[id] = parentOf[id];
        }
      });
    }

    // The taxon a synonym stands for, following synonyms of synonyms; 0 if that leads nowhere.
    private int acceptedTaxon(int synonymId) {
      Set<Integer> seen = new HashSet<>();
      int id = synonymId;
      while (id != 0 && !ctx.taxa.get(id)) {
        id = seen.add(id) ? linkTo[id] : 0;
      }
      return id;
    }

    // Our id for one of the archive, or null with an issue. `ids` is what the column points into: a
    // parentID names a usage, a basionymID a name.
    private Integer resolve(Function<String, Integer> ids, String sourceId, String kind, String rowId) {
      if (isBlank(sourceId)) {
        return null;
      }
      Integer id = ids.apply(sourceId);
      if (id == null) {
        ctx.issue(NAME_USAGE, rowId, kind + " " + sourceId + " not found");
      }
      return id;
    }

    private void forEachNode(NodeConsumer consumer) {
      for (int i = 0; i < nodes.size(); i++) {
        consumer.accept(firstId + i, nodes.get(i));
      }
    }

    // --- names: second reading ---------------------------------------------------------------------

    private void loadNames() {
      runs.deferParentChecks(); // a parent can come after its children
      List<NameUsage> chunk = new ArrayList<>(BATCH);
      int[] position = {0};
      rows.forEach(row -> {
        if (isBlank(row.get(ColdpTerm.scientificName))) {
          return;
        }
        chunk.add(toUsage(row, firstId + position[0]++));
        if (chunk.size() == BATCH) {
          insertNames(chunk);
          if (position[0] == BATCH) {
            runs.analyzeNames();
          }
        }
      });
      insertNames(chunk);
      if (position[0] > BATCH) {
        runs.analyzeNames();
      }
    }

    private void insertNames(List<NameUsage> chunk) {
      chunk.parallelStream().forEach(u -> {
        // Replaces the archive's name parts by those of the parser, as for a name typed in.
        parser.parseInto(u, nomCode);
        if (isBlank(u.getRank())) {
          u.setRank("unranked"); // neither the archive nor the parser knows it
        }
      });
      chunk.forEach(usages::insert);
      for (NameUsage u : chunk) {
        if (u.getExtinct() != null || u.getEnvironment() != null || u.getTemporalRangeStart() != null
            || u.getTemporalRangeEnd() != null) {
          taxonInfo.upsert(projectId, u.getId(), u.getExtinct(), u.getEnvironment(),
              u.getTemporalRangeStart(), u.getTemporalRangeEnd());
        }
      }
      batch.flush();
      chunk.clear();
    }

    private NameUsage toUsage(Row row, int id) {
      NameUsage u = new NameUsage();
      u.setProjectId(projectId);
      u.setId(id);
      u.setModifiedBy(userId);
      u.setScientificName(row.get(ColdpTerm.scientificName));
      u.setAuthorship(row.get(ColdpTerm.authorship));
      u.setRank(row.get(ColdpTerm.rank));
      u.setNamePhrase(row.get(ColdpTerm.namePhrase));
      u.setPublishedInYear(ColdpParse.intOrNull(row.get(ColdpTerm.namePublishedInYear)));
      u.setPublishedInPage(row.get(ColdpTerm.namePublishedInPage));
      u.setPublishedInPageLink(row.get(ColdpTerm.namePublishedInPageLink));
      u.setGender(ColdpParse.parseEnum(Gender.class, row.get(ColdpTerm.gender)));
      u.setGenderAgreement(ColdpParse.boolOrNull(row.get(ColdpTerm.genderAgreement)));
      u.setEtymology(row.get(ColdpTerm.etymology));
      u.setNomStatus(ColdpParse.parseEnum(NomStatus.class, row.get(ColdpTerm.nameStatus)));
      u.setOrdinal(ColdpParse.intOrNull(row.get(ColdpTerm.ordinal)));
      u.setRemarks(row.get(ColdpTerm.remarks));
      u.setAlternativeId(identifiers(row.get(ColdpTerm.alternativeID), row.get(ColdpTerm.ID)));
      u.setStatus(statusOf(row));
      if (u.getStatus().isTaxon()) {
        u.setParentId(linkTo[id] == 0 ? null : linkTo[id]);
        // only a taxon has these
        u.setExtinct(ColdpParse.boolOrNull(row.get(ColdpTerm.extinct)));
        List<Environment> environments = ColdpParse.csv(row.get(ColdpTerm.environment)).stream()
            .map(e -> ColdpParse.parseEnum(Environment.class, e)).filter(Objects::nonNull).toList();
        u.setEnvironment(environments.isEmpty() ? null : environments);
        u.setTemporalRangeStart(row.get(ColdpTerm.temporalRangeStart));
        u.setTemporalRangeEnd(row.get(ColdpTerm.temporalRangeEnd));
      }
      u.setPublishedInReferenceId(
          reference(NAME_USAGE, row.get(ColdpTerm.ID), "nameReferenceID", row.get(ColdpTerm.nameReferenceID)));
      List<Integer> refs = ColdpParse.csv(row.get(ColdpTerm.referenceID)).stream()
          .map(ref -> reference(NAME_USAGE, row.get(ColdpTerm.ID), "referenceID", ref))
          .filter(Objects::nonNull).distinct().toList();
      u.setReferenceId(refs.isEmpty() ? null : refs);
      return u;
    }

    // --- links between names -----------------------------------------------------------------------

    private void loadLinks() {
      int[] queued = {0};
      forEachNode((id, n) -> {
        if (n.status().isTaxon()) {
          return;
        }
        if (linkTo[id] != 0) {
          synonymAccepted.link(projectId, id, linkTo[id], 0);
          queued[0]++;
        }
        int ordinal = 0;
        for (String accepted : n.otherAccepted()) {
          Integer acceptedId = ctx.usageIds.get(accepted);
          if (acceptedId == null || acceptedId == id) {
            ctx.issue(NAME_USAGE, n.id(), "pro-parte accepted " + accepted + " not found");
          } else {
            synonymAccepted.link(projectId, id, acceptedId, ++ordinal);
            queued[0]++;
          }
        }
        if (queued[0] >= BATCH) {
          batch.flush();
          queued[0] = 0;
        }
      });
      batch.flush();
    }

    private record Relation(int usageId, int relatedId, String type) {
      static Relation of(int usageId, int relatedId, String type) {
        return new Relation(usageId, relatedId, type == null ? null : type.toLowerCase(Locale.ROOT).replaceAll("[_-]", " "));
      }
    }

    // The relations there are, so that one the archive has both as a basionymID and as a relation is only
    // added once.
    private final Set<Relation> relations = new HashSet<>();

    private void loadBasionyms() {
      Buffer<NameRelationRequest> buffer = new Buffer<>(NAME_RELATION, nameRelations::insert);
      forEachNode((id, n) -> {
        Integer basionym = resolve(ctx::usageByNameId, n.basionymId(), "basionym", n.id());
        if (basionym != null && basionym != id && relations.add(Relation.of(id, basionym, "basionym"))) {
          buffer.add(id, new NameRelationRequest(basionym, "basionym", null, null, null, null));
        }
      });
      buffer.flush();
      nodes.clear(); // the last to need them
    }

    // --- references and authors --------------------------------------------------------------------

    private void loadReferences() {
      ctx.referenceCount = loadSources(ColdpTerm.Reference, REFERENCE, ctx.refIds, rec -> {
        Reference r = new Reference();
        r.setAlternativeId(identifiers(rec.get(ColdpTerm.alternativeID), rec.get(ColdpTerm.ID)));
        r.setCitation(rec.get(ColdpTerm.citation));
        // An unknown type would make the next edit of the reference fail.
        r.setType(RefMapping.canonicalCslType(rec.get(ColdpTerm.type)));
        r.setAuthor(RefMapping.parseNames(rec.get(ColdpTerm.author)));
        r.setEditor(RefMapping.parseNames(rec.get(ColdpTerm.editor)));
        r.setTitle(rec.get(ColdpTerm.title));
        r.setTitleShort(rec.get(ColdpTerm.titleShort));
        r.setContainerTitle(rec.get(ColdpTerm.containerTitle));
        r.setContainerTitleShort(rec.get(ColdpTerm.containerTitleShort));
        r.setIssued(rec.get(ColdpTerm.issued));
        r.setVolume(rec.get(ColdpTerm.volume));
        r.setIssue(rec.get(ColdpTerm.issue));
        r.setPage(rec.get(ColdpTerm.page));
        r.setPublisher(rec.get(ColdpTerm.publisher));
        r.setDoi(rec.get(ColdpTerm.doi));
        r.setIsbn(rec.get(ColdpTerm.isbn));
        r.setIssn(rec.get(ColdpTerm.issn));
        r.setLink(rec.get(ColdpTerm.link));
        r.setAccessed(rec.get(ColdpTerm.accessed));
        r.setRemarks(rec.get(ColdpTerm.remarks));
        r.setProjectId(projectId);
        r.setModifiedBy(userId);
        return r;
      }, Reference::setId, references::insert);
    }

    private void loadAuthors() {
      ctx.authorCount = loadSources(ColdpTerm.Author, AUTHOR, ctx.authorIds, rec -> {
        Author a = new Author();
        a.setAlternativeId(identifiers(rec.get(ColdpTerm.alternativeID), rec.get(ColdpTerm.ID)));
        a.setGiven(rec.get(ColdpTerm.given));
        a.setFamily(rec.get(ColdpTerm.family));
        a.setSuffix(rec.get(ColdpTerm.suffix));
        a.setAbbreviationBotany(rec.get(ColdpTerm.abbreviationBotany));
        a.setAffiliation(rec.get(ColdpTerm.affiliation));
        a.setCountry(rec.get(ColdpTerm.country));
        a.setBirth(rec.get(ColdpTerm.birth));
        a.setBirthPlace(rec.get(ColdpTerm.birthPlace));
        a.setDeath(rec.get(ColdpTerm.death));
        a.setLink(rec.get(ColdpTerm.link));
        a.setRemarks(rec.get(ColdpTerm.remarks));
        a.setProjectId(projectId);
        a.setModifiedBy(userId);
        return a;
      }, Author::setId, authors::insert);
    }

    // Loads a file whose records others refer to, noting their ids in `ids`. Returns how many there are.
    private <T> int loadSources(ColdpTerm file, String entity, Map<String, Integer> ids,
        Function<VerbatimRecord, T> map, BiConsumer<T, Integer> setId, Consumer<T> insert) {
      if (!reader.hasSchema(file)) {
        return 0;
      }
      List<T> chunk = new ArrayList<>(BATCH);
      List<String> sourceIds = new ArrayList<>(BATCH);
      int[] count = {0};
      Runnable write = () -> {
        if (chunk.isEmpty()) {
          return;
        }
        int id = reserveIds(entity, chunk.size());
        for (int i = 0; i < chunk.size(); i++, id++) {
          setId.accept(chunk.get(i), id);
          insert.accept(chunk.get(i));
          String sourceId = sourceIds.get(i);
          if (sourceId != null && ids.put(sourceId, id) != null) {
            ctx.issue(entity, sourceId, "duplicate ID — later row shadows earlier in cross-references");
          }
        }
        batch.flush();
        count[0] += chunk.size();
        chunk.clear();
        sourceIds.clear();
      };
      reader.stream(file).forEach(rec -> {
        chunk.add(map.apply(rec));
        sourceIds.add(rec.get(ColdpTerm.ID));
        if (chunk.size() == BATCH) {
          write.run();
        }
      });
      write.run();
      return count[0];
    }

    // --- records of a name -------------------------------------------------------------------------

    private void loadRecords() {
      loadRecords(ColdpTerm.TypeMaterial, TYPE_MATERIAL, typeMaterials::insert, (usageId, rec) ->
          new TypeMaterialRequest(rec.get(ColdpTerm.citation), rec.get(ColdpTerm.status),
              rec.get(ColdpTerm.institutionCode), rec.get(ColdpTerm.catalogNumber), null,
              rec.get(ColdpTerm.locality), rec.get(ColdpTerm.country), rec.get(ColdpTerm.collector),
              rec.get(ColdpTerm.date), rec.get(ColdpTerm.sex), reference(TYPE_MATERIAL, rec),
              rec.get(ColdpTerm.link), rec.get(ColdpTerm.remarks),
              ColdpParse.doubleOrNull(rec.get(ColdpTerm.latitude)),
              ColdpParse.doubleOrNull(rec.get(ColdpTerm.longitude)), null));
      loadRecords(ColdpTerm.Distribution, DISTRIBUTION, distributions::insert, (usageId, rec) ->
          new DistributionRequest(rec.get(ColdpTerm.area), rec.get(ColdpTerm.areaID),
              rec.get(ColdpTerm.gazetteer), rec.get(ColdpTerm.establishmentMeans),
              rec.get(ColdpTerm.threatStatus), reference(DISTRIBUTION, rec), rec.get(ColdpTerm.remarks), null));
      loadRecords(ColdpTerm.VernacularName, VERNACULAR, vernaculars::insert, (usageId, rec) ->
          new VernacularRequest(rec.get(ColdpTerm.name), rec.get(ColdpTerm.language),
              rec.get(ColdpTerm.country), rec.get(ColdpTerm.sex),
              ColdpParse.boolOrNull(rec.get(ColdpTerm.preferred)), reference(VERNACULAR, rec),
              rec.get(ColdpTerm.remarks), null));
      loadRecords(ColdpTerm.Media, MEDIA, media::insert, (usageId, rec) ->
          new MediaRequest(rec.get(ColdpTerm.url), rec.get(ColdpTerm.type), rec.get(ColdpTerm.title),
              rec.get(ColdpTerm.creator), rec.get(ColdpTerm.license), rec.get(ColdpTerm.link),
              rec.get(ColdpTerm.remarks), null));
      loadRecords(ColdpTerm.SpeciesEstimate, ESTIMATE, estimates::insert, (usageId, rec) ->
          new EstimateRequest(ColdpParse.intOrNull(rec.get(ColdpTerm.estimate)), rec.get(ColdpTerm.type),
              reference(ESTIMATE, rec), rec.get(ColdpTerm.remarks), null));
      loadRecords(ColdpTerm.NameRelation, NAME_RELATION, nameRelations::insert, this::nameRelation);
      loadRecords(ColdpTerm.TaxonProperty, PROPERTY, properties::insert, (usageId, rec) ->
          new PropertyRequest(rec.get(ColdpTerm.property), rec.get(ColdpTerm.value), rec.get(ColdpTerm.page),
              reference(PROPERTY, rec), rec.get(ColdpTerm.remarks), null));
    }

    // Null if the other name is missing or the relation is there already.
    private NameRelationRequest nameRelation(int usageId, VerbatimRecord rec) {
      String related = rec.get(ColdpTerm.relatedNameID);
      Integer relatedId = related == null ? null : ctx.usageByNameId(related);
      if (relatedId == null) {
        ctx.issue(NAME_RELATION, rec.get(ColdpTerm.ID),
            related == null ? "missing relatedNameID" : "relatedNameID " + related + " not found");
        return null;
      }
      String type = rec.get(ColdpTerm.type);
      return !relations.add(Relation.of(usageId, relatedId, type)) ? null
          : new NameRelationRequest(relatedId, type, reference(NAME_RELATION, rec), rec.get(ColdpTerm.page),
              rec.get(ColdpTerm.remarks), null);
    }

    // Loads one kind of record. Type material and relations belong to a name; the others to a taxon, as
    // everywhere in the app, so those of a synonym are left out.
    private <Q> void loadRecords(ColdpTerm file, String entity, RecordInsert<Q> insert,
        BiFunction<Integer, VerbatimRecord, Q> map) {
      if (!reader.hasSchema(file)) {
        return;
      }
      boolean ofName = file == ColdpTerm.TypeMaterial || file == ColdpTerm.NameRelation;
      Buffer<Q> buffer = new Buffer<>(entity, insert);
      reader.stream(file).forEach(rec -> {
        String owner = rec.get(ofName ? ColdpTerm.nameID : ColdpTerm.taxonID);
        Integer usageId = ofName ? ctx.usageByNameId(owner) : ctx.usageIds.get(owner);
        if (usageId == null) {
          ctx.issue(entity, rec.get(ColdpTerm.ID), (ofName ? "name " : "taxon ") + owner + " not found");
        } else if (!ofName && !ctx.taxa.get(usageId)) {
          ctx.issue(entity, rec.get(ColdpTerm.ID),
              "taxon " + owner + " is not accepted — " + entity + " skipped");
        } else {
          Q record = map.apply(usageId, rec);
          if (record != null) {
            buffer.add(usageId, record);
          }
        }
      });
      buffer.flush();
    }

    private Integer reference(String entity, VerbatimRecord rec) {
      return reference(entity, rec.get(ColdpTerm.ID), "referenceID", rec.get(ColdpTerm.referenceID));
    }

    private Integer reference(String entity, String rowId, String column, String sourceId) {
      if (isBlank(sourceId)) {
        return null;
      }
      Integer id = ctx.refIds.get(sourceId);
      if (id == null) {
        ctx.issue(entity, rowId, column + " " + sourceId + " not found");
      }
      return id;
    }

    // --- helpers -----------------------------------------------------------------------------------

    private final class Buffer<Q> {
      private final String entity;
      private final RecordInsert<Q> insert;
      private final List<Integer> usageIds = new ArrayList<>(BATCH);
      private final List<Q> records = new ArrayList<>(BATCH);

      Buffer(String entity, RecordInsert<Q> insert) {
        this.entity = entity;
        this.insert = insert;
      }

      void add(int usageId, Q record) {
        usageIds.add(usageId);
        records.add(record);
        if (records.size() == BATCH) {
          flush();
        }
      }

      void flush() {
        if (records.isEmpty()) {
          return;
        }
        int id = reserveIds(entity, records.size());
        for (int i = 0; i < records.size(); i++) {
          insert.insert(projectId, id + i, usageIds.get(i), records.get(i), userId);
        }
        batch.flush();
        usageIds.clear();
        records.clear();
      }
    }

    // Takes `count` ids and returns the first. Nobody else can see the project yet, so holding on to its
    // counters (see IdBlocks) is no problem.
    private int reserveIds(String entity, int count) {
      return idSeq.allocateBlock(projectId, entity, count) - count + 1;
    }

    // The archive's own identifiers of a record and, if they are kept, its ID.
    private List<String> identifiers(String alternativeIds, String sourceId) {
      List<String> ids = new ArrayList<>(ColdpParse.csv(alternativeIds));
      if (idScope != null && sourceId != null && !ids.contains(idScope + ":" + sourceId)) {
        ids.add(idScope + ":" + sourceId);
      }
      return ids.isEmpty() ? null : ids;
    }
  }

  @FunctionalInterface
  private interface NodeConsumer {
    void accept(int id, Load.Node node);
  }

  @FunctionalInterface
  private interface RecordInsert<Q> {
    void insert(int projectId, int id, int usageId, Q record, int modifiedBy);
  }

  // Taxa that are their own ancestor would be cut off from every root, invisible in the tree, and
  // endless to any walk up it. Returns one taxon per cycle to import without a parent, which turns
  // the rest of that cycle into its ordinary descendants: the lowest id, i.e. the first row in the
  // archive. Each taxon has at most one parent, so one walk that never revisits a node finds them all.
  // parentOf is indexed by id and holds 0 for a root.
  static Set<Integer> cycleBreakers(int[] parentOf) {
    Set<Integer> breakers = new HashSet<>();
    int[] walkOf = new int[parentOf.length]; // node -> the start of the walk that reached it
    for (int start = 1; start < parentOf.length; start++) {
      int id = start;
      while (id != 0 && walkOf[id] == 0) {
        walkOf[id] = start;
        id = parentOf[id];
      }
      if (id != 0 && walkOf[id] == start) { // back on this walk's own path: a new cycle
        int first = id;
        for (int n = parentOf[id]; n != id; n = parentOf[n]) {
          first = Math.min(first, n);
        }
        breakers.add(first);
      }
    }
    return breakers;
  }

  // For an archive without a title: its file name without the extension.
  private static String filenameStem(String sourceName) {
    if (isBlank(sourceName)) {
      return "import";
    }
    String base = sourceName.substring(Math.max(sourceName.lastIndexOf('/'), sourceName.lastIndexOf('\\')) + 1);
    int dot = base.lastIndexOf('.');
    String stem = dot > 0 ? base.substring(0, dot) : base;
    return stem.isBlank() ? "import" : stem;
  }

  private static String lower(NomCode code) {
    return code.name().toLowerCase(Locale.ROOT);
  }

  private static boolean isBlank(String s) {
    return s == null || s.isBlank();
  }
}
