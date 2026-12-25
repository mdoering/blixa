package org.catalogueoflife.editor.coldp.imprt;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.catalogueoflife.editor.coldp.imprt.dto.ImportRunResponse;
import org.catalogueoflife.editor.coldp.io.ColdpZip;
import org.catalogueoflife.editor.validation.ValidationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

// Imports an uploaded checklist as a new project, whose owner becomes the user. start() checks and unpacks
// the upload during the request, so that a broken file is refused at once; run() then loads it in the
// background, see ArchiveLoader, and validates the new project.
@Service
public class ImportRunService {

  private static final Logger log = LoggerFactory.getLogger(ImportRunService.class);

  private final ImportRunMapper runs;
  private final ObjectMapper json;
  private final Path importDir;
  private final long maxBytes;
  private final long maxUnpackedBytes;
  private final ArchiveLoader loader;
  private final ValidationService validationService;
  // Format -> adapter, indexed once in the constructor from the injected List<SourceFormatAdapter>
  // (one bean per SourceFormat -- see SourceFormat's javadoc for how a new format is added). start()
  // looks the right one up by SourceFormat.detect(filename) instead of hardcoding ColdpZip.
  private final Map<SourceFormat, SourceFormatAdapter> adapters;

  // Itself through the Spring proxy, without which run() would not be asynchronous.
  @Autowired
  @Lazy
  private ImportRunService self;

  public ImportRunService(ImportRunMapper runs, ObjectMapper json,
      ArchiveLoader loader, ValidationService validationService, List<SourceFormatAdapter> adapterList,
      @Value("${coldp.import.dir:${java.io.tmpdir}/coldp-imports}") String importDir,
      @Value("${coldp.import.max-bytes:157286400}") long maxBytes,
      @Value("${coldp.import.max-unpacked-bytes:2147483648}") long maxUnpackedBytes) {
    this.runs = runs;
    this.json = json;
    this.loader = loader;
    this.validationService = validationService;
    this.adapters = adapterList.stream()
        .collect(java.util.stream.Collectors.toMap(SourceFormatAdapter::format, a -> a));
    this.importDir = Path.of(importDir);
    this.maxBytes = maxBytes;
    this.maxUnpackedBytes = maxUnpackedBytes;
    try {
      Files.createDirectories(this.importDir);
    } catch (IOException e) {
      throw new UncheckedIOException("failed to create import dir " + importDir, e);
    }
  }

