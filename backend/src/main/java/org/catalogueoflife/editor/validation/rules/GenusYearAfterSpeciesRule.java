package org.catalogueoflife.editor.validation.rules;

import java.util.Optional;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.validation.Finding;
import org.catalogueoflife.editor.validation.RuleContext;
import org.catalogueoflife.editor.validation.Severity;
import org.catalogueoflife.editor.validation.ValidationRule;
import org.gbif.nameparser.api.NomCode;
import org.springframework.stereotype.Component;

// features.md: the year of a genus should equal or precede that of the names placed in it -- a genus
// can't be published after a species it contains. INFO (not a hard error): publication years are
// often approximate and the check uses publishedInYear, which may be unset or rough.
//
// In zoology a name keeps the year of its original description when it moves to another genus, so
// Panthera Oken, 1816 rightly contains Panthera leo (Linnaeus, 1758). The parentheses tell such a name
// apart from one described in the genus it is in, which can't be older than that. In botany the year of
// a combination, "(L.) Mill.", is its own, and the check holds for it. Lynx lynx lynx and other names
// without an author of their own share the author and the year of the species, which is checked itself.
@Component
public class GenusYearAfterSpeciesRule implements ValidationRule {

  @Override
  public String key() {
    return "genus_year_after_species";
  }

  @Override
  public Severity severity() {
    return Severity.INFO;
  }

  @Override
  public Optional<Finding> evaluate(RuleContext ctx) {
    NameUsage u = ctx.usage();
    Integer year = u.getPublishedInYear();
    Integer genusYear = ctx.ancestorGenusYear();
    if (u.getStatus() == Status.ACCEPTED && year != null && genusYear != null && genusYear > year
        && !keepsOriginalYear(ctx)) {
      return Optional.of(new Finding(key(), severity(),
          "the genus was published in " + genusYear + ", after this name's year " + year, null));
    }
    return Optional.empty();
  }

  // With no code given, original authors without combination authors are the zoological way of writing.
  private static boolean keepsOriginalYear(RuleContext ctx) {
    NameUsage u = ctx.usage();
    boolean autonym = !isBlank(u.getInfraspecificEpithet()) && isBlank(u.getAuthorship())
        && u.getInfraspecificEpithet().equals(u.getSpecificEpithet());
    boolean recombined = !isBlank(u.getBasionymAuthorship());
    return autonym || recombined
        && (ctx.nomCode() == NomCode.ZOOLOGICAL || isBlank(u.getCombinationAuthorship()));
  }

  private static boolean isBlank(String s) {
    return s == null || s.isBlank();
  }
}
