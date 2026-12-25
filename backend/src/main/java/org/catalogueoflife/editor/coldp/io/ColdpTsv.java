package org.catalogueoflife.editor.coldp.io;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.common.io.TabWriter;

/**
 * Term-keyed TSV write primitive for ColDP data files.
 *
 * <p>Writes one file per ColDP class/file term ({@code ColdpTerm.RESOURCES.get(fileTerm)} is the
 * canonical, ordered column list for that term), with a <b>bare</b> (unprefixed) header row —
 * e.g. {@code scientificName}, not {@code col:scientificName} — for maximum interop; {@code
 * life.catalogue.csv.ColdpReader} accepts both bare and {@code col:}-prefixed headers. Uses
 * {@link TabWriter} so tabs/newlines/carriage-returns embedded in values are escaped and the file
 * stays well-formed TSV.
 *
 * <p>Reading is done directly with {@code ColdpReader.from(Path)} from the CLB {@code reader}
 * library — no wrapper needed here.
 */
public final class ColdpTsv {

  private ColdpTsv() {}

  /**
   * Writes {@code dir/{fileTerm.simpleName()}.tsv}.
   *
   * @param dir the folder to write into; must already exist
   * @param fileTerm the ColDP class/file term, e.g. {@link ColdpTerm#NameUsage}
   * @param rows the rows to write, each a term-keyed map of column values; a row missing a column (or
   *     holding {@code null} for it) writes an empty string for that column
   */
  public static void writeFile(
      Path dir, ColdpTerm fileTerm, Iterable<Map<ColdpTerm, String>> rows) throws IOException {
    try (RowWriter writer = new RowWriter(dir, fileTerm)) {
      for (Map<ColdpTerm, String> row : rows) {
        writer.write(row);
      }
    }
  }

  /** Writes a file row by row, for rows that should not all be held in memory. */
  public static final class RowWriter implements Closeable {
    private final List<ColdpTerm> columns;
    private final TabWriter writer;

    public RowWriter(Path dir, ColdpTerm fileTerm) throws IOException {
      columns = ColdpTerm.RESOURCES.get(fileTerm);
      writer = TabWriter.fromFile(dir.resolve(fileTerm.simpleName() + ".tsv").toFile());
      writer.write(columns.stream().map(ColdpTerm::simpleName).toArray(String[]::new));
    }

    public void write(Map<ColdpTerm, String> row) throws IOException {
      String[] values = new String[columns.size()];
      for (int i = 0; i < values.length; i++) {
        String value = row.get(columns.get(i));
        values[i] = value == null ? "" : value;
      }
      writer.write(values);
    }

    @Override
    public void close() throws IOException {
      writer.close();
    }
  }
}