  // Validates the upload, inserts the RUNNING import_run row synchronously (so the 202 response
  // always has a real id to poll), then materializes it into a ColDP-readable dir ON THE REQUEST
  // THREAD via the format-detected adapter -- unlike the rest of the job, this is deliberately NOT
  // async, so a malformed zip (ColdpArchiveAdapter, whose ColdpZip.extractToTemp is zip-bomb-guarded)
  // or an unparsable text-tree (TxtTreeAdapter) fails the request fast with a clear 400 instead of
  // silently failing a background job the caller has to go poll for. Only once materialization
  // succeeds does the (possibly long) archive walk move to the background via self.run.
  public ImportRunResponse start(int userId, MultipartFile file, boolean preserveIds, String idScope,
      String title) {
    if (file == null || file.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "file is required");
    }
    SourceFormat format = SourceFormat.detect(file.getOriginalFilename());
    // ColDP and DwC-A are both .zip -- tell them apart by peeking for the DwC-A meta.xml descriptor.
    if (format == SourceFormat.COLDP && looksLikeDwca(file)) {
      format = SourceFormat.DWCA;
    }
    // Preserve-ids/id-scope only make sense for a ColDP archive with real source ids; a text-tree's
    // synthetic line ids -- and a DwC-A's synthesized higher taxa (flat-classification fallback) --
    // must never be kept as identifiers.
    if (format == SourceFormat.TXTREE || format == SourceFormat.DWCA) {
      preserveIds = false;
      idScope = null;
    }
    if (preserveIds && (idScope == null || idScope.isBlank())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "idScope is required when preserveIds is set");
    }
    if (file.getSize() > maxBytes) {
      throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,
          "file is larger than " + ColdpZip.size(maxBytes));
    }

    ImportRun run = new ImportRun();
    run.setUserId(userId);
    run.setSourceName(file.getOriginalFilename());
    run.setPreserveIds(preserveIds);
    run.setIdScope(idScope);
    runs.insertRunning(run);
    long runId = run.getId();

    Path dir = importDir.resolve(String.valueOf(runId));
    try {
      adapters.get(format).materialize(file, dir, title, maxUnpackedBytes);
    } catch (Exception e) {
      runs.fail(runId, e.getMessage());
      deleteQuietly(dir);
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "invalid " + format.name().toLowerCase(java.util.Locale.ROOT) + ": " + e.getMessage());
    }

    try {
      self.run(runId, dir, userId, preserveIds, idScope);
    } catch (TaskRejectedException e) {
      // The single-thread, bounded-queue (queueCapacity(50)) executor is full: self.run(...) throws
      // synchronously at this call site, before run()'s own try/catch (which maps failures to
      // runs.fail) ever gets a chance to run. Without this catch the just-inserted RUNNING row would
      // be stuck forever and the caller would see an unhandled 500 instead of a clean, retryable 503.
      runs.fail(runId, "import service busy — try again later");
      deleteQuietly(dir);
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
          "import service busy, try again later");
    }

    return ImportRunResponse.of(runs.findById(runId), json);
  }

  // Poll target for the 202's id: scoped to the requesting user (import has no project to check
  // membership against yet, and even once it does, the run itself is a personal upload, not a
  // shared project resource) -- 404 both for a missing runId and for one that belongs to a
  // different user, never leaking another user's import.
  public ImportRunResponse get(int userId, long runId) {
    ImportRun run = runs.findById(runId);
    if (run == null || !run.getUserId().equals(userId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "import run not found");
    }
    return ImportRunResponse.of(run, json);
  }

  // Latest-run view (load-on-mount for an eventual import page): returns null (-> 204 at the
  // controller) rather than 404 when this user has never started an import.
  public ImportRunResponse latest(int userId) {
    ImportRun run = runs.findLatestByUser(userId);
    return run == null ? null : ImportRunResponse.of(run, json);
  }

  // Loads the archive and records the outcome. The run is finished before the project is validated: by then
  // the data is in, and a problem in a validation rule must not make the import look failed.
  @Async(ImportAsyncConfig.EXECUTOR_BEAN)
  public void run(long runId, Path dir, int userId, boolean preserveIds, String idScope) {
    ImportContext ctx;
    try {
      ctx = loader.load(runId, dir, userId, preserveIds ? idScope : null);
      runs.finish(runId, ctx.nameUsageCount, ctx.referenceCount, ctx.authorCount,
          ctx.issues().isEmpty() ? null : json.writeValueAsString(ctx.issues()));
    } catch (Exception | Error e) { // also an OutOfMemoryError must not leave the run "running" forever
      log.warn("import run {} failed for user {}: {}", runId, userId, e.getMessage(), e);
      // A ResponseStatusException, e.g. for a title that exists already, has a message made for the user.
      String reason = e instanceof ResponseStatusException rse && rse.getReason() != null
          ? rse.getReason() : e.getMessage() != null ? e.getMessage() : e.toString();
      runs.fail(runId, reason);
      return;
    } finally {
      deleteQuietly(dir);
    }
    try {
      validationService.revalidateProject(ctx.projectId);
    } catch (Exception e) {
      log.warn("validation after import run {} (project {}) failed: {}", runId, ctx.projectId, e.getMessage(), e);
    }
  }

  // Content sniff to tell a DwC-A .zip from a ColDP .zip: a DwC-A carries a meta.xml descriptor at
  // its root (dwca-io reads it). Reads only the central directory entry names, not the data. A file
  // that isn't a readable zip simply isn't a DwC-A (it'll fail later as a ColDP archive with a clear
  // error). getInputStream() returns a fresh stream, so the later materialize() re-reads cleanly.
  private static boolean looksLikeDwca(MultipartFile file) {
    try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(file.getInputStream())) {
      java.util.zip.ZipEntry e;
      while ((e = zis.getNextEntry()) != null) {
        String name = e.getName();
        if (name.equals("meta.xml") || name.endsWith("/meta.xml")) {
          return true;
        }
      }
    } catch (IOException ex) {
      return false;
    }
    return false;
  }

  private void deleteQuietly(Path dir) {
    try {
      if (!Files.exists(dir)) {
        return;
      }
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (IOException ignored) {
            // best-effort
          }
        });
      }
    } catch (IOException ignored) {
      // best-effort
    }
  }
}
