
package videoops_api.job;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import videoops_api.storage.S3MetadataService;
import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class S3JobServiceTest {

    private static final String BUCKET =
            "videoops-test-bucket";

    private static final String OBJECT_KEY =
            "uploads/08f140e6-2bb8-4521-b9b4-e7b99abe5c16.mp4";


    // TEST 1: Valid S3 video creates a processing job
    @Test
    void shouldCreateJobWithS3Source() {

        S3MetadataService metadataService =
                mock(S3MetadataService.class);

        CloudJobPersistenceService persistenceService =
                mock(CloudJobPersistenceService.class);

        S3ObjectMetadata metadata = new S3ObjectMetadata(
            OBJECT_KEY,
            16568227L,
            "video/mp4",
            "\"test-etag\"",
            Instant.now()
        );

        when(metadataService.getMetadata(OBJECT_KEY))
                .thenReturn(metadata);

        VideoJob expected = new VideoJob(
            UUID.randomUUID(),
            VideoPreset.VERTICAL,
            JobStatus.PENDING,
            Instant.now(),
            Instant.now(),
            null
        );

        when(persistenceService.createJobWithOutbox(
            eq(metadata),
            eq(VideoPreset.VERTICAL),
            eq(BUCKET)
        )).thenReturn(expected);

        S3JobService service = new S3JobService(
            metadataService,
            persistenceService,
            BUCKET
        );

        VideoJob result = service.createJob(
            OBJECT_KEY,
            VideoPreset.VERTICAL
        );

        assertEquals(expected.id(), result.id());
        assertEquals(JobStatus.PENDING, result.status());
        assertEquals(VideoPreset.VERTICAL, result.preset());

        verify(metadataService).getMetadata(OBJECT_KEY);

        verify(persistenceService).createJobWithOutbox(
            eq(metadata),
            eq(VideoPreset.VERTICAL),
            eq(BUCKET)
        );
    }


    // TEST 2: Reject empty video
    @Test
    void shouldRejectEmptyVideo() {
        assertInvalidUpload(
            0L,
            "video/mp4",
            "\"etag\""
        );
    }


    // TEST 3: Reject oversized video
    @Test
    void shouldRejectOversizedVideo() {
        assertInvalidUpload(
            500L * 1024 * 1024 + 1,
            "video/mp4",
            "\"etag\""
        );
    }


    // TEST 4: Reject unsupported content type
    @Test
    void shouldRejectUnsupportedContentType() {
        assertInvalidUpload(
            1024L,
            "application/pdf",
            "\"etag\""
        );
    }


    // TEST 5: Reject missing ETag
    @Test
    void shouldRejectMissingETag() {
        assertInvalidUpload(
            1024L,
            "video/mp4",
            null
        );
    }


    // TEST 6: S3 failure must not create a database job
    @Test
    void shouldNotPersistWhenS3VerificationFails() {

        S3MetadataService metadataService =
                mock(S3MetadataService.class);

        CloudJobPersistenceService persistenceService =
                mock(CloudJobPersistenceService.class);

        when(metadataService.getMetadata(OBJECT_KEY))
                .thenThrow(
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Video not found"
                    )
                );

        S3JobService service = new S3JobService(
            metadataService,
            persistenceService,
            BUCKET
        );

        ResponseStatusException exception =
                assertThrows(
                    ResponseStatusException.class,
                    () -> service.createJob(
                        OBJECT_KEY,
                        VideoPreset.VERTICAL
                    )
                );

        assertEquals(
            HttpStatus.NOT_FOUND,
            exception.getStatusCode()
        );

        verifyNoInteractions(persistenceService);
    }


    // Helper method for invalid upload tests
    private void assertInvalidUpload(
            long size,
            String contentType,
            String etag
    ) {

        S3MetadataService metadataService =
                mock(S3MetadataService.class);

        CloudJobPersistenceService persistenceService =
                mock(CloudJobPersistenceService.class);

        when(metadataService.getMetadata(OBJECT_KEY))
                .thenReturn(
                    new S3ObjectMetadata(
                        OBJECT_KEY,
                        size,
                        contentType,
                        etag,
                        Instant.now()
                    )
                );

        S3JobService service = new S3JobService(
            metadataService,
            persistenceService,
            BUCKET
        );

        ResponseStatusException exception =
                assertThrows(
                    ResponseStatusException.class,
                    () -> service.createJob(
                        OBJECT_KEY,
                        VideoPreset.VERTICAL
                    )
                );

        assertEquals(
            HttpStatus.BAD_REQUEST,
            exception.getStatusCode()
        );

        // Invalid uploads must never reach persistence
        verifyNoInteractions(persistenceService);
    }
}
