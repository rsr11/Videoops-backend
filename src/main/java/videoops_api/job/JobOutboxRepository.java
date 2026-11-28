
package videoops_api.job;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface JobOutboxRepository
        extends JpaRepository<JobOutboxEntity, UUID> {

    Optional<JobOutboxEntity> findByJobId(UUID jobId);
}
