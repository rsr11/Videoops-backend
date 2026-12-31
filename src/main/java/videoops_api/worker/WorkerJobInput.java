package videoops_api.worker;

import videoops_api.video.VideoPreset;

import java.util.UUID;

public record WorkerJobInput(
    UUID jobId,
    VideoPreset preset,
    String sourceBucket,
    String sourceKey,
    UUID claimToken,
    int cropPosition
) {}