package org.catalogueoflife.editor.name;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import life.catalogue.api.model.CSLType;
import life.catalogue.api.model.CslName;
import org.catalogueoflife.editor.name.dto.CreateReferenceRequest;
import org.catalogueoflife.editor.name.dto.DoiCandidate;
import org.jbibtex.BibTeXDatabase;
import org.jbibtex.BibTeXEntry;
import org.jbibtex.BibTeXParser;
import org.jbibtex.Key;
import org.jbibtex.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

// Maps external reference formats (a Crossref/CSL work message; a DataCite JSON:API attributes
// node; BibTeX entries) into the editor's CreateReferenceRequest so they flow through the normal
// ReferenceService.create path. Pure/static; the HTTP fetches live in CrossrefClient/DataciteClient
// and the persistence in ReferenceImportService.
public final class RefMapping {

  private RefMapping() {}

  // --- DOI normalization ---

  // A raw DOI input may arrive bare (10.xxxx/yyyy), "doi:"-prefixed (case-insensitive), or as a
  // resolver URL (https://doi.org/..., http://doi.org/..., https://dx.doi.org/...). Strip whichever
  // of those wraps the bare DOI and trim, so CrossrefClient/DataciteClient always see 10.xxxx/yyyy.
  private static final Pattern DOI_PREFIX =
      Pattern.compile("^\\s*(?:doi:|https?://(?:dx\\.)?doi\\.org/)?\\s*", Pattern.CASE_INSENSITIVE);

  public static String normalizeDoi(String raw) {
    if (raw == null) {
      return null;
    }
    return DOI_PREFIX.matcher(raw).replaceFirst("").trim();
  }

  // --- Crossref / CSL ---

  public static CreateReferenceRequest fromCrossref(JsonNode message) {
    String title = text(message.path("title").path(0));
    List<CslName> author = jsonNames(message.path("author"));
    List<CslName> editor = jsonNames(message.path("editor"));
    String container = text(message.path("container-title").path(0));
    String year = crossrefYear(message.path("issued"));
    String volume = text(message.path("volume"));
    String issue = text(message.path("issue"));
    String page = text(message.path("page"));
    String publisher = text(message.path("publisher"));
    String doi = text(message.path("DOI"));
    String isbn = text(message.path("ISBN").path(0));
    String issn = text(message.path("ISSN").path(0));
    String link = text(message.path("URL"));
    String type = crossrefType(text(message.path("type")));
    String accessed = crossrefDate(message.path("accessed"));
    String citation = citation(author, year, title, container, volume, issue, page);
    return new CreateReferenceRequest(citation, false, type, author, editor,
        title, null, container, null, year, volume, issue, page, publisher, doi, isbn, issn, link,
        accessed, null);
  }

  // Maps a Crossref /works search `items` array (GET /works?query.bibliographic=...) into DOI
  // candidates for an existing reference (DOI consolidation). Items without a DOI are skipped -- a
  // candidate the user can't apply is noise. `score` is Crossref's relevance score, carried through
  // so the UI can order/flag weak matches; the user always confirms before applying.
  public static List<DoiCandidate> doiCandidates(JsonNode items) {
    List<DoiCandidate> out = new ArrayList<>();
    if (items == null || !items.isArray()) {
      return out;
    }
    for (JsonNode it : items) {
      String doi = text(it.path("DOI"));
      if (doi == null) {
        continue;
      }
      JsonNode scoreNode = it.path("score");
      Double score = scoreNode.isNumber() ? scoreNode.asDouble() : null;
      out.add(new DoiCandidate(doi, text(it.path("title").path(0)), joinNames(jsonNames(it.path("author"))),
          text(it.path("container-title").path(0)), crossrefYear(it.path("issued")), score));
    }
    return out;
  }

  // A Crossref or CSL-JSON name array. Institutions come as `name` (Crossref) or `literal` (CSL).
  private static List<CslName> jsonNames(JsonNode arr) {
    if (arr == null || !arr.isArray()) {
      return null;
    }
    List<CslName> names = new ArrayList<>();
    for (JsonNode a : arr) {
      String family = text(a.path("family"));
      String given = text(a.path("given"));
      String literal = text(a.path("literal")) != null ? text(a.path("literal")) : text(a.path("name"));
      if (family != null) {
        CslName n = new CslName(given, family);
        n.setNonDroppingParticle(text(a.path("non-dropping-particle")));
        n.setDroppingParticle(text(a.path("dropping-particle")));
        n.setSuffix(text(a.path("suffix")));
        names.add(n);
      } else if (literal != null || given != null) {
        names.add(literalName(literal != null ? literal : given));
      }
    }
    return names.isEmpty() ? null : names;
  }

