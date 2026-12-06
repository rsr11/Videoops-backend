package videoops_api.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import videoops_api.video.VideoPreset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class S3OutputUploadServiceTest {

    private static final String BUCKET = "videoops-test-bucket";

    @TempDir
    Path tempDir;

    @Test
    void shouldUploadProcessedVideoToS3() throws Exception {
        S3Client client = mock(S3Client.class);
        S3OutputUploadService service =
            new S3OutputUploadService(client, BUCKET);

        UUID jobId = UUID.randomUUID();
        UUID claimToken = UUID.randomUUID();
        Path output = tempDir.resolve("rendered.mp4");
        Files.writeString(output, "processed-video-content");

        when(client.putObject(
            any(PutObjectRequest.class),
            any(RequestBody.class)
        )).thenReturn(PutObjectResponse.builder()
            .eTag("\"output-etag\"")
            .build());

        S3UploadedOutput result = service.upload(
            jobId, claimToken, VideoPreset.VERTICAL, output
        );

        String expectedKey =
            "outputs/" + jobId + "/" + claimToken + "/vertical.mp4";

        assertEquals(BUCKET, result.bucket());
        assertEquals(expectedKey, result.objectKey());
        assertEquals(Files.size(output), result.sizeBytes());
        assertEquals("\"output-etag\"", result.eTag());

        ArgumentCaptor<PutObjectRequest> captor =
            ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(client).putObject(
            captor.capture(), any(RequestBody.class)
        );

        assertEquals(BUCKET, captor.getValue().bucket());
        assertEquals(expectedKey, captor.getValue().key());
        assertEquals("video/mp4", captor.getValue().contentType());
    }

    @Test
    void shouldRejectEmptyProcessedVideo() throws Exception {
        S3Client client = mock(S3Client.class);
        S3OutputUploadService service =
            new S3OutputUploadService(client, BUCKET);

        Path output = tempDir.resolve("empty.mp4");
        Files.createFile(output);

        assertThrows(IOException.class, () -> service.upload(
            UUID.randomUUID(),
            UUID.randomUUID(),
            VideoPreset.VERTICAL,
            output
        ));

        verifyNoInteractions(client);
    }

    @Test
    void shouldPropagateS3UploadFailure() throws Exception {
        S3Client client = mock(S3Client.class);
        S3OutputUploadService service =
            new S3OutputUploadService(client, BUCKET);

        Path output = tempDir.resolve("rendered.mp4");
        Files.writeString(output, "video-content");

        when(client.putObject(
            any(PutObjectRequest.class),
            any(RequestBody.class)
        )).thenThrow(S3Exception.builder()
            .statusCode(503)
            .message("S3 unavailable")
            .build());

        assertThrows(S3Exception.class, () -> service.upload(
            UUID.randomUUID(),
            UUID.randomUUID(),
            VideoPreset.SQUARE,
            output
        ));

        // Preserve the file for handling by the orchestrator.
        assertTrue(Files.exists(output));
    }

    @Test
    void shouldUseDifferentKeysForDifferentAttempts() throws Exception {
        S3Client client = mock(S3Client.class);
        S3OutputUploadService service =
            new S3OutputUploadService(client, BUCKET);

        UUID jobId = UUID.randomUUID();
        UUID firstToken = UUID.randomUUID();
        UUID secondToken = UUID.randomUUID();

        Path output = tempDir.resolve("rendered.mp4");
        Files.writeString(output, "processed-video");

        when(client.putObject(
            any(PutObjectRequest.class),
            any(RequestBody.class)
        )).thenReturn(PutObjectResponse.builder()
            .eTag("\"etag\"")
            .build());

        S3UploadedOutput first = service.upload(
            jobId, firstToken, VideoPreset.VERTICAL, output
        );
        S3UploadedOutput second = service.upload(
            jobId, secondToken, VideoPreset.VERTICAL, output
        );

        assertNotEquals(first.objectKey(), second.objectKey());
        assertEquals(
            "outputs/" + jobId + "/" + firstToken + "/vertical.mp4",
            first.objectKey()
        );
        assertEquals(
            "outputs/" + jobId + "/" + secondToken + "/vertical.mp4",
            second.objectKey()
        );
        verify(client, times(2)).putObject(
            any(PutObjectRequest.class),
            any(RequestBody.class)
        );
    }
}
