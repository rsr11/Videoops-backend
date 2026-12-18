
package videoops_api.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class S3VideoDownloadServiceTest {

    private static final String BUCKET =
        "videoops-test-bucket";

    private static final String KEY =
        "uploads/08f140e6-2bb8-4521-b9b4-e7b99abe5c16.mp4";

    @TempDir
    Path tempDir;

    @Test
    void shouldRequestCorrectS3Object()
            throws Exception {

        S3Client client = mock(S3Client.class);

        S3VideoDownloadService service =
            new S3VideoDownloadService(client, BUCKET);

        Path target = tempDir.resolve("original.mp4");

        Path result = service.download(KEY, target);

        assertEquals(target.toAbsolutePath(), result);

        ArgumentCaptor<GetObjectRequest> captor =
            ArgumentCaptor.forClass(GetObjectRequest.class);

        verify(client).getObject(
            captor.capture(),
            any(ResponseTransformer.class)
        );

        assertEquals(BUCKET, captor.getValue().bucket());
        assertEquals(KEY, captor.getValue().key());
    }

    @Test
    void shouldRejectInvalidObjectKey() {

        S3Client client = mock(S3Client.class);

        S3VideoDownloadService service =
            new S3VideoDownloadService(client, BUCKET);

        assertThrows(
            IllegalArgumentException.class,
            () -> service.download(
                "../private/secret.mp4",
                tempDir.resolve("original.mp4")
            )
        );

        verifyNoInteractions(client);
    }

    @Test
    void shouldDeletePartialFileWhenDownloadFails()
            throws Exception {

        S3Client client = mock(S3Client.class);

        S3VideoDownloadService service =
            new S3VideoDownloadService(client, BUCKET);

        Path target = tempDir.resolve("original.mp4");

        doAnswer(invocation -> {
            Files.writeString(target, "partial");
            throw new IllegalStateException(
                "Simulated download failure"
            );
        }).when(client).getObject(
            any(GetObjectRequest.class),
            any(ResponseTransformer.class)
        );

        assertThrows(
            IllegalStateException.class,
            () -> service.download(KEY, target)
        );

        assertFalse(Files.exists(target));
    }
}