  private static CslName literalName(String literal) {
    CslName n = new CslName();
    n.setLiteral(literal);
    return n;
  }

  private static String crossrefYear(JsonNode issued) {
    JsonNode y = issued.path("date-parts").path(0).path(0);
    return (y.isMissingNode() || y.isNull()) ? null : String.valueOf(y.asInt());
  }

  // CSL date field (e.g. "accessed") -> an ISO string, as precise as the date-parts triple allows:
  // [[2026,7,10]] -> "2026-07-10", [[2026,7]] -> "2026-07", [[2026]] -> "2026". Zero-pads month/day.
  private static String crossrefDate(JsonNode dateField) {
    JsonNode parts = dateField.path("date-parts").path(0);
    JsonNode y = parts.path(0);
    if (y.isMissingNode() || y.isNull()) {
      return null;
    }
    JsonNode m = parts.path(1);
    if (m.isMissingNode() || m.isNull()) {
      return String.valueOf(y.asInt());
    }
    JsonNode d = parts.path(2);
    if (d.isMissingNode() || d.isNull()) {
      return "%04d-%02d".formatted(y.asInt(), m.asInt());
    }
    return "%04d-%02d-%02d".formatted(y.asInt(), m.asInt(), d.asInt());
  }

  // Crossref's own `type` vocabulary (https://api.crossref.org/types) is NOT CSL's -- e.g.
  // "journal-article" vs CSL's "article-journal" -- so passing it straight through used to 400 the
  // moment ReferenceService.create started validating `type` against CSLType (see that class's
  // validateType). Maps the common Crossref types CoL actually sees onto the closest CSL wire value;
  // anything else returns null (type is optional everywhere it's stored) rather than guessing or
  // 400ing the whole import over one unmapped work type.
  public static String crossrefType(String raw) {
    if (raw == null) {
      return null;
    }
    return canonicalCslType(switch (raw) {
      case "journal-article" -> "article-journal";
      case "book-chapter", "book-section" -> "chapter";
      case "proceedings-article" -> "paper-conference";
      case "posted-content" -> "article";
      case "book", "monograph", "reference-book" -> "book";
      case "dataset" -> "dataset";
      case "report" -> "report";
      case "dissertation" -> "thesis";
      default -> null;
    });
  }

  private static String text(JsonNode n) {
    if (n == null || n.isMissingNode() || n.isNull()) {
      return null;
    }
    String s = n.asString();
    return (s == null || s.isBlank()) ? null : s.trim();
  }

  // --- CSL-JSON (citeproc format: Zotero/CrossRef "Get citation", pandoc, etc.) ---

  private static final Pattern FOUR_DIGIT_YEAR = Pattern.compile("\\d{4}");

  // Maps a CSL-JSON document -- an array of items, or a single item object -- into create requests.
  // CSL-JSON overlaps heavily with the Crossref work message but differs in a few fields:
  // title/container-title are plain strings (not arrays), `type` is already a CSL type, ISBN/ISSN are
  // strings, and institutions use `literal`. Non-object array elements are skipped; the caller
  // (ReferenceImportService) treats an empty result as a 400.
  public static List<CreateReferenceRequest> fromCslJson(JsonNode root) {
    List<CreateReferenceRequest> out = new ArrayList<>();
    if (root != null && root.isArray()) {
      for (JsonNode item : root) {
        if (item.isObject()) {
          out.add(cslJsonEntry(item));
        }
      }
    } else if (root != null && root.isObject()) {
      out.add(cslJsonEntry(root));
    }
    return out;
  }

