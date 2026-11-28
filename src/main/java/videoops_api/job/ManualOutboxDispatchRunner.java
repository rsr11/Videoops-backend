
package videoops_api.job;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@Profile("local")
@ConditionalOnProperty(
    name = "videoops.dispatch.manual.enabled",
    havingValue = "true"
)
public class ManualOutboxDispatchRunner
        implements ApplicationRunner {

    private final OutboxDispatchService dispatcher;
    private final String jobIdText;

    public ManualOutboxDispatchRunner(
            OutboxDispatchService dispatcher,
            @Value("${videoops.dispatch.manual.job-id:}")
            String jobIdText
    ) {
        this.dispatcher = dispatcher;
        this.jobIdText = jobIdText;
    }

    @Override
    public void run(ApplicationArguments args) {

        if (jobIdText.isBlank()) {
            throw new IllegalArgumentException(
                "Manual dispatch requires a job ID"
            );
        }

        UUID jobId = UUID.fromString(jobIdText.trim());

        boolean dispatched =
                dispatcher.dispatchJob(jobId);

        if (!dispatched) {
            System.out.println(
                "No eligible outbox event for job: "
                    + jobId
            );
            return;
        }

        System.out.println(
            "Successfully dispatched job to SQS: "
                + jobId
        );
    }
}
