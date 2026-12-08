/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.acceptance.jupiter;

import org.junit.jupiter.api.extension.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.dockerfile.DockerfileBuilder;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JUnit5 Extension for managing EmbabelA2AServer container lifecycle.
 * SINGLETON pattern - container initialized ONCE and shared across all test classes.
 *
 * Usage in test classes:
 * <pre>
 * {@code
 * @ExtendWith(EmbabelA2AServerExtension.class)
 * class MyTest {
 *     @Test
 *     void test(ServerInfo server) {
 *         String baseUrl = server.getBaseUrl();
 *     }
 * }
 * }
 * </pre>
 */
public class EmbabelA2AServerExtension implements BeforeAllCallback, AfterAllCallback, ParameterResolver {

    // Maven artifact coordinates
    private static final String GROUP_ID = "com.embabel.example.java";
    private static final String ARTIFACT_ID = "example-agent-java";
    // Version to download. Surefire sets this system property from the Maven property
    // embabel-agent.version (root pom.xml); override per run with -Dembabel-agent.version=<version>.
    private static final String AGENT_VERSION_PROPERTY = "embabel.agent.version";

    // Repository URLs
    private static final List<String> MAVEN_REPOSITORIES = List.of(
            "https://repo.embabel.com/artifactory/libs-release",
            "https://repo.embabel.com/artifactory/libs-snapshot"
    );

    // Container configuration
    private static final int DEFAULT_SERVER_PORT = 8080;
    private static final String DEFAULT_JVM_ARGS = "-Xmx1024m";
    private static final Duration DEFAULT_STARTUP_TIMEOUT = Duration.ofMinutes(2);
    // The /a2a endpoint is only registered after ApplicationReadyEvent, well after the port opens
    private static final Duration A2A_READY_TIMEOUT = Duration.ofMinutes(5);
    private static final String A2A_REGISTERED_LOG_REGEX = "(?s).*Registering \\d+ A2A endpoints.*";
    private static final String DOCKER_BASE_IMAGE = "eclipse-temurin:21-jre-alpine";

    // Zipkin configuration
    private static final String ZIPKIN_IMAGE = "openzipkin/zipkin:latest";
    private static final int ZIPKIN_PORT = 9411;
    private static final String ZIPKIN_NETWORK_ALIAS = "zipkin";

    // Extension context keys
    private static final String STORE_KEY_PORT = "embabelPort";
    private static final String STORE_KEY_BASE_URL = "embabelBaseUrl";
    private static final String STORE_KEY_ZIPKIN_URL = "zipkinBaseUrl";

    // Singleton containers - shared across ALL test classes
    private static volatile GenericContainer<?> container;
    private static volatile GenericContainer<?> zipkinContainer;
    private static volatile Network network;
    private static volatile Path downloadedJarPath;
    private static final Object LOCK = new Object();

    /**
     * Server information holder for parameter injection.
     */
    public static class ServerInfo {
        private final String baseUrl;
        private final int port;
        private final GenericContainer<?> container;
        private final String zipkinBaseUrl;

        public ServerInfo(String baseUrl, int port, GenericContainer<?> container, String zipkinBaseUrl) {
            this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl cannot be null");
            this.port = port;
            this.container = Objects.requireNonNull(container, "container cannot be null");
            this.zipkinBaseUrl = Objects.requireNonNull(zipkinBaseUrl, "zipkinBaseUrl cannot be null");
        }

        public String getBaseUrl() { return baseUrl; }
        public int getPort() { return port; }
        public GenericContainer<?> getContainer() { return container; }
        public String getZipkinBaseUrl() { return zipkinBaseUrl; }
    }

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        if (!isContainerRunning()) {
            synchronized (LOCK) {
                if (!isContainerRunning()) {
                    if (container != null) {
                        logDeadContainerDiagnostics();
                        stopLeftoverInfrastructure();
                    }
                    initializeContainer();
                } else {
                    log("Reusing existing container (singleton)");
                }
            }
        } else {
            log("Reusing existing container (singleton)");
        }

