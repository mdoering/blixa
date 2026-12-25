package org.catalogueoflife.editor.merge;

import static org.assertj.core.api.Assertions.assertThat;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

// Expected scores are what similarity() of PostgreSQL's pg_trgm returns for the same texts.
class TrigramIndexTest {

  private static double score(String a, String b) {
    TrigramIndex index = new TrigramIndex();
    index.add(1, a, "");
    TrigramIndex.Hit hit = index.best(b, "", 0);
    return hit == null ? -1 : hit.score();
  }

  @Test
  void scoresLikePgTrgm() {
    Offset<Double> d = Offset.offset(0.0001);
    assertThat(score("Panthera leo", "Panthera leoo")).isEqualTo(0.8, d);
    assertThat(score("Panthera leo", "PANTHERA  leo.")).isEqualTo(1, d);
    assertThat(score("Panthera", "Pantera")).isEqualTo(0.54545, d);
    assertThat(score("Aus bus", "Aus cus")).isEqualTo(0.4, d);
    assertThat(score("Müller 1900. Über Käfer", "Müller 1900. Über Kafer")).isEqualTo(0.75, d);
  }

  @Test
  void findsTyposInOneWordAndOnlyWithinTheGroup() {
    TrigramIndex index = new TrigramIndex();
    index.add(1, "Panthera leo", "species");
    index.add(2, "Panthera pardus", "species");
    index.add(3, "Panthera", "genus");

    assertThat(index.best("Pantera pardus", "species", 0.6).id()).isEqualTo(2);
    assertThat(index.best("Panthera leoo", "species", 0.7).id()).isEqualTo(1);
    assertThat(index.best("Pantera", "genus", 0.4).id()).isEqualTo(3);
    assertThat(index.best("Pantera", "family", 0.1)).isNull();
    assertThat(index.best("Felis catus", "species", 0.1)).isNull();
    assertThat(index.best("Panthera onca", "species", 0.7)).isNull();
    assertThat(index.best(null, "species", 0.1)).isNull();
  }

  @Test
  void theLowestIdWinsATie() {
    TrigramIndex index = new TrigramIndex();
    index.add(7, "Aus bus", "");
    index.add(3, "Aus bus", "");
    assertThat(index.best("Aus buss", "", 0.5).id()).isEqualTo(3);
  }
}
