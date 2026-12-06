
package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import videoops_api.video.VideoConversionService;
import videoops_api.video.VideoValidationService;
import videoops_api.video.VideoPreset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkerTranscodeServiceTest {

    private static final String KEY =
        "uploads/08f140e6-2bb8-4521-b9b4-e7b99abe5c16.mp4";

    @TempDir
    Path tempDir;

    private S3VideoDownloadService downloader;
    private VideoConversionService converter;
    private VideoValidationService validator;

    private WorkerTranscodeService service;

    @BeforeEach
    void setUp() {

        downloader = mock(S3VideoDownloadService.class);
        converter = mock(VideoConversionService.class);
        validator = mock(VideoValidationService.class);

        service = new WorkerTranscodeService(
            downloader,
            converter,
            validator
        );
    }

    private void mockDownload() throws Exception {

        when(downloader.download(
            eq(KEY),
            any(Path.class)
        )).thenAnswer(invocation -> {

            Path input = invocation.getArgument(1);

            Files.writeString(input, "original-video");
            return input;
        });
    }

    @Test
    void shouldDownloadConvertAndValidate()
            throws Exception {

        mockDownload();

        doAnswer(invocation -> {

            Path output = invocation.getArgument(1);

            Files.writeString(
                output,
                "converted-video"
            );

            return null;

        }).when(converter).convert(
            any(Path.class),
            any(Path.class),
            eq(VideoPreset.VERTICAL)
        );

        Path directory = tempDir.resolve("job-1");

        Path result = service.transcode(
            KEY,
            VideoPreset.VERTICAL,
            directory
        );

        Path expectedOutput =
            directory.resolve("rendered.mp4");

        assertEquals(expectedOutput, result);
        assertTrue(Files.exists(result));

        // Original should be removed after conversion
        assertFalse(Files.exists(
            directory.resolve("original.mp4")
        ));

        verify(validator).validate(
            expectedOutput,
            VideoPreset.VERTICAL
        );

        // Verify correct execution order
        var order = inOrder(
            downloader,
            converter,
            validator
        );

        order.verify(downloader).download(
            eq(KEY),
            any(Path.class)
        );

        order.verify(converter).convert(
            any(Path.class),
            eq(expectedOutput),
            eq(VideoPreset.VERTICAL)
        );

        order.verify(validator).validate(
            expectedOutput,
            VideoPreset.VERTICAL
        );
    }

    @Test
    void shouldCleanFilesWhenConversionFails()
            throws Exception {

        mockDownload();

        doAnswer(invocation -> {

            Path output = invocation.getArgument(1);

            Files.writeString(output, "partial");

            throw new IOException("FFmpeg failed");

        }).when(converter).convert(
            any(Path.class),
            any(Path.class),
            eq(VideoPreset.VERTICAL)
        );

        Path directory = tempDir.resolve("job-2");

        assertThrows(
            IOException.class,
            () -> service.transcode(
                KEY,
                VideoPreset.VERTICAL,
                directory
            )
        );

        assertFalse(Files.exists(
            directory.resolve("original.mp4")
        ));

        assertFalse(Files.exists(
            directory.resolve("rendered.mp4")
        ));

        verifyNoInteractions(validator);
    }

    @Test
    void shouldCleanFilesWhenValidationFails()
            throws Exception {

        mockDownload();

        doAnswer(invocation -> {

            Path output = invocation.getArgument(1);

            Files.writeString(output, "invalid-output");
            return null;

        }).when(converter).convert(
            any(Path.class),
            any(Path.class),
            eq(VideoPreset.SQUARE)
        );

        doThrow(new IOException("Invalid video"))
            .when(validator)
            .validate(
                any(Path.class),
                eq(VideoPreset.SQUARE)
            );

        Path directory = tempDir.resolve("job-3");

        assertThrows(
            IOException.class,
            () -> service.transcode(
                KEY,
                VideoPreset.SQUARE,
                directory
            )
        );

        assertFalse(Files.exists(
            directory.resolve("original.mp4")
        ));

        assertFalse(Files.exists(
            directory.resolve("rendered.mp4")
        ));
    }
}