        storeInContext(context);
    }

    @Override
    public void afterAll(ExtensionContext context) {
        log("Test class completed - container remains running for other tests");
    }

    @Override
    public boolean supportsParameter(ParameterContext parameterContext, ExtensionContext extensionContext) {
        return parameterContext.getParameter().getType() == ServerInfo.class;
    }

    @Override
    public Object resolveParameter(ParameterContext parameterContext, ExtensionContext extensionContext) {
        var store = extensionContext.getStore(ExtensionContext.Namespace.GLOBAL);
        String baseUrl = store.get(STORE_KEY_BASE_URL, String.class);
        Integer port = store.get(STORE_KEY_PORT, Integer.class);
        String zipkinBaseUrl = store.get(STORE_KEY_ZIPKIN_URL, String.class);
        return new ServerInfo(baseUrl, port, container, zipkinBaseUrl);
    }

    private boolean isContainerRunning() {
        return container != null && container.isRunning();
    }

    /**
     * The singleton app container died between test classes. Log why before restarting,
     * so mid-suite restarts are visible and diagnosable instead of silent.
     */
    private void logDeadContainerDiagnostics() {
        log("!!! App container is no longer running - it died since a previous test class. Restarting.");
        try {
            var state = container.getCurrentContainerInfo().getState();
            log("Dead container state: status=" + state.getStatus()
                    + ", exitCode=" + state.getExitCodeLong()
                    + ", oomKilled=" + state.getOOMKilled()
                    + ", error=" + state.getError()
                    + ", finishedAt=" + state.getFinishedAt());
        } catch (Exception e) {
            log("Could not inspect dead container: " + e.getMessage());
        }
        try {
            String logs = container.getLogs();
            String tail = logs.length() > 4000 ? logs.substring(logs.length() - 4000) : logs;
            log("Dead container log tail:\n" + tail);
        } catch (Exception e) {
            log("Could not fetch dead container logs: " + e.getMessage());
        }
    }

    /**
     * Stop the previous Zipkin container and network before re-initializing,
     * so a restart does not accumulate orphaned containers and networks.
     */
    private void stopLeftoverInfrastructure() {
        try {
            container.stop();
        } catch (Exception e) {
            log("Could not remove dead app container: " + e.getMessage());
        }
        container = null;
        if (zipkinContainer != null) {
            try {
                zipkinContainer.stop();
            } catch (Exception e) {
                log("Could not stop leftover Zipkin container: " + e.getMessage());
            }
            zipkinContainer = null;
        }
        if (network != null) {
            try {
                network.close();
            } catch (Exception e) {
                log("Could not close leftover network: " + e.getMessage());
            }
            network = null;
        }
    }

    private void initializeContainer() throws Exception {
        log("Initializing containers (singleton - shared across all tests)");

        // Resolve before starting anything, so a missing version fails without leaving containers behind
        String agentVersion = resolveAgentVersion();
        log("Embabel Agent version under test: " + agentVersion);

        // Create shared network so the app container can reach Zipkin by hostname
        network = Network.newNetwork();

        // Start Zipkin first — the app needs it available at startup for trace export
        startZipkinContainer();

        downloadedJarPath = downloadJarLocally(agentVersion);
        var image = buildDockerImage(downloadedJarPath);
        var envVars = buildEnvironmentVariables();

        container = new GenericContainer<>(image)
                .withNetwork(network)
                .withExposedPorts(DEFAULT_SERVER_PORT)
                .withEnv(envVars)
                .withLogConsumer(frame -> System.out.print("[EmbabelA2A] " + frame.getUtf8String()))
                // Listening port is not enough: Tomcat accepts connections while agent scanning
                // is still in progress, and A2AEndpointRegistrar only mounts /a2a after
                // ApplicationReadyEvent. Requests sent before that get 404.
                .waitingFor(new WaitAllStrategy(WaitAllStrategy.Mode.WITH_INDIVIDUAL_TIMEOUTS_ONLY)
                        .withStrategy(Wait.forListeningPort().withStartupTimeout(DEFAULT_STARTUP_TIMEOUT))
                        .withStrategy(Wait.forLogMessage(A2A_REGISTERED_LOG_REGEX, 1)
                                .withStartupTimeout(A2A_READY_TIMEOUT)));

        log("Starting app container...");
        container.start();
        log("App container started on port " + getMappedPort());

        registerShutdownHook();
    }

    private void startZipkinContainer() {
        log("Starting Zipkin container...");
        zipkinContainer = new GenericContainer<>(ZIPKIN_IMAGE)
                .withNetwork(network)
                .withNetworkAliases(ZIPKIN_NETWORK_ALIAS)
                .withExposedPorts(ZIPKIN_PORT)
                .withLogConsumer(frame -> System.out.print("[Zipkin] " + frame.getUtf8String()))
                .waitingFor(Wait.forHttp("/api/v2/services").forPort(ZIPKIN_PORT).withStartupTimeout(Duration.ofSeconds(60)));

        zipkinContainer.start();
        log("Zipkin started at: " + getZipkinBaseUrl());
    }

    private ImageFromDockerfile buildDockerImage(Path jarPath) {
        return new ImageFromDockerfile()
                .withFileFromPath("app.jar", jarPath)
                .withDockerfileFromBuilder(this::buildDockerfile);
    }

    private Map<String, String> buildEnvironmentVariables() {
        Map<String, String> envVars = new HashMap<>();

        // Core AI API keys
        envVars.put("OPENAI_API_KEY", getEnvironmentVariable("EMBABEL_OI_API_KEY"));
        envVars.put("ANTHROPIC_API_KEY", getEnvironmentVariable("EMBABEL_AC_API_KEY"));

        // Activate the observability profile for tracing/metrics support
        envVars.put("SPRING_PROFILES_ACTIVE", "observability");

        // Zipkin tracing — use the internal Docker network alias so the app can reach Zipkin
        envVars.put("MANAGEMENT_ZIPKIN_TRACING_ENDPOINT",
                String.format("http://%s:%d/api/v2/spans", ZIPKIN_NETWORK_ALIAS, ZIPKIN_PORT));

        // AWS configuration
        envVars.put("AWS_REGION", "us-east-2");
        getOptionalEnvironmentVariable("AWS_ACCESS_KEY_ID").ifPresent(v -> envVars.put("EMBABEL_AS_KEY_ID", v));
        getOptionalEnvironmentVariable("AWS_SECRET_ACCESS_KEY").ifPresent(v -> envVars.put("EMBABEL_ST_AS_KEY", v));

        // MCP server API keys (optional - fail silently if not present)
        getOptionalEnvironmentVariable("BRAVE_API_KEY").ifPresent(v -> envVars.put("BRAVE_API_KEY", v));
        getOptionalEnvironmentVariable("GITHUB_PERSONAL_ACCESS_TOKEN").ifPresent(v -> envVars.put("GITHUB_PERSONAL_ACCESS_TOKEN", v));
        getOptionalEnvironmentVariable("GOOGLE_MAPS_API_KEY").ifPresent(v -> envVars.put("GOOGLE_MAPS_API_KEY", v));

        return envVars;
    }

    private String getEnvironmentVariable(String key) {
        return Optional.ofNullable(System.getenv(key))
                .orElseThrow(() -> new IllegalStateException("Environment variable not set: " + key));
    }

    private Optional<String> getOptionalEnvironmentVariable(String key) {
        return Optional.ofNullable(System.getenv(key));
    }

    private void registerShutdownHook() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                if (isContainerRunning()) {
                    log("Stopping app container on JVM shutdown");
                    container.stop();
                }
                if (zipkinContainer != null && zipkinContainer.isRunning()) {
                    log("Stopping Zipkin container on JVM shutdown");
                    zipkinContainer.stop();
                }
                if (network != null) {
                    network.close();
                }
            } finally {
                cleanupDownloadedJar();
            }
        }));
    }

    private void cleanupDownloadedJar() {
        if (downloadedJarPath != null) {
            try {
                Files.deleteIfExists(downloadedJarPath);
                Files.deleteIfExists(downloadedJarPath.getParent());
            } catch (IOException e) {
                System.err.println("Failed to cleanup downloaded jar: " + e.getMessage());
            }
        }
    }

    private int getMappedPort() {
        return container.getMappedPort(DEFAULT_SERVER_PORT);
    }

    private String getHost() {
        return container.getHost();
    }

    private String getBaseUrl() {
        return String.format("http://%s:%d", getHost(), getMappedPort());
    }

    private String getZipkinBaseUrl() {
        return String.format("http://%s:%d",
                zipkinContainer.getHost(), zipkinContainer.getMappedPort(ZIPKIN_PORT));
    }

    private static String resolveAgentVersion() {
        String version = System.getProperty(AGENT_VERSION_PROPERTY);
        if (version == null || version.isBlank()) {
            throw new IllegalStateException("System property '" + AGENT_VERSION_PROPERTY + "' is not set. "
                    + "Maven passes it from the embabel-agent.version property in pom.xml; when running "
                    + "outside Maven, add -D" + AGENT_VERSION_PROPERTY + "=<version> to the run configuration.");
        }
        return version.trim();
    }

    private Path downloadJarLocally(String version) throws Exception {
        Path tempDir = Files.createTempDirectory("embabel-test-");
        Path jarPath = tempDir.resolve(ARTIFACT_ID + ".jar");

        List<String> command = buildMavenCommand(tempDir, version);

        int exitCode = executeMavenCommand(command);
        if (exitCode != 0) {
            throw new RuntimeException("Maven download failed with exit code: " + exitCode);
        }

        if (!Files.exists(jarPath)) {
            throw new RuntimeException("JAR not found at expected path: " + jarPath);
        }

        log("Downloaded JAR to: " + jarPath);
        return jarPath;
    }

    private List<String> buildMavenCommand(Path outputDirectory, String version) {
        String mavenExecutable = getMavenExecutable();
        String repositoriesArg = buildRepositoriesArgument();

        List<String> command = new ArrayList<>();
        command.add(mavenExecutable);
        command.add("dependency:copy");
        command.add("-U");
        command.add(String.format("-Dartifact=%s:%s:%s:jar", GROUP_ID, ARTIFACT_ID, version));
        command.add("-DoutputDirectory=" + outputDirectory.toAbsolutePath());
        command.add("-Dmdep.stripVersion=true");

        if (!repositoriesArg.isEmpty()) {
            command.add("-DremoteRepositories=" + repositoriesArg);
        }

        return command;
    }

    private String getMavenExecutable() {
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        String wrapperName = isWindows ? "mvnw.cmd" : "mvnw";

        Path currentDir = Paths.get(System.getProperty("user.dir"));

        while (currentDir != null) {
            Path wrapperPath = currentDir.resolve(wrapperName);

            if (Files.exists(wrapperPath) && Files.isExecutable(wrapperPath)) {
                log("Using Maven wrapper: " + wrapperPath);
                return wrapperPath.toString();
            }

            currentDir = currentDir.getParent();
        }

        // Fall back to system Maven (useful for CI/CD environments)
        String systemMaven = isWindows ? "mvn.cmd" : "mvn";
        log("Maven wrapper not found, using system Maven: " + systemMaven);
        return systemMaven;
    }

    private String buildRepositoriesArgument() {
        return IntStream.range(0, MAVEN_REPOSITORIES.size())
                .mapToObj(i -> String.format("repo%d::default::%s", i + 1, MAVEN_REPOSITORIES.get(i)))
                .collect(Collectors.joining(","));
    }

    private int executeMavenCommand(List<String> command) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);

        Process process = pb.start();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            reader.lines().forEach(line -> System.out.println("[Maven] " + line));
        }

        return process.waitFor();
    }

    private void buildDockerfile(DockerfileBuilder builder) {
        builder.from(DOCKER_BASE_IMAGE);
        builder.workDir("/app");
        builder.copy("app.jar", "/app/app.jar");

        // Install Node.js/npm (for npx-based MCP servers) and Chromium (for Puppeteer)
        builder.run("apk add --no-cache nodejs npm chromium");
        builder.env("PUPPETEER_EXECUTABLE_PATH", "/usr/bin/chromium-browser");

        builder.expose(DEFAULT_SERVER_PORT);
        builder.entryPoint("java", DEFAULT_JVM_ARGS, "-jar", "/app/app.jar");
    }

    private void storeInContext(ExtensionContext context) {
        // Do NOT put the GenericContainer itself in the store: recent JUnit versions
        // auto-close AutoCloseable store values when the test class context ends,
        // which would stop the shared container after every test class.
        var store = context.getStore(ExtensionContext.Namespace.GLOBAL);
        store.put(STORE_KEY_PORT, getMappedPort());
        store.put(STORE_KEY_BASE_URL, getBaseUrl());
        store.put(STORE_KEY_ZIPKIN_URL, getZipkinBaseUrl());
    }

    private void log(String message) {
        System.out.println("[EmbabelA2AServerExtension] " + message);
    }
}
