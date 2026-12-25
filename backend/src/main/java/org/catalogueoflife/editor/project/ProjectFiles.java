package org.catalogueoflife.editor.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.catalogueoflife.editor.name.PdfService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The files a project has on disk: the PDFs of its references, its exports and its releases. */
@Component
public class ProjectFiles {

  private static final Logger log = LoggerFactory.getLogger(ProjectFiles.class);

  private final FileMapper files;
  private final PdfService pdfs;

  public ProjectFiles(FileMapper files, PdfService pdfs) {
    this.files = files;
    this.pdfs = pdfs;
  }

  /** Looks up the files, which only the project's rows know, and returns what deletes them. */
  public Runnable deletion(int projectId) {
    List<String> pdfNames = files.pdfs(projectId);
    List<String> archives = files.archives(projectId);
    return () -> {
      pdfNames.forEach(pdfs::delete);
      for (String archive : archives) {
        try {
          Files.deleteIfExists(Path.of(archive));
        } catch (IOException e) {
          log.warn("failed to delete {} of project {}: {}", archive, projectId, e.toString());
        }
      }
    };
  }

  @Mapper
  public interface FileMapper {

    @Select("SELECT pdf FROM reference WHERE project_id = #{projectId} AND pdf IS NOT NULL")
    List<String> pdfs(@Param("projectId") int projectId);

    @Select("""
        SELECT file_path FROM export_run WHERE project_id = #{projectId} AND file_path IS NOT NULL
        UNION SELECT file_path FROM release
        WHERE project_id = #{projectId} AND file_path IS NOT NULL
        """)
    List<String> archives(@Param("projectId") int projectId);
  }
}
