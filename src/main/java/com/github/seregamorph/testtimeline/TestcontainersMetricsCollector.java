package com.github.seregamorph.testtimeline;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;
import org.testcontainers.DockerClientFactory;

/**
 * Counts the containers of the current Testcontainers session.
 * <p>
 * It never initializes Testcontainers by itself: initializing {@link DockerClientFactory#client()} connects to Docker
 * and starts the Ryuk container, which would otherwise happen in every test JVM that merely has Testcontainers on the
 * classpath, even if it runs no test that needs Docker. So containers are only counted once the tests themselves have
 * made Testcontainers connect to Docker; until then the count is {@code null}.
 */
public class TestcontainersMetricsCollector {

    private static final Logger logger = LoggerFactory.getLogger(TestcontainersMetricsCollector.class);

    // set once the Docker environment turned out to be unavailable, no further Testcontainers calls after that
    private volatile boolean disabled = false;

    /**
     * Package-private {@code DockerClientFactory.client}, non-null once {@link DockerClientFactory#client()} has
     * connected to Docker. Read via reflection, because every public accessor initializes the client.
     * Null if this Testcontainers version has no such field: then containers are not counted at all.
     */
    @Nullable
    private final Field clientField;

    public TestcontainersMetricsCollector() {
        Field field;
        try {
            field = DockerClientFactory.class.getDeclaredField("client");
            if (!DockerClient.class.isAssignableFrom(field.getType())) {
                throw new NoSuchFieldException("Unexpected type of DockerClientFactory.client: " + field.getType());
            }
            field.setAccessible(true);
        } catch (Exception | LinkageError e) {
            logger.info("Unsupported Testcontainers version, skipping container counting: {}", e.toString());
            field = null;
        }
        this.clientField = field;
    }

    /**
     * Plain reflection instead of Spring's {@code ClassUtils}: this is called when the suite starts, and
     * spring-core may be missing from the test classpath.
     */
    public static boolean isAvailable() {
        try {
            Class.forName("org.testcontainers.DockerClientFactory", false,
                TestcontainersMetricsCollector.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /**
     * @return number of containers of the current Testcontainers session or null if Docker env is not available or
     * Testcontainers has not connected to Docker (yet)
     */
    @Nullable
    public Integer getContainersCount() {
        if (disabled || clientField == null) {
            return null;
        }
        DockerClient client;
        try {
            // instance() only creates the empty singleton, it does not connect to Docker
            client = (DockerClient) clientField.get(DockerClientFactory.instance());
        } catch (Exception e) {
            disabled = true;
            logger.info("Cannot access the Testcontainers Docker client, skipping container counting: {}",
                e.toString());
            return null;
        }
        if (client == null) {
            // Testcontainers is not initialized (yet), don't trigger it
            return null;
        }
        try {
            return countTestContainers(client, DockerClientFactory.SESSION_ID);
        } catch (RuntimeException e) {
            disabled = true;
            logger.info("Docker env is not available, skipping container counting");
            return null;
        }
    }

    @SuppressWarnings("resource")
    private static int countTestContainers(DockerClient client, String sessionId) {
        List<Container> containers = client
            .listContainersCmd()
            .withShowAll(true)
            .withLabelFilter(Collections.singletonMap("org.testcontainers.sessionId", sessionId))
            .exec();
        return containers.size();
    }
}
