import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * One slot for test tasks that start Testcontainers. With org.gradle.parallel, five services
 * starting PostgreSQL, Redis, Kafka and ClickHouse at once overload a developer's Docker host
 * (container start-up timeouts, latency-sensitive tests flaking). Compilation stays parallel.
 */
abstract class DockerTestSlot : BuildService<BuildServiceParameters.None>
