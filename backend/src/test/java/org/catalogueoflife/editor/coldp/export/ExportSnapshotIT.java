package org.catalogueoflife.editor.coldp.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectMapper;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

class ExportSnapshotIT extends AbstractPostgresIT {

  @Autowired ProjectMapper projects;
  @Autowired ColdpWriter writer;
  @Autowired ExportRunService exports;
  @Autowired ExportRunMapper runs;
  @Autowired JdbcTemplate jdbc;
  @MockitoSpyBean NameUsageColdpWriter names;

  private int project(String title) {
    Project p = new Project();
    p.setTitle(title);
    projects.insert(p);
    jdbc.update("INSERT INTO name_usage (project_id, id, status, scientific_name, rank) "
        + "VALUES (?, 1, 'ACCEPTED', 'Aus', 'genus')", p.getId());
    jdbc.update("INSERT INTO reference (project_id, id, citation) VALUES (?, 1, 'A paper')", p.getId());
    return p.getId();
  }

  @Test
  void editsDuringAnExportAreNotInIt(@TempDir Path dir) throws Exception {
    int pid = project("Snapshot");
    doAnswer(call -> {
      Object count = call.callRealMethod();
      // someone else adds a reference and cites it, after the names have been written
      CompletableFuture.runAsync(() -> jdbc.update(
          "INSERT INTO reference (project_id, id, citation) VALUES (?, 2, 'Too late')", pid)).join();
      return count;
    }).when(names).write(any(), anyInt(), any());

    AtomicInteger alongside = new AtomicInteger();
    ColdpWriter.Counts counts = writer.write(pid, dir.resolve("a.zip"), () -> alongside.set(
        jdbc.queryForObject("SELECT count(*) FROM reference WHERE project_id = ?", Integer.class, pid)));

    assertThat(counts.referenceCount()).isEqualTo(1);
    assertThat(alongside).as("the release metrics see the same").hasValue(1);
    assertThat(Files.size(dir.resolve("a.zip"))).isPositive();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM reference WHERE project_id = ?", Integer.class, pid))
        .isEqualTo(2);
  }

  @Test
  void anErrorEndsTheRunToo() throws Exception {
    int pid = project("Out of memory");
    doThrow(new OutOfMemoryError("test")).when(names).write(any(), anyInt(), any());
    ExportRun run = new ExportRun();
    run.setProjectId(pid);
    runs.insertRunning(run);
    exports.run(pid, run.getId(), 1);
    for (int i = 0; i < 100 && "RUNNING".equals(runs.findById(run.getId()).getStatus()); i++) {
      Thread.sleep(50);
    }
    assertThat(runs.findById(run.getId()).getStatus()).isEqualTo("FAILED");
  }
}
