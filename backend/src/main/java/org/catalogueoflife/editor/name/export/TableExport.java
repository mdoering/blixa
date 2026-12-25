package org.catalogueoflife.editor.name.export;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.ibatis.cursor.Cursor;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// Writes all matches of a search on the Names or References page to a temporary TSV file, which the
// caller sends and deletes. The file comes first so that an error on the way is an error for the user,
// not a file that ends too early, and so that a slow download doesn't hold on to a database connection.
@Component
public class TableExport {

  private final NameUsageMapper usages;
  private final ReferenceMapper references;
  private final TransactionTemplate tx;

  public TableExport(NameUsageMapper usages, ReferenceMapper references,
      PlatformTransactionManager txManager) {
    this.usages = usages;
    this.references = references;
    this.tx = new TransactionTemplate(txManager);
    tx.setReadOnly(true);
  }

  public Path usages(int projectId, String q, String rank, String status) throws IOException {
    return toFile(out -> {
      try (Cursor<NameUsage> rows = usages.streamSearch(projectId, q, rank, status)) {
        SearchTsv.writeUsages(out, rows);
      }
    });
  }

  public Path references(int projectId, String q, Integer yearFrom, Integer yearTo) throws IOException {
    return toFile(out -> {
      try (Cursor<Reference> rows = references.streamSearch(projectId, q, yearFrom, yearTo)) {
        SearchTsv.writeReferences(out, rows);
      }
    });
  }

  private interface Content {
    void writeTo(OutputStream out) throws IOException;
  }

  private Path toFile(Content content) throws IOException {
    Path file = Files.createTempFile("table-export-", ".tsv");
    boolean complete = false;
    try {
      tx.executeWithoutResult(s -> {
        try (OutputStream out = Files.newOutputStream(file)) {
          content.writeTo(out);
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      });
      complete = true;
      return file;
    } catch (UncheckedIOException e) {
      throw e.getCause();
    } finally {
      if (!complete) {
        Files.deleteIfExists(file);
      }
    }
  }
}
