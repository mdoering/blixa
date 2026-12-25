package org.catalogueoflife.editor.name;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import life.catalogue.api.model.CslName;
import org.catalogueoflife.editor.name.dto.CreateReferenceRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

// How author names and LaTeX in BibTeX files, and records without a proper end in RIS files, are read.
class RefMappingNamesTest {

  @ParameterizedTest
  @CsvSource(delimiter = '|', quoteCharacter = '#', value = {
      "M{\\\"u}ller | Müller", "M\\\"uller | Müller", "Garc{\\'\\i}a | García", "Garc\\'{\\i}a | García",
      "\\o{}rsted | ørsted", "Stra{\\ss}e | Straße", "\\v{C}ern\\'y | Černý", "Fran\\c{c}ois | François",
      "\\L\\'od\\'z | Łódź", "\\r{a} {\\aa}ngstr\\\"om | å ångström", "Erd\\H{o}s | Erdős",
      "Smith \\& Sons | Smith & Sons", "a~b | a b", "The {DNA} of \\emph{Aus bus} | The DNA of Aus bus",
      "50\\% of $5 | 50% of $5", "1990--1995 | 1990–1995", "``Aus'' | “Aus”", "plain é text | plain é text",
      "\\ | #\\#", "unbalanced {brace | unbalanced brace"})
  void decodesLatex(String latex, String text) {
    assertThat(LatexText.decode(latex)).isEqualTo(text.equals("\\") ? "" : text);
  }

  private static CreateReferenceRequest bibtex(String fields) {
    return RefMapping.fromBibtex("@article{x, " + fields + "}").getFirst();
  }

  private static List<String> names(List<CslName> names) {
    return names.stream().map(n -> n.getLiteral() != null ? "[" + n.getLiteral() + "]"
        : n.getFamily() + "|" + n.getGiven() + (n.getSuffix() == null ? "" : "|" + n.getSuffix())).toList();
  }

  @Test
  void readsEveryWayBibtexWritesNames() {
    CreateReferenceRequest r = bibtex("""
        author = {Carl Linnaeus and John A. Smith and Jan van der Hoeven and Fritz M{\\"u}ller and
                  de Jussieu, Antoine and King, Jr, Martin L. and {World Flora Online}
                  and {Barnes and Noble} and Plato and others}""");
    assertThat(names(r.author())).containsExactly("Linnaeus|Carl", "Smith|John A.", "van der Hoeven|Jan",
        "Müller|Fritz", "de Jussieu|Antoine", "King|Martin L.|Jr", "[World Flora Online]", "[Barnes and Noble]",
        "Plato|null", "[et al.]");
    assertThat(r.citation()).startsWith("Linnaeus, Carl; Smith, John A.; van der Hoeven, Jan; Müller, Fritz");
  }

  @Test
  void keepsUrlAndDoiAsTheyAre() {
    CreateReferenceRequest r = bibtex("url = {https://x.org/~a/b--c\\_d%20e}, doi = {10.1/a\\_b}, pages = {1--9}");
    assertThat(r.link()).isEqualTo("https://x.org/~a/b--c_d%20e");
    assertThat(r.doi()).isEqualTo("10.1/a_b");
    assertThat(r.page()).isEqualTo("1-9");
  }

  // "ER  -" without a trailing space is what many programs write, and what trimming editors leave.
  @Test
  void readsRisRecordsWithoutAProperEnd() {
    String ris = "\uFEFFTY  - JOUR\nTI  - One\nER  -\nTY  - JOUR\nTI  - Two\nTY  - BOOK\nTI  - Three";
    assertThat(RefMapping.fromRis(ris)).extracting(CreateReferenceRequest::title)
        .containsExactly("One", "Two", "Three");
  }
}
