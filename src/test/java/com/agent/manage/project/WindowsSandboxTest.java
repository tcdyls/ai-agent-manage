package com.agent.manage.project;

import com.agent.manage.config.PlatformProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 显式指定外部测试目录才做真实 AppContainer 验收。不接触项目本身和用户 Maven 仓库。 */
@EnabledOnOs(OS.WINDOWS)
@EnabledIfSystemProperty(named = "p6.maven.probe", matches = ".+")
class WindowsSandboxTest {
    @Test
    void releasesTemporaryDriveAfterFailureAndCancellation() throws IOException {
        Path probe = Files.createTempDirectory(Path.of(System.getProperty("p6.maven.probe")), "drive-test-");
        Path failed;
        try (WindowsBuildDrive drive = WindowsBuildDrive.open(probe)) {
            failed = drive.root();
            assertTrue(Files.isSameFile(probe, failed));
        }
        assertFalse(Files.exists(failed));
        Path[] captured = new Path[1];
        assertThrows(IllegalStateException.class, () -> {
            try (WindowsBuildDrive drive = WindowsBuildDrive.open(probe)) {
                captured[0] = drive.root();
                throw new IllegalStateException("模拟启动前中断");
            }
        });
        assertFalse(Files.exists(captured[0]));

        Path cancelled;
        try (var box = new WindowsSandbox()) {
            box.grant(probe, false);
            try (WindowsBuildDrive drive = WindowsBuildDrive.open(probe)) {
                cancelled = drive.root();
                var exit = box.execute(cancelled, List.of(Path.of(System.getenv("SystemRoot"),
                    "System32", "where.exe").toString()), MavenRunner.environment(cancelled, cancelled),
                    Duration.ofSeconds(10), () -> true, ignored -> { });
                assertTrue(exit.cancelled());
            }
        }
        assertFalse(Files.exists(cancelled));
    }

    @Test
    void validatesOfflineInCopyAndIgnoresProjectWrapper() throws IOException {
        Path probe = Files.createTempDirectory(Path.of(System.getProperty("p6.maven.probe")), "maven-test-");
        Path data = Files.createDirectory(probe.resolve("data"));
        Path source = Files.createDirectory(probe.resolve("project"));
        Files.writeString(source.resolve("pom.xml"), """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId>
              <artifactId>isolated</artifactId>
              <version>1</version>
            </project>
            """);
        Files.writeString(Files.createDirectory(source.resolve(".mvn")).resolve("maven.config"), "deploy");
        Files.writeString(source.resolve(".env"), "private");
        var settings = new PlatformProperties(data, null, null);
        var projects = new ProjectService(null, settings) {
            @Override
            public Project require(String id) {
                return new Project(id, id, source.toString(), true, 0L, 0L, null);
            }

            @Override
            public String read(String id, String name) {
                try (var files = new ProjectFiles(source, ProjectFiles.rootKey(source, data), data)) {
                    return files.read(name);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
        var runner = new MavenRunner(projects, settings);
        assertTrue(runner.available());
        var spec = runner.preview("p", List.of("mvn", "validate"));
        try (var files = Files.list(data)) {
            assertEquals(0L, files.count());
        }
        var output = new StringBuilder();
        var result = runner.run("p", spec, output::append, () -> false);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(output.toString().contains("BUILD SUCCESS"));
        Path copy = data.resolve(result.artifactDirectory());
        assertTrue(copy.startsWith(data));
        assertTrue(Files.isRegularFile(copy.resolve("pom.xml")));
        assertFalse(Files.exists(copy.resolve(".mvn")));
        assertFalse(Files.exists(copy.resolve(".env")));
        assertFalse(Files.exists(source.resolve("target")));
        assertFalse(Files.exists(copy.getParent().resolve("runtime")));
    }
}