  private static CreateReferenceRequest cslJsonEntry(JsonNode obj) {
    String title = cslText(obj.path("title"));
    String titleShort = cslText(obj.path("title-short"));
    List<CslName> author = jsonNames(obj.path("author"));
    List<CslName> editor = jsonNames(obj.path("editor"));
    String container = cslText(obj.path("container-title"));
    String containerShort = cslText(obj.path("container-title-short"));
    String year = cslYear(obj.path("issued"));
    String volume = text(obj.path("volume"));
    String issue = text(obj.path("issue"));
    String page = text(obj.path("page"));
    String publisher = text(obj.path("publisher"));
    String doi = text(obj.path("DOI"));
    String isbn = cslText(obj.path("ISBN"));
    String issn = cslText(obj.path("ISSN"));
    String link = text(obj.path("URL"));
    String type = canonicalCslType(text(obj.path("type")));
    String accessed = crossrefDate(obj.path("accessed"));
    String citation = citation(author, year, title, container, volume, issue, page);
    return new CreateReferenceRequest(citation, false, type, author, editor,
        title, titleShort, container, containerShort, year, volume, issue, page, publisher, doi, isbn,
        issn, link, accessed, null);
  }

  // CSL string fields are plain strings, but some producers wrongly emit single-element arrays
  // (Crossref-style); tolerate both.
  private static String cslText(JsonNode n) {
    if (n == null || n.isMissingNode() || n.isNull()) {
      return null;
    }
    return n.isArray() ? text(n.path(0)) : text(n);
  }

  // CSL `issued` -> a 4-digit year: prefer the date-parts triple's year, else the first 4-digit run
  // in a `raw`/`literal` free-text date. Stored as the reference year (like the other importers).
  private static String cslYear(JsonNode issued) {
    String fromParts = crossrefYear(issued);
    if (fromParts != null) {
      return fromParts;
    }
    String raw = text(issued.path("raw"));
    if (raw == null) {
      raw = text(issued.path("literal"));
    }
    if (raw == null) {
      return null;
    }
    Matcher m = FOUR_DIGIT_YEAR.matcher(raw);
    return m.find() ? m.group() : null;
  }

  // --- DataCite ---

  // Maps the `data.attributes` node of DataCite's GET /dois/{doi} response (JSON:API). Used as a
  // fallback when a DOI isn't registered with Crossref (datasets, software, and other DataCite-only
  // DOIs commonly aren't).
  public static CreateReferenceRequest fromDatacite(JsonNode attributes) {
    String title = text(attributes.path("titles").path(0).path("title"));
    List<CslName> author = dataciteNames(attributes.path("creators"), null);
    List<CslName> editor = dataciteNames(attributes.path("contributors"), "Editor");
    String year = dataciteYear(attributes.path("publicationYear"));
    String publisher = dataciteText(attributes.path("publisher"));
    JsonNode container = attributes.path("container");
    String containerTitle = text(container.path("title"));
    String volume = text(container.path("volume"));
    String issue = text(container.path("issue"));
    String page = joinPage(text(container.path("firstPage")), text(container.path("lastPage")));
    String doi = text(attributes.path("doi"));
    String link = text(attributes.path("url"));
    String type = dataciteType(dataciteText(attributes.path("types").path("resourceTypeGeneral")));
    String citation = citation(author, year, title, containerTitle, volume, issue, page);
    return new CreateReferenceRequest(citation, false, type, author, editor,
        title, null, containerTitle, null, year, volume, issue, page, publisher, doi, null, null, link,
        null, null);
  }

  // DataCite creators/contributors: familyName/givenName, else "name" (typically "Family, Given"). When
  // contributorType is non-null, only entries whose contributorType matches are included (e.g.
  // "Editor" for the editor field) -- creators (the author field) pass null to take everyone.
  private static List<CslName> dataciteNames(JsonNode arr, String contributorType) {
    if (arr == null || !arr.isArray() || arr.isEmpty()) {
      return null;
    }
    List<CslName> names = new ArrayList<>();
    for (JsonNode a : arr) {
      if (contributorType != null
          && !contributorType.equalsIgnoreCase(text(a.path("contributorType")))) {
        continue;
      }
      String family = text(a.path("familyName"));
      String name = text(a.path("name"));
      if (family != null) {
        names.add(new CslName(text(a.path("givenName")), family));
      } else if (name != null) {
        names.add(parseName(name));
      }
    }
    return names.isEmpty() ? null : names;
  }

  // publicationYear is a JSON number in the DataCite API, not a string.
  private static String dataciteYear(JsonNode n) {
    if (n == null || n.isMissingNode() || n.isNull()) {
      return null;
    }
    return n.isNumber() ? String.valueOf(n.asInt()) : text(n);
  }

  // publisher is usually a plain string, but defensively accept an object with a "name" child too
  // (newer DataCite schema versions allow a structured publisher).
  private static String dataciteText(JsonNode n) {
    if (n == null || n.isMissingNode() || n.isNull()) {
      return null;
    }
    return n.isObject() ? text(n.path("name")) : text(n);
  }

