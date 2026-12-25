package org.catalogueoflife.editor.coldp.export;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata.ColdpMetadataDto;
import org.catalogueoflife.editor.coldp.io.ColdpZip;
import org.catalogueoflife.editor.project.Licenses;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

// The ColDP entity-writing entry point for an export (called off-request by ExportRunService.run,
// on ExportAsyncConfig.EXECUTOR_BEAN): builds a flat ColDP folder in a fresh temp dir, zips it to
// targetZip (ColdpZip.zipFolder), and cleans the temp dir up. Writes metadata.yaml (the project's
// own fields, via ColdpMetadata.write), the combined NameUsage.tsv (NameUsageColdpWriter),
// Reference.tsv (ReferenceColdpWriter, always written), Author.tsv (AuthorColdpWriter, written
// only when the project has authors) and the 7 taxon/name child-entity files -- TypeMaterial,
// Distribution, VernacularName, Media, SpeciesEstimate, NameRelation, TaxonProperty
// (ChildColdpWriter, each written only when its list is non-empty) -- later tasks add further
// entity files to this same method's temp-dir population step, without touching the zip/cleanup
// shape or its (int projectId, Path targetZip) signature.
@Component
public class ColdpWriter {

  private final ProjectMapper projects;
  private final NameUsageColdpWriter nameUsageWriter;
  private final ReferenceColdpWriter referenceWriter;
  private final AuthorColdpWriter authorWriter;
  private final ChildColdpWriter childWriter;
  private final TransactionTemplate snapshot;

  public ColdpWriter(ProjectMapper projects, NameUsageColdpWriter nameUsageWriter,
      ReferenceColdpWriter referenceWriter, AuthorColdpWriter authorWriter,
      ChildColdpWriter childWriter, PlatformTransactionManager txManager) {
    this.projects = projects;
    this.nameUsageWriter = nameUsageWriter;
    this.referenceWriter = referenceWriter;
    this.authorWriter = authorWriter;
    this.childWriter = childWriter;
    // Everything is read as it was when the export began, although others keep editing: otherwise the
    // archive could hold a name below a parent, or citing a reference, that isn't in it.
    this.snapshot = new TransactionTemplate(txManager);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setReadOnly(true);
  }

  // Per-entity tallies for the export_run row's *_count columns.
  public record Counts(int nameUsageCount, int referenceCount) {
    public static final Counts ZERO = new Counts(0, 0);
  }

  public Counts write(int projectId, Path targetZip) throws IOException {
    return write(projectId, targetZip, () -> { });
  }

  /** @param alongside reads from the same state of the data as the archive */
  public Counts write(int projectId, Path targetZip, Runnable alongside) throws IOException {
    Path tempDir = Files.createTempDirectory("coldp-export-" + projectId + "-");
    try {
      Counts counts = snapshot.execute(s -> {
        try {
          Counts written = writeTables(projectId, tempDir);
          alongside.run();
          return written;
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      });
      ColdpZip.zipFolder(tempDir, targetZip);
      return counts;
    } catch (UncheckedIOException e) {
      throw e.getCause();
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private Counts writeTables(int projectId, Path dir) throws IOException {
    Project project = projects.findById(projectId);
    if (project == null) {
      // Shouldn't happen in practice: ExportRunService.start already resolved projectId via
      // requireRole before this runs, so the project existed at request time. Guards against the
      // narrow race of a project being deleted while its export is queued/running.
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found");
    }
    ColdpMetadata.write(dir, toMetadataDto(project));
    int nameUsageCount = nameUsageWriter.write(dir, projectId, project.getNomCode());
    int referenceCount = referenceWriter.write(dir, projectId);
    authorWriter.write(dir, projectId);
    childWriter.write(dir, projectId);
    return new Counts(nameUsageCount, referenceCount);
  }

  private static ColdpMetadataDto toMetadataDto(Project p) {
    return new ColdpMetadataDto(
        p.getTitle(),
        p.getAlias(),
        p.getDescription(),
        Licenses.toWire(p.getLicense()),
        p.getGeographicScope(),
        p.getTaxonomicScope());
  }

  // Best-effort recursive delete of the working temp dir: a leftover temp dir on cleanup failure
  // (e.g. a file locked by another process) must never fail the export itself -- the zip has
  // already been written by the time this runs.
  private static void deleteRecursively(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
          // best-effort
        }
      });
    } catch (IOException ignored) {
      // best-effort
    }
  }
}
