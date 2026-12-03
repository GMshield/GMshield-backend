package io.github.gmshield.materials.service;

import io.github.gmshield.limits.service.StoredBytes;
import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.UploadStorage;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * How much material an owner stores, for the limits (Story 9.3): each version at the size of the file the GM sent, and an
 * upload in progress (a set's open and complete photos) with its full size. A discarded version holds nothing.
 */
@Service
class MaterialStorage implements StoredBytes {

    private final MaterialStore materials;
    private final UploadStorage uploads;

    MaterialStorage(MaterialStore materials, UploadStorage uploads) {
        this.materials = materials;
        this.uploads = uploads;
    }

    @Override
    public long of(UUID ownerId) {
        return materials.storedBytes() + uploads.joined().lengths(ownerId, materials.uploadingVersions());
    }
}