  // DataCite's `types.resourceTypeGeneral` is a controlled vocabulary of its own (PascalCase on the
  // wire, e.g. "JournalArticle", "BookChapter") -- not CSL's. Lower-cases defensively (callers
  // already lower-case, but this is also called directly by tests/other callers), maps the common
  // DataCite resource types onto the closest CSL wire value, and returns null for anything else
  // (type is optional) rather than 400ing the whole import over an unmapped resource type.
  public static String dataciteType(String raw) {
    if (raw == null) {
      return null;
    }
    return canonicalCslType(switch (raw.toLowerCase()) {
      case "dataset" -> "dataset";
      case "text" -> "document";
      case "journalarticle", "journal article" -> "article-journal";
      case "book" -> "book";
      case "bookchapter" -> "chapter";
      case "conferencepaper" -> "paper-conference";
      case "report" -> "report";
      case "dissertation" -> "thesis";
      case "preprint" -> "article";
      case "software" -> "software";
      default -> null;
    });
  }

  // --- BibTeX ---

  public static List<CreateReferenceRequest> fromBibtex(String bibtex) {
    if (bibtex == null || bibtex.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "no BibTeX provided");
    }
    BibTeXDatabase db;
    try {
      db = new BibTeXParser().parse(new StringReader(bibtex));
    } catch (Exception e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "could not parse BibTeX");
    }
    List<CreateReferenceRequest> out = new ArrayList<>();
    for (BibTeXEntry e : db.getEntries().values()) {
      List<CslName> author = bibtexNames(rawField(e, "author"));
      List<CslName> editor = bibtexNames(rawField(e, "editor"));
      String title = field(e, "title");
      String container = field(e, "journal") != null ? field(e, "journal") : field(e, "booktitle");
      String year = field(e, "year");
      String volume = field(e, "volume");
      String issue = field(e, "number");
      String page = pageRange(field(e, "pages"));
      String type = bibtexType(e.getType() == null ? null : e.getType().getValue());
      String citation = citation(author, year, title, container, volume, issue, page);
      out.add(new CreateReferenceRequest(citation, false, type, author, editor,
          title, null, container, null, year, volume, issue, page, field(e, "publisher"), verbatim(e, "doi"),
          field(e, "isbn"), field(e, "issn"), verbatim(e, "url"), field(e, "urldate"), null));
    }
    if (out.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "no BibTeX entries found");
    }
    return out;
  }

  // BibTeX's `@entrytype` vocabulary -> CSL. jbibtex preserves whatever case the source .bib file
  // used (lower-case is the near-universal convention, but not guaranteed), so normalize before
  // matching. Unmapped/unknown entry types (misc, unpublished, booklet, proceedings, ...) return
  // null -- type is optional -- rather than 400ing the whole import.
  public static String bibtexType(String raw) {
    if (raw == null) {
      return null;
    }
    return canonicalCslType(switch (raw.toLowerCase()) {
      case "article" -> "article-journal";
      case "book" -> "book";
      case "incollection", "inbook" -> "chapter";
      case "inproceedings", "conference" -> "paper-conference";
      case "phdthesis", "mastersthesis" -> "thesis";
      case "techreport" -> "report";
      case "manual" -> "book";
      default -> null;
    });
  }

  private static String field(BibTeXEntry e, String key) {
    String raw = rawField(e, key);
    if (raw == null) {
      return null;
    }
    String s = LatexText.decode(raw);
    return s.isEmpty() ? null : s;
  }

  // URLs and DOIs: only escapes and braces go; "~" and "--" belong to them.
  private static String verbatim(BibTeXEntry e, String key) {
    String raw = rawField(e, key);
    if (raw == null) {
      return null;
    }
    String s = raw.replaceFirst("^\\s*\\\\url\\s*", "").replaceAll("[{}\\\\]", "").trim();
    return s.isEmpty() ? null : s;
  }

  private static String rawField(BibTeXEntry e, String key) {
    Value v = e.getField(new Key(key));
    return v == null ? null : v.toUserString();
  }

  // BibTeX separates names with "and", and writes each as "First von Last", "von Last, First" or
  // "von Last, Jr, First". Braces keep a part together, and a name wholly in braces, such as
  // {World Flora Online}, is an institution. "and others" means et al.
  private static List<CslName> bibtexNames(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    List<CslName> names = new ArrayList<>();
    for (String name : splitOutsideBraces(raw.trim(), BIBTEX_AND)) {
      if (name.equalsIgnoreCase("others")) {
        names.add(literalName("et al."));
      } else if (isOneGroup(name)) {
        names.add(literalName(LatexText.decode(name)));
      } else {
        names.add(bibtexName(name));
      }
    }
    names.removeIf(n -> isBlank(n.getFamily()) && isBlank(n.getLiteral()));
    return names.isEmpty() ? null : names;
  }

  private static CslName bibtexName(String name) {
    List<String> parts = splitOutsideBraces(name, COMMA).stream().map(LatexText::decode).toList();
    if (parts.size() > 1) {
      CslName n = new CslName(blankToNull(parts.getLast()), parts.getFirst());
      if (parts.size() > 2) {
        n.setSuffix(blankToNull(parts.get(1)));
      }
      return n;
    }
    // First von Last: the family name starts at the first lower-case word ("van der Hoeven"), else it is
    // the last word.
    List<String> words = splitOutsideBraces(name, SPACE).stream().map(LatexText::decode)
        .filter(w -> !w.isEmpty()).toList();
    int family = words.size() - 1;
    for (int i = 0; i < family; i++) {
      if (Character.isLowerCase(words.get(i).charAt(0))) {
        family = i;
      }
    }
    if (family < 1) {
      return family < 0 ? new CslName() : new CslName(null, String.join(" ", words));
    }
    return new CslName(String.join(" ", words.subList(0, family)),
        String.join(" ", words.subList(family, words.size())));
  }

  private static final Pattern BIBTEX_AND = Pattern.compile("\\s+and\\s+", Pattern.CASE_INSENSITIVE);
  private static final Pattern COMMA = Pattern.compile(",");
  private static final Pattern SPACE = Pattern.compile("[\\s~]+");

  private static List<String> splitOutsideBraces(String s, Pattern separator) {
    List<String> parts = new ArrayList<>();
    Matcher m = separator.matcher(s);
    int start = 0;
    int depth = 0;
    int pos = 0;
    while (pos < s.length()) {
      char c = s.charAt(pos);
      if (c == '\\') {
        pos += 2; // an escaped character or a command, such as \{ or \~
        continue;
      }
      depth += c == '{' ? 1 : c == '}' ? -1 : 0;
      if (depth == 0 && m.region(pos, s.length()).lookingAt()) {
        parts.add(s.substring(start, pos).trim());
        start = pos = m.end();
      } else {
        pos++;
      }
    }
    parts.add(s.substring(start).trim());
    return parts;
  }

  private static boolean isOneGroup(String s) {
    if (!s.startsWith("{")) {
      return false;
    }
    int depth = 0;
    for (int i = 0; i < s.length(); i++) {
      depth += s.charAt(i) == '{' ? 1 : s.charAt(i) == '}' ? -1 : 0;
      if (depth == 0) {
        return i == s.length() - 1;
      }
    }
    return false;
  }

  private static boolean isBlank(String s) {
    return s == null || s.isBlank();
  }

  private static String blankToNull(String s) {
    return isBlank(s) ? null : s;
  }

  // --- RIS (Zotero/EndNote/Mendeley export) ---

  // A tagged RIS line: a 2-char tag, two spaces, a hyphen, then a space and the value. Many files have
  // no space after the hyphen of an empty value, above all in the "ER  -" that ends each record.
  private static final Pattern RIS_LINE = Pattern.compile("^([A-Z0-9]{2})  -(?: (.*))?$");

  public static List<CreateReferenceRequest> fromRis(String ris) {
    if (ris == null || ris.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "no RIS provided");
    }
    List<CreateReferenceRequest> out = new ArrayList<>();
    // (tag, value) pairs in the order they appear in the record -- kept as a flat ordered list
    // (rather than grouped per tag) so that e.g. a record mixing AU and A1 lines still joins its
    // authors in document order rather than all-AU-then-all-A1.
    List<String[]> record = null;
    for (String line : ris.replace("\uFEFF", "").split("\r\n|\r|\n")) {
      if (line.isBlank()) {
        continue;
      }
      Matcher m = RIS_LINE.matcher(line);
      if (!m.matches()) {
        continue; // stray/unrecognized line outside the TY..ER shape: ignore
      }
      String tag = m.group(1);
      String value = m.group(2) == null ? "" : m.group(2).trim();
      if (tag.equals("TY")) {
        if (record != null) {
          out.add(risRecordToRequest(record)); // the record before lacks its ER
        }
        record = new ArrayList<>();
        record.add(new String[] {tag, value});
      } else if (tag.equals("ER")) {
        if (record != null) {
          out.add(risRecordToRequest(record));
          record = null;
        }
      } else if (record != null) {
        record.add(new String[] {tag, value});
      } // a tag line before the first TY (no open record yet): ignore
    }
    if (record != null) {
      out.add(risRecordToRequest(record)); // the last record lacks its ER
    }
    if (out.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "no RIS entries found");
    }
    return out;
  }

  private static CreateReferenceRequest risRecordToRequest(List<String[]> tags) {
    String type = risType(risFirst(tags, "TY"));
    List<CslName> author = risNames(tags, "AU", "A1");
    List<CslName> editor = risNames(tags, "A2", "ED");
    String title = risFirst(tags, "TI", "T1");
    String container = risFirst(tags, "T2", "JO", "JF", "JA");
    String year = risYear(risFirst(tags, "PY", "Y1"));
    String volume = risFirst(tags, "VL");
    String issue = risFirst(tags, "IS");
    String page = joinPage(risFirst(tags, "SP"), risFirst(tags, "EP"));
    String doi = risFirst(tags, "DO");
    String sn = risFirst(tags, "SN");
    String isbn = isIsbn(sn) ? sn : null;
    String issn = (sn != null && !isIsbn(sn)) ? sn : null;
    String publisher = risFirst(tags, "PB");
    String link = risFirst(tags, "UR", "L1");
    // CreateReferenceRequest has no dedicated alternative-id slot (see NameUsage/Author's
    // alternativeId for that concept elsewhere) and ReferenceService.create doesn't accept one
    // either, so the RIS record id -- if present -- rides along in the one free-text field left:
    // remarks, same as fromBibtex leaves remarks null when there's nothing to say.
    String id = risFirst(tags, "ID");
    String remarks = id == null ? null : "ris:" + id;
    String citation = citation(author, year, title, container, volume, issue, page);
    return new CreateReferenceRequest(citation, false, type, author, editor,
        title, null, container, null, year, volume, issue, page, publisher, doi, isbn, issn, link, null,
        remarks);
  }

  // RIS's TY vocabulary -> CSL. Unmapped/unrecognized TY codes return null (type is optional)
  // rather than the old blanket "document" fallback, which risked silently masking a code this
  // mapping simply hasn't been taught yet.
  private static String risType(String risCode) {
    if (risCode == null) {
      return null;
    }
    return canonicalCslType(switch (risCode) {
      case "JOUR" -> "article-journal";
      case "BOOK" -> "book";
      case "CHAP" -> "chapter";
      case "CONF", "CPAPER" -> "paper-conference";
      case "THES" -> "thesis";
      case "RPRT" -> "report";
      case "DATA" -> "dataset";
      case "ELEC", "WEB" -> "webpage";
      default -> null;
    });
  }

  // PY is plain "2020"; Y1 can be "2020/01/15/" (RIS's slash-delimited y/m/d/other-info date) --
  // either way, take the leading year.
  private static String risYear(String py) {
    if (py == null) {
      return null;
    }
    int slash = py.indexOf('/');
    String year = slash >= 0 ? py.substring(0, slash) : py;
    return year.isBlank() ? null : year;
  }

  // BibTeX writes a range with "--"; the other sources use a plain hyphen.
  private static String pageRange(String pages) {
    return pages == null ? null : pages.replaceAll("\\s*–\\s*", "-");
  }

  // Joins a first/last page pair as "first-last" (or just "first" when there's no last). Shared by
  // RIS (SP/EP tags) and DataCite (container.firstPage/lastPage).
  private static String joinPage(String first, String last) {
    if (first == null) {
      return null;
    }
    return last == null ? first : first + "-" + last;
  }

  // SN is ambiguous in RIS (both books and journals use it): treat it as an ISBN when it looks
  // like one (10 or 13 digits, optional hyphens/spaces, ISBN-10 may end in X), otherwise ISSN.
  private static boolean isIsbn(String sn) {
    if (sn == null) {
      return false;
    }
    String stripped = sn.replaceAll("[-\\s]", "");
    if (stripped.length() == 10) {
      return stripped.substring(0, 9).matches("\\d+") && stripped.substring(9).matches("[\\dXx]");
    }
    return stripped.length() == 13 && stripped.matches("\\d{13}");
  }

  // First non-blank value among the given tag names, scanning the record in document order.
  private static String risFirst(List<String[]> tags, String... tagNames) {
    for (String[] pair : tags) {
      if (contains(tagNames, pair[0]) && !pair[1].isBlank()) {
        return pair[1];
      }
    }
    return null;
  }

  // The names in all the given tags (e.g. AU and A1 both hold authors), in document order.
  private static List<CslName> risNames(List<String[]> tags, String... tagNames) {
    List<CslName> names = tags.stream().filter(t -> contains(tagNames, t[0]) && !t[1].isBlank())
        .map(t -> parseName(t[1])).toList();
    return names.isEmpty() ? null : names;
  }

  private static boolean contains(String[] tagNames, String tag) {
    for (String t : tagNames) {
      if (t.equals(tag)) {
        return true;
      }
    }
    return false;
  }

  // --- shared ---

  // Tolerantly resolves `raw` into the canonical CSL-JSON wire id (e.g. "article-journal") via the
  // exact same CSLType.fromString(...).toString() resolution ReferenceService.validateType uses for
  // HTTP create/update -- except this never throws. Every per-source *Type mapping above already
  // hands it a hand-picked CSL candidate, so in practice this is a defensive final canonicalization
  // (case/separator normalization, and a safety net against ever emitting a value CSLType wouldn't
  // itself accept); a raw source string that doesn't resolve becomes null rather than 400ing an
  // entire import over one reference's type -- `type` is optional on CreateReferenceRequest and on
  // the ColDP Reference.tsv `type` column alike.
  public static String canonicalCslType(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    CSLType type = CSLType.fromString(raw);
    return type == null ? null : type.toString();
  }

  // Splits a "; "-joined name string -- the shape CLB's CslName.toColdpString(CslName[]) emits for ColDP's own
  // author/editor columns (see ImportRunService.loadReferences, which reuses this same helper) --
  // into structured CslName entries. An entry containing a comma splits into family (before the
  // first comma) / given (after, trimmed) -- CSL's own "family, given" convention, the inverse of
  // toColdpString. A comma-free entry -- typically an institution ("World Flora Online") or an
  // already-terse single name that never had one -- is stored in CslName.literal rather than
  // guessed at as a bare family name, matching CSL's own literal/institutional-name convention.
  // Returns null (not an empty list) for a null/blank input, so callers that previously passed a
  // null joined string straight into CreateReferenceRequest keep getting a null author/editor.
  public static List<CslName> parseNames(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    List<CslName> names = new ArrayList<>();
    for (String entry : raw.split("; ")) {
      entry = entry.trim();
      if (entry.isEmpty()) {
        continue;
      }
      names.add(parseName(entry));
    }
    return names.isEmpty() ? null : names;
  }

  private static CslName parseName(String entry) {
    int comma = entry.indexOf(',');
    if (comma < 0) {
      return literalName(entry.trim());
    }
    return new CslName(blankToNull(entry.substring(comma + 1).trim()), entry.substring(0, comma).trim());
  }

  private static String joinNames(List<CslName> names) {
    if (names == null) {
      return null;
    }
    return names.stream().map(n -> n.getLiteral() != null ? n.getLiteral()
        : Stream.of(Stream.of(n.getDroppingParticle(), n.getNonDroppingParticle(), n.getFamily())
                .filter(Objects::nonNull).collect(Collectors.joining(" ")), n.getGiven(), n.getSuffix())
            .filter(Objects::nonNull).collect(Collectors.joining(", ")))
        .collect(Collectors.joining("; "));
  }

  private static String citation(List<CslName> author, String year, String title, String container,
      String volume, String issue, String page) {
    StringBuilder sb = new StringBuilder();
    if (author != null) {
      sb.append(joinNames(author)).append(' ');
    }
    if (year != null) {
      sb.append('(').append(year).append("). ");
    }
    if (title != null) {
      sb.append(title).append(". ");
    }
    if (container != null) {
      sb.append(container);
      if (volume != null) {
        sb.append(' ').append(volume);
      }
      if (issue != null) {
        sb.append('(').append(issue).append(')');
      }
      if (page != null) {
        sb.append(": ").append(page);
      }
    }
    String s = sb.toString().trim();
    return s.isEmpty() ? null : s;
  }
}
