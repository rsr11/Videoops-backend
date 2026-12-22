-- Display name of the file the user uploaded. Sanitized by the API before insert;
-- the check is a second line of defence. NULL for uploads created before V15
-- or when the client sent no usable name.
ALTER TABLE videoops_uploads
    ADD COLUMN original_file_name VARCHAR(200),
    ADD CONSTRAINT videoops_upload_file_name_shape CHECK (
        original_file_name IS NULL OR (
            char_length(original_file_name) BETWEEN 1 AND 200
            -- Explicit ranges (not [[:cntrl:]]) so the result does not depend on database locale.
            AND original_file_name !~ '[\x01-\x1F\x7F/\\"]'
        )
    );