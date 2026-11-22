package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("TomcatDirectoriesConfig")
class TomcatDirectoriesConfigTest {

  @TempDir Path tmp;
  @TempDir Path home;

  private String savedTmpDir;

  @BeforeEach
  void pointTmpDirAtTempFolder() {
    savedTmpDir = System.getProperty("java.io.tmpdir");
    System.setProperty("java.io.tmpdir", tmp.toString());
  }

  @AfterEach
  void restoreTmpDir() {
    System.setProperty("java.io.tmpdir", savedTmpDir);
  }

  private TomcatServletWebServerFactory customize(String dir, int port) {
    TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
    new TomcatDirectoriesConfig().tomcatDirectories(dir, port).customize(factory);
    return factory;
  }

  @Test
  @DisplayName("sets fixed base and docbase directories under router.tomcat.dir")
  void setsFixedDirectories() {
    Path root = home.resolve("tomcat");
    TomcatServletWebServerFactory factory = customize(root.toString(), 8080);
    assertAll(
        () ->
            assertEquals(
                root.resolve("base").toFile(),
                ReflectionTestUtils.getField(factory, "baseDirectory")),
        () ->
            assertEquals(root.resolve("docbase").toFile(), factory.getSettings().getDocumentRoot()),
        () -> assertTrue(Files.isDirectory(root.resolve("base"))),
        () -> assertTrue(Files.isDirectory(root.resolve("docbase"))));
  }

  @Test
  @DisplayName("removes this port's leftover random dirs and keeps everything else")
  void removesOnlyThisPortsLeftovers() throws Exception {
    Path old = Files.createDirectory(tmp.resolve("tomcat.8080.111"));
    Files.createDirectories(old.resolve("work/Tomcat"));
    Files.createFile(old.resolve("work/Tomcat/x.tmp"));
    Path oldDoc = Files.createDirectory(tmp.resolve("tomcat-docbase.8080.222"));
    Path otherPort = Files.createDirectory(tmp.resolve("tomcat.8082.333"));
    Path plainFile = Files.createFile(tmp.resolve("tomcat.8080.file"));

    customize(home.resolve("tomcat").toString(), 8080);

    assertAll(
        () -> assertFalse(Files.exists(old)),
        () -> assertFalse(Files.exists(oldDoc)),
        () -> assertTrue(Files.exists(otherPort)),
        () -> assertTrue(Files.exists(plainFile)));
  }

  @Test
  @DisplayName("keeps Tomcat's defaults and touches nothing when the dir can't be created")
  void fallsBackWhenDirectoryCannotBeCreated() throws Exception {
    Path blocker = Files.createFile(home.resolve("not-a-dir"));
    Path old = Files.createDirectory(tmp.resolve("tomcat.8080.111"));

    TomcatServletWebServerFactory factory = customize(blocker.resolve("tomcat").toString(), 8080);

    assertAll(
        () -> assertNull(ReflectionTestUtils.getField(factory, "baseDirectory")),
        () -> assertNull(factory.getSettings().getDocumentRoot()),
        () -> assertTrue(Files.exists(old), "leftovers are kept while still in use"));
  }

  @Test
  @DisplayName("a missing temp directory removes nothing")
  void missingTempDirectory() {
    assertEquals(0, TomcatDirectoriesConfig.deleteLeftovers(tmp.resolve("absent"), "tomcat.*"));
  }

  @Test
  @DisplayName("a leftover that can't be deleted is skipped, not thrown")
  void undeletableLeftoverIsSkipped() throws Exception {
    Path locked = Files.createDirectory(tmp.resolve("tomcat.8080.444"));
    Files.createFile(locked.resolve("inside"));
    Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-x------"));
    try {
      assertEquals(0, TomcatDirectoriesConfig.deleteLeftovers(tmp, "tomcat.8080.*"));
      assertTrue(Files.exists(locked));
    } finally {
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
    }
  }
}
