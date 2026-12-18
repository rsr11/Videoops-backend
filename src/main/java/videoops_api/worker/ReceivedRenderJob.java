
package videoops_api.worker;

public record ReceivedRenderJob(
    String messageId,
    String receiptHandle,
    RenderJobMessage payload
) {}
