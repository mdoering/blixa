package org.catalogueoflife.editor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import life.catalogue.api.vocab.GeoTime;
import org.junit.jupiter.api.Test;

/**
 * The other tests run on Maven's class path, where the system class loader finds everything. Started
 * with {@code java -jar} it only sees the top level of the jar, where the build has to put the data
 * files that the CLB library reads through it (see pom.xml).
 */
class PackagedJarIT {

  @Test
  void theDataFilesOfTheClbLibraryAreAtTheTopLevelOfTheJar() throws Exception {
    Path target = Path.of("target");
    Path jar;
    try (var files = Files.list(target)) {
      jar = files.filter(f -> f.getFileName().toString().matches("blixa-backend-.*\\.jar"))
          .findFirst().orElse(null);
    }
    assumeTrue(jar != null, "not packaged yet: run by mvn verify");

    Path library = Path.of(GeoTime.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    try (JarFile app = new JarFile(jar.toFile()); JarFile clb = new JarFile(library.toFile())) {
      var dataFiles = clb.stream()
          .filter(e -> !e.isDirectory() && !e.getName().endsWith(".class")
              && !e.getName().startsWith("META-INF/"))
          .toList();
      assertThat(dataFiles).isNotEmpty();
      for (var file : dataFiles) {
        assertThat(app.getEntry(file.getName())).as(file.getName()).isNotNull();
        try (InputStream copy = app.getInputStream(app.getEntry(file.getName()));
            InputStream original = clb.getInputStream(file)) {
          assertThat(copy.readAllBytes()).as(file.getName()).isEqualTo(original.readAllBytes());
        }
      }
    }
  }
}
