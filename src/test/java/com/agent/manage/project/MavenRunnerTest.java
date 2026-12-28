package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MavenRunnerTest {
    @Test
    void allowsOnlyStructuredLifecycleAndTestOptions() {
        for (String command : List.of("mvn -v", "mvn --version", "mvn validate", "mvn compile", "mvn clean test",
            "mvn -pl core,api/impl -am test -Dtest=example.NameTest#caseOne", "mvn package -DskipTests",
            "mvn clean verify -pl module -am -DskipTests=true")) {
            assertDoesNotThrow(() -> MavenCommand.validate(List.of(command.split(" "))), command);
        }
    }

    @Test
    void rejectsArbitraryPluginsShellAndEnvironmentOverrides() {
        for (String command : List.of("mvnw test", "mvn verify deploy", "mvn install", "mvn clean",
            "mvn exec:java", "mvn -f outside.xml test", "mvn test --settings settings.xml",
            "mvn compile -Dmaven.repo.local=tmp", "mvn test -DargLine=-javaagent:agent.jar",
            "mvn test -Dtest=Test*;dir", "mvn test -pl ../outside", "mvn test -pl module,,api",
            "mvn test -pl C:/path", "mvn test -pl .git", "mvn test -pl -am", "mvn test -am",
            "mvn test -Dtest=One -DskipTests", "mvn test -Dtest=One -Dtest=Two", "mvn --version package",
            "mvn test clean", "mvn verify | calc", "mvn test -DskipTests=false")) {
            assertThrows(ApiException.class, () -> MavenCommand.validate(List.of(command.split(" "))), command);
        }
    }

    @Test
    void hidesCredentialsAcrossPipeChunksAndRetainsFailureSummary() {
        var lines = new StringBuilder();
        var output = new MavenOutput(Path.of("sandbox"), lines::append);
        String message = "[INFO] 中文\npassword=private-value\n-----BEGIN PRIVATE KEY-----\nhidden\n"
            + "-----END PRIVATE KEY-----\n[ERROR] BUILD FAILURE\n";
        for (byte b : message.getBytes(UTF_8)) {
            output.append(new byte[]{b});
        }
        output.append("x".repeat(16384).getBytes(UTF_8));
        output.finish();
        assertTrue(output.tail().contains("[INFO] 中文"));
        assertTrue(lines.toString().contains("BUILD FAILURE"));
        assertFalse(lines.toString().contains("private-value"));
        assertFalse(output.tail().contains("hidden"));
        assertTrue(output.truncated());
    }
}
